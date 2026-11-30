"""Exercise the private Voice Teacher HTTP contract without provider credentials."""

import base64
import io
import json
import wave
from dataclasses import replace
from uuid import uuid4

import httpx
import pytest
from fastapi.testclient import TestClient

from app import main, provider_registry, teacher_live, teacher_speech
from app.config import GEMINI_COMPLETIONS_URL, GeminiSource, Settings
from app.gemini_pool import quota_store

TOKEN = "teacher-test-token-at-least-32-characters"
HEADERS = {"X-Service-Token": TOKEN}
WAV_HEADERS = {**HEADERS, "Content-Type": "audio/wav"}
STT = "/v1/teacher/speech-to-text"
TTS = "/v1/teacher/text-to-speech"
LIVE = "/v1/teacher/live"
CARTESIA_WAV = "/v1/tts/cartesia/wav"
GEMINI_MODEL = "gemini-3.5-flash-lite"


def wav_bytes(rate=16000, frames=10, channels=1):
    output = io.BytesIO()
    with wave.open(output, "wb") as audio:
        audio.setparams((channels, 2, rate, 0, "NONE", "NONE"))
        audio.writeframes(b"\x01\x00" * frames * channels)
    return output.getvalue()


def gemini_source(id, **overrides):
    return GeminiSource(**{"id": id, "project_id": uuid4().hex, "model": GEMINI_MODEL,
                          "api_key": "gemini-" + id, "enabled": True, **overrides})


def gemini_response(result, finish="stop"):
    return httpx.Response(200, json={"choices": [{"message": {"content": json.dumps(result)}, "finish_reason": finish}]})


@pytest.fixture
def speech_api(monkeypatch, tmp_path):
    settings = Settings(service_token=TOKEN, teacher_speech_enabled=True, gemini_model=GEMINI_MODEL,
                        gemini_quota_enabled=True, gemini_quota_backend="memory", gemini_providers=[gemini_source("speech")],
                        cartesia_api_key="tts-test-key", jobs_database=str(tmp_path / "jobs.sqlite"))
    monkeypatch.setattr(main, "settings", settings)
    monkeypatch.setattr(main, "semaphore", None)
    monkeypatch.setattr(teacher_speech, "_cooldown_until", {})
    real_client = httpx.AsyncClient

    def provider(handler):
        def connect(**options):
            assert options == {"follow_redirects": False, "trust_env": False}
            return real_client(transport=httpx.MockTransport(handler), **options)
        monkeypatch.setattr(teacher_speech.httpx, "AsyncClient", connect)

    with TestClient(main.app) as client:
        yield client, provider, settings
    assert not list(tmp_path.iterdir())


def test_speech_auth_and_validation_precede_provider(speech_api):
    client, provider, settings = speech_api
    provider(lambda _: pytest.fail("invalid input dispatched"))
    assert client.post(STT, content=wav_bytes(), headers={"Content-Type": "audio/wav"}).status_code == 401
    assert client.post(TTS, json={"text": "At nine.", "language": "en"}).status_code == 401
    settings.teacher_speech_enabled = False
    assert client.post(STT, headers=HEADERS).status_code == 503
    settings.teacher_speech_enabled = True
    assert client.post(STT, content=wav_bytes(), headers=HEADERS).status_code == 415
    assert client.post(TTS, content=b"{}", headers=HEADERS).status_code == 415
    audio = wav_bytes()
    wrong_bit_depth = audio[:34] + b"\x0c\x00" + audio[36:]
    extra_bytes = audio + b"\x00\x00"
    extra_bytes = extra_bytes[:4] + (len(extra_bytes) - 8).to_bytes(4, "little") + extra_bytes[8:]
    for wav in (b"invalid", wav_bytes(rate=24000), wav_bytes(channels=2), wav_bytes(frames=960001),
                audio[:-1], wrong_bit_depth, extra_bytes):
        reply = client.post(STT, content=wav, headers=WAV_HEADERS)
        assert reply.status_code == 400 and reply.headers["Cache-Control"] == "private, no-store"
    assert client.post(STT, content=b"x" * 2_000_001, headers=WAV_HEADERS).status_code == 413
    assert client.post(TTS, content=b"x" * 8193,
                       headers={**HEADERS, "Content-Type": "application/json"}).status_code == 413
    for text in ({"text": " ", "language": "en"}, {"text": "abc", "language": "de"},
                 {"text": "abc", "language": "en", "voice": "unsafe"}, {"text": "test@example.com", "language": "en"}):
        reply = client.post(TTS, json=text, headers=HEADERS)
        assert reply.status_code == 400 and "test@example.com" not in reply.text


