const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');
const vm = require('node:vm');
const {WAV_RATE, MAX_RECORD_MS, makeVad, encodeWav, canCapture, canReplay, playBuffer, livePlayer, readLiveVoice} =
    require('../../main/resources/static/js/teacher.js');

const speech = new Float32Array(320).fill(0.055);
const silence = new Float32Array(320);
const teacherSource = fs.readFileSync(path.join(__dirname, '../../main/resources/static/js/teacher.js'), 'utf8');

function liveHandlers(names, globals) {
    const source = names.map(name => {
        const match = teacherSource.match(new RegExp(`^    (?:async )?function ${name}\\([^]*?^    }`, 'm'));
        assert.ok(match, name);
        return match[0];
    }).join('\n');
    return vm.runInNewContext(`${source}\n({${names.join(',')}})`, globals);
}

function feed(vad, frame, count, manual) {
    let result;
    for (let i = 0; i < count; i++) result = vad(frame, WAV_RATE, manual);
    return result;
}

function teacherPage(preferences = new Map(), speechStatus, liveResponse) {
    function node() {
        const listeners = new Map();
        return {
            dataset: {}, classList: {toggle() {}}, textContent: '', focus() {},
            addEventListener(type, listener) { listeners.set(type, listener); },
            dispatch(type, event) { return listeners.get(type)?.(event); },
            querySelectorAll: () => [],
            replaceChildren() { this.innerHTML = ''; }
        };
    }
    const nodes = new Map();
    function element(selector) {
        if (!nodes.has(selector)) nodes.set(selector, node());
        return nodes.get(selector);
    }
    const root = element('#teacher-content');
    root.querySelector = element;
    element('#teacher-start-free').elements = {topic: {...node(), value: 'Travel'}, customTopic: node(),
        transport: {...node(), value: 'CHAIN'}};
    const requests = [];
    const previews = [];
    const {context, sources, finished} = speaker();
    finished(10);
    Object.assign(context, {
        audioWorklet: {addModule: async () => {}}, addEventListener() {}, resume: async () => {}, close: async () => {},
        decodeAudioData: async () => ({duration: 1, length: 1})
    });
    class Sample {
        constructor(url) {
            Object.assign(this, node(), {url});
            previews.push(this);
        }
        play() { return Promise.resolve(); }
        pause() { this.paused = true; }
        removeAttribute() {}
        load() {}
    }
    const window = {
        AudioContext: function () { return context; }, AudioWorkletNode: function () {},
        localStorage: {getItem: key => preferences.get(key) ?? null, setItem: (key, value) => preferences.set(key, String(value))},
        DictaLabListeningBridge: {
            stopRecordedAudio() {},
            async api(url, options) {
                requests.push({url, options});
                if (url.endsWith('/availability')) return {enabled: true, liveEnabled: Boolean(liveResponse)};
                if (url.endsWith('/sessions')) return {sessionId: 'one', turnId: 'first', phase: 'SPEECH_READY'};
                if (url.endsWith('/live')) return liveResponse;
                if (url.endsWith('/played') && !options.body.replayAvailable) return {sessionId: 'one', phase: 'LEARNER'};
                if (url.endsWith('/played')) return {sessionId: 'one', turnId: 'second', phase: 'SPEECH_READY'};
                if (speechStatus && url.includes('/speech?')) throw Object.assign(new Error('speech failed'), {status: speechStatus});
                return new ArrayBuffer(0);
            }
        },
        ...node()
    };
    const mediaDevices = {calls: 0, async getUserMedia() {
        this.calls++;
        return {getAudioTracks: () => [], getTracks: () => []};
    }};
    vm.runInNewContext(teacherSource, {
        window, document: {...node(), querySelector: element, visibilityState: 'visible'}, Audio: Sample,
        AudioContext: window.AudioContext, navigator: {mediaDevices}, AbortController, TextDecoder, atob,
        crypto: {randomUUID: () => 'request'},
        setTimeout: callback => queueMicrotask(callback), setInterval() {}, clearTimeout() {}, clearInterval() {}
    });
    return {...window.DictaLabTeacher, root, element, previews, sources, requests, mediaDevices, window};
}

