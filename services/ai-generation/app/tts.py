"""Shared TTS providers and bounded WAV transport. Audio is returned privately to Core."""
import asyncio
import base64
import io
import json
import logging
import time
import wave
from datetime import datetime, timedelta, timezone
from email.utils import parsedate_to_datetime
from typing import Literal

from pydantic import Field, field_validator, model_validator, model_serializer

from .coach import StrictModel
from .providers.base import ProviderError
from .redaction import redact_string

MAX_AUDIO_BYTES = 3_000_000
CARTESIA_TTS_URL = "https://api.cartesia.ai/tts/bytes"
MAX_CARTESIA_ERROR_BYTES = 8192
logger = logging.getLogger(__name__)
PROMPT_VERSION = "TTS_WAV_V1"
# Preserve provenance and queued-job fingerprints for recipes created before provider selection.
LEGACY_SCENARIO_PROMPT_HASH = "be3eaa2824a9727a70bf4975c1b1caffe31176bc2fad82092cd32de4d4c0837d"


class TtsInput(StrictModel):
    kind: Literal["tts"] = "tts"
    text: str = Field(min_length=1, max_length=1200)

    @field_validator("text")
    @classmethod
    def safe_text(cls, value):
        return redact_string(value)


class ScenarioTtsRecipe(StrictModel):
    provider: Literal["cartesia", "openai_compatible"] = "cartesia"
    id: str = Field(pattern=r"^[a-zA-Z0-9_.-]{1,64}$")
    model: str = Field(pattern=r"^[a-zA-Z0-9_.-]{1,100}$")
    apiVersion: str = Field(max_length=10)
    language: Literal["en"]
    outputFormat: Literal["wav-pcm16-mono-24000"]
    voices: list[str] = Field(min_length=2, max_length=2)

    @model_serializer(mode="wrap")
    def preserve_legacy_recipe(self, handler):
        result = handler(self)
        if "provider" not in self.model_fields_set:
            result.pop("provider", None)
        return result

    @model_validator(mode="after")
    def valid_voices(self):
        import re
        pattern = r"[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}" if self.provider == "cartesia" else r"[a-zA-Z0-9_.-]{1,100}"
        if len(set(self.voices)) != 2 or any(not re.fullmatch(pattern, v) for v in self.voices):
            raise ValueError("recipe requires two distinct provider voice IDs")
        if (self.provider == "cartesia" and not re.fullmatch(r"\d{4}-\d{2}-\d{2}", self.apiVersion)
                or self.provider != "cartesia" and self.apiVersion):
            raise ValueError("invalid recipe API version")
        return self


class ScenarioTtsInput(StrictModel):
    kind: Literal["scenario_tts"] = "scenario_tts"
    text: str = Field(min_length=1, max_length=1200)
    speakerId: str = Field(pattern=r"^[a-z][a-z0-9-]{0,15}$")
    voiceId: str = Field(min_length=1, max_length=100)
    recipe: ScenarioTtsRecipe

    @field_validator("text")
    @classmethod
    def unchanged_safe_text(cls, value):
        if redact_string(value) != value or "[REDACTED]" in value:
            raise ValueError("TTS_TEXT_REDACTED")
        return value

    @model_validator(mode="after")
    def approved_voice(self):
        if self.voiceId not in self.recipe.voices:
            raise ValueError("voice is not in the recipe")
        return self


def validate_wav(audio: bytes):
    if not 44 <= len(audio) <= MAX_AUDIO_BYTES:
        raise ValueError("invalid audio size")
    if audio[:4] != b"RIFF" or audio[8:12] != b"WAVE" or int.from_bytes(audio[4:8], "little") + 8 != len(audio):
        raise ValueError("invalid WAV signature or length")
    try:
        with wave.open(io.BytesIO(audio), "rb") as wav:
            if (wav.getnchannels() != 1 or wav.getsampwidth() != 2 or wav.getframerate() != 24000
                    or wav.getcomptype() != "NONE" or wav.getnframes() < 1
                    or len(wav.readframes(wav.getnframes())) != wav.getnframes() * 2):
                raise ValueError("invalid PCM audio")
    except (wave.Error, EOFError) as exc:
        raise ValueError("invalid WAV") from exc


