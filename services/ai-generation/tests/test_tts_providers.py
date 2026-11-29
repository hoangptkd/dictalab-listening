"""Provider switching must preserve the private audio contract and frozen lesson recipes."""
import base64
import io
import json
import time
import wave
from dataclasses import replace
from datetime import datetime, timedelta, timezone
from uuid import uuid4
from unittest.mock import patch

import httpx
import pytest

from app import provider_registry, tts
from app.config import Settings
from app.jobs import JobEvent, JobRequest, JobStore, capability_metadata, digest, execution_fingerprint
from app.worker import execute


def wav_bytes():
    output = io.BytesIO()
    with wave.open(output, "wb") as audio:
        audio.setparams((1, 2, 24000, 0, "NONE", "NONE"))
        audio.writeframes(b"\x01\x00" * 10)
    return output.getvalue()


def recipe(provider="openai_compatible"):
    return {"id": "speech-pair-v1", "provider": provider, "model": "speech-model", "apiVersion": "",
            "language": "en", "outputFormat": "wav-pcm16-mono-24000", "voices": ["alloy", "nova"]}


def request(payload):
    return JobRequest(jobId=uuid4(), requestId=uuid4(), userScope="a" * 64, idempotencyKey="tts/" + str(uuid4()),
                      deadline=datetime.now(timezone.utc) + timedelta(seconds=60), payload=payload)


@pytest.mark.asyncio
@pytest.mark.parametrize("provider", ["cartesia", "openai_compatible"])
async def test_provider_selection_has_separate_credentials_and_preserves_audio(provider):
    settings = Settings(tts_provider=provider, conversation_enabled=False, cartesia_api_key="cartesia-test-key",
                        openai_tts_api_key="speech-test-key", openai_tts_model="speech-model", openai_tts_voice="alloy")
    calls = []
    def respond(req):
        calls.append(req)
        body = json.loads(req.content)
        if provider == "cartesia":
            assert req.headers["Authorization"] == "Bearer cartesia-test-key"
            assert body["transcript"] == "At nine."
            assert body["voice"]["mode"] == "id"
            assert "Cartesia-Version" in req.headers
        else:
            assert req.headers["Authorization"] == "Bearer speech-test-key"
            assert body == {"model": "speech-model", "input": "At nine.", "voice": "alloy", "response_format": "wav"}
            assert "Cartesia-Version" not in req.headers
        return httpx.Response(200, content=wav_bytes(), headers={"Content-Type": "audio/wav"})
    payload = tts.TtsInput(text="At nine.")
    async with httpx.AsyncClient(transport=httpx.MockTransport(respond)) as client:
        result = await tts.synthesize(payload, settings, client, time.monotonic() + 20)
    assert base64.b64decode(result["audioBase64"]) == wav_bytes()
    assert capability_metadata(payload, settings)["provider"] == provider
    assert len(calls) == 1


@pytest.mark.asyncio
async def test_frozen_recipe_survives_default_provider_change_and_has_verifiable_metadata(tmp_path):
    approved = recipe()
    settings = Settings(tts_provider="cartesia", openai_tts_api_key="speech-test-key", scenario_tts_recipes=[approved])
    store = JobStore(tmp_path / "tts.sqlite")
    for voice in approved["voices"]:
        req = request({"kind": "scenario_tts", "text": "At nine.", "speakerId": "c1", "voiceId": voice, "recipe": approved})
        store.register(req, settings)
        event = JobEvent(**req.model_dump(), payloadHash=digest(req.payload.model_dump()))
        def respond(http_request):
            assert json.loads(http_request.content)["voice"] == voice
            assert http_request.headers["Authorization"] == "Bearer speech-test-key"
            return httpx.Response(200, content=wav_bytes(), headers={"Content-Type": "audio/wav"})
        client = httpx.AsyncClient(transport=httpx.MockTransport(respond))
        with patch("app.worker.httpx.AsyncClient", return_value=client):
            result = await execute(event, settings)
        assert result["provider"] == "openai_compatible"
        assert result["recipeHash"] == digest(approved)
        assert result["voiceId"] == voice
        assert result["model"] == approved["model"]
        changed = settings.model_copy(update={"tts_provider": "openai_compatible", "openai_tts_voice": "other"})
        assert execution_fingerprint(req.payload, changed) == execution_fingerprint(req.payload, settings)