test('voice preview plays only the selected static sample and stops on choice changes and navigation', async () => {
    const preferences = new Map([['dictalab.teacher.voice', 'unrecognized'], ['dictalab.teacher.voice-rotation', '99']]);
    const page = teacherPage(preferences);
    await page.show();
    assert.match(page.root.innerHTML, /label="Anh–Mỹ"[^]*Skylar[^]*Daniel[^]*Jacqueline[^]*Kyle[^]*<\/optgroup>/);
    assert.match(page.root.innerHTML, /label="Anh–Anh"[^]*Gemma[^]*Archie[^]*Victoria[^]*George[^]*<\/optgroup>/);
    const choice = page.element('#teacher-voice-choice');
    const button = page.element('#teacher-preview-voice');
    const status = page.element('#teacher-preview-status');
    assert.equal(choice.value, '');
    assert.match(page.element('#teacher-next-voice').textContent, /Skylar \(Anh–Mỹ\)/);
    await button.dispatch('click');
    assert.equal(page.previews[0].url, '/audio/teacher-voices/skylar.mp3');
    choice.value = 'gemma';
    choice.dispatch('change');
    assert.equal(page.previews[0].paused, true);
    assert.equal(button.textContent, 'Nghe thử');
    await button.dispatch('click');
    assert.equal(page.previews[1].url, '/audio/teacher-voices/gemma.mp3');
    page.previews[0].dispatch('error');
    assert.equal(button.textContent, 'Dừng nghe');
    page.previews[1].dispatch('error');
    assert.match(status.textContent, /Không phát được giọng mẫu/);
    await button.dispatch('click');
    page.window.dispatch('pagehide');
    assert.equal(page.previews[2].paused, true);
    assert.equal(page.mediaDevices.calls, 0);
    assert.deepEqual(page.requests.map(call => call.url), ['/api/v1/teacher/availability']);
    const reloaded = teacherPage(preferences);
    await reloaded.show();
    assert.equal(reloaded.element('#teacher-voice-choice').value, 'gemma');
});

test('auto rotation alternates accents across modes and preserves one voice for the live session', async () => {
    const preferences = new Map();
    const page = teacherPage(preferences);
    await page.show();
    await page.element('#teacher-preview-voice').dispatch('click');
    await page.element('#teacher-start-guided').dispatch('click');
    assert.equal(page.previews[0].paused, true);
    assert.match(page.root.innerHTML, /Skylar \(Anh–Mỹ\)/);
    page.sources[0].onended();
    await new Promise(resolve => setImmediate(resolve));
    const urls = page.requests.filter(call => call.url.includes('/speech?')).map(call => {
        assert.equal(call.options.method, 'POST');
        return call.url;
    });
    assert.deepEqual(urls, [
        '/api/v1/teacher/sessions/one/turns/first/speech?voice=skylar',
        '/api/v1/teacher/sessions/one/turns/second/speech?voice=skylar'
    ]);
    page.leave();
    const reloaded = teacherPage(preferences);
    await reloaded.show();
    assert.match(reloaded.element('#teacher-next-voice').textContent, /Gemma \(Anh–Anh\)/);
    reloaded.element('#teacher-start-free').dispatch('submit', {preventDefault() {}});
    await new Promise(resolve => setImmediate(resolve));
    assert.match(reloaded.root.innerHTML, /Gemma \(Anh–Anh\)/);
    assert.equal(reloaded.requests.find(call => call.options.body?.mode === 'FREE').options.body.topic, 'Travel');
    assert.ok(reloaded.requests.some(call => call.url.endsWith('/speech?voice=gemma')));
    reloaded.leave();
});

test('unavailable named voice leaves the existing skip and end controls available', async () => {
    const preferences = new Map([['dictalab.teacher.voice', 'victoria']]);
    const page = teacherPage(preferences, 503);
    await page.show();
    await page.element('#teacher-start-guided').dispatch('click');
    assert.match(page.root.innerHTML, /Victoria \(Anh–Anh\)/);
    assert.match(page.element('#teacher-live-error').textContent, /Dịch vụ giọng nói đang tạm gián đoạn/);
    assert.equal(page.element('#teacher-abandon').hidden, false);
    assert.ok(page.requests.some(call => call.url.endsWith('/speech?voice=victoria')));
    assert.equal(preferences.has('dictalab.teacher.voice-rotation'), false);
    page.leave();
});

function liveResponse(...lines) {
    const encoder = new TextEncoder();
    return new Response(new ReadableStream({
        start(controller) {
            for (const line of lines) controller.enqueue(encoder.encode(line));
            controller.close();
        }
    }), {headers: {'Content-Type': 'application/x-ndjson'}});
}