def finalize_wav(audio: bytes) -> bytes:
    # Cartesia streams WAV with unknown RIFF/data sizes; finalize only after HTTP EOF.
    if (44 <= len(audio) <= MAX_AUDIO_BYTES and audio[:4] == b"RIFF"
            and audio[8:12] == b"WAVE" and audio[4:8] == b"\xff" * 4):
        offset = 12
        while offset + 8 <= len(audio):
            chunk = audio[offset:offset + 4]
            size = int.from_bytes(audio[offset + 4:offset + 8], "little")
            if chunk == b"data":
                if size == 0xFFFFFFFF:
                    size = len(audio) - offset - 8
                    if size < 2 or size % 2:
                        raise ValueError("invalid PCM audio")
                    finalized = bytearray(audio)
                    finalized[4:8] = (len(audio) - 8).to_bytes(4, "little")
                    finalized[offset + 4:offset + 8] = size.to_bytes(4, "little")
                    audio = bytes(finalized)
                break
            offset += 8 + size + size % 2
    validate_wav(audio)
    return audio


class CartesiaProvider:
    @staticmethod
    def configuration(settings):
        return {"url": settings.cartesia_url, "key": settings.cartesia_api_key, "model": settings.cartesia_model,
                "voice": settings.cartesia_voice, "version": settings.cartesia_version}

    @staticmethod
    def request(text, model, voice, version, language="en"):
        return ({"model_id": model, "transcript": text, "language": language, "voice": {"mode": "id", "id": voice},
                 "output_format": {"container": "wav", "encoding": "pcm_s16le", "sample_rate": 24000}},
                {"Cartesia-Version": version})


class CartesiaUnavailable(ProviderError):
    """No eligible account or the private account registry could not be used."""


class _CartesiaCreditsExhausted(Exception):
    def __init__(self, retry_at):
        super().__init__("Cartesia credits exhausted")
        self.retry_at = retry_at


def _credit_retry_at(value):
    now = datetime.now(timezone.utc)
    try:
        if value and value.isascii() and value.isdecimal():
            if len(value) > 7:
                return None
            retry_at = now + timedelta(seconds=int(value))
        else:
            retry_at = parsedate_to_datetime(value)
        if now < retry_at <= now + timedelta(days=31):
            return retry_at
    except (TypeError, ValueError, OverflowError):
        pass
    return None


async def _cartesia_credits_exhausted(response):
    body = bytearray()
    async for chunk in response.aiter_bytes(chunk_size=MAX_CARTESIA_ERROR_BYTES):
        if len(body) + len(chunk) > MAX_CARTESIA_ERROR_BYTES:
            return False
        body.extend(chunk)
    try:
        error = json.loads(body)
    except (ValueError, RecursionError):
        return False
    # Cartesia uses 402 for payment errors beyond the account's model credits.
    return (isinstance(error, dict) and error.get("error_code") == "quota_exceeded"
            and error.get("title") == "Model credits limit reached")


async def _cartesia_registry_call(operation, *args, **kwargs):
    try:
        return await asyncio.to_thread(operation, *args, **kwargs)
    except ValueError:
        raise CartesiaUnavailable("Cartesia account service unavailable") from None