def test_provider_and_voice_changes_invalidate_generic_jobs_but_key_rotation_does_not():
    payload = tts.TtsInput(text="At nine.")
    settings = Settings(tts_provider="openai_compatible", openai_tts_model="speech-model", openai_tts_voice="alloy")
    original = execution_fingerprint(payload, settings)
    for changes in ({"tts_provider": "cartesia"}, {"openai_tts_voice": "nova"}, {"openai_tts_model": "another-model"},
                    {"openai_tts_url": "https://example.com/speech"}):
        assert execution_fingerprint(payload, settings.model_copy(update=changes)) != original
    assert execution_fingerprint(payload, settings.model_copy(update={"openai_tts_api_key": "rotated-test-key"})) == original


@pytest.mark.asyncio
@pytest.mark.parametrize("status,content_type,body", [(429, "audio/wav", wav_bytes()),
    (503, "audio/wav", wav_bytes()), (200, "application/json", b"{}"), (200, "audio/wav", b"invalid")])
async def test_alternate_provider_errors_never_retry_or_fall_back(status, content_type, body):
    calls = []
    settings = Settings(tts_provider="openai_compatible", cartesia_api_key="cartesia-test-key",
        openai_tts_api_key="speech-test-key", openai_tts_model="speech-model", openai_tts_voice="alloy")
    def respond(req):
        calls.append(req)
        assert req.headers["Authorization"] == "Bearer speech-test-key"
        return httpx.Response(status, content=body, headers={"Content-Type": content_type})
    async with httpx.AsyncClient(transport=httpx.MockTransport(respond)) as client:
        with pytest.raises((httpx.HTTPStatusError, ValueError)):
            await tts.synthesize(tts.TtsInput(text="At nine."), settings, client, time.monotonic() + 20)
    assert len(calls) == 1


def test_implicit_legacy_recipe_serialization_and_provenance_stay_unchanged():
    old = {"id": "pair-v1", "model": "sonic-3.6", "apiVersion": "2026-08-14", "language": "en",
           "outputFormat": "wav-pcm16-mono-24000",
           "voices": ["00000000-0000-0000-0000-000000000001", "00000000-0000-0000-0000-000000000002"]}
    payload = tts.ScenarioTtsInput(text="At nine.", speakerId="c1", voiceId=old["voices"][0], recipe=old)
    assert payload.model_dump()["recipe"] == old
    assert capability_metadata(payload, Settings())["promptHash"] == tts.LEGACY_SCENARIO_PROMPT_HASH
    explicit = {**old, "provider": "cartesia"}
    assert tts.ScenarioTtsRecipe(**explicit).model_dump() == explicit


@pytest.mark.asyncio
async def test_disabled_missing_credentials_and_unapproved_recipe_never_send():
    calls = []
    async with httpx.AsyncClient(transport=httpx.MockTransport(lambda req: calls.append(req))) as client:
        for settings in (Settings(tts_enabled=False, cartesia_api_key="test-key"), Settings(tts_provider="openai_compatible")):
            with pytest.raises(ValueError, match="TTS is not configured"):
                await tts.synthesize(tts.TtsInput(text="At nine."), settings, client, time.monotonic() + 20)
        payload = tts.ScenarioTtsInput(text="At nine.", speakerId="c1", voiceId="alloy", recipe=recipe())
        with pytest.raises(ValueError, match="not approved"):
            await tts.synthesize(payload, Settings(openai_tts_api_key="test-key"), client, time.monotonic() + 20)
    assert calls == []


@pytest.mark.parametrize("values", [{"tts_provider": "unknown"}, {"openai_tts_url": "http://example.com/speech"},
    {"openai_tts_url": "https://secret@example.com/speech"}, {"openai_tts_api_key": "bad\nkey"}])
def test_configuration_rejects_unsafe_or_unknown_providers(values):
    with pytest.raises(ValueError):
        Settings(**values)