test('Free Gemini Live plays before acknowledgment and retains chained as the default', async () => {
    const chained = teacherPage();
    await chained.show();
    assert.doesNotMatch(chained.root.innerHTML, /id="teacher-transport"/);
    const page = teacherPage(new Map(), null, liveResponse('{"audio":"AAA="}\n',
        '{"state":{"sessionId":"one","phase":"PLAYING","turnId":"first"}}\n'));
    await page.show();
    assert.match(page.root.innerHTML, /value="CHAIN"[^]*value="LIVE"/);
    const free = page.element('#teacher-start-free');
    free.elements.transport.value = 'LIVE';
    const start = free.dispatch('submit', {preventDefault() {}});
    await new Promise(resolve => setImmediate(resolve));
    const request = page.requests.find(call => call.url.endsWith('/sessions'));
    assert.equal(request.options.body.transport, 'LIVE');
    assert.equal(page.requests.find(call => call.url.endsWith('/live')).options.rawBody.byteLength, 0);
    assert.equal(page.sources.length, 1);
    assert.match(page.element('#teacher-voice-status').textContent, /Mic tắt/);
    assert.equal(page.requests.some(call => call.url.endsWith('/played')), false);
    page.sources[0].onended();
    await start;
    assert.equal(page.requests.find(call => call.url.endsWith('/played')).options.body.replayAvailable, false);
    assert.equal(page.requests.some(call => call.url.includes('/speech?')), false);
    page.leave();
});

test('interrupted Gemini Live audio stops without acknowledgment or chained fallback', async () => {
    const page = teacherPage(new Map(), null, liveResponse('{"audio":"AAA="}\n', '{"error":true}\n'));
    await page.show();
    const free = page.element('#teacher-start-free');
    free.elements.transport.value = 'LIVE';
    await free.dispatch('submit', {preventDefault() {}});
    assert.equal(page.sources[0].stopped, true);
    assert.match(page.element('#teacher-live-error').textContent, /Gemini Live bị gián đoạn/);
    assert.equal(page.requests.some(call => call.url.endsWith('/played') || call.url.includes('/speech?')), false);
    page.leave();
});

test('auto waits for speech and does not send during a hesitation', () => {
    const vad = makeVad();
    assert.equal(feed(vad, silence, 300).shouldSubmit, false);
    assert.equal(feed(vad, speech, 4).heard, false);
    assert.equal(feed(vad, silence, 120).shouldSubmit, false);
    assert.equal(feed(vad, speech, 15).heard, true);
    assert.equal(feed(vad, silence, 90).shouldSubmit, false);
    assert.equal(feed(vad, speech, 15).shouldSubmit, false);
    assert.equal(feed(vad, silence, 119).shouldSubmit, false);
    assert.equal(feed(vad, silence, 1).shouldSubmit, true);
});

test('manual always requires the user to finish even after sustained silence', () => {
    const vad = makeVad();
    feed(vad, speech, 17, true);
    const result = feed(vad, silence, 400, true);
    assert.equal(result.heard, true);
    assert.equal(result.shouldSubmit, false);
});

test('a quiet speaker can choose manual in the lobby and keep the setting after a reload', async () => {
    const quiet = new Float32Array(320).fill(0.014);
    assert.equal(feed(makeVad(), quiet, 20, false).heard, false);
    const manualVad = makeVad();
    assert.equal(feed(manualVad, quiet, 20, true).heard, true);
    assert.equal(feed(manualVad, silence, 160, true).shouldSubmit, false);
    const preferences = new Map();
    const page = teacherPage(preferences);
    await page.show();
    const control = page.element('#teacher-initial-record-mode');
    control.value = 'manual';
    control.dispatch('change');
    const next = teacherPage(preferences);
    await next.show();
    assert.equal(next.element('#teacher-initial-record-mode').value, 'manual');
    await next.element('#teacher-start-guided').dispatch('click');
    assert.equal(next.element('#teacher-record-mode').value, 'manual');
    next.leave();
});

test('summary explains provider failure separately from a session with no learner evidence', () => {
    const {renderSummary} = liveHandlers(['renderSummary'], {escape: String});
    const output = {};
    const base = {summaryStatus: 'UNAVAILABLE', mode: 'TEACHER', summary: {}};
    renderSummary(output, {...base, transcript: []});
    assert.match(output.innerHTML, /Chưa đủ dữ liệu/);
    renderSummary(output, {...base, transcript: [{role: 'LEARNER', status: 'ACCEPTED'}]});
    assert.match(output.innerHTML, /Chưa tạo được tổng kết/);
});

