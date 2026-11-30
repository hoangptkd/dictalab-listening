(() => {
    "use strict";

    const WAV_RATE = 16000;
    const MAX_RECORD_MS = 59000;
    const VAD_PRE_ROLL_MS = 320;

    function makeVad() {
        let speech = 0;
        let silence = 0;
        let heard = false;
        return (samples, rate, manual = false) => {
            let power = 0;
            for (const sample of samples) power += sample * sample;
            const duration = samples.length * 1000 / rate;
            // Manual capture has an explicit send action, so it can accept a quieter voice.
            if (Math.sqrt(power / samples.length) >= (manual ? 0.008 : 0.016)) {
                speech += duration;
                silence = 0;
                if (speech >= 180) heard = true;
            } else {
                speech = Math.max(0, speech - duration);
                silence += duration;
            }
            return {heard, silence, shouldSubmit: heard && !manual && silence >= 2400};
        };
    }

    function encodeWav(frames, sampleRate) {
        const length = frames.reduce((sum, samples) => sum + samples.length, 0);
        const input = new Float32Array(length);
        let offset = 0;
        for (const samples of frames) {
            input.set(samples, offset);
            offset += samples.length;
        }
        const ratio = sampleRate / WAV_RATE;
        const count = Math.floor(length / ratio);
        const wav = new DataView(new ArrayBuffer(44 + count * 2));
        const tag = (offset, name) => [...name].forEach((c, i) => wav.setUint8(offset + i, c.charCodeAt(0)));
        tag(0, "RIFF"); wav.setUint32(4, wav.byteLength - 8, true); tag(8, "WAVE");
        tag(12, "fmt "); wav.setUint32(16, 16, true); wav.setUint16(20, 1, true); wav.setUint16(22, 1, true);
        wav.setUint32(24, WAV_RATE, true); wav.setUint32(28, WAV_RATE * 2, true);
        wav.setUint16(32, 2, true); wav.setUint16(34, 16, true);
        tag(36, "data"); wav.setUint32(40, count * 2, true);
        for (let i = 0; i < count; i++) {
            const start = i * ratio;
            const end = (i + 1) * ratio;
            let sum = 0;
            for (let sample = Math.floor(start); sample < end && sample < length; sample++) {
                const weight = Math.min(sample + 1, end) - Math.max(sample, start);
                sum += input[sample] * weight;
            }
            const value = Math.max(-1, Math.min(1, sum / ratio));
            wav.setInt16(44 + i * 2, value < 0 ? value * 32768 : value * 32767, true);
        }
        return wav.buffer;
    }

    function canCapture(state, visible, busy) {
        return state?.phase === "LEARNER" && visible && !busy;
    }

    function canReplay(state, buffer) {
        return state?.phase === "CHECK" && Boolean(state.check) && buffer?.completed === true && buffer.turnId === state.turnId;
    }

    function playBuffer(context, buffer, complete) {
        const source = context.createBufferSource();
        let tail;
        let cancelled = false;
        const end = context.currentTime + buffer.duration;
        const afterOutput = () => {
            if (cancelled) return;
            const timestamp = context.getOutputTimestamp?.();
            if (context.state !== "running" || (timestamp?.performanceTime > 0 && timestamp.contextTime < end)) {
                tail = setTimeout(afterOutput, 25);
            } else {
                complete();
            }
        };
        source.buffer = buffer;
        source.connect(context.destination);
        source.onended = () => {
            source.disconnect();
            const latency = (context.baseLatency || 0) + (context.outputLatency || 0);
            tail = setTimeout(afterOutput, Math.ceil(latency * 1000));
        };
        try { source.start(0); }
        catch (error) { source.disconnect(); throw error; }
        return () => {
            cancelled = true;
            clearTimeout(tail);
            source.onended = null;
            source.stop();
            source.disconnect();
        };
    }

    function livePlayer(context) {
        const sources = new Set();
        let end = 0;
        let finished = false;
        let cancelled = false;
        let timer;
        let resolve;
        const drained = new Promise(done => { resolve = done; });
        function afterOutput() {
            if (cancelled || !finished || sources.size) return;
            const timestamp = context.getOutputTimestamp?.();
            if (context.state === "closed") {
                resolve(false);
            } else if (context.state !== "running" || (timestamp?.performanceTime > 0 && timestamp.contextTime < end)) {
                timer = setTimeout(afterOutput, 25);
            } else {
                resolve(true);
            }
        }
        return {
            append(base64) {
                if (cancelled || finished) throw new Error("Audio queue closed");
                const pcm = atob(base64);
                if (!pcm.length || pcm.length % 2) throw new Error("Invalid PCM");
                const audio = context.createBuffer(1, pcm.length / 2, 24000);
                const samples = audio.getChannelData(0);
                for (let i = 0; i < samples.length; i++) {
                    const word = pcm.charCodeAt(i * 2) | pcm.charCodeAt(i * 2 + 1) << 8;
                    samples[i] = (word << 16 >> 16) / 32768;
                }
                const source = context.createBufferSource();
                const start = end > context.currentTime ? end : context.currentTime + 0.025;
                source.buffer = audio;
                source.connect(context.destination);
                source.onended = () => {
                    sources.delete(source);
                    source.disconnect();
                    if (finished && !sources.size) {
                        const latency = (context.baseLatency || 0) + (context.outputLatency || 0);
                        timer = setTimeout(afterOutput, Math.ceil(latency * 1000));
                    }
                };
                try { source.start(start); }
                catch (error) { source.disconnect(); throw error; }
                sources.add(source);
                end = start + audio.duration;
            },
            finish() {
                finished = true;
                if (!sources.size) {
                    const latency = (context.baseLatency || 0) + (context.outputLatency || 0);
                    timer = setTimeout(afterOutput, Math.ceil(latency * 1000));
                }
                return drained;
            },
            cancel() {
                cancelled = true;
                clearTimeout(timer);
                for (const source of sources) {
                    source.onended = null;
                    source.stop();
                    source.disconnect();
                }
                sources.clear();
                resolve(false);
            }
        };
    }

    async function readLiveVoice(body, onAudio) {
        const reader = body.getReader();
        const decoder = new TextDecoder("utf-8", {fatal: true});
        let pending = "";
        let audioLength = 0;
        let state;
        const limit = 300_000;
        function line(text) {
            if (!text.trim()) return;
            if (state || text.length > limit) throw new Error("Invalid live response");
            const event = JSON.parse(text);
            if (typeof event.audio === "string" && event.audio.length > 0) {
                audioLength += event.audio.length;
                if (audioLength > 4_000_000) throw new Error("Live audio too long");
                onAudio(event.audio);
            } else if (event.state?.phase === "PLAYING" && typeof event.state.turnId === "string") {
                state = event.state;
            } else {
                throw new Error("Live voice unavailable");
            }
        }
        try {
            while (true) {
                const {value, done} = await reader.read();
                pending += decoder.decode(value, {stream: !done});
                let index;
                while ((index = pending.indexOf("\n")) !== -1) {
                    line(pending.slice(0, index));
                    pending = pending.slice(index + 1);
                }
                if (pending.length > limit) throw new Error("Live frame too large");
                if (done) break;
            }
            line(pending);
            if (!state || !audioLength) throw new Error("Incomplete live response");
            return state;
        } catch (error) {
            void reader.cancel().catch(() => {});
            throw error;
        } finally {
            reader.releaseLock();
        }
    }

    if (typeof module !== "undefined" && module.exports) {
        module.exports = {WAV_RATE, MAX_RECORD_MS, makeVad, encodeWav, canCapture, canReplay, playBuffer, livePlayer, readLiveVoice};
        return;
    }

    const apiRoot = "/api/v1/teacher";
    const viewRoot = "/ai-teacher";
    const bridge = () => window.DictaLabListeningBridge;
    const root = document.querySelector("#teacher-content");
    const heading = document.querySelector("#teacher-heading");
    const navigation = document.querySelector("#teacher-navigation");
    const skills = {LISTENING: "Hiểu khi nghe", SPEAKING: "Diễn đạt khi nói",
        INTERACTION: "Tương tác hội thoại", FOUNDATION: "Nền tảng ngôn ngữ"};
    const levels = {UNASSESSED: "Chưa đánh giá", BEGINNER: "Bắt đầu", DEVELOPING: "Đang phát triển",
        INDEPENDENT: "Tự chủ", CONFIDENT: "Tự tin"};
    const topics = ["Daily Life", "Work", "Travel", "Job Interview"];
    const topicNames = {"Daily Life": "Đời sống", Work: "Công việc", Travel: "Du lịch", "Job Interview": "Phỏng vấn"};
    const accents = {US: "Anh–Mỹ", UK: "Anh–Anh"};
    const voices = [
        {alias: "skylar", name: "Skylar", accent: "US"},
        {alias: "gemma", name: "Gemma", accent: "UK"},
        {alias: "daniel", name: "Daniel", accent: "US"},
        {alias: "archie", name: "Archie", accent: "UK"},
        {alias: "jacqueline", name: "Jacqueline", accent: "US"},
        {alias: "victoria", name: "Victoria", accent: "UK"},
        {alias: "kyle", name: "Kyle", accent: "US"},
        {alias: "george", name: "George", accent: "UK"}
    ];
    const voiceChoiceKey = "dictalab.teacher.voice";
    const voiceRotationKey = "dictalab.teacher.voice-rotation";
    const recordModeKey = "dictalab.teacher.record-mode";
    const outcomes = {CORRECT: "Đúng", PARTIAL: "Đúng một phần", INCORRECT: "Chưa đúng", UNGRADED: "Chưa chấm được"};
    const formatDate = new Intl.DateTimeFormat("vi-VN", {dateStyle: "medium", timeStyle: "short"});
    let availability;
    let liveAvailable = false;
    let currentView;
    let live;
    let lastView;
    let voicePreview;
    const savedVoice = readVoiceSetting(voiceChoiceKey);
    let preferredVoice = voices.find(voice => voice.alias === savedVoice);
    const savedRotation = Number(readVoiceSetting(voiceRotationKey));
    let rotationIndex = Number.isInteger(savedRotation) && voices[savedRotation] ? savedRotation : 0;

    const escape = value => String(value ?? "").replaceAll("&", "&amp;").replaceAll("<", "&lt;")
        .replaceAll(">", "&gt;").replaceAll('"', "&quot;");
    const lookup = (map, value, fallback = "") => Object.hasOwn(map, value) ? map[value] : fallback;
    const modeLabel = mode => mode === "FREE" ? "Free Conversation" : "AI Teacher";
    const voiceLabel = voice => `${voice.name} (${accents[voice.accent]})`;
    const nextVoice = () => preferredVoice || voices[rotationIndex];
    const dateLabel = value => value && Number.isFinite(Date.parse(value)) ? formatDate.format(new Date(value)) : "";
    const acceptedClick = event => event.button === 0 && !event.metaKey && !event.ctrlKey && !event.shiftKey && !event.altKey;
    const api = (path, options = {}) => bridge().api(apiRoot + path, {cache: "no-store", ...options});
    const base = session => `/sessions/${encodeURIComponent(session.state.sessionId)}`;
    const turn = session => `${base(session)}/turns/${encodeURIComponent(session.state.turnId)}`;
    const current = session => live === session;
    const see = (params = {}) => bridge().navigate("teacher", params);
    const visible = () => document.visibilityState !== "hidden";

    function readVoiceSetting(key) {
        try { return window.localStorage.getItem(key); }
        catch { return null; }
    }

    function storeVoiceSetting(key, value) {
        try { window.localStorage.setItem(key, value); }
        catch {}
    }

    function stopVoicePreview() {
        if (!voicePreview) return;
        const {audio, button} = voicePreview;
        voicePreview = null;
        audio.pause();
        audio.removeAttribute("src");
        audio.load();
        button.textContent = "Nghe thử";
    }

    async function toggleVoicePreview(button, status) {
        status.textContent = "";
        if (voicePreview) {
            stopVoicePreview();
            return;
        }
        const audio = new Audio(`/audio/teacher-voices/${nextVoice().alias}.mp3`);
        const preview = {audio, button};
        voicePreview = preview;
        button.textContent = "Dừng nghe";
        const finish = failed => {
            if (voicePreview !== preview) return;
            stopVoicePreview();
            if (failed) status.textContent = "Không phát được giọng mẫu. Bạn có thể thử lại.";
        };
        audio.addEventListener("ended", () => finish(false), {once: true});
        audio.addEventListener("error", () => finish(true), {once: true});
        try { await audio.play(); }
        catch { finish(true); }
    }

    function refreshNavigation(signedIn) {
        availability = null;
        liveAvailable = false;
        setNavigation(false);
        if (signedIn) available().catch(() => {});
    }

    function setNavigation(enabled) {
        document.querySelectorAll("[data-teacher-navigation]").forEach(link => { link.hidden = !enabled; });
    }

    function available() {
        if (availability) return availability;
        const pending = api("/availability", {redirectOnUnauthorized: false, timeoutMs: 10000}).then(result => {
            const enabled = result?.enabled === true;
            if (availability === pending) {
                liveAvailable = enabled && result?.liveEnabled === true;
                setNavigation(enabled);
            }
            return enabled;
        }).catch(error => {
            if (availability === pending) availability = null;
            throw error;
        });
        availability = pending;
        return pending;
    }

    function closeRemotely(session) {
        if (!session.state?.sessionId || session.state.phase === "CLOSED") return Promise.resolve();
        return api(`${base(session)}/end`, {method: "POST", keepalive: true, timeoutMs: 8000, redirectOnUnauthorized: false});
    }

    function release(session) {
        live = null;
        session.request.abort();
        clearInterval(session.heartbeat);
        clearTimeout(session.feedbackTimer);
        stopCapture(session);
        stopPlayback(session);
        session.buffer = null;
        session.stream?.getTracks().forEach(track => track.stop());
        if (session.context?.state !== "closed") session.context?.close().catch(() => {});
    }

    function leave() {
        stopVoicePreview();
        currentView?.abort();
        currentView = null;
        if (live) {
            const session = live;
            release(session);
            closeRemotely(session).catch(() => {});
        }
        root.replaceChildren();
    }

    async function show(params = {}) {
        const {view = "voice", sessionId, filters = {}} = params;
        if (view === "voice" && live) return;
        leave();
        lastView = params;
        const controller = new AbortController();
        currentView = controller;
        heading.textContent = {history: "Lịch sử luyện nói", detail: "Kết quả buổi luyện", progress: "Tiến trình luyện nói"}[view] || "AI Teacher";
        navigation.hidden = true;
        root.innerHTML = '<p role="status">Đang tải…</p>';
        try {
            const enabled = await available();
            if (controller.signal.aborted) return;
            if (!enabled) {
                root.innerHTML = '<p role="status">AI Teacher chưa khả dụng.</p>';
                return;
            }
            navigation.hidden = false;
            navigation.querySelectorAll("a").forEach(link => {
                if (link.dataset.teacherView === (view === "detail" ? "history" : view)) link.setAttribute("aria-current", "page");
                else link.removeAttribute("aria-current");
            });
            if (view === "history") await showHistory(controller.signal, filters);
            else if (view === "detail") await showDetail(controller.signal, sessionId, filters);
            else if (view === "progress") await showProgress(controller.signal);
            else renderLobby();
        } catch (error) {
            if (controller.signal.aborted) return;
            if (view === "detail" && error.status === 404) {
                root.innerHTML = `<p role="status">Không tìm thấy buổi luyện đã kết thúc.</p>
                    <a href="${escape(historyUrl(null, filters))}" data-teacher-view="history">Về lịch sử luyện nói</a>`;
            } else renderPageError(params);
        }
    }

    function renderPageError(params) {
        root.innerHTML = '<p role="alert">Không tải được nội dung. Vui lòng thử lại.</p><button type="button" class="text-button">Thử lại</button>';
        root.querySelector("button").addEventListener("click", () => show(params));
    }

    function renderLobby() {
        root.innerHTML = `
            <p class="teacher-intro">Luyện nói tiếng Anh theo lượt. Bạn nghe hết lời AI rồi trả lời qua mic.</p>
            <div class="teacher-voice-picker">
                <label for="teacher-voice-choice">Giọng AI</label>
                <select id="teacher-voice-choice" aria-describedby="teacher-next-voice">
                    <option value="">Luân phiên mỗi buổi</option>
                    ${Object.entries(accents).map(([accent, label]) => `<optgroup label="${label}">
                        ${voices.filter(voice => voice.accent === accent).map(voice =>
                            `<option value="${voice.alias}">${voice.name}</option>`).join("")}
                    </optgroup>`).join("")}
                </select>
                <button type="button" class="text-button" id="teacher-preview-voice" aria-describedby="teacher-next-voice">Nghe thử</button>
                <p class="teacher-hint" id="teacher-next-voice"></p>
                <p class="teacher-error" id="teacher-preview-status" role="status"></p>
            </div>
            <div class="teacher-voice-picker">
                <label for="teacher-initial-record-mode">Khi nào gửi lời của bạn?</label>
                <select id="teacher-initial-record-mode">
                    <option value="auto">Tự động khi ngừng nói</option>
                    <option value="manual">Khi tôi bấm “Tôi đã nói xong”</option>
                </select>
            </div>
            <div class="teacher-modes">
                <section class="teacher-panel teacher-mode">
                    <h2>AI Teacher</h2>
                    <p>Trò chuyện theo mục tiêu của bạn, nhận gợi ý khi bí và góp ý ở điểm dừng phù hợp.</p>
                    <a href="${viewRoot}/progress" data-teacher-view="progress">Xem hoặc sửa mục tiêu học</a>
                    <button type="button" class="primary-button" id="teacher-start-guided">Bắt đầu với AI Teacher</button>
                </section>
                <form class="teacher-panel teacher-mode" id="teacher-start-free">
                    <h2>Free Conversation</h2>
                    <p>Trò chuyện tự nhiên về một chủ đề bạn chọn.</p>
                    <label for="teacher-topic">Chủ đề</label>
                    <select id="teacher-topic" name="topic">${topics.map(topic => `<option value="${topic}">${topicNames[topic]}</option>`).join("")}
                        <option value="custom">Chủ đề khác</option>
                    </select>
                    <div id="teacher-custom-topic" hidden>
                        <label for="teacher-topic-text">Nhập chủ đề</label>
                        <input id="teacher-topic-text" name="customTopic" type="text" maxlength="200">
                    </div>
                    ${liveAvailable ? `
                        <label for="teacher-transport">Cách phát lời AI</label>
                        <select id="teacher-transport" name="transport" aria-describedby="teacher-transport-hint">
                            <option value="CHAIN">Chuẩn (Gemini và Cartesia)</option>
                            <option value="LIVE">Gemini Live (thử nghiệm)</option>
                        </select>
                        <p id="teacher-transport-hint" class="teacher-hint">Gemini Live phát theo luồng và dùng giọng của Gemini.</p>` : ""}
                    <button type="submit" class="primary-button">Bắt đầu trò chuyện</button>
                </form>
            </div>
            <p class="teacher-hint">Âm thanh được xử lý khi luyện nói. Nội dung đã nhận dạng có thể được lưu trong lịch sử của bạn.</p>`;
        const choice = root.querySelector("#teacher-voice-choice");
        const recordMode = root.querySelector("#teacher-initial-record-mode");
        recordMode.value = readVoiceSetting(recordModeKey) === "manual" ? "manual" : "auto";
        recordMode.addEventListener("change", () => storeVoiceSetting(recordModeKey, recordMode.value));
        const next = root.querySelector("#teacher-next-voice");
        const preview = root.querySelector("#teacher-preview-voice");
        const previewStatus = root.querySelector("#teacher-preview-status");
        const showVoice = () => { next.textContent = `Buổi tiếp theo · ${voiceLabel(nextVoice())}`; };
        choice.value = preferredVoice?.alias || "";
        showVoice();
        choice.addEventListener("change", () => {
            stopVoicePreview();
            previewStatus.textContent = "";
            preferredVoice = voices.find(voice => voice.alias === choice.value);
            storeVoiceSetting(voiceChoiceKey, preferredVoice?.alias || "");
            showVoice();
        });
        preview.addEventListener("click", () => toggleVoicePreview(preview, previewStatus));
        root.querySelector("#teacher-start-guided").addEventListener("click", () => start("TEACHER"));
        const free = root.querySelector("#teacher-start-free");
        free.elements.topic.addEventListener("change", () => {
            const custom = free.elements.topic.value === "custom";
            free.querySelector("#teacher-custom-topic").hidden = !custom;
            free.elements.customTopic.required = custom;
            if (custom) free.elements.customTopic.focus();
        });
        free.addEventListener("submit", event => {
            event.preventDefault();
            const topic = free.elements.topic.value === "custom" ? free.elements.customTopic.value.trim() : free.elements.topic.value;
            if (topic) return start("FREE", topic, liveAvailable && free.elements.transport?.value === "LIVE");
            else free.elements.customTopic.focus();
        });
    }

    function mountLive(session, mode) {
        root.innerHTML = `
            <section class="teacher-panel teacher-live" aria-labelledby="teacher-live-mode" aria-describedby="teacher-live-voice">
                <header class="teacher-live-header">
                    <div>
                        <h2 id="teacher-live-mode">${modeLabel(mode)}</h2>
                        <p class="teacher-hint" id="teacher-live-voice">Giọng AI · ${session.liveVoice ? "Gemini Live (thử nghiệm)" : voiceLabel(session.voice)}</p>
                    </div>
                    <button id="teacher-end" type="button" class="text-button">Kết thúc buổi</button>
                </header>
                <div class="teacher-voice" id="teacher-voice">
                    <div class="teacher-signal" aria-hidden="true"><i></i><i></i><i></i><i></i><i></i></div>
                    <p id="teacher-voice-status" role="status" tabindex="-1"></p>
                    <div id="teacher-controls" class="teacher-actions" hidden>
                        <label>Chốt lượt nói <select id="teacher-record-mode">
                            <option value="auto">Tự động</option><option value="manual">Thủ công</option>
                        </select></label>
                        <button id="teacher-send" type="button" class="primary-button">Tôi đã nói xong</button>
                    </div>
                    <div id="teacher-recovery" class="teacher-actions" hidden>
                        <button id="teacher-retry" type="button" class="primary-button"></button>
                        <button id="teacher-abandon" type="button" class="text-button">Bỏ qua đoạn tiếng</button>
                    </div>
                </div>
                <div id="teacher-card"></div>
                <div id="teacher-check"></div>
                <p id="teacher-live-error" class="teacher-error" role="alert"></p>
                <p id="teacher-feedback" class="teacher-feedback" role="status"></p>
                <div id="teacher-onboarding" class="teacher-onboarding" hidden>
                    <p>Đợi AI nói xong, rồi trả lời theo cách của bạn. Nếu cần thời gian suy nghĩ, chọn chốt lượt thủ công.</p>
                    <button id="teacher-skip-onboarding" type="button" class="text-button">Bỏ qua hướng dẫn</button>
                </div>
                <div id="teacher-end-suggestion" class="teacher-end-suggestion" hidden>
                    <p>Bạn có thể tiếp tục trò chuyện hoặc kết thúc để xem lại buổi luyện.</p>
                    <button id="teacher-continue" type="button" class="text-button">Tiếp tục trò chuyện</button>
                </div>
            </section>`;
        const element = id => root.querySelector(`#teacher-${id}`);
        session.ui = Object.fromEntries(["end", "voice", "voice-status", "controls", "record-mode", "send", "recovery", "retry",
            "abandon", "card", "check", "live-error", "feedback", "onboarding", "skip-onboarding", "end-suggestion", "continue"]
            .map(id => [id, element(id)]));
        session.ui.end.addEventListener("click", () => end(session));
        session.ui["record-mode"].value = session.manual ? "manual" : "auto";
        session.ui["record-mode"].addEventListener("change", event => {
            session.manual = event.target.value === "manual";
            storeVoiceSetting(recordModeKey, event.target.value);
        });
        session.ui.send.addEventListener("click", () => submitCapture(session));
        session.ui.retry.addEventListener("click", () => retry(session));
        session.ui.abandon.addEventListener("click", () => abandon(session));
        session.ui["skip-onboarding"].addEventListener("click", () => skipOnboarding(session));
        session.ui.continue.addEventListener("click", () => {
            session.dismissedSuggestion = session.state.turnId;
            renderLive(session);
            session.ui["voice-status"].focus({preventScroll: true});
        });
        renderLive(session);
        session.ui["voice-status"].focus({preventScroll: true});
    }

    async function start(mode, topic, liveVoice = false) {
        if (live) return;
        stopVoicePreview();
        bridge().stopRecordedAudio();
        window.speechSynthesis?.cancel();
        const rotatesVoice = !liveVoice && !preferredVoice;
        const session = {request: new AbortController(), busy: true, phase: "CONNECTING", voice: nextVoice(),
            liveVoice, manual: root.querySelector("#teacher-initial-record-mode").value === "manual"};
        live = session;
        mountLive(session, mode);
        try {
            if (!navigator.mediaDevices?.getUserMedia || !window.AudioContext || !window.AudioWorkletNode) {
                throw new Error("unsupported");
            }
            session.context = new AudioContext();
            session.context.addEventListener("statechange", () => {
                if (!current(session)) return;
                if (session.cancelPlayback && !session.replaying && session.context.state !== "running") {
                    session.recovery = "play";
                    session.error = "Âm thanh đang tạm dừng. Hãy bấm phát để tiếp tục.";
                    renderLive(session);
                }
            });
            const unlocking = session.context.resume();
            const opening = navigator.mediaDevices.getUserMedia({audio: {channelCount: 1, echoCancellation: true,
                noiseSuppression: true, autoGainControl: true}}).then(stream => {
                if (!current(session)) stream.getTracks().forEach(track => track.stop());
                else {
                    session.stream = stream;
                    enableTracks(session, false);
                    stream.getAudioTracks().forEach(track => track.addEventListener("ended", () => {
                        if (!current(session)) return;
                        stopCapture(session);
                        session.error = "Mic đã ngắt kết nối. Bạn có thể kết thúc và bắt đầu buổi mới.";
                        renderLive(session);
                    }));
                }
            });
            await Promise.all([unlocking, opening, session.context.audioWorklet.addModule("/js/teacher-capture.js")]);
            if (!current(session)) return;
        } catch (error) {
            if (current(session)) {
                release(session);
                renderLobby();
                const alert = document.createElement("p");
                alert.className = "teacher-error";
                alert.setAttribute("role", "alert");
                alert.textContent = error.message === "unsupported"
                    ? "Trình duyệt này chưa hỗ trợ mic cho buổi luyện nói."
                    : "Không mở được mic. Hãy kiểm tra quyền mic và thử lại.";
                root.prepend(alert);
                alert.tabIndex = -1;
                alert.focus({preventScroll: true});
            }
            return;
        }
        session.phase = "PREPARING";
        renderLive(session);
        try {
            const state = await api("/sessions", {method: "POST", timeoutMs: 60000,
                body: {requestId: crypto.randomUUID(), mode, ...(topic ? {topic} : {}),
                    ...(liveVoice ? {transport: "LIVE"} : {})}, redirectOnUnauthorized: false});
            session.state = state;
            if (!current(session)) {
                await closeRemotely(session).catch(() => {});
                return;
            }
            if (rotatesVoice) {
                rotationIndex = (rotationIndex + 1) % voices.length;
                storeVoiceSetting(voiceRotationKey, rotationIndex);
            }
            session.heartbeat = setInterval(() => heartbeat(session), 15000);
            await applyState(session, state);
        } catch (error) {
            if (current(session)) {
                release(session);
                closeRemotely(session).catch(() => {});
                renderPageError({view: "voice"});
            }
        }
    }

    function enableTracks(session, enabled) {
        session.stream?.getAudioTracks().forEach(track => { track.enabled = enabled; });
    }

    function disconnectCapture(session, capture) {
        enableTracks(session, false);
        if (!capture?.node) return;
        capture.node.port.onmessage = null;
        capture.node.port.postMessage("stop");
        capture.source.disconnect();
        capture.node.disconnect();
        capture.node = null;
    }

    function stopCapture(session) {
        disconnectCapture(session, session.capture);
        session.capture = null;
    }

    function setupCapture(session) {
        if (!current(session) || !canCapture(session, visible(), session.busy) || session.capture
            || !session.stream?.getAudioTracks().some(track => track.readyState === "live")) return;
        const context = session.context;
        if (context.state !== "running") {
            session.recovery = "mic";
            return;
        }
        const capture = {frames: [], elapsed: 0, vad: makeVad(), heard: false};
        session.capture = capture;
        capture.source = context.createMediaStreamSource(session.stream);
        // The connected worklet outputs silence and sends only the learner turn frames to the main thread.
        capture.node = new AudioWorkletNode(context, "teacher-capture", {channelCount: 1, channelCountMode: "explicit"});
        capture.node.port.onmessage = event => {
            if (!current(session) || session.capture !== capture || !capture.node || !canCapture(session, visible(), session.busy)) return;
            const frame = event.data;
            const duration = frame.length * 1000 / context.sampleRate;
            const result = capture.vad(frame, context.sampleRate, session.manual);
            capture.frames.push(frame);
            if (result.heard) capture.elapsed = capture.heard ? capture.elapsed + duration : capture.frames.length * duration;
            capture.heard = result.heard;
            if (!capture.heard && capture.frames.length > Math.ceil(VAD_PRE_ROLL_MS / duration)) capture.frames.shift();
            if (result.shouldSubmit) {
                const trim = Math.floor(Math.max(0, result.silence - 350) / duration);
                if (trim) capture.frames.splice(-trim);
                submitCapture(session);
            } else if (capture.elapsed >= MAX_RECORD_MS) {
                if (!session.manual) submitCapture(session);
                else {
                    disconnectCapture(session, capture);
                    renderLive(session);
                }
            }
        };
        capture.node.addEventListener("processorerror", () => {
            if (!current(session) || session.capture !== capture) return;
            stopCapture(session);
            session.recovery = "mic";
            session.error = "Mic đã ngắt. Hãy mở lại mic để tiếp tục.";
            renderLive(session);
        });
        capture.source.connect(capture.node).connect(context.destination);
        enableTracks(session, true);
    }

    async function submitCapture(session) {
        if (!current(session) || !canCapture(session, visible(), session.busy)) return;
        const capture = session.capture;
        if (!capture?.heard) {
            session.error = "Chưa nghe thấy bạn nói. Hãy thử nói gần mic hơn.";
            renderLive(session);
            return;
        }
        stopCapture(session);
        session.busy = true;
        session.phase = "PREPARING";
        session.practiceCard = null;
        session.dismissedSuggestion = session.state.turnId;
        session.error = "";
        session.feedback = "";
        session.goalUpdated = false;
        renderLive(session);
        try {
            const rawBody = encodeWav(capture.frames, session.context.sampleRate);
            capture.frames.length = 0;
            if (session.liveVoice) {
                await fetchLiveSpeech(session, rawBody);
                return;
            }
            const state = await api(`${base(session)}/turns`, {method: "POST", rawBody, timeoutMs: 65000,
                signal: session.request.signal, headers: {"Content-Type": "audio/wav", "X-Request-Id": crypto.randomUUID()}});
            if (current(session)) await applyState(session, state);
        } catch (error) {
            if (current(session)) uncertain(session, "Không xác nhận được lượt vừa gửi. Hãy kiểm tra trạng thái buổi luyện.");
        }
    }

    const sessionPost = (session, path, options = {}) => api(path, {method: "POST", signal: session.request.signal,
        timeoutMs: 45000, ...options});

    async function heartbeat(session) {
        try {
            await sessionPost(session, `${base(session)}/heartbeat`, {timeoutMs: 10000, redirectOnUnauthorized: false});
        } catch (error) {
            if (current(session) && error.status === 401) bridge().requireLogin();
        }
    }

    function uncertain(session, message) {
        stopCapture(session);
        session.busy = false;
        session.recovery = "state";
        session.error = message;
        renderLive(session);
    }

    async function applyState(session, state) {
        if (!current(session)) return;
        if (state.phase !== "LEARNER") session.practiceCard = null;
        else if (session.buffer?.completed && session.state?.card && session.buffer.turnId === session.state.turnId)
            session.practiceCard = session.state.card;
        session.state = state;
        session.phase = state.phase;
        if (state.goalUpdated) session.goalUpdated = true;
        session.busy = false;
        session.recovery = "";
        session.error = state.notice || "";
        if (session.buffer?.turnId !== state.turnId || !["SPEECH_READY", "PLAYING", "CHECK"].includes(state.phase)) {
            session.buffer = null;
        }
        if (state.phase !== "LEARNER") stopCapture(session);
        if (state.phase === "CLOSED") {
            release(session);
            await see({view: "detail", sessionId: state.sessionId});
            return;
        }
        if (state.phase === "LEARNER") setupCapture(session);
        if (state.feedback) showFeedback(session, state.feedback);
        if (state.phase === "PREPARING" || state.phase === "GRADING") session.recovery = "state";
        if (state.phase === "PLAYING" || state.phase === "SPEECH_READY") session.recovery = "abandon";
        renderLive(session);
        if (state.phase === "SPEECH_READY") {
            if (session.liveVoice) await fetchLiveSpeech(session, new ArrayBuffer(0));
            else await fetchSpeech(session);
        }
        if (state.phase === "CHECK" && !canReplay(state, session.buffer)) await resolveCheck(session, "SKIP");
    }

    function stopPlayback(session) {
        session.cancelPlayback?.();
        session.cancelPlayback = null;
        session.speaking = false;
        session.replaying = false;
    }

    async function fetchLiveSpeech(session, rawBody) {
        session.busy = true;
        session.recovery = "";
        const player = livePlayer(session.context);
        session.cancelPlayback = player.cancel;
        renderLive(session);
        try {
            const response = await sessionPost(session, `${base(session)}/live`, {
                rawBody, rawResponse: true, headers: {"Content-Type": "audio/wav",
                    Accept: "application/x-ndjson", "X-Request-Id": crypto.randomUUID()}, timeoutMs: 50000
            });
            if (!response.body || !response.headers.get("Content-Type")?.startsWith("application/x-ndjson"))
                throw new Error("Gemini Live stream unavailable");
            const state = await readLiveVoice(response.body, audio => {
                if (!current(session)) throw new Error("Conversation ended");
                player.append(audio);
                if (!session.speaking) {
                    session.phase = "PLAYING";
                    session.speaking = true;
                    renderLive(session);
                }
            });
            if (!current(session) || state.sessionId !== session.state.sessionId) throw new Error("Conversation changed");
            session.state = state;
            const played = await player.finish();
            if (!current(session)) return;
            if (!played) throw new Error("Gemini Live audio did not finish");
            session.cancelPlayback = null;
            session.speaking = false;
            session.recovery = "";
            session.buffer = {turnId: state.turnId, completed: true};
            await acknowledge(session);
        } catch (error) {
            if (!current(session)) return;
            stopPlayback(session);
            session.failedSpeech = session.state.turnId;
            uncertain(session, "Gemini Live bị gián đoạn. Hãy kiểm tra trạng thái hoặc kết thúc buổi.");
        }
    }

    async function fetchSpeech(session) {
        session.busy = true;
        session.recovery = "";
        renderLive(session);
        const turnId = session.state.turnId;
        try {
            const bytes = await sessionPost(session, `${turn(session)}/speech?voice=${session.voice.alias}`, {arrayBuffer: true,
                headers: {Accept: "audio/wav"}, timeoutMs: 60000});
            if (!current(session) || session.state.turnId !== turnId) return;
            const audio = await session.context.decodeAudioData(bytes);
            if (!current(session) || session.state.turnId !== turnId) return;
            if (!audio.length || !Number.isFinite(audio.duration)) throw new Error("empty audio");
            session.buffer = {audio, turnId};
            session.phase = "PLAYING";
            session.busy = false;
            startPlayback(session);
        } catch (error) {
            if (current(session)) {
                session.failedSpeech = turnId;
                session.busy = false;
                session.recovery = "abandon";
                session.error = error.status === 503
                    ? "Dịch vụ giọng nói đang tạm gián đoạn. Bạn có thể bỏ qua đoạn này hoặc kết thúc và thử lại sau."
                    : "Không phát được đoạn tiếng. Bạn có thể bỏ qua để tiếp tục.";
                renderLive(session);
            }
        }
    }

    function startPlayback(session, replay = false) {
        if (!current(session) || session.busy || !session.buffer || session.cancelPlayback) return;
        if (session.phase !== (replay ? "CHECK" : "PLAYING")) return;
        if (replay && !canReplay(session.state, session.buffer)) return;
        if (session.context.state !== "running") {
            if (!replay) session.recovery = "play";
            session.error = "Âm thanh đang tạm dừng. Hãy bấm phát để tiếp tục.";
            renderLive(session);
            return;
        }
        const buffer = session.buffer;
        session.recovery = "";
        session.error = "";
        try {
            session.cancelPlayback = playBuffer(session.context, buffer.audio, () => {
                if (!current(session) || session.buffer !== buffer) return;
                session.cancelPlayback = null;
                session.speaking = false;
                session.replaying = false;
                if (replay) renderLive(session);
                else {
                    session.recovery = "";
                    buffer.completed = true;
                    acknowledge(session);
                }
            });
            session.speaking = !replay;
            session.replaying = replay;
        } catch (error) {
            if (!replay) session.recovery = "play";
            session.error = "Không phát được âm thanh. Hãy thử phát lại.";
        }
        renderLive(session);
    }

    async function acknowledge(session) {
        if (!current(session) || !session.buffer?.completed || session.phase !== "PLAYING") return;
        session.busy = true;
        renderLive(session);
        try {
            const state = await sessionPost(session, `${turn(session)}/played`, {body: {replayAvailable: !session.liveVoice}});
            if (current(session)) await applyState(session, state);
        } catch (error) {
            if (current(session)) uncertain(session, "Không xác nhận được đoạn tiếng đã nghe. Hãy kiểm tra trạng thái buổi luyện.");
        }
    }

    async function retry(session) {
        if (!current(session) || (session.busy && !(session.liveVoice && session.recovery === "play"))) return;
        const action = session.recovery;
        if (action === "play" || action === "mic") {
            try {
                await session.context.resume();
                if (!current(session)) return;
                session.error = "";
                session.recovery = "";
                if (action === "play") {
                    if (session.cancelPlayback) renderLive(session);
                    else startPlayback(session);
                }
                else { setupCapture(session); renderLive(session); }
            } catch (error) {
                if (current(session)) {
                    session.error = "Chưa mở được âm thanh. Hãy kiểm tra cài đặt và thử lại.";
                    renderLive(session);
                }
            }
            return;
        }
        session.busy = true;
        renderLive(session);
        try {
            const state = await api(`${base(session)}/state`, {signal: session.request.signal, timeoutMs: 10000});
            if (!current(session)) return;
            if (state.phase === "PLAYING" && session.buffer?.turnId === state.turnId && session.buffer.completed) {
                session.busy = false;
                await acknowledge(session);
            } else if (state.phase === "SPEECH_READY" && session.buffer?.turnId !== state.turnId && session.failedSpeech === state.turnId) {
                session.state = state;
                session.phase = state.phase;
                session.busy = false;
                session.recovery = "abandon";
                session.error = "Đoạn tiếng chưa phát được. Bạn có thể bỏ qua để tiếp tục.";
                renderLive(session);
            } else await applyState(session, state);
        } catch (error) {
            if (current(session)) uncertain(session, "Chưa kiểm tra được trạng thái buổi luyện. Hãy thử lại.");
        }
    }

    async function abandon(session) {
        if (!current(session) || session.busy || !["abandon", "play"].includes(session.recovery)) return;
        session.busy = true;
        stopPlayback(session);
        session.buffer = null;
        renderLive(session);
        try {
            const state = await sessionPost(session, `${turn(session)}/abandon`);
            if (current(session)) await applyState(session, state);
        } catch (error) {
            if (current(session)) uncertain(session, "Chưa bỏ qua được đoạn tiếng. Hãy kiểm tra trạng thái buổi luyện.");
        }
    }

    async function skipOnboarding(session) {
        if (session.skippingOnboarding || !session.state?.onboarding) return;
        session.skippingOnboarding = true;
        renderLive(session);
        try {
            await sessionPost(session, `${base(session)}/skip-onboarding`);
            session.skippedOnboarding = true;
        } catch (error) {
            session.error = "Chưa lưu được lựa chọn. Bạn có thể tiếp tục buổi luyện.";
        } finally {
            session.skippingOnboarding = false;
            if (current(session)) {
                renderLive(session);
                if (session.skippedOnboarding && session.phase !== "CHECK" && session.phase !== "GRADING") {
                    session.ui["voice-status"].focus({preventScroll: true});
                }
            }
        }
    }

    async function resolveCheck(session, action, answer = {}) {
        const check = session.state?.check;
        if (!current(session) || session.phase !== "CHECK" || session.busy || !check) return;
        session.busy = true;
        session.error = "";
        stopPlayback(session);
        renderLive(session);
        try {
            const state = await sessionPost(session, `${base(session)}/checks/${encodeURIComponent(check.id)}/resolve`,
                {body: {requestId: crypto.randomUUID(), action, ...answer}});
            if (!current(session)) return;
            await applyState(session, state);
            if (current(session) && state.phase === "LEARNER") session.ui["voice-status"].focus({preventScroll: true});
        } catch (error) {
            if (current(session)) uncertain(session, "Chưa xác nhận được câu trả lời. Hãy kiểm tra trạng thái buổi luyện.");
        }
    }

    function showFeedback(session, feedback) {
        const outcome = lookup(outcomes, feedback.outcome);
        session.feedback = [outcome, feedback.answerVi, feedback.explanationVi].filter(Boolean).join(" · ");
        clearTimeout(session.feedbackTimer);
        session.feedbackTimer = setTimeout(() => {
            session.feedback = "";
            if (current(session)) renderLive(session);
        }, 18000);
    }

    function renderCheck(session) {
        const container = session.ui.check;
        const check = session.phase === "CHECK" && canReplay(session.state, session.buffer) ? session.state.check : null;
        if (!check) {
            container.replaceChildren();
            delete container.dataset.check;
            return;
        }
        if (container.dataset.check !== String(check.id)) {
            container.dataset.check = check.id;
            container.innerHTML = `
                <form class="teacher-check">
                    <fieldset>
                        <legend tabindex="-1">${escape(check.question)}</legend>
                        ${check.kind === "MCQ" ? (check.options || []).map(option => `
                            <label class="teacher-choice"><input type="radio" name="choiceId" value="${escape(option.id)}" required>
                                <span>${escape(option.text)}</span></label>`).join("") : `
                            <label for="teacher-answer">Câu trả lời ngắn bằng tiếng Việt</label>
                            <input id="teacher-answer" type="text" name="answerVi" maxlength="500" required>`}
                    </fieldset>
                    <div class="teacher-actions">
                        <button type="button" class="text-button" data-replay>Nghe lại</button>
                        <button type="submit" class="primary-button">Gửi câu trả lời</button>
                        <button type="button" class="text-button" data-skip>Bỏ qua</button>
                    </div>
                </form>`;
            const form = container.querySelector("form");
            const answer = form.elements.answerVi;
            answer?.addEventListener("input", () => answer.setCustomValidity(""));
            form.addEventListener("submit", event => {
                event.preventDefault();
                const values = new FormData(form);
                const answerVi = answer?.value.trim();
                if (answer && !answerVi) {
                    answer.setCustomValidity("Hãy nhập câu trả lời hoặc chọn Bỏ qua.");
                    answer.reportValidity();
                    return;
                }
                resolveCheck(session, "SUBMIT", answer ? {answerVi} : {choiceId: values.get("choiceId")});
            });
            form.querySelector("[data-skip]").addEventListener("click", () => resolveCheck(session, "SKIP"));
            form.querySelector("[data-replay]").addEventListener("click", async () => {
                if (!current(session) || session.busy || session.replaying || session.recovery || session.phase !== "CHECK") return;
                if (session.context.state !== "running") await session.context.resume().catch(() => {});
                if (session.state?.check === check) startPlayback(session, true);
            });
            form.querySelector("legend").focus();
        }
        const locked = session.busy || Boolean(session.recovery);
        container.querySelector("fieldset").disabled = locked;
        container.querySelectorAll("button").forEach(button => { button.disabled = locked; });
        const replay = container.querySelector("[data-replay]");
        replay.setAttribute("aria-disabled", String(session.replaying || locked));
        replay.textContent = session.replaying ? "Đang phát lại…" : "Nghe lại";
    }

    function renderLive(session) {
        const {ui, phase} = session;
        const learner = phase === "LEARNER";
        const checking = phase === "CHECK" && canReplay(session.state, session.buffer);
        const labels = {
            CONNECTING: "Đang mở mic…", PREPARING: "AI đang chuẩn bị lời đáp…", SPEECH_READY: "Đang chuẩn bị âm thanh…",
            PLAYING: session.speaking ? "AI đang nói · Mic tắt" : "Đang chuyển lượt · Mic tắt",
            LEARNER: session.capture && !session.capture.node ? "Đã đủ thời lượng. Hãy gửi lượt nói."
                : session.capture ? "Đến lượt bạn · Mic đang bật" : "Đến lượt bạn · Mic tắt",
            CHECK: session.replaying ? "Đang phát lại · Mic tắt" : "Trả lời câu hỏi nghe hiểu · Mic tắt",
            GRADING: "Đang chấm câu trả lời…"
        };
        const status = {state: "Lượt nói đang tạm dừng · Mic tắt", play: "Âm thanh đang tạm dừng · Mic tắt",
            abandon: "Đoạn tiếng chưa phát trọn · Mic tắt"}[session.recovery] || labels[phase] || "";
        setText(ui["voice-status"], status);
        setText(ui["live-error"], session.error || "");
        setText(ui.feedback, checking ? "" : session.feedback || (session.goalUpdated ? "Đã cập nhật mục tiêu học dài hạn." : ""));
        ui.voice.dataset.phase = session.speaking && session.recovery !== "play" ? "playing" : learner && session.capture?.node ? "learner" : "paused";
        ui.voice.classList.toggle("teacher-check-voice", checking && session.recovery !== "state");
        ui.controls.hidden = !learner || Boolean(session.recovery);
        ui["record-mode"].disabled = !session.capture?.node;
        ui.send.disabled = !learner || session.busy || !session.capture;
        ui.recovery.hidden = !session.recovery;
        ui.retry.hidden = !session.recovery || session.recovery === "abandon";
        ui.retry.disabled = session.busy && !(session.liveVoice && session.recovery === "play");
        setText(ui.retry, {state: "Kiểm tra trạng thái", play: "Phát lời AI", mic: "Mở lại mic"}[session.recovery] || "");
        ui.abandon.hidden = !["abandon", "play"].includes(session.recovery);
        ui.abandon.disabled = session.busy;
        ui.onboarding.hidden = !session.state?.onboarding || session.skippedOnboarding || ["CHECK", "GRADING"].includes(phase);
        ui["skip-onboarding"].disabled = session.skippingOnboarding;
        ui["end-suggestion"].hidden = !learner || !session.state?.suggestEnd || session.dismissedSuggestion === session.state.turnId;
        const card = learner && !session.recovery ? session.practiceCard
            : session.speaking && session.recovery !== "play" && session.state?.card;
        const cardMarkup = card ? `<aside class="teacher-card" aria-labelledby="teacher-term" role="status">
            <h3 id="teacher-term" lang="en">${escape(card.term)}</h3>
            <p>${escape(card.meaningVi)}</p><p lang="en">${escape(card.example)}</p></aside>` : "";
        if (session.cardMarkup !== cardMarkup) {
            ui.card.innerHTML = cardMarkup;
            session.cardMarkup = cardMarkup;
        }
        renderCheck(session);
    }

    function setText(element, text) {
        if (element.textContent !== text) element.textContent = text;
    }

    async function end(session) {
        if (!current(session)) return;
        const sessionId = session.state?.sessionId;
        release(session);
        if (!sessionId) { renderLobby(); root.querySelector("#teacher-start-guided").focus(); return; }
        const view = currentView;
        root.innerHTML = '<p role="status">Đang kết thúc buổi luyện…</p>';
        try { await closeRemotely(session); }
        catch (error) {
            if (currentView !== view) return;
            root.innerHTML = '<p role="alert">Kết nối bị gián đoạn khi kết thúc buổi. Hãy kiểm tra lịch sử để xem các lượt đã lưu.</p>';
            const history = document.createElement("a");
            history.href = `${viewRoot}/history`;
            history.dataset.teacherView = "history";
            history.textContent = "Mở lịch sử luyện nói";
            root.append(history);
            history.focus({preventScroll: true});
            return;
        }
        if (currentView === view) await see({view: "detail", sessionId});
    }

    const historyFilters = ["from", "to", "topic", "skill", "q"];
    const historyUrl = (sessionId, filters = {}) => {
        const query = new URLSearchParams(filters);
        const detail = sessionId ? `/${encodeURIComponent(sessionId)}` : "";
        return `${viewRoot}/history${detail}${query.size ? `?${query}` : ""}`;
    };

    function dateFilter(value, end = false) {
        if (!/^\d{4}-\d{2}-\d{2}$/.test(value || "")) return value;
        const date = new Date(`${value}T00:00:00`);
        if (!Number.isFinite(date.getTime())) return value;
        if (end) date.setDate(date.getDate() + 1);
        return date.toISOString();
    }

    async function showHistory(signal, filters) {
        root.innerHTML = `
            <form class="teacher-panel teacher-filters">
                <label class="teacher-search">Tìm trong nội dung
                    <input type="search" name="q" maxlength="100" value="${escape(filters.q)}" placeholder="Nhập từ hoặc cụm từ">
                </label>
                <label>Chủ đề <input type="text" name="topic" maxlength="200" value="${escape(filters.topic)}" placeholder="Ví dụ: Work"></label>
                <label>Kỹ năng <select name="skill"><option value="">Tất cả</option>
                    ${Object.entries(skills).map(([id, label]) => `<option value="${id}"${id === filters.skill ? " selected" : ""}>${label}</option>`).join("")}
                </select></label>
                <label>Từ ngày <input type="date" name="from" value="${escape(filters.from)}"></label>
                <label>Đến ngày <input type="date" name="to" value="${escape(filters.to)}"></label>
                <div class="teacher-actions"><button type="submit" class="primary-button">Lọc</button>
                    <a href="${historyUrl()}" data-teacher-view="history">Bỏ bộ lọc</a></div>
            </form>
            <p id="teacher-history-status" role="status">Đang tải các buổi luyện…</p>
            <div id="teacher-history-results"></div>`;
        const form = root.querySelector("form");
        form.addEventListener("change", () => form.elements.to.setCustomValidity(""));
        form.addEventListener("submit", event => {
            event.preventDefault();
            if (form.elements.from.value && form.elements.to.value && form.elements.to.value < form.elements.from.value) {
                form.elements.to.setCustomValidity("Ngày kết thúc phải từ ngày bắt đầu trở đi.");
                form.elements.to.reportValidity();
                return;
            }
            const params = Object.fromEntries(historyFilters.map(key => [key, form.elements[key].value.trim()]).filter(([, value]) => value));
            see({view: "history", filters: params});
        });
        const query = new URLSearchParams(filters);
        if (filters.from) query.set("from", dateFilter(filters.from));
        if (filters.to) query.set("to", dateFilter(filters.to, true));
        const data = await api(`/sessions${query.size ? `?${query}` : ""}`, {signal});
        if (signal.aborted) return;
        const status = root.querySelector("#teacher-history-status");
        if (data.items.length) status.classList.add("sr-only");
        status.textContent = data.items.length ? `Có ${data.items.length} buổi luyện trên trang này.`
            : query.size ? "Không có buổi luyện phù hợp." : "Bạn chưa có buổi luyện nói nào đã kết thúc.";
        const results = root.querySelector("#teacher-history-results");
        const {cursor, ...first} = filters;
        const next = data.nextCursor ? {...first, cursor: data.nextCursor} : null;
        results.innerHTML = data.items.length ? `
            <h2 class="sr-only">Các buổi luyện đã kết thúc</h2>
            <ul class="teacher-history-list">${data.items.map(item => `
                <li class="teacher-panel teacher-history-item">
                    <div><h3><a href="${escape(historyUrl(item.sessionId, filters))}" data-teacher-view="detail"
                        data-session-id="${escape(item.sessionId)}">${escape(item.topic || modeLabel(item.mode))}</a></h3>
                        <p>${modeLabel(item.mode)}${item.transport === "LIVE" ? " · Gemini Live" : ""}${item.skill ? ` · ${escape(lookup(skills, item.skill))}` : ""}</p></div>
                    <time datetime="${escape(item.endedAt)}">${dateLabel(item.endedAt)}</time>
                </li>`).join("")}</ul>
            ${cursor || next ? `<nav aria-label="Phân trang lịch sử" class="teacher-actions teacher-pagination">
                ${cursor ? `<a href="${escape(historyUrl(null, first))}" data-teacher-view="history">Về trang đầu</a>` : ""}
                ${next ? `<a href="${escape(historyUrl(null, next))}" data-teacher-view="history">Trang tiếp theo →</a>` : ""}
            </nav>` : ""}` : `<a href="${cursor ? escape(historyUrl(null, first)) : viewRoot}" data-teacher-view="${cursor ? "history" : "voice"}">
                    ${cursor ? "Về trang đầu" : "Bắt đầu luyện nói"}</a>`;
    }

    async function showDetail(signal, sessionId, filters) {
        const {turn: evidenceTurn, ...historyQuery} = filters;
        const path = `/sessions/${encodeURIComponent(sessionId)}`;
        const data = await api(path, {signal});
        if (signal.aborted) return;
        const title = data.topic || modeLabel(data.mode);
        root.innerHTML = `
            <p><a href="${escape(historyUrl(null, historyQuery))}" data-teacher-view="history">← Về lịch sử luyện nói</a></p>
            <div class="teacher-panel teacher-result-heading">
                <div><h2>${escape(title)}</h2><p>${modeLabel(data.mode)}${data.transport === "LIVE" ? " · Gemini Live" : ""}${data.skill ? ` · ${escape(lookup(skills, data.skill))}` : ""}</p></div>
                <time datetime="${escape(data.endedAt)}">${dateLabel(data.endedAt)}</time>
            </div>
            <section class="teacher-panel teacher-result" aria-labelledby="teacher-summary-label">
                <h2 id="teacher-summary-label">Tổng kết</h2><div id="teacher-summary" aria-live="polite"></div>
            </section>
            <section class="teacher-panel teacher-result" aria-labelledby="teacher-transcript-label">
                <h2 id="teacher-transcript-label">Nội dung hội thoại</h2>
                ${data.transcript.length ? `<p class="teacher-hint">Lời của bạn được nhận dạng tự động và có thể có sai sót.</p>
                    <ol class="teacher-transcript">${data.transcript.map(item => `
                        <li${item.turnId === evidenceTurn ? ' id="teacher-evidence-turn" tabindex="-1"' : ""}><strong>${item.role === "LEARNER" ? "Bạn" : modeLabel(data.mode)}</strong>
                            <p>${item.status === "ABANDONED" || !item.text ? "Lượt này phát chưa trọn vẹn." : escape(item.text)}</p></li>`).join("")}</ol>`
                    : "<p>Buổi này chưa có lượt hội thoại được lưu.</p>"}
            </section>`;
        const summary = root.querySelector("#teacher-summary");
        renderSummary(summary, data);
        if (evidenceTurn) root.querySelector("#teacher-evidence-turn")?.focus();
        if (!["PENDING", "RUNNING"].includes(data.summaryStatus)) return;
        let timer;
        let attempts = 0;
        signal.addEventListener("abort", () => clearTimeout(timer), {once: true});
        const poll = async () => {
            if (signal.aborted) return;
            try {
                const result = await api(path, {signal, timeoutMs: 10000});
                if (signal.aborted) return;
                if (!["PENDING", "RUNNING"].includes(result.summaryStatus)) {
                    renderSummary(summary, result);
                    return;
                }
            } catch (error) {
                if (signal.aborted) return;
            }
            if (++attempts < 20) timer = setTimeout(poll, 3000);
            else {
                summary.innerHTML = '<p role="status">Tổng kết vẫn đang được chuẩn bị.</p><button type="button" class="text-button">Kiểm tra lại</button>';
                summary.querySelector("button").addEventListener("click", () => {
                    summary.innerHTML = '<p role="status">Đang kiểm tra tổng kết…</p>';
                    attempts = 0;
                    poll();
                });
            }
        };
        timer = setTimeout(poll, 2400);
    }

    function renderSummary(container, {summary, summaryStatus, mode, transcript}) {
        if (["PENDING", "RUNNING"].includes(summaryStatus)) {
            container.innerHTML = '<p role="status">Đang chuẩn bị tổng kết…</p>';
            return;
        }
        const items = (label, entries) => Array.isArray(entries) && entries.length ? `
            <div><h3>${label}</h3><ul>${entries.map(value => `<li>${escape(value)}</li>`).join("")}</ul></div>` : "";
        const notes = items("Điểm làm tốt", summary?.strengths) + items("Góp ý", summary?.improvements)
            + items("Điều đáng nhớ", summary?.knowledge) + (summary?.nextFocus ? `<div><h3>Lần sau</h3><p>${escape(summary.nextFocus)}</p></div>` : "");
        const counts = summary?.listening;
        const results = {correct: "Đúng", partial: "Đúng một phần", incorrect: "Chưa đúng", skipped: "Bỏ qua", ungraded: "Chưa chấm"};
        const missing = summaryStatus === "UNAVAILABLE" && transcript?.some(t => t.role === "LEARNER" && t.status === "ACCEPTED")
            ? "Chưa tạo được tổng kết. Bạn vẫn có thể xem lại nội dung hội thoại."
            : "Chưa đủ dữ liệu để tổng kết buổi luyện này.";
        container.innerHTML = `${notes || `<p role="status">${missing}</p>`}
            ${mode === "TEACHER" && counts ? `<h3>Kết quả câu hỏi nghe hiểu</h3><dl class="teacher-counts">
                ${Object.entries(results).map(([key, label]) => `<div><dt>${label}</dt><dd>${Number(counts[key]) || 0}</dd></div>`).join("")}</dl>` : ""}`;
    }

    async function showProgress(signal) {
        const profile = await api("/profile", {signal});
        if (signal.aborted) return;
        const observations = [
            ["Chủ đề đang luyện", lookup(topicNames, profile.topic, profile.topic)], ["Kỹ năng đang luyện", lookup(skills, profile.skill)],
            ["Điểm mạnh", profile.strength], ["Điểm cần cải thiện", profile.weakness], ["Nên ôn lại", profile.review], ["Lần sau", profile.nextFocus]
        ].filter(([, value]) => value);
        root.innerHTML = `
            <section class="teacher-panel teacher-result" aria-labelledby="teacher-goal-label">
                <h2 id="teacher-goal-label">Mục tiêu dài hạn</h2>
                <form id="teacher-goal-form" class="teacher-goal">
                    <label class="sr-only" for="teacher-goal">Mục tiêu dài hạn của bạn</label>
                    <textarea id="teacher-goal" name="goal" maxlength="500" rows="3" aria-describedby="teacher-goal-status" placeholder="Ví dụ: Tự tin trao đổi bằng tiếng Anh trong các buổi họp">${escape(profile.goal)}</textarea>
                    <div class="teacher-actions"><button class="primary-button" type="submit">Lưu mục tiêu</button></div>
                    <p id="teacher-goal-status" role="status"></p>
                </form>
            </section>
            <section class="teacher-panel teacher-result" aria-labelledby="teacher-levels-label">
                <h2 id="teacher-levels-label">Mức hiện tại</h2>
                <p class="teacher-hint">Mức tham khảo dựa trên những gì bạn đã luyện qua nhiều buổi.</p>
                <dl class="teacher-levels">${Object.entries(skills).map(([skill, label]) => `
                    <div><dt>${label}</dt><dd>${lookup(levels, profile.levels?.[skill], levels.UNASSESSED)}</dd></div>`).join("")}</dl>
            </section>
            ${observations.length ? `<section class="teacher-panel teacher-result" aria-labelledby="teacher-observations-label">
                <h2 id="teacher-observations-label">Quan sát gần đây</h2><dl class="teacher-observations">${observations.map(([label, value]) => `
                    <div><dt>${label}</dt><dd>${escape(value)}</dd></div>`).join("")}</dl></section>` : ""}
            <section class="teacher-panel teacher-result" aria-labelledby="teacher-level-history-label">
                <h2 id="teacher-level-history-label">Lịch sử thay đổi mức</h2>
                ${profile.levelHistory?.length ? `<ol class="teacher-level-history">${profile.levelHistory.map(change => `
                    <li><div><strong>${lookup(skills, change.skill)}</strong>
                        <time datetime="${escape(change.changedAt)}">${dateLabel(change.changedAt)}</time></div>
                        <p>${lookup(levels, change.previousLevel)} → ${lookup(levels, change.newLevel)}</p><p>${escape(change.reason)}</p>
                        ${(change.evidence || []).filter(ref => ref.sessionId).map((ref, i) =>
                            `<a href="${escape(historyUrl(ref.sessionId, ref.turnId ? {turn: ref.turnId} : {}))}" data-teacher-view="detail"
                                data-session-id="${escape(ref.sessionId)}">${i === 0 ? "Xem buổi gần nhất" : "Xem buổi trước đó"}</a>`).join(" · ")}</li>`).join("")}</ol>`
                    : "<p>Các lần đổi mức sẽ xuất hiện ở đây kèm buổi luyện làm bằng chứng.</p>"}
            </section>`;
        const form = root.querySelector("#teacher-goal-form");
        const status = form.querySelector("#teacher-goal-status");
        const save = form.querySelector("button");
        let version = profile.goalVersion;
        form.addEventListener("submit", async event => {
            event.preventDefault();
            if (save.disabled) return;
            save.disabled = true;
            status.textContent = "Đang lưu mục tiêu…";
            try {
                const updated = await api("/profile/goal", {method: "PUT", signal, timeoutMs: 10000,
                    body: {goal: form.elements.goal.value.trim(), expectedVersion: version, requestId: crypto.randomUUID()}});
                if (signal.aborted) return;
                version = updated.goalVersion;
                status.textContent = "Đã lưu mục tiêu.";
            } catch (error) {
                if (signal.aborted) return;
                status.textContent = error.status === 409 ? "Mục tiêu đã được cập nhật ở nơi khác. Đang tải phiên bản mới…" : "Chưa lưu được mục tiêu. Hãy thử lại.";
                if (error.status === 409) {
                    try {
                        const currentProfile = await api("/profile", {signal, timeoutMs: 10000});
                        if (signal.aborted) return;
                        version = currentProfile.goalVersion;
                        status.textContent = currentProfile.goal
                            ? `Mục tiêu hiện tại: ${currentProfile.goal}. Kiểm tra phần đang nhập trước khi bấm Lưu lại.`
                            : "Mục tiêu hiện tại đã được xóa. Kiểm tra phần đang nhập trước khi bấm Lưu lại.";
                    } catch (error) {
                        if (!signal.aborted) status.textContent = "Chưa tải được mục tiêu mới. Hãy thử lại.";
                    }
                }
            } finally {
                if (!signal.aborted) save.disabled = false;
            }
        });
    }

    document.querySelector("#teacher-view").addEventListener("click", event => {
        const link = event.target.closest("a[data-teacher-view]");
        if (!link || !acceptedClick(event)) return;
        event.preventDefault();
        see({view: link.dataset.teacherView, sessionId: link.dataset.sessionId,
            filters: Object.fromEntries(new URL(link.href).searchParams)});
    });

    document.addEventListener("visibilitychange", () => {
        if (!visible()) stopVoicePreview();
        const session = live;
        if (!session || session.phase !== "LEARNER" || session.busy || session.recovery === "state") return;
        if (visible()) setupCapture(session);
        else {
            const dropped = session.capture?.heard;
            stopCapture(session);
            if (dropped) session.error = "Lượt chưa gửi đã được bỏ khi bạn rời tab. Hãy nói lại để tiếp tục.";
        }
        renderLive(session);
    });
    window.addEventListener("pagehide", leave);
    window.addEventListener("pageshow", event => {
        if (event.persisted && document.body.dataset.route === "teacher") show(lastView);
    });
    window.addEventListener("offline", () => {
        if (live) end(live);
    });

    window.DictaLabTeacher = {show, leave, refreshNavigation};
})();