async def synthesize_cartesia(text, settings, config, client, deadline, *, language="en"):
    from . import provider_registry

    accounts = None
    dsn = settings.ai_provider_database_url
    if settings.registry_ownership == "private":
        accounts = await _cartesia_registry_call(provider_registry.list_cartesia_keys, dsn, settings.ai_provider_encryption_key)
    if accounts is not None:
        if config["url"] != CARTESIA_TTS_URL:
            raise CartesiaUnavailable("Private Cartesia accounts require the official endpoint")
        for account in accounts:
            if time.monotonic() >= deadline:
                raise TimeoutError("TTS deadline exhausted")
            if account.exhausted and not account.probe_due:
                continue
            probe = None
            if account.exhausted:
                probe = await _cartesia_registry_call(provider_registry.claim_cartesia_probe, dsn, account)
                if probe is None:
                    continue
            try:
                audio = await synthesize_wav(text, CartesiaProvider, {**config, "key": account.api_key},
                                             client, deadline, language=language, pooled_cartesia=True)
            except _CartesiaCreditsExhausted as error:
                await _cartesia_registry_call(provider_registry.record_cartesia_exhaustion, dsn, account,
                                              error.retry_at, probe=probe)
                continue
            if probe is not None:
                try:
                    await _cartesia_registry_call(provider_registry.restore_cartesia_key, dsn, account, probe=probe)
                except CartesiaUnavailable:
                    # The WAV is complete. Keep the existing lease and return the paid result.
                    logger.warning("cartesia_account_restore_unavailable")
            return audio
        raise CartesiaUnavailable("No eligible Cartesia account")
    if not config["key"]:
        if settings.registry_ownership == "private":
            raise CartesiaUnavailable("No eligible Cartesia account")
        raise ValueError("TTS is not configured")
    return await synthesize_wav(text, CartesiaProvider, config, client, deadline, language=language)


class OpenAiCompatibleProvider:
    @staticmethod
    def configuration(settings):
        return {"url": settings.openai_tts_url, "key": settings.openai_tts_api_key, "model": settings.openai_tts_model,
                "voice": settings.openai_tts_voice, "version": ""}

    @staticmethod
    def request(text, model, voice, version, language="en"):
        return {"model": model, "input": text, "voice": voice, "response_format": "wav"}, {}


PROVIDERS = {"cartesia": CartesiaProvider, "openai_compatible": OpenAiCompatibleProvider}


def provider_for(payload, settings):
    return payload.recipe.provider if isinstance(payload, ScenarioTtsInput) else settings.tts_provider


async def synthesize(payload, settings, client, deadline):
    recipe = payload.recipe if isinstance(payload, ScenarioTtsInput) else None
    if recipe is not None and recipe not in settings.scenario_tts_recipes:
        raise ValueError("scenario TTS recipe is not approved")
    adapter = PROVIDERS[provider_for(payload, settings)]
    config = adapter.configuration(settings)
    if recipe is not None:
        config.update(model=recipe.model, voice=payload.voiceId, version=recipe.apiVersion)
    if not settings.tts_enabled or not all(config[field] for field in ("model", "voice")):
        raise ValueError("TTS is not configured")
    if adapter is CartesiaProvider:
        audio = await synthesize_cartesia(payload.text, settings, config, client, deadline)
    else:
        if not config["key"]:
            raise ValueError("TTS is not configured")
        audio = await synthesize_wav(payload.text, adapter, config, client, deadline)
    return {"contentType": "audio/wav", "size": len(audio), "audioBase64": base64.b64encode(audio).decode()}


async def synthesize_wav(text, adapter, config, client, deadline, *, language="en", pooled_cartesia=False) -> bytes:
    body, headers = adapter.request(text, config["model"], config["voice"], config["version"], language)
    timeout = min(45, deadline - time.monotonic())
    if timeout <= 0:
        raise TimeoutError("TTS deadline exhausted")
    async with client.stream("POST", config["url"], json=body, timeout=timeout, follow_redirects=False,
            headers={"Authorization": "Bearer " + config["key"], **headers}) as response:
        if pooled_cartesia and response.status_code == 402 and await _cartesia_credits_exhausted(response):
            raise _CartesiaCreditsExhausted(_credit_retry_at(response.headers.get("Retry-After")))
        response.raise_for_status()
        if response.headers.get("content-type", "").split(";")[0].lower() not in ("audio/wav", "audio/x-wav", "audio/wave"):
            raise ValueError("invalid audio content type")
        audio = bytearray()
        async for chunk in response.aiter_bytes():
            if len(audio) + len(chunk) > MAX_AUDIO_BYTES:
                raise ValueError("audio exceeds limit")
            audio.extend(chunk)
    return finalize_wav(bytes(audio))
