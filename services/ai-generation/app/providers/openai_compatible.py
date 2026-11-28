"""Provider-neutral OpenAI-compatible chat-completions client.

Gemini's OpenAI-compatible endpoint uses this request/response contract. The
client is only selected when the configured provider is a cloud provider.

API key is read from config and never written to logs or exception messages.
"""
from __future__ import annotations

import json
import logging
import re
import time
from typing import Any

import httpx
from jsonschema import Draft202012Validator, ValidationError

from ..providers.base import ModelProvider, ProviderError, ProviderHttpError

logger = logging.getLogger("dictalab.ai_generation.providers.openai_compatible")

_FENCE_RE = re.compile(r"```(?:json)?\s*([\s\S]*?)```", re.IGNORECASE)
_DEADLINE_BUFFER = 1.0
_MAX_AUDIO_RESPONSE_BYTES = 32_000


class OpenAiCompatibleProvider(ModelProvider):
    """OpenAI-compatible cloud provider used by Gemini."""

    def __init__(
        self,
        *,
        base_url: str,
        api_key: str,
        model: str,
        temperature: float = 0.3,
        client: httpx.AsyncClient,
        max_tokens: int = 2200,
        provider_name: str = "openai_compatible",
        chat_completions_path: str | None = None,
        extra_headers: dict[str, str] | None = None,
        use_json_schema: bool = False,
        extra_body: dict[str, Any] | None = None,
        cache_stable_prefix: bool = False,
        private_audio: bool = False,
    ) -> None:
        base = base_url.rstrip("/")
        if chat_completions_path:
            self._url = (base if base.endswith("/chat/completions") else
                         base + "/chat/completions" if base.endswith("/v1") else
                         base + "/" + chat_completions_path.lstrip("/"))
        else:
            self._url = base if base.endswith("/chat/completions") else base + ("/chat/completions" if base.endswith("/v1") else "/v1/chat/completions")
        self._api_key = api_key   # never logged
        self._model = model
        self._temperature = temperature
        self._client = client
        self._max_tokens = max_tokens
        self.last_usage = {}
        self.last_request = {}
        self._provider_name = provider_name
        self._extra_headers = dict(extra_headers or {})
        self._use_json_schema = use_json_schema
        self._extra_body = dict(extra_body or {})
        if type(cache_stable_prefix) is not bool or cache_stable_prefix and provider_name != "deepseek":
            raise ValueError("cache prefix layout requires DeepSeek")
        self._cache_stable_prefix = cache_stable_prefix
        self._private_audio = private_audio

    @property
    def name(self) -> str:
        return self._provider_name

    async def complete(
        self,
        messages: list[dict[str, Any]],
        schema: dict[str, Any],
        deadline: float,
        purpose: str,
        *,
        temperature: float | None = None,
    ) -> dict[str, Any]:
        self.last_usage = {}
        self.last_request = {}
        if not self._api_key:
            raise ProviderError(f"{self._provider_name}:no_api_key_configured")
        remaining = deadline - time.monotonic()
        if remaining < _DEADLINE_BUFFER:
            raise TimeoutError(f"{self._provider_name}: deadline exhausted before {purpose}")
        response_format = (
            {"type": "json_schema", "json_schema": {
                "name": purpose, "strict": True, "schema": schema,
            }}
            if self._use_json_schema else {"type": "json_object"}
        )
        body = {
            "model": self._model,
            "max_tokens": self._max_tokens,
            "temperature": temperature if temperature is not None else self._temperature,
            "messages": messages,
            "response_format": response_format,
            **self._extra_body,
        }
        if self._provider_name != "gemini" and schema:
            schema_message = {"role": "system", "content": "Return one JSON object matching this JSON schema: " + json.dumps(schema)}
            # Per-request enum IDs must not precede the reusable instructions/payload prefix.
            body["messages"] = ([*messages, schema_message] if self._cache_stable_prefix else
                                [schema_message, *messages])
        headers = {
            "Authorization": f"Bearer {self._api_key}",
            "Content-Type": "application/json",
            **self._extra_headers,
        }
        from ..cache_observation import request_details, usage_details
        if not self._private_audio:
            self.last_request = request_details(body)
        try:
            timeout = httpx.Timeout(max(remaining - 0.5, 1.0))
            response = (await self._bounded_audio_response(body, headers, timeout) if self._private_audio else
                        await self._client.post(self._url, json=body, headers=headers, timeout=timeout))
            if response.status_code == 429 or response.status_code >= 500:
                server_failure = False
                if self._provider_name == "gemini" and response.status_code in (500, 503):
                    try:
                        error = response.json()
                        if isinstance(error, list) and len(error) == 1:
                            error = error[0]
                        # Gateway HTML/timeouts do not prove that Gemini rejected the generation.
                        detail = error.get("error", {}) if isinstance(error, dict) and set(error) == {"error"} else {}
                        server_failure = (isinstance(detail, dict) and detail.get("code") == response.status_code
                            and detail.get("status") == {500: "INTERNAL", 503: "UNAVAILABLE"}[response.status_code])
                    except ValueError:
                        pass
                raise ProviderHttpError(response.status_code, response.headers.get("Retry-After"), self._provider_name,
                                        server_failure=server_failure)
            if response.status_code in (400, 401, 403, 422):
                error = ProviderError(
                    f"{self._provider_name}:{purpose}:client_error:{response.status_code}"
                )
                # Preserve only the numeric status; response bodies can contain private request data.
                error.status = response.status_code
                raise error
            response.raise_for_status()
            data = response.json()
            if self._private_audio:
                choices = data.get("choices") if isinstance(data, dict) else None
                choice = choices[0] if isinstance(choices, list) and len(choices) == 1 else None
                message = choice.get("message") if isinstance(choice, dict) else None
                if (not isinstance(message, dict) or not isinstance(message.get("content"), str)
                        or choice.get("finish_reason") != "stop"):
                    raise ProviderError("Gemini audio response is incomplete")
                self.last_usage = usage_details(data)
                return _parse_content(message["content"], purpose, self._provider_name)
            self.last_usage = usage_details(data)
            choice = (data.get("choices") or [{}])[0]
            from ..observability import record_response
            usage = data.get("usage") if isinstance(data.get("usage"), dict) else {}
            record_response((choice.get("message") or {}).get("content"), model=data.get("model") or self._model,
                input_tokens=usage.get("prompt_tokens"), output_tokens=usage.get("completion_tokens"),
                cached_tokens=self.last_usage.get("cached_input_tokens"),
                finish_reason=choice.get("finish_reason"),
                reasoning=(choice.get("message") or {}).get("reasoning_content"))
            if choice.get("finish_reason") == "length":
                raise ProviderError(f"{self._provider_name}:{purpose}:output_truncated")
            raw = (choice.get("message") or {}).get("content", "")
            parsed = _parse_content(raw, purpose, self._provider_name)
            if self._provider_name != "gemini" and schema:
                try:
                    Draft202012Validator(schema).validate(parsed)
                except ValidationError:
                    raise ProviderError(f"{self._provider_name}:{purpose}:schema_mismatch") from None
            logger.info(
                f"{self._provider_name}_provider_complete",
                extra={"provider": self._provider_name, "purpose": purpose, "model": self._model},
            )
            return parsed
        except (httpx.TimeoutException, httpx.ConnectError) as exc:
            raise TimeoutError(f"{self._provider_name}:{purpose}:timeout") from exc
        except (httpx.HTTPStatusError, json.JSONDecodeError) as exc:
            raise ProviderError(f"{self._provider_name}:{purpose}:http_or_parse_error") from exc

    async def _bounded_audio_response(self, body, headers, timeout):
        headers["Accept-Encoding"] = "identity"
        async with self._client.stream("POST", self._url, json=body, headers=headers, timeout=timeout) as response:
            content = bytearray()
            if response.is_success:
                if response.headers.get("content-type", "").split(";", 1)[0].strip().lower() != "application/json":
                    raise ProviderError("Gemini audio response is not JSON")
                async for chunk in response.aiter_bytes():
                    if len(content) + len(chunk) > _MAX_AUDIO_RESPONSE_BYTES:
                        raise ProviderError("Gemini audio response exceeds limit")
                    content.extend(chunk)
            retry = response.headers.get("Retry-After")
            return httpx.Response(response.status_code, content=bytes(content), headers={"Retry-After": retry} if retry else {},
                                  request=response.request)


def _parse_content(raw: str, purpose: str, provider_name: str = "openai_compatible") -> dict[str, Any]:
    """Strip optional markdown fences then strict-parse JSON."""
    stripped = raw.strip()
    match = _FENCE_RE.search(stripped)
    if match:
        stripped = match.group(1).strip()
    try:
        parsed = json.loads(stripped)
    except json.JSONDecodeError as exc:
        raise ProviderError(f"{provider_name}:{purpose}:invalid_json") from exc
    if not isinstance(parsed, dict):
        raise ProviderError(f"{provider_name}:{purpose}:response_not_object")
    return parsed