@pytest.mark.parametrize("opener", (True, False))
def test_live_uses_managed_upstream_and_only_emits_terminal_transcripts(speech_api, monkeypatch, opener, caplog):
    client, _, settings = speech_api
    payload = {"topic": "Train tickets", "recentTurns": [{"role": "TEACHER", "text": "Which train?"}]}
    pcm = b"\x02\x01" * 8_000
    wav = wav_bytes(frames=4_100)
    if not opener:
        payload["audioBase64"] = base64.b64encode(wav).decode()
    outcome, sent = [], []
    source = gemini_source("live")
    store = type("Quota", (), {"report": lambda self, *args: outcome.append(args)})()
    replies = iter([
        {"setupComplete": {}},
        {"serverContent": {"modelTurn": {"parts": [{"inlineData": {"mimeType": "audio/pcm;rate=24000",
            "data": base64.b64encode(pcm).decode()}}]},
            "inputTranscription": {"text": "" if opener else "Hỏi vé train nhé."}}},
        {"serverContent": {"turnComplete": True, "outputTranscription": {"text": "Which day works for you?"}}},
    ])

    class Socket:
        async def __aenter__(self):
            return self

        async def __aexit__(self, *_):
            return False

        async def recv(self):
            return json.dumps(next(replies))

        async def send(self, message):
            sent.append(json.loads(message))

    def connection(url, **options):
        assert url == teacher_live.LIVE_URL
        assert options["additional_headers"] == {"x-goog-api-key": source.api_key}
        assert options["proxy"] is None and options["logger"].disabled
        return Socket()

    monkeypatch.setattr(teacher_live, "reserve_source", lambda *_: (store, source))
    monkeypatch.setattr(teacher_live, "DirectConnection", connection)
    assert client.post(LIVE, json=payload).status_code == 401
    assert client.post(LIVE, headers=HEADERS, json=payload).status_code == 503
    assert not sent
    settings.teacher_live_enabled = True
    assert client.post(LIVE, headers=HEADERS,
                       json={**payload, "audioBase64": base64.b64encode(wav_bytes(rate=24000)).decode()}).status_code == 400
    assert not sent
    response = client.post(LIVE, headers=HEADERS, json=payload)
    assert response.status_code == 200 and response.headers["X-Accel-Buffering"] == "no"
    assert response.headers["Cache-Control"] == "private, no-store"
    events = [json.loads(line) for line in response.iter_lines()]
    assert len(events) == 3 and all(set(line) == {"audio"} for line in events[:-1])
    assert b"".join(base64.b64decode(line["audio"]) for line in events[:-1]) == pcm
    assert events[-1] == {"learnerText": "" if opener else "Hỏi vé train nhé.", "spokenText": "Which day works for you?"}
    assert sent[0]["setup"]["realtimeInputConfig"] == {
        "automaticActivityDetection": {"disabled": True}, "activityHandling": "NO_INTERRUPTION"}
    if opener:
        assert set(sent[1]["realtimeInput"]) == {"text"}
    else:
        assert sent[1] == {"realtimeInput": {"activityStart": {}}}
        assert sent[-1] == {"realtimeInput": {"activityEnd": {}}}
        assert b"".join(base64.b64decode(item["realtimeInput"]["audio"]["data"]) for item in sent[2:-1]) == wav[44:]
    assert outcome == [(source, "success", 0)]
    assert "Which day works for you?" not in caplog.text and source.api_key not in caplog.text


def test_live_quota_uses_official_registry_keys_and_a_distinct_model_bucket(speech_api):
    _, _, configured = speech_api
    good = gemini_source("official")
    ignored = gemini_source("alternate", url="https://example.com/chat/completions")
    settings = configured.model_copy(update={"ai_provider_config_source": "database",
        "registry_ownership": "private", "cloud_providers": [ignored, good]})
    settings._registry_snapshot = True
    store, source = teacher_live.reserve_source(settings, 100)
    assert source.id == good.id and source.model == teacher_live.LIVE_MODEL
    assert store.execute(source, op="status")[:3] == [1, 100, 1]
    assert store.execute(good, op="status")[:3] == [0, 0, 0]


