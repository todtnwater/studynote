// 관리자 '작업 현황': 워커 상태, 대기열, 최근 받아쓰기·요약 작업. 5초마다 새로고침.
import { get, h, setDocTitle, setTopbar, breadcrumbs, formatDateTime } from './api.js';

const REFRESH_MS = 5000;

const TYPE_LABEL = { TRANSCRIBE: '받아쓰기', SUMMARIZE: '요약' };
const STATUS_LABEL = { PENDING: '대기', RUNNING: '처리 중', DONE: '완료', FAILED: '실패' };
const STATUS_CLASS = { PENDING: 'status-ended', RUNNING: 'status-summarizing', DONE: 'status-done', FAILED: 'status-failed' };

function duration(sec) {
  if (sec === null || sec === undefined) return '';
  if (sec < 60) return `${sec}초`;
  const m = Math.floor(sec / 60);
  const s = sec % 60;
  if (m < 60) return s ? `${m}분 ${s}초` : `${m}분`;
  return `${Math.floor(m / 60)}시간 ${m % 60}분`;
}

function ago(sec) {
  if (sec < 5) return '방금';
  if (sec < 60) return `${sec}초 전`;
  if (sec < 3600) return `${Math.floor(sec / 60)}분 전`;
  return `${Math.floor(sec / 3600)}시간 전`;
}

function stat(label, value, cls = '') {
  return h('div', { class: `job-stat ${cls}`.trim() },
    h('div', { class: 'job-stat-value', text: String(value) }),
    h('div', { class: 'job-stat-label', text: label }));
}

function workerCard(w) {
  const info = w.info || {};
  const lines = [];
  if (info.whisperModel || info.ollamaModel) {
    lines.push(`받아쓰기 ${info.whisperModel || '?'} · 요약 ${info.ollamaModel || '?'}`);
  }
  const gpu = [];
  if (info.gpuTempC !== null && info.gpuTempC !== undefined) gpu.push(`${info.gpuTempC}°C`);
  if (info.gpuMemUsedMb !== null && info.gpuMemUsedMb !== undefined && info.gpuMemTotalMb) {
    gpu.push(`VRAM ${(info.gpuMemUsedMb / 1024).toFixed(1)} / ${(info.gpuMemTotalMb / 1024).toFixed(1)}GB`);
  }
  if (info.gpuUtil !== null && info.gpuUtil !== undefined) gpu.push(`사용률 ${info.gpuUtil}%`);
  const hot = typeof info.gpuTempC === 'number' && info.gpuTempC >= 85;
  return h('div', { class: 'job-worker' },
    h('div', { class: 'job-worker-head' },
      h('span', { class: `job-dot ${w.online ? 'on' : 'off'}`, 'aria-hidden': 'true' }),
      h('strong', { text: w.workerId }),
      h('span', { class: 'muted small', text: w.online ? (w.currentJobId ? `작업 #${w.currentJobId} 처리 중` : '대기 중') : '연결 끊김' }),
      h('span', { class: 'muted small job-ago', text: `마지막 연락 ${ago(w.secondsAgo)}` })),
    lines.length ? h('div', { class: 'small', text: lines.join('') }) : null,
    gpu.length ? h('div', { class: `small ${hot ? 'job-hot' : 'muted'}`, text: `GPU ${gpu.join(' · ')}${hot ? ' · 뜨거움' : ''}` }) : null);
}

