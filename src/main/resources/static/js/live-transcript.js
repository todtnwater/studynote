// 녹음 상세 화면의 "받아쓰기 전문"에 실시간 자막을 쌓아 보여준다. 정식 받아쓰기가 나오면 그만두고 정식본에 자리를 내준다.
import { get } from './api.js';

const TICK_MS = 1000;
const FETCH_EVERY = 3;
const WAITING = new Set(['RECORDING', 'ENDED', 'SUMMARIZING']);
const LABEL = '받아쓰기 전문 (실시간 자막, 끝나면 정식본으로 바뀜)';

// state(): { data, content } — 화면이 다시 그려지면 content가 바뀌므로 매번 새로 찾는다
export function watchLiveText(id, state) {
  const lines = [];
  let partial = '';
  let ticks = 0;
  let busy = false;
  let stopped = false;
  let opened = false;

  function paint() {
    const { data, content } = state();
    if (!data || !content || data.transcript || !WAITING.has(data.status)) return;
    if (!lines.length && !partial) return;
    const details = content.el.querySelector('.rec-transcript');
    const pre = details && details.querySelector('.transcript');
    const summary = details && details.querySelector('summary');
    if (!pre || !summary) return;
    if (!opened) {
      opened = true;
      details.open = true;
    }
    const text = lines.concat(partial || []).join('\n');
    if (pre.textContent === text) return;
    const selection = window.getSelection();
    if (selection && !selection.isCollapsed && pre.contains(selection.anchorNode)) return; // 글자를 고르는 중이면 건드리지 않는다
    const fresh = summary.textContent !== LABEL;
    const atBottom = fresh || pre.scrollHeight - pre.scrollTop - pre.clientHeight < 40;
    summary.textContent = LABEL;
    pre.textContent = text;
    if (atBottom) pre.scrollTop = pre.scrollHeight;
  }

  async function tick() {
    if (stopped) return;
    const { data } = state();
    const waiting = data && !data.transcript && WAITING.has(data.status);
    if (waiting && !busy && ticks % FETCH_EVERY === 0) {
      busy = true;
      try {
        const live = await get(`/api/recordings/${id}/live?from=${lines.length}`);
        if (live.from !== lines.length) lines.length = live.from; // 서버가 다시 켜져 처음부터 쌓이는 경우
        lines.push(...live.lines);
        partial = data.status === 'RECORDING' ? live.partial : '';
      } catch (e) {
        if (e.status === 501 || e.status === 404 || e.status === 401) stopped = true;
      } finally {
        busy = false;
      }
    }
    if (waiting) ticks += 1;
    else ticks = 0;
    if (!stopped) paint();
  }

  const timer = setInterval(tick, TICK_MS);
  return () => {
    stopped = true;
    clearInterval(timer);
  };
}
