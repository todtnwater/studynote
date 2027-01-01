// 실시간 자막 번역: 문장마다 밑에 번역을 보여준다 (아직 말하는 중인 문장도). 들린 언어마다 번역할 언어를 따로 고른다.
// 번역은 화면에만 있고 저장되지 않는다. 번역이 실패해도 자막과 녹음은 계속된다.
import { h, toast } from './api.js';

const PREF_KEY = 'studynote.live.translate';
const NAMES = { ja: '일본어', en: '영어', ko: '한국어' };
const DEFAULTS = { on: false, ja: 'ko', en: 'ko', ko: 'none' };
const MAX_BATCH = 20;
const MAX_CHARS = 2000;
const MAX_RESULTS = 20000;
const MAX_RETRY_MS = 30000;
const REQUEST_TIMEOUT_MS = 30000;

function readMeta(name) {
  const meta = document.querySelector(`meta[name="${name}"]`);
  return meta ? meta.getAttribute('content') : null;
}

// api.js의 post는 로그인이 풀리면 로그인 화면으로 넘어가 녹음이 끊길 수 있어서 따로 보낸다
async function send(recordingId, body) {
  const headers = { Accept: 'application/json', 'Content-Type': 'application/json' };
  const token = readMeta('_csrf');
  const header = readMeta('_csrf_header');
  if (token && header) headers[header] = token;
  const abort = new AbortController();
  const timer = setTimeout(() => abort.abort(), REQUEST_TIMEOUT_MS);
  try {
    const res = await fetch(`/api/recordings/${recordingId}/live/translate`, {
      method: 'POST', headers, body: JSON.stringify(body), credentials: 'same-origin', signal: abort.signal,
    });
    const type = res.headers.get('content-type') || '';
    const data = type.includes('application/json') ? await res.json() : null;
    if (!res.ok || !data || res.redirected) {
      const error = new Error((data && data.error) || `번역 요청 실패 (${res.status})`);
      error.status = res.ok ? 401 : res.status;
      throw error;
    }
    return data;
  } finally {
    clearTimeout(timer);
  }
}

// 글자를 보고 들린 언어를 정한다. 한글이 있으면 한국어, 가나·한자면 일본어, 영문자면 영어.
export function languageOf(text) {
  const count = (pattern) => (text.match(pattern) || []).length;
  const hangul = count(/[\uac00-\ud7a3]/g);
  const kana = count(/[\u3040-\u30ff]/g);
  if (hangul && hangul >= kana) return 'ko';
  if (kana || count(/[\u4e00-\u9fff]/g)) return 'ja';
  return count(/[A-Za-z]/g) ? 'en' : null;
}