def test_stt_destination_contract_and_private_multilingual_response(speech_api, caplog, monkeypatch):
    client, provider, settings = speech_api
    audio = wav_bytes(frames=960000)
    transcript = "Let's go at nine. Chín giờ nhé."
    store = quota_store(settings, "gemini")
    monkeypatch.setenv("LANGFUSE_TRACING_ENABLED", "true")
    monkeypatch.setenv("DICTALAB_AI_TRACE_CONTENT", "true")
    monkeypatch.setattr("app.cache_observation.request_details", lambda _: pytest.fail("private audio was fingerprinted"))

    def respond(request):
        assert str(request.url) == GEMINI_COMPLETIONS_URL
        assert request.headers["Authorization"] == "Bearer gemini-speech"
        assert "X-Service-Token" not in request.headers
        payload = json.loads(request.content)
        assert payload["model"] == GEMINI_MODEL and payload["temperature"] == 0
        assert payload["response_format"]["json_schema"]["schema"]["required"] == ["text"]
        system, learner = payload["messages"]
        instruction = system["content"]
        assert "English and Vietnamese" in instruction and "Never translate" in instruction
        assert "starting at the first spoken words" in instruction
        assert "spoken command, question, or request is part of the transcript" in instruction
        assert "without carrying it out" in instruction
        part, = learner["content"]
        assert part["type"] == "input_audio" and part["input_audio"]["format"] == "wav"
        assert base64.b64decode(part["input_audio"]["data"]) == audio
        admitted = store.execute(settings.gemini_providers[0], op="status")
        assert admitted[0] == 1 and 1920 < admitted[1] < 8000
        return gemini_response({"text": " " + transcript + " "})

    provider(respond)
    response = client.post(STT, content=audio, headers=WAV_HEADERS)
    assert response.status_code == 200 and response.json() == {"text": transcript}
    assert response.headers["Cache-Control"] == "private, no-store"
    assert transcript not in caplog.text
    assert settings.selected_provider == "ollama"


@pytest.mark.parametrize("language,voice,provider_voice", [
    ("en", None, None),
    ("en", "skylar", "db6b0ed5-d5d3-463d-ae85-518a07d3c2b4"),
    ("en", "daniel", "47c38ca4-5f35-497b-b1a3-415245fb35e1"),
    ("en", "gemma", "62ae83ad-4f6a-430b-af41-a9bede9286ca"),
    ("en", "archie", "ef191366-f52f-447a-a398-ed8c0f2943a1"),
    ("en", "jacqueline", "9626c31c-bec5-4cca-baa8-f8ba9e84c8bc"),
    ("en", "kyle", "c961b81c-a935-4c17-bfb3-ba2239de8c2f"),
    ("en", "victoria", "dc30854e-e398-4579-9dc8-16f6cb2c19b9"),
    ("en", "george", "4bc3cb8c-adb9-4bb8-b5d5-cbbef950b991"),
    ("vi", None, "097283b8-f785-42e2-bbf0-83738e0be65a"),
    ("vi", "skylar", "097283b8-f785-42e2-bbf0-83738e0be65a"),
])
def test_ephemeral_tts_reuses_validated_binary_transport(speech_api, language, voice, provider_voice):
    client, provider, settings = speech_api
    output = wav_bytes(rate=24000)
    text = "Chín giờ nhé." if language == "vi" else "At nine."

    def respond(request):
        assert str(request.url) == "https://api.cartesia.ai/tts/bytes"
        assert request.headers["Authorization"] == "Bearer tts-test-key"
        payload = json.loads(request.content)
        assert payload["transcript"] == text and payload["language"] == ("vi-VN" if language == "vi" else "en")
        assert payload["voice"] == {"mode": "id", "id": provider_voice or settings.cartesia_voice}
        assert payload["output_format"] == {"container": "wav", "encoding": "pcm_s16le", "sample_rate": 24000}
        return httpx.Response(200, headers={"Content-Type": "audio/wav"}, content=output)

    provider(respond)
    payload = {"text": text, "language": language}
    if voice is not None:
        payload["voice"] = voice
    response = client.post(TTS, json=payload, headers=HEADERS)
    assert response.status_code == 200 and response.content == output
    assert response.headers["Content-Type"] == "audio/wav"
    assert response.headers["Cache-Control"] == "private, no-store"


