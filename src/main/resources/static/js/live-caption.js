// 실시간 자막: 녹음 중인 소리를 1초쯤마다 서버로 보내고 돌아온 글자를 오른쪽 아래 창에 보여준다.
// 녹음(recorder.js)과 완전히 따로 돈다. 여기서 무슨 오류가 나도 녹음은 계속된다. 내용은 저장하지 않는다.
import { h, toast } from './api.js';
import { createTranslator } from './live-translate.js';

const RATE = 16000;
const SEND_SAMPLES = RATE;
const MAX_WAITING_SAMPLES = 20 * RATE;
const MAX_SEND_SAMPLES = 10 * RATE;
const REQUEST_TIMEOUT_MS = 30000;
const MAX_RETRY_MS = 15000;
const PREF_KEY = 'studynote.live';

let run = null;
let ui = null;

function readMeta(name) {
  const meta = document.querySelector(`meta[name="${name}"]`);
  return meta ? meta.getAttribute('content') : null;
}

function isOn() {
  try {
    return localStorage.getItem(PREF_KEY) !== 'off';
  } catch {
    return true;
  }
}

function setOn(on) {
  try {
    localStorage.setItem(PREF_KEY, on ? 'on' : 'off');
  } catch {
    // 기억하지 못해도 동작에는 문제 없음
  }
}

// ---------- 화면 ----------

// 끄면 창 대신 오른쪽 아래에 남는 작은 자막 아이콘. 누르면 다시 켜진다.
function buildIcon() {
  const ns = 'http://www.w3.org/2000/svg';
  const svg = document.createElementNS(ns, 'svg');
  svg.setAttribute('viewBox', '0 0 24 24');
  svg.setAttribute('aria-hidden', 'true');
  const path = document.createElementNS(ns, 'path');
  path.setAttribute('d', 'M5 5h14a2 2 0 0 1 2 2v10a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V7a2 2 0 0 1 2-2zM7 11h4M14 11h3M7 15h2M12 15h5');
  svg.append(path);
  const icon = h('button', {
    type: 'button', class: 'live-icon', title: '실시간 자막 켜기', 'aria-label': '실시간 자막 켜기', hidden: true,
    onclick: () => setCaption(true),
  });
  icon.append(svg);
  return icon;
}

function buildUi() {
  if (!document.querySelector('link[data-live-caption]')) {
    document.head.append(h('link', { rel: 'stylesheet', href: '/css/live-caption.css?v=4', 'data-live-caption': '1' }));
  }
  const status = h('span', { class: 'live-status', role: 'status' });
  const toggle = h('button', { type: 'button', class: 'live-btn', onclick: () => setCaption(!captionOn()) });
  const fold = h('button', { type: 'button', class: 'live-btn', text: '접기', onclick: () => setFolded(!ui.folded) });
  const copy = h('button', { type: 'button', class: 'live-btn', text: '복사', onclick: () => copyAll() });
  const close = h('button', { type: 'button', class: 'live-btn', text: '닫기', hidden: true, onclick: () => hideUi() });
  const lines = h('div', { class: 'live-lines' });
  const partial = h('div', { class: 'live-partial' });
  const body = h('div', { class: 'live-body', tabindex: '0', 'aria-label': '실시간 자막 내용' }, lines, partial);
  const translator = createTranslator();
  const root = h('section', { class: 'live-caption', 'aria-label': '실시간 자막' },
    h('div', { class: 'live-head' }, h('strong', { text: '실시간 자막' }), status,
      translator.button, translator.languages, copy, toggle, fold, close),
    translator.settings, body);
  const icon = buildIcon();
  document.body.append(root, icon);
  ui = { root, icon, status, toggle, fold, copy, close, lines, partial, body, translator, folded: false };
  translator.onLayout(keepBottom);
}

function hideUi() {
  if (!ui) return;
  ui.root.hidden = true;
  ui.icon.hidden = true;
}

// 켜짐이면 자막 창, 꺼짐이면 작은 아이콘
function showPanel(on) {
  ui.root.hidden = !on;
  ui.icon.hidden = on;
  if (on) setFolded(false);
}

function setFolded(folded) {
  ui.folded = folded;
  ui.body.hidden = folded;
  ui.fold.textContent = folded ? '펼치기' : '접기';
  if (!folded) ui.body.scrollTop = ui.body.scrollHeight;
}

function setStatus(text, warn = false) {
  ui.status.textContent = text;
  ui.status.classList.toggle('warn', warn);
}

// 켜져 있거나, 끄는 마무리가 끝나면 다시 켜질 상태
function captionOn() {
  return !!(run && run.wanted && (run.active || run.toggling));
}