function jobRow(j) {
  const target = j.recordingId
    ? h('a', { href: `#/recordings/${j.recordingId}`, text: j.recordingTitle || `녹음 #${j.recordingId}` })
    : h('span', { class: 'muted', text: '(삭제된 녹음)' });
  const what = j.type === 'TRANSCRIBE' && j.chunkSeq !== null && j.chunkSeq !== undefined
    ? `${TYPE_LABEL[j.type]} · 조각 ${j.chunkSeq + 1}`
    : (TYPE_LABEL[j.type] || j.type);
  return [
    h('tr', {},
      h('td', { class: 'num muted', text: `#${j.id}` }),
      h('td', {}, h('div', {}, target), h('div', { class: 'muted small', text: what })),
      h('td', {}, h('span', { class: `pill ${STATUS_CLASS[j.status] || 'status-unknown'}`, text: STATUS_LABEL[j.status] || j.status })),
      h('td', { class: 'num', text: duration(j.runSeconds) }),
      h('td', { class: 'num hide-mobile muted', text: duration(j.waitSeconds) }),
      h('td', { class: 'num hide-mobile', text: j.attempts > 1 ? `${j.attempts}회` : '' }),
      h('td', { class: 'hide-mobile muted small', text: formatDateTime(j.createdAt) })),
    j.error && j.status !== 'DONE'
      ? h('tr', { class: 'job-error-row' }, h('td', {}), h('td', { colspan: '6' }, h('div', { class: 'job-error', text: j.error })))
      : null,
  ];
}

export function renderJobs(root) {
  let disposed = false;
  let timer = null;
  setDocTitle('작업 현황');
  setTopbar(breadcrumbs([{ label: '작업 현황' }]), null);

  const updated = h('span', { class: 'muted small' });
  const body = h('div', {}, h('p', { class: 'muted', text: '불러오는 중…' }));
  root.appendChild(h('div', { class: 'content jobs-view' },
    h('h1', { class: 'view-title', text: '작업 현황' }),
    h('p', { class: 'lead' }, '녹음 받아쓰기·요약을 처리하는 워커와 작업 상태입니다. 5초마다 새로고침됩니다. ', updated),
    body));

  async function load() {
    let st;
    try {
      st = await get('/api/admin/jobs/status');
    } catch (e) {
      if (disposed) return;
      body.replaceChildren(h('div', { class: 'alert alert-error', text: `불러오지 못했습니다: ${e.message}` }));
      schedule();
      return;
    }
    if (disposed) return;
    const c = st.counts || {};
    const workers = st.workers || [];
    body.replaceChildren(
      h('section', { class: 'block-section' },
        h('h2', { class: 'section-label', text: '워커' }),
        workers.length
          ? h('div', { class: 'job-workers' }, workers.map(workerCard))
          : h('p', { class: 'muted', text: '아직 연락한 워커가 없습니다. 오멘에서 워커가 돌고 있는지 확인하세요 (서버를 막 재시작했다면 몇 초 기다리면 나타납니다).' })),
      h('section', { class: 'block-section' },
        h('h2', { class: 'section-label', text: '대기열' }),
        h('div', { class: 'job-stats' },
          stat('대기', c.PENDING || 0, (c.PENDING || 0) > 0 ? 'warn' : ''),
          stat('처리 중', c.RUNNING || 0),
          stat('최근 24시간 완료', st.doneLast24h || 0),
          stat('최근 24시간 실패', st.failedLast24h || 0, (st.failedLast24h || 0) > 0 ? 'bad' : ''))),
      h('section', { class: 'block-section' },
        h('h2', { class: 'section-label', text: '최근 작업' }),
        (st.recent || []).length
          ? h('div', { class: 'table-scroll' }, h('table', { class: 'admin-table job-table' },
            h('thead', {}, h('tr', {},
              h('th', { text: '' }),
              h('th', { text: '대상' }),
              h('th', { text: '상태' }),
              h('th', { class: 'num', text: '처리 시간' }),
              h('th', { class: 'num hide-mobile', text: '대기 시간' }),
              h('th', { class: 'num hide-mobile', text: '시도' }),
              h('th', { class: 'hide-mobile', text: '등록' }))),
            h('tbody', {}, (st.recent || []).map(jobRow))))
          : h('p', { class: 'muted', text: '아직 작업이 없습니다.' })));
    updated.textContent = `마지막 확인 ${new Date().toLocaleTimeString('ko-KR')}`;
    schedule();
  }

  function schedule() {
    if (disposed) return;
    clearTimeout(timer);
    timer = setTimeout(() => {
      if (document.visibilityState === 'hidden') {
        schedule();
        return;
      }
      load();
    }, REFRESH_MS);
  }

  load();
  return {
    cleanup() {
      disposed = true;
      clearTimeout(timer);
    },
  };
}