@pytest.mark.parametrize("voice", ["", "Skylar", "unknown", "db6b0ed5-d5d3-463d-ae85-518a07d3c2b4"])
def test_ephemeral_tts_rejects_invalid_voice_before_provider_request(speech_api, voice):
    client, provider, _ = speech_api
    provider(lambda _: pytest.fail("invalid voice reached the provider"))
    response = client.post(TTS, json={"text": "At nine.", "language": "en", "voice": voice}, headers=HEADERS)
    assert response.status_code == 400
    assert response.headers["Cache-Control"] == "private, no-store"


@pytest.mark.parametrize("failure,expected", [("rate", 429), ("timeout", 504), ("redirect", 502),
    ("unexpected", 502), ("oversized", 502), ("broken-json", 502), ("bad-text", 502), ("truncated", 502)])
def test_stt_provider_failures_are_bounded_sanitized_and_never_retried(speech_api, failure, expected, caplog):
    client, provider, _ = speech_api
    calls = []
    sentinel = "PRIVATE_TRANSCRIPT_SENTINEL"

    def respond(request):
        calls.append(request)
        if failure == "rate":
            return httpx.Response(429, content=sentinel, headers={"Retry-After": "8"})
        if failure == "timeout":
            raise httpx.ReadTimeout(sentinel)
        if failure == "redirect":
            return httpx.Response(302, headers={"Location": "https://example.com"})
        if failure == "unexpected":
            return httpx.Response(200, content=sentinel)
        if failure == "oversized":
            return gemini_response({"text": sentinel * 2000})
        if failure == "broken-json":
            return httpx.Response(200, text=sentinel, headers={"Content-Type": "application/json"})
        if failure == "truncated":
            return gemini_response({"text": sentinel}, finish="length")
        return gemini_response({"text": sentinel + "\x00"})

    provider(respond)
    response = client.post(STT, content=wav_bytes(), headers=WAV_HEADERS)
    assert response.status_code == expected
    assert sentinel not in response.text and sentinel not in caplog.text
    if failure == "rate":
        assert response.headers["Retry-After"] == "8"
        blocked = client.post(STT, content=wav_bytes(), headers=WAV_HEADERS)
        assert blocked.status_code == 429 and int(blocked.headers["Retry-After"]) > 0
    assert len(calls) == 1


def test_speech_never_replays_a_quota_rejection_and_cooldown_is_shared(speech_api):
    client, provider, settings = speech_api
    settings.gemini_providers.append(gemini_source("second", priority=1))
    hits = []

    def respond(request):
        hits.append(request.headers["Authorization"])
        return httpx.Response(429, headers={"Retry-After": "8"})

    provider(respond)
    assert client.post(STT, content=wav_bytes(), headers=WAV_HEADERS).status_code == 429
    assert hits == ["Bearer gemini-speech"]
    # A later separate request may use another account, but a sent request is never replayed.
    assert client.post(STT, content=wav_bytes(), headers=WAV_HEADERS).status_code == 429
    assert hits == ["Bearer gemini-speech", "Bearer gemini-second"]
    assert client.post(STT, content=wav_bytes(), headers=WAV_HEADERS).status_code == 429
    assert len(hits) == 2


def test_ephemeral_tts_rejects_invalid_provider_wav(speech_api):
    client, provider, _ = speech_api
    provider(lambda _: httpx.Response(200, content=wav_bytes(), headers={"Content-Type": "audio/wav"}))
    response = client.post(TTS, json={"text": "At nine.", "language": "en"}, headers=HEADERS)
    assert response.status_code == 502
    assert response.headers["Cache-Control"] == "private, no-store"


@pytest.mark.parametrize("migrated", [False, True])
def test_cartesia_429_does_not_fail_over_and_cooldown_is_shared(speech_api, monkeypatch, migrated):
    client, provider, settings = speech_api
    settings.registry_ownership = "private"
    settings.ai_provider_config_source = "database"
    keys = tuple(provider_registry.CartesiaKey(name, "private-" + name, uuid4(), False, False)
                 for name in ("first", "second"))
    monkeypatch.setattr(provider_registry, "list_cartesia_keys", lambda *_: keys if migrated else None)
    hits = []

    def respond(request):
        hits.append(request.headers["Authorization"])
        return httpx.Response(429, headers={"Retry-After": "8"})

    provider(respond)
    first = client.post(TTS, json={"text": "At nine.", "language": "en"}, headers=HEADERS)
    assert first.status_code == 429 and first.headers["Retry-After"] == "8"
    for route, payload in ((TTS, {"text": "At nine.", "language": "en"}), (CARTESIA_WAV, {"text": "At nine."})):
        blocked = client.post(route, json=payload, headers=HEADERS)
        assert blocked.status_code == 429 and int(blocked.headers["Retry-After"]) > 0
    assert hits == ["Bearer private-first" if migrated else "Bearer tts-test-key"]