// 쉬지 않고 말하면 한 줄이 아주 길어지므로 문장마다 나눈다
export function sentencesOf(text) {
  return text.replace(/([。？！]+)\s*/g, '$1\n').replace(/([.!?]+["')\]]?)\s+/g, '$1\n')
    .split('\n').map((part) => part.trim()).filter(Boolean);
}

function readPrefs() {
  const prefs = { ...DEFAULTS };
  try {
    const saved = JSON.parse(localStorage.getItem(PREF_KEY)) || {};
    prefs.on = saved.on === true;
    for (const source of Object.keys(NAMES)) {
      const target = saved[source];
      if (target === 'none' || (NAMES[target] && target !== source)) prefs[source] = target;
    }
  } catch {
    // 저장된 설정을 못 읽으면 기본값으로
  }
  return prefs;
}

export function createTranslator() {
  const prefs = readPrefs();
  let rows = []; // 확정된 문장
  let live = []; // 아직 말하는 중이라 바뀔 수 있는 문장
  const results = new Map(); // '번역할 언어\n문장' → 번역
  let recordingId = null;
  let busy = false;
  let timer = 0;
  let failures = 0;
  let broken = '';

  const button = h('button', { type: 'button', class: 'live-btn', onclick: () => setOn(!prefs.on) });
  const languages = h('button', {
    type: 'button', class: 'live-btn', text: '언어', title: '번역 언어 고르기', 'aria-expanded': 'false',
    onclick: () => {
      settings.hidden = !settings.hidden;
      languages.setAttribute('aria-expanded', String(!settings.hidden));
    },
  });
  const settings = h('div', { class: 'live-langs', hidden: true });
  for (const source of Object.keys(NAMES)) {
    const select = h('select', { 'aria-label': `${NAMES[source]} 번역 언어` },
      ...Object.keys(NAMES).filter((target) => target !== source).map((target) => h('option', { value: target, text: NAMES[target] })),
      h('option', { value: 'none', text: '번역 안 함' }));
    select.value = prefs[source];
    select.addEventListener('change', () => {
      prefs[source] = select.value;
      save();
      refresh();
    });
    settings.append(h('label', {}, h('span', { text: `${NAMES[source]} →` }), select));
  }

  function save() {
    try {
      localStorage.setItem(PREF_KEY, JSON.stringify(prefs));
    } catch {
      // 기억하지 못해도 동작에는 문제 없음
    }
  }

  function updateButton() {
    button.textContent = prefs.on ? '번역 숨기기' : '번역 보기';
    button.setAttribute('aria-pressed', String(prefs.on));
  }

  function setOn(on) {
    prefs.on = on;
    save();
    updateButton();
    for (const row of rows.concat(live)) row.shown = null; // 줄마다 따로 누른 것은 전체 버튼을 누르면 풀린다
    broken = '';
    failures = 0;
    refresh();
  }

  function targetOf(row) {
    const target = row.source ? prefs[row.source] : 'none';
    return target === 'none' ? null : target;
  }

  function isShown(row) {
    return targetOf(row) !== null && (row.shown === null ? prefs.on : row.shown);
  }

  function resultOf(row) {
    return results.get(`${targetOf(row)}\n${row.text}`);
  }

  // 말하는 중인 문장은 글자가 늘어날 때마다 다시 번역하므로, 새 번역이 올 때까지 직전 번역을 그대로 둔다
  function paint(row) {
    const shown = isShown(row);
    const done = shown ? resultOf(row) : undefined;
    if (done !== undefined) row.last = { target: targetOf(row), text: done };
    const previous = shown && row.last && row.last.target === targetOf(row) ? row.last.text : undefined;
    row.translation.hidden = !shown;
    row.translation.textContent = !shown ? '' : previous !== undefined ? previous : broken || '번역 중';
    row.translation.classList.toggle('waiting', shown && previous === undefined);
  }

  function refresh() {
    for (const row of rows.concat(live)) paint(row);
    request();
  }

  // 지금 보고 있는 아래쪽(최근) 줄부터, 같은 언어끼리 묶어서 번역한다
  function nextBatch() {
    const batch = [];
    let source = '';
    let target = '';
    let chars = 0;
    const all = rows.concat(live);
    for (let i = all.length - 1; i >= 0 && batch.length < MAX_BATCH; i -= 1) {
      const row = all[i];
      if (!isShown(row) || resultOf(row) !== undefined) continue;
      if (!batch.length) {
        source = row.source;
        target = targetOf(row);
      } else if (row.source !== source || targetOf(row) !== target) {
        continue;
      }
      const length = Math.min(row.text.length, MAX_CHARS);
      if (batch.length && chars + length > MAX_CHARS) break;
      chars += length;
      batch.push(row);
    }
    return { batch, source, target };
  }

  async function request() {
    if (busy || broken || timer || recordingId === null) return;
    const { batch, source, target } = nextBatch();
    if (!batch.length) return;
    busy = true;
    const texts = batch.map((row) => row.text);
    try {
      const data = await send(recordingId, { source, target, texts: texts.map((text) => text.slice(0, MAX_CHARS)) });
      if (!Array.isArray(data.texts) || data.texts.length !== batch.length) throw new Error('번역 응답이 올바르지 않음');
      failures = 0;
      texts.forEach((text, i) => results.set(`${target}\n${text}`, data.texts[i]));
      while (results.size > MAX_RESULTS) results.delete(results.keys().next().value);
      keepScroll(() => batch.forEach((row, i) => {
        // 기다리는 사이 문장이 더 길어졌으면 방금 온 번역을 먼저 보여준다
        if (row.text !== texts[i] && targetOf(row) === target) row.last = { target, text: data.texts[i] };
        paint(row);
      }));
    } catch (e) {
      if (e && [400, 401, 404, 501].includes(e.status)) {
        broken = `번역할 수 없음: ${e.message}`;
        for (const row of rows.concat(live)) paint(row);
      } else {
        failures += 1;
        timer = setTimeout(() => {
          timer = 0;
          request();
        }, Math.min(MAX_RETRY_MS, 1000 * 2 ** failures));
      }
    } finally {
      busy = false;
      if (!timer) request();
    }
  }

  let keepScroll = (change) => change();

  function onRowClick(row) {
    const selection = window.getSelection();
    if (selection && !selection.isCollapsed) return; // 글자를 고르는 중
    if (!row.source) return;
    if (targetOf(row) === null) {
      toast(`${NAMES[row.source]}는 '번역 안 함'으로 되어 있습니다. '언어'에서 바꿀 수 있습니다`);
      return;
    }
    row.shown = !isShown(row);
    broken = '';
    keepScroll(() => paint(row));
    request();
  }

  function createRow(text) {
    const original = h('p', { text });
    const translation = h('p', { class: 'live-translation', hidden: true });
    const element = h('div', { class: 'live-line', title: '누르면 이 문장만 번역' }, original, translation);
    const row = { text, source: languageOf(text), shown: null, last: null, original, translation, element };
    element.addEventListener('click', () => onRowClick(row));
    return row;
  }

  updateButton();
  return {
    button,
    languages,
    settings,
    // change(): 줄 높이를 바꾸는 일. 맨 아래를 보고 있었으면 계속 맨 아래를 보여준다.
    onLayout(wrapper) {
      keepScroll = wrapper;
    },
    reset(id) {
      rows = [];
      live = [];
      results.clear();
      recordingId = id;
      broken = '';
      failures = 0;
      clearTimeout(timer);
      timer = 0;
    },
    // 확정된 자막 한 줄 → 문장마다 나눈 화면 요소들
    line(text) {
      const added = sentencesOf(text).map((sentence) => {
        const row = createRow(sentence);
        const before = live.find((item) => item.text === sentence);
        if (before) row.shown = before.shown;
        rows.push(row);
        paint(row);
        return row.element;
      });
      request();
      return added;
    },
    // 아직 말하는 중인 글자. 앞 문장은 그대로 두고 바뀐 문장만 고친다
    partial(container, text) {
      const sentences = sentencesOf(text);
      while (live.length > sentences.length) live.pop().element.remove();
      sentences.forEach((sentence, i) => {
        let row = live[i];
        if (!row) {
          row = createRow(sentence);
          live.push(row);
          container.append(row.element);
        } else if (row.text !== sentence) {
          if (!sentence.startsWith(row.text.slice(0, 4))) {
            row.last = null; // 다른 문장이 이 자리로 온 경우
            row.shown = null;
          }
          row.text = sentence;
          row.source = languageOf(sentence);
          row.original.textContent = sentence;
        }
        paint(row);
      });
      request();
    },
    copyText() {
      return rows.concat(live).map((row) => {
        const done = isShown(row) ? resultOf(row) : undefined;
        return done ? `${row.text}\n→ ${done}` : row.text;
      });
    },
  };
}