function updateButtons() {
  const on = captionOn();
  ui.toggle.textContent = on ? '끄기' : '켜기';
  ui.toggle.hidden = !run;
  ui.close.hidden = !!run;
}

function addLines(lines) {
  for (const line of lines) ui.lines.append(...ui.translator.line(line));
}

function setPartial(text) {
  ui.translator.partial(ui.partial, text);
}

function addGap() {
  if (ui.lines.lastElementChild && ui.lines.lastElementChild.classList.contains('live-gap')) return;
  ui.lines.append(h('p', { class: 'live-gap', text: '(연결이 끊겨 일부 빠짐)' }));
}

// 맨 아래를 보고 있었으면 내용이 늘어나도 맨 아래를 보여주고, 위로 올려 읽는 중이면 끌어내리지 않는다
function keepBottom(change) {
  const atBottom = ui.body.scrollHeight - ui.body.scrollTop - ui.body.clientHeight < 40;
  change();
  if (atBottom) ui.body.scrollTop = ui.body.scrollHeight;
}

function render(lines, partial) {
  keepBottom(() => {
    addLines(lines);
    setPartial(partial);
  });
}

async function copyAll() {
  const text = ui.translator.copyText().join('\n');
  try {
    await navigator.clipboard.writeText(text);
    toast('자막을 복사했습니다');
  } catch {
    toast('복사하지 못했습니다', 'error');
  }
}

// ---------- 소리 보내기 ----------

async function openAudio(r) {
  const Ctx = window.AudioContext || window.webkitAudioContext;
  if (!Ctx || typeof AudioWorkletNode === 'undefined') throw new Error('이 브라우저는 실시간 자막을 지원하지 않습니다');
  const ctx = new Ctx();
  r.ctx = ctx;
  await ctx.audioWorklet.addModule('/js/live-audio-worklet.js');
  if (r.ctx !== ctx) return;
  const source = ctx.createMediaStreamSource(r.stream);
  const node = new AudioWorkletNode(ctx, 'studynote-pcm', { numberOfInputs: 1, numberOfOutputs: 1 });
  node.port.onmessage = (e) => {
    if (!r.active) return;
    r.waiting.push(new Int16Array(e.data));
    r.waitingSamples += e.data.byteLength / 2;
    pump(r); // 보낼 수 있으면 먼저 보내고, 그래도 밀린 것만 버린다
    trim(r);
  };
  source.connect(node);
  node.connect(ctx.destination);
  r.source = source;
  r.node = node;
  if (ctx.state === 'suspended') await ctx.resume().catch(() => {});
}

function closeAudio(r) {
  if (r.node) r.node.port.onmessage = null;
  try {
    if (r.source) r.source.disconnect();
    if (r.node) r.node.disconnect();
  } catch {
    // 이미 끊긴 연결
  }
  if (r.ctx && r.ctx.state !== 'closed') r.ctx.close().catch(() => {});
  r.ctx = null;
  r.source = null;
  r.node = null;
}

// 연결이 오래 끊기면 옛날 소리는 버린다 (자막이 한참 뒤처지는 것보다 지금 말을 보여주는 게 낫다)
function trim(r) {
  while (r.waitingSamples > MAX_WAITING_SAMPLES && r.waiting.length > 1) {
    r.waitingSamples -= r.waiting.shift().length;
    r.dropped = true;
  }
}

function take(r, limit) {
  let count = 0;
  const parts = [];
  while (r.waiting.length && count < limit) {
    const part = r.waiting.shift();
    parts.push(part);
    count += part.length;
  }
  r.waitingSamples -= count;
  const pcm = new Int16Array(count);
  let offset = 0;
  for (const part of parts) {
    pcm.set(part, offset);
    offset += part.length;
  }
  return pcm;
}

async function send(r, path, seq, pcm) {
  const headers = { Accept: 'application/json', 'Content-Type': 'application/octet-stream' };
  const token = readMeta('_csrf');
  const header = readMeta('_csrf_header');
  if (token && header) headers[header] = token;
  const abort = new AbortController();
  const timer = setTimeout(() => abort.abort(), REQUEST_TIMEOUT_MS);
  try {
    const res = await fetch(`/api/recordings/${r.recordingId}/live${path}?seq=${seq}`, {
      method: 'POST', headers, body: pcm.buffer, credentials: 'same-origin', signal: abort.signal,
    });
    const type = res.headers.get('content-type') || '';
    const data = type.includes('application/json') ? await res.json() : null;
    if (!res.ok || !data || res.redirected) {
      const error = new Error((data && data.error) || `자막 요청 실패 (${res.status})`);
      error.status = res.ok ? 401 : res.status;
      throw error;
    }
    return data;
  } finally {
    clearTimeout(timer);
  }
}