def test_generic_cartesia_endpoint_shares_teacher_key_state_and_works_without_teacher(speech_api, monkeypatch):
    client, provider, settings = speech_api
    settings.registry_ownership = "private"
    settings.ai_provider_config_source = "database"
    settings.cartesia_api_key = ""
    keys = [provider_registry.CartesiaKey(name, "private-" + name, uuid4(), False, False)
            for name in ("first", "second")]
    calls = []
    output = wav_bytes(rate=24000)

    def record(_, key, retry_at, *, probe):
        keys[keys.index(key)] = replace(key, exhausted=True)

    def respond(req):
        calls.append((req.headers["Authorization"], json.loads(req.content)))
        if calls[-1][0] == "Bearer private-first":
            return httpx.Response(402, json={"error_code": "quota_exceeded", "title": "Model credits limit reached"})
        return httpx.Response(200, headers={"Content-Type": "audio/wav"}, content=output)

    monkeypatch.setattr(provider_registry, "list_cartesia_keys", lambda *_: tuple(keys))
    monkeypatch.setattr(provider_registry, "record_cartesia_exhaustion", record)
    provider(respond)
    result = client.post(TTS, json={"text": "At nine.", "language": "vi"}, headers=HEADERS)
    assert result.status_code == 200 and result.content == output
    assert calls[0][1] == calls[1][1]
    assert calls[0][1]["voice"]["id"] == teacher_speech.TEACHER_VI_VOICE
    assert calls[0][1]["language"] == "vi-VN"

    settings.teacher_speech_enabled = False
    assert client.post(CARTESIA_WAV, json={"text": "At nine."}).status_code == 401
    assert client.post(CARTESIA_WAV, json={"text": "At nine.", "voice": "skip-default"}, headers=HEADERS).status_code == 400
    result = client.post(CARTESIA_WAV, json={"text": "At nine."}, headers=HEADERS)
    assert result.status_code == 200 and result.content == output
    assert result.headers["Cache-Control"] == "private, no-store"
    assert [call[0] for call in calls] == ["Bearer private-first", "Bearer private-second", "Bearer private-second"]
    assert calls[-1][1]["voice"]["id"] == settings.cartesia_voice
    assert calls[-1][1]["model_id"] == settings.cartesia_model

    keys.clear()
    result = client.post(CARTESIA_WAV, json={"text": "At nine."}, headers=HEADERS)
    assert result.status_code == 503 and result.headers["Cache-Control"] == "private, no-store"
    assert len(calls) == 3


def test_voice_requires_explicit_opt_in_and_existing_official_gemini_access():
    assert not Settings().teacher_speech_enabled
    with pytest.raises(ValueError, match="Teacher transcription requires"):
        Settings(service_token=TOKEN, teacher_speech_enabled=True, cartesia_api_key="tts-test-key")
    with pytest.raises(ValueError, match="Teacher speech requires"):
        Settings(service_token=TOKEN, teacher_speech_enabled=True, gemini_api_key="gemini-test-key",
                 cartesia_url="https://example.com/tts/bytes", cartesia_api_key="tts-test-key")
    with pytest.raises(ValueError, match="Teacher transcription requires"):
        Settings(service_token=TOKEN, teacher_speech_enabled=True, cartesia_api_key="tts-test-key",
                 gemini_quota_enabled=True, gemini_quota_backend="memory",
                 gemini_providers=[gemini_source("unsafe", url="https://example.com/chat/completions")])


def test_private_teacher_can_start_with_keys_managed_instead_of_legacy_environment(monkeypatch):
    monkeypatch.setattr(provider_registry, "load_registry", lambda *_, **__: ({}, [gemini_source("speech")]))
    settings = Settings(service_token=TOKEN, teacher_speech_enabled=True, registry_ownership="private",
                        ai_provider_config_source="database", cartesia_api_key="")
    assert settings.teacher_speech_enabled and not settings.cartesia_api_key