def test_shared_environment_settings_are_independent_of_text_provider_and_hide_keys(monkeypatch):
    monkeypatch.setenv("DICTALAB_TTS_PROVIDER", "openai_compatible")
    monkeypatch.setenv("DICTALAB_TTS_OPENAI_API_KEY", "speech-test-key")
    monkeypatch.setenv("DICTALAB_TTS_OPENAI_MODEL", "speech-model")
    monkeypatch.setenv("DICTALAB_TTS_OPENAI_VOICE", "alloy")
    settings = Settings(cartesia_api_key="cartesia-test-key")
    assert settings.tts_provider == "openai_compatible"
    assert settings.openai_tts_api_key == "speech-test-key"
    assert "speech-test-key" not in repr(settings)
    assert "cartesia-test-key" not in repr(settings)


@pytest.fixture
def cartesia_registry(monkeypatch):
    accounts = [provider_registry.CartesiaKey(name, "test-" + name, uuid4(), False, False)
                for name in ("first", "second")]
    calls = []
    lease = uuid4()

    def exhaust(_, account, retry_at, *, probe):
        calls.append(("exhaust", account.id, retry_at, probe))
        accounts[accounts.index(account)] = replace(account, exhausted=True, probe_due=False)

    def claim(_, account):
        calls.append(("claim", account.id))
        return lease

    def restore(_, account, *, probe):
        assert probe == lease
        calls.append(("restore", account.id))
        accounts[accounts.index(account)] = replace(account, exhausted=False, probe_due=False)

    monkeypatch.setattr(provider_registry, "list_cartesia_keys", lambda *_: tuple(accounts))
    monkeypatch.setattr(provider_registry, "claim_cartesia_probe", claim)
    monkeypatch.setattr(provider_registry, "record_cartesia_exhaustion", exhaust)
    monkeypatch.setattr(provider_registry, "restore_cartesia_key", restore)
    return accounts, calls


def private_cartesia_settings(**values):
    return Settings(cartesia_api_key="test-legacy", **values).model_copy(
        update={"registry_ownership": "private", "ai_provider_config_source": "database"})


def credit_error(**overrides):
    return {"error_code": "quota_exceeded", "title": "Model credits limit reached", **overrides}


@pytest.mark.asyncio
async def test_cartesia_worker_failover_keeps_recipe_and_recovers_in_priority_order(cartesia_registry):
    accounts, changes = cartesia_registry
    approved = {**recipe("cartesia"), "apiVersion": "2026-08-14",
                "voices": ["00000000-0000-0000-0000-000000000001", "00000000-0000-0000-0000-000000000002"]}
    settings = private_cartesia_settings(scenario_tts_recipes=[approved])
    req = request({"kind": "scenario_tts", "text": "At nine.", "speakerId": "c1",
                   "voiceId": approved["voices"][1], "recipe": approved})
    event = JobEvent(**req.model_dump(), payloadHash=digest(req.payload.model_dump()))
    calls = []

    def respond(req):
        calls.append((req.headers["Authorization"], req.headers["Cartesia-Version"], json.loads(req.content)))
        if len(calls) == 1:
            return httpx.Response(402, json=credit_error(), headers={"Retry-After": "180"})
        return httpx.Response(200, content=wav_bytes(), headers={"Content-Type": "audio/wav"})

    client = httpx.AsyncClient(transport=httpx.MockTransport(respond))
    now = datetime.now(timezone.utc)
    with patch("app.worker.httpx.AsyncClient", return_value=client):
        result = await execute(event, settings)
    assert [call[0] for call in calls] == ["Bearer test-first", "Bearer test-second"]
    assert calls[0][1:] == calls[1][1:]
    assert calls[1][1] == approved["apiVersion"]
    assert calls[1][2]["model_id"] == approved["model"]
    assert calls[1][2]["voice"]["id"] == approved["voices"][1]
    assert result["voiceId"] == approved["voices"][1]
    assert changes[0][:2] == ("exhaust", "first") and changes[0][3] is None
    assert now + timedelta(seconds=179) <= changes[0][2] <= datetime.now(timezone.utc) + timedelta(seconds=180)

    payload = tts.TtsInput(text="At nine.")
    async with httpx.AsyncClient(transport=httpx.MockTransport(respond)) as client:
        await tts.synthesize(payload, settings, client, time.monotonic() + 20)
        accounts[0] = replace(accounts[0], probe_due=True)
        await tts.synthesize(payload, settings, client, time.monotonic() + 20)
    assert [call[0] for call in calls[2:]] == ["Bearer test-second", "Bearer test-first"]
    assert changes[1:] == [("claim", "first"), ("restore", "first")]
    assert not accounts[0].exhausted