// 한 번에 하나씩만 보낸다. 실패하면 같은 번호로 다시 보내서 서버가 중복을 걸러낸다.
async function pump(r) {
  if (r.busy || !r.active || Date.now() < r.retryAt) return;
  if (!r.unsent && r.waitingSamples < SEND_SAMPLES) return;
  r.busy = true;
  try {
    if (!r.unsent) {
      r.unsent = { seq: r.seq, pcm: take(r, MAX_SEND_SAMPLES) };
      r.seq += 1;
    }
    const data = await send(r, '', r.unsent.seq, r.unsent.pcm);
    r.unsent = null;
    r.failures = 0;
    r.retryAt = 0;
    if (run === r) {
      if (r.dropped) addGap();
      r.dropped = false;
      if (r.active) setStatus('듣는 중');
      render(data.lines || [], r.active ? data.partial || '' : '');
    }
  } catch (e) {
    if (run === r && r.active) {
      if ([401, 404, 409, 501].includes(e.status)) {
        stopSending(r);
        setStatus(e.message, true);
        updateButtons();
      } else {
        r.failures += 1;
        r.retryAt = Date.now() + Math.min(MAX_RETRY_MS, 1000 * 2 ** r.failures);
        setStatus('오멘 연결 안 됨, 다시 시도 중 (녹음은 계속됨)', true);
      }
    }
  } finally {
    r.busy = false;
  }
}

async function startSending(r) {
  r.active = true;
  r.waiting = [];
  r.waitingSamples = 0;
  r.unsent = null;
  r.failures = 0;
  r.retryAt = 0;
  setStatus('준비 중');
  updateButtons();
  try {
    await openAudio(r);
  } catch (e) {
    stopSending(r);
    if (run === r) {
      setStatus(e.message || '자막을 켤 수 없습니다', true);
      updateButtons();
    }
  }
}

function stopSending(r) {
  r.active = false;
  closeAudio(r);
}

async function finishSending(r) {
  const wasActive = r.active;
  stopSending(r);
  if (!wasActive) return;
  for (let i = 0; i < 50 && r.busy; i += 1) await new Promise((resolve) => setTimeout(resolve, 100));
  if (r.failures > 0) return;
  try {
    const seq = r.unsent ? r.unsent.seq : r.seq;
    const pcm = r.unsent ? r.unsent.pcm : take(r, MAX_SEND_SAMPLES);
    r.seq = seq + 1;
    r.unsent = null;
    const data = await send(r, '/end', seq, pcm);
    addLines(data.lines || []);
  } catch {
    // 마지막 한 문장을 못 받아도 최종 받아쓰기에는 들어간다
  }
}

// 화면은 누르자마자 바뀐다. 끄는 마무리가 끝나기 전에 다시 켜면 마무리가 끝난 뒤 이어서 켠다.
async function setCaption(on) {
  const r = run;
  if (!r || r.ended) return;
  r.wanted = on;
  setOn(on);
  showPanel(on);
  if (r.toggling) updateButtons();
  (on ? ui.toggle : ui.icon).focus({ preventScroll: true });
  if (r.toggling) {
    if (on) setStatus('다시 켜는 중');
    return;
  }
  r.toggling = true;
  try {
    let target;
    do {
      target = r.wanted;
      if (target) {
        if (!r.active) await startSending(r);
      } else {
        await finishSending(r);
        if (run === r) setPartial('');
      }
    } while (run === r && !r.ended && r.wanted !== target);
  } finally {
    r.toggling = false;
    if (run === r) updateButtons();
  }
}

// ---------- recorder.js가 부르는 함수 ----------

export function startLiveCaption({ recordingId, stream }) {
  try {
    if (run) stopSending(run);
    if (!ui) buildUi();
    const r = {
      recordingId, stream, active: false, busy: false, toggling: false, wanted: isOn(), ended: false, seq: Date.now(),
      waiting: [], waitingSamples: 0, unsent: null, failures: 0, retryAt: 0, dropped: false,
      ctx: null, source: null, node: null,
    };
    run = r;
    setPartial('');
    ui.translator.reset(recordingId);
    ui.lines.replaceChildren();
    showPanel(r.wanted);
    updateButtons();
    if (r.wanted) startSending(r);
  } catch (e) {
    console.warn('실시간 자막을 시작하지 못함', e);
  }
}

export function stopLiveCaption() {
  const r = run;
  if (!r) return;
  r.ended = true;
  ui.icon.hidden = true;
  setStatus('마무리 중');
  finishSending(r).catch((e) => console.warn('실시간 자막 마무리 실패', e)).finally(() => {
    if (run !== r) return;
    run = null;
    setPartial('');
    setStatus('녹음 끝, 정식 받아쓰기는 따로 저장됨');
    updateButtons();
    ui.body.scrollTop = ui.body.scrollHeight;
  });
}