test('only the completed explanation supplies a practice card, and a check clears it', async () => {
    const card = {term: 'night shift', meaningVi: 'ca đêm', example: 'I work the night shift.'};
    const {applyState} = liveHandlers(['applyState'], {current: () => true, setupCapture() {},
        renderLive() {}, stopCapture() {}, canReplay: () => true});
    const session = {state: {turnId: 'x', card}, buffer: {turnId: 'x', completed: true}};
    await applyState(session, {phase: 'LEARNER'});
    assert.equal(session.practiceCard, card);
    await applyState(session, {phase: 'CHECK', turnId: 'y'});
    assert.equal(session.practiceCard, null);
    const interrupted = {state: {turnId: 'x', card}, buffer: {turnId: 'x', completed: false}};
    await applyState(interrupted, {phase: 'LEARNER'});
    assert.equal(interrupted.practiceCard, undefined);
});

test('capture requires the learner phase with a visible tab and no current request', () => {
    for (const phase of ['SPEECH_READY', 'PLAYING', 'PREPARING', 'CHECK', 'GRADING', 'CLOSED']) {
        assert.equal(canCapture({phase}, true, false), false, phase);
    }
    assert.equal(canCapture({phase: 'LEARNER'}, false, false), false);
    assert.equal(canCapture({phase: 'LEARNER'}, true, true), false);
    assert.equal(canCapture({phase: 'LEARNER'}, true, false), true);
});

test('manual finish disables capture before upload and submits exactly once', async () => {
    const track = {enabled: true};
    const session = {
        state: {sessionId: 'session', phase: 'LEARNER'}, phase: 'LEARNER', busy: false, manual: true,
        capture: {heard: true, frames: [speech]}, request: new AbortController(), context: {sampleRate: WAV_RATE}
    };
    let active = session;
    let resolve;
    let applied = 0;
    const calls = [];
    const {submitCapture} = liveHandlers(['submitCapture'], {
        current: value => value === active, canCapture, visible: () => true,
        stopCapture: value => { value.capture = null; track.enabled = false; },
        renderLive() {}, encodeWav, base: () => '/sessions/session', crypto: {randomUUID: () => 'request'},
        api(url, options) { calls.push({url, options, mic: track.enabled}); return new Promise(done => { resolve = done; }); },
        applyState() { applied++; }
    });
    const first = submitCapture(session);
    await submitCapture(session);
    assert.equal(calls.length, 1);
    const [{url, options, mic}] = calls;
    assert.equal(mic, false);
    assert.equal(url, '/sessions/session/turns');
    assert.equal(options.headers['Content-Type'], 'audio/wav');
    assert.equal(options.headers['X-Request-Id'], 'request');
    assert.equal(Buffer.from(options.rawBody).readUInt32LE(40), speech.length * 2);
    active = null;
    resolve({sessionId: 'session', phase: 'SPEECH_READY', turnId: 'next'});
    await first;
    assert.equal(applied, 0);
});

test('skip stops the replay immediately and wins over simultaneous submit', async () => {
    const session = {state: {check: {id: 'check'}}, phase: 'CHECK', replaying: true, ui: {}};
    const calls = [];
    let resolve;
    let active = session;
    let applied = 0;
    const {resolveCheck} = liveHandlers(['resolveCheck'], {
        current: value => value === active,
        stopPlayback: value => { value.replaying = false; },
        renderLive() {}, base: () => '/sessions/session', crypto: {randomUUID: () => 'request'},
        sessionPost(value, url, options) {
            calls.push({url, action: options.body.action, replaying: value.replaying});
            return new Promise(done => { resolve = done; });
        },
        applyState() { applied++; }
    });
    const first = resolveCheck(session, 'SKIP');
    await resolveCheck(session, 'SUBMIT', {choiceId: 'A'});
    assert.deepEqual(calls, [{url: '/sessions/session/checks/check/resolve', action: 'SKIP', replaying: false}]);
    active = null;
    resolve({phase: 'LEARNER'});
    await first;
    assert.equal(applied, 0);
});

test('WAV encoder downsamples live mic frames to the strict mono signed PCM contract', () => {
    const frames = [new Float32Array([0.5, 0.5, 0.5]), new Float32Array([-0.5, -0.5, -0.5])];
    const wav = Buffer.from(encodeWav(frames, 48000));
    assert.equal(wav.toString('ascii', 0, 4), 'RIFF');
    assert.equal(wav.readUInt32LE(4), wav.length - 8);
    assert.equal(wav.toString('ascii', 8, 16), 'WAVEfmt ');
    assert.equal(wav.readUInt32LE(16), 16);
    assert.equal(wav.readUInt16LE(20), 1);
    assert.equal(wav.readUInt16LE(22), 1);
    assert.equal(wav.readUInt32LE(24), 16000);
    assert.equal(wav.readUInt32LE(28), 32000);
    assert.equal(wav.readUInt16LE(32), 2);
    assert.equal(wav.readUInt16LE(34), 16);
    assert.equal(wav.toString('ascii', 36, 40), 'data');
    assert.equal(wav.readUInt32LE(40), 4);
    assert.equal(wav.readInt16LE(44), 16383);
    assert.equal(wav.readInt16LE(46), -16384);
    const frame44100 = new Float32Array(882).fill(.25);
    assert.equal(encodeWav([frame44100], 44100).byteLength, 684);
    assert.ok(MAX_RECORD_MS < 60000);
});