class InterruptedAudio(httpx.AsyncByteStream):
    async def __aiter__(self):
        yield b"began audio"
        raise httpx.ReadError("stream interrupted")


@pytest.mark.asyncio
@pytest.mark.parametrize("failure,expected", [
    ("different-402", httpx.HTTPStatusError), ("oversized-402", httpx.HTTPStatusError),
    ("unauthorized", httpx.HTTPStatusError), ("rate-limited", httpx.HTTPStatusError),
    ("server-error", httpx.HTTPStatusError), ("redirect", httpx.HTTPStatusError),
    ("timeout", httpx.ReadTimeout), ("interrupted", httpx.ReadError), ("invalid-wav", ValueError),
])
async def test_cartesia_never_replays_ambiguous_or_non_credit_errors(cartesia_registry, failure, expected):
    _, changes = cartesia_registry
    calls = []

    def respond(req):
        calls.append(req.headers["Authorization"])
        if failure == "different-402":
            return httpx.Response(402, json=credit_error(title="Payment required"))
        if failure == "oversized-402":
            return httpx.Response(402, json=credit_error(message="a" * 8192))
        if failure == "unauthorized":
            return httpx.Response(401)
        if failure == "rate-limited":
            return httpx.Response(429, json=credit_error())
        if failure == "server-error":
            return httpx.Response(503)
        if failure == "redirect":
            return httpx.Response(307, headers={"Location": "https://elsewhere.example"})
        if failure == "timeout":
            raise httpx.ReadTimeout("uncertain request result")
        if failure == "interrupted":
            return httpx.Response(200, stream=InterruptedAudio(), headers={"Content-Type": "audio/wav"})
        return httpx.Response(200, content=b"invalid WAV", headers={"Content-Type": "audio/wav"})

    async with httpx.AsyncClient(transport=httpx.MockTransport(respond), follow_redirects=True) as client:
        with pytest.raises(expected):
            await tts.synthesize(tts.TtsInput(text="At nine."), private_cartesia_settings(), client, time.monotonic() + 20)
    assert calls == ["Bearer test-first"]
    assert changes == []


@pytest.mark.asyncio
async def test_cartesia_lease_conflict_skips_probe_and_pool_exhaustion_stays_closed(cartesia_registry, monkeypatch):
    accounts, changes = cartesia_registry
    accounts[0] = replace(accounts[0], exhausted=True, probe_due=True)
    monkeypatch.setattr(provider_registry, "claim_cartesia_probe", lambda *_: None)
    calls = []

    def respond(req):
        calls.append(req.headers["Authorization"])
        return httpx.Response(402, json=credit_error(), headers={"Retry-After": "invalid"})

    async with httpx.AsyncClient(transport=httpx.MockTransport(respond)) as client:
        for _ in range(2):
            with pytest.raises(tts.CartesiaUnavailable):
                await tts.synthesize(tts.TtsInput(text="At nine."), private_cartesia_settings(), client, time.monotonic() + 20)
    assert calls == ["Bearer test-second"]
    assert changes == [("exhaust", "second", None, None)]


@pytest.mark.asyncio
async def test_cartesia_legacy_key_is_used_only_before_registry_migration(monkeypatch):
    calls = []

    def respond(req):
        calls.append(req.headers["Authorization"])
        return httpx.Response(200, content=wav_bytes(), headers={"Content-Type": "audio/wav"})

    settings, payload = private_cartesia_settings(), tts.TtsInput(text="At nine.")
    async with httpx.AsyncClient(transport=httpx.MockTransport(respond)) as client:
        monkeypatch.setattr(provider_registry, "list_cartesia_keys", lambda *_: None)
        await tts.synthesize(payload, settings, client, time.monotonic() + 20)
        monkeypatch.setattr(provider_registry, "list_cartesia_keys", lambda *_: ())
        with pytest.raises(tts.CartesiaUnavailable):
            await tts.synthesize(payload, settings, client, time.monotonic() + 20)
    assert calls == ["Bearer test-legacy"]