function speaker() {
    const sources = [];
    let outputTime = 0;
    const context = {
        currentTime: 4, state: 'running', destination: {},
        getOutputTimestamp: () => ({contextTime: outputTime, performanceTime: 10}),
        createBuffer(channels, size, rate) {
            assert.equal(channels, 1);
            assert.equal(rate, 24000);
            const data = new Float32Array(size);
            return {duration: size / rate, getChannelData: () => data};
        },
        createBufferSource() {
            const source = {connect() {}, disconnect() {}, start(time) { this.startTime = time; },
                stop() { this.stopped = true; this.onended?.(); }};
            sources.push(source);
            return source;
        }
    };
    return {context, sources, finished: time => { outputTime = time; }};
}

test('a natural playback end waits for the device tail, then replay uses the exact completed turn', async () => {
    const {context, sources, finished} = speaker();
    const audio = {duration: 2};
    const replay = {audio, turnId: 'current', completed: false};
    const check = {phase: 'CHECK', turnId: 'current', check: {id: 'one'}};
    const completed = new Promise(resolve => playBuffer(context, audio, () => { replay.completed = true; resolve(); }));
    sources[0].onended();
    await new Promise(resolve => setTimeout(resolve, 10));
    assert.equal(canReplay(check, replay), false);
    finished(6);
    await completed;
    assert.equal(canReplay({...check, turnId: 'previous'}, replay), false);
    assert.equal(canReplay({...check, phase: 'PLAYING'}, replay), false);
    assert.equal(canReplay(check, replay), true);
    const stop = playBuffer(context, replay.audio, () => assert.fail('replay was stopped'));
    assert.strictEqual(sources[1].buffer, sources[0].buffer);
    stop();
});

test('cancel before device output completion cannot become a natural end', async () => {
    const {context, sources} = speaker();
    context.state = 'suspended';
    let completed = 0;
    const stop = playBuffer(context, {duration: 1}, () => completed++);
    sources[0].onended();
    stop();
    await new Promise(resolve => setTimeout(resolve, 35));
    assert.equal(completed, 0);
});

test('Gemini Live decodes split NDJSON, queues contiguous PCM, and waits for output', async () => {
    const {context, sources, finished} = speaker();
    const player = livePlayer(context);
    const response = liveResponse('{"aud', 'io":"AIAA', 'QA=="}\n{"audio":"AAA="}\n{"state":{"phase":"PL', 'AYING","turnId":"turn"}}');
    const state = await readLiveVoice(response.body, player.append);
    assert.equal(state.turnId, 'turn');
    assert.equal(sources.length, 2);
    assert.deepEqual(Array.from(sources[0].buffer.getChannelData(0)), [-1, 0.5]);
    assert.equal(sources[1].startTime, sources[0].startTime + sources[0].buffer.duration);
    let drained = false;
    const played = player.finish().then(ok => { drained = ok; });
    sources[0].onended();
    sources[1].onended();
    await new Promise(resolve => setTimeout(resolve, 10));
    assert.equal(drained, false);
    finished(10);
    await played;
    assert.equal(drained, true);
});

test('audio worklet emits fixed mono frames across render quantum boundaries', () => {
    const frames = [];
    let processor;
    const file = path.join(__dirname, '../../main/resources/static/js/teacher-capture.js');
    vm.runInNewContext(fs.readFileSync(file, 'utf8'), {
        sampleRate: 48000,
        AudioWorkletProcessor: class { port = {postMessage: frame => frames.push(frame), close() {}}; },
        registerProcessor(name, implementation) { assert.equal(name, 'teacher-capture'); processor = new implementation(); }
    });
    for (let i = 0; i < 7; i++) processor.process([[new Float32Array(128).fill(0.1)]]);
    assert.equal(frames.length, 0);
    processor.process([[new Float32Array(128).fill(0.2)]]);
    assert.equal(frames.length, 1);
    assert.equal(frames[0].length, 960);
    assert.ok(Math.abs(frames[0][895] - 0.1) < 0.001);
    assert.ok(Math.abs(frames[0][896] - 0.2) < 0.001);
    processor.port.onmessage();
    assert.equal(processor.process([[new Float32Array(128)]]), false);
});
