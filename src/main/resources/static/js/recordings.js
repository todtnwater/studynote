// 녹음 목록(페이지 하단 섹션, 전체 목록)과 녹음 상세 화면
import {
  get, patch, post, del, h, setChildren, toast, formatDateTime, isDarkMode, handleContentLinks, setDocTitle,
  icon, iconButton, openMenu, setTopbar, breadcrumbs, fillBreadcrumbs,
} from './api.js';
import { openRecorderDialog, getActiveRecordingId, stopRecording, fetchInterrupted, resumeRecording } from './recorder.js';
// >>> v2
import { watchLiveText } from './live-transcript.js';
// <<< v2
import { flattenTree, getNode } from './tree.js';

const POLL_MS = 10000;

export const STATUS_LABEL = {
  RECORDING: '녹음 중',
  ENDED: '받아쓰기 중',
  SUMMARIZING: '요약 중',
  DONE: '완료',
  FAILED: '실패',
};

const MODE_LABEL = { MIC: '마이크', ZOOM: '화면 소리 + 마이크' };
const LANGUAGE_LABEL = { ko: '한국어', ja: '日本語', en: 'English' };
const IN_PROGRESS = new Set(['RECORDING', 'ENDED', 'SUMMARIZING']);

export function isInProgress(status) {
  return IN_PROGRESS.has(status);
}

export function statusBadge(status) {
  const cls = typeof status === 'string' ? status.toLowerCase() : 'unknown';
  return h('span', { class: `pill status-${cls}`, text: STATUS_LABEL[status] || String(status || '') });
}

function progressText(r) {
  const total = r.expectedChunks ?? r.chunkTotal ?? 0;
  let text = `받아쓰기 ${r.chunkDone ?? 0}/${total}`;
  if (r.chunkFailed) text += `, 실패 ${r.chunkFailed}`;
  return text;
}

function dateText(iso) {
  return formatDateTime(iso);
}

function progressBar(r) {
  const total = r.expectedChunks ?? r.chunkTotal ?? 0;
  const done = (r.chunkDone ?? 0) + (r.chunkFailed ?? 0);
  const pct = total > 0 ? Math.min(100, Math.round((done / total) * 100)) : 0;
  return h('div', { class: 'progress', role: 'progressbar', 'aria-valuemin': '0', 'aria-valuemax': '100', 'aria-valuenow': String(pct) },
    h('div', { class: 'progress-fill', style: { width: `${pct}%` } }));
}

function createViewer(el, markdown) {
  const options = {
    el,
    viewer: true,
    initialValue: markdown || '',
    usageStatistics: false,
  };
  if (isDarkMode()) options.theme = 'dark';
  const viewer = toastui.Editor.factory(options);
  handleContentLinks(el);
  return viewer;
}

function statusMessage(r) {
  switch (r.status) {
    case 'RECORDING': return '녹음이 끝나면 받아쓰기와 요약이 자동으로 만들어집니다.';
    case 'ENDED': return `받아쓰는 중입니다 (${progressText(r)}). 끝나면 요약이 만들어집니다.`;
    case 'SUMMARIZING': return '받아쓰기가 끝나 요약을 만드는 중입니다.';
    case 'FAILED': return '처리에 실패했습니다.';
    default: return '요약이 없습니다.';
  }
}

// 요약(뷰어) + 받아쓰기(접힌 상태) 블록. destroy()로 뷰어 정리
function buildContent(detail, transcriptOpen) {
  const viewers = [];
  const root = h('div', { class: 'rec-content' });

  if (detail.status === 'FAILED' && detail.error) {
    root.appendChild(h('div', { class: 'alert alert-error', text: `오류: ${detail.error}` }));
  }

  const summaryBox = h('section', { class: 'rec-summary' }, h('h3', { class: 'section-label', text: '요약' }));
  if (detail.summary) {
    const viewerHost = h('div', { class: 'viewer-host rec-summary-body' });
    summaryBox.appendChild(viewerHost);
    try {
      viewers.push(createViewer(viewerHost, detail.summary));
    } catch (e) {
      console.error(e);
      viewerHost.appendChild(h('pre', { class: 'transcript', text: detail.summary }));
    }
  } else {
    summaryBox.appendChild(h('p', { class: 'hint', text: statusMessage(detail) }));
  }
  root.appendChild(summaryBox);

  const details = h('details', { class: 'rec-transcript', open: !!transcriptOpen },
    h('summary', { text: '받아쓰기 전문' }),
    h('pre', { class: 'transcript', text: detail.transcript ? detail.transcript : '(아직 받아쓰기 결과가 없습니다)' }));
  root.appendChild(details);

  return {
    el: root,
    isTranscriptOpen: () => details.open,
    destroy: () => {
      for (const v of viewers) {
        try {
          v.destroy();
        } catch {
          // 이미 정리됨
        }
      }
    },
  };
}

// ---------- 페이지 하단 녹음 섹션 ----------

export function mountRecordingsSection(container, pageId, getPageTitle) {
  let disposed = false;
  let pollTimer = null;
  const items = new Map();

  const list = h('div', { class: 'rec-list' });
  const empty = h('p', { class: 'hint', text: '이 페이지에 연결된 녹음이 없습니다.', hidden: true });
  const startBtn = h('button', {
    type: 'button',
    class: 'btn btn-small btn-record',
    onclick: () => openRecorderDialog({ pageId, pageTitle: getPageTitle ? getPageTitle() : '' }),
  }, h('span', { class: 'rec-dot', 'aria-hidden': 'true' }), '녹음 시작');

  const section = h('section', { class: 'block-section recordings-section' },
    h('div', { class: 'section-head' }, h('h2', { class: 'section-label', text: '녹음' }), startBtn),
    empty,
    list);
  container.appendChild(section);

  function createItem(r) {
    const item = { data: r, expanded: false, content: null, transcriptOpen: false, loadingBody: false };
    const titleEl = h('span', { class: 'rec-item-title' });
    const badgeHost = h('span', { class: 'rec-item-badge' });
    const progressEl = h('span', { class: 'rec-item-progress' });
    const metaEl = h('span', { class: 'rec-item-date' });
    const chevron = h('span', { class: 'rec-chevron', 'aria-hidden': 'true' }, icon('chevron-right'));
    const head = h('button', { type: 'button', class: 'rec-item-head', 'aria-expanded': 'false' }, chevron, badgeHost, titleEl, progressEl, metaEl);
    const detailLink = h('a', { class: 'rec-item-link', href: `#/recordings/${r.id}`, text: '열기', title: '녹음 상세 보기' });
    const body = h('div', { class: 'rec-item-body', hidden: true });
    const el = h('div', { class: 'rec-item' }, h('div', { class: 'rec-item-row' }, head, detailLink), body);

    item.el = el;
    item.update = (data) => {
      const prevStatus = item.data.status;
      const prevDone = item.data.chunkDone;
      item.data = data;
      titleEl.textContent = data.title || '제목 없는 녹음';
      badgeHost.replaceChildren(statusBadge(data.status));
      metaEl.textContent = dateText(data.startedAt);
      progressEl.textContent = isInProgress(data.status) && (data.status !== 'RECORDING' || (data.chunkTotal ?? 0) > 0)
        ? progressText(data) : '';
      if (item.expanded && (prevStatus !== data.status || (isInProgress(data.status) && prevDone !== data.chunkDone))) {
        loadBody();
      }
    };
    const loadBody = async () => {
      if (item.loadingBody) return;
      item.loadingBody = true;
      try {
        const detail = await get(`/api/recordings/${item.data.id}`);
        if (disposed || !item.expanded) return;
        if (item.content) {
          item.transcriptOpen = item.content.isTranscriptOpen();
          item.content.destroy();
        }
        item.content = buildContent(detail, item.transcriptOpen);
        body.replaceChildren(item.content.el);
      } catch (e) {
        if (!disposed) body.replaceChildren(h('div', { class: 'alert alert-error', text: e.message }));
      } finally {
        item.loadingBody = false;
      }
    };
    head.addEventListener('click', () => {
      item.expanded = !item.expanded;
      head.setAttribute('aria-expanded', String(item.expanded));
      el.classList.toggle('open', item.expanded);
      body.hidden = !item.expanded;
      if (item.expanded) {
        body.replaceChildren(h('p', { class: 'hint', text: '불러오는 중…' }));
        loadBody();
      } else if (item.content) {
        item.transcriptOpen = item.content.isTranscriptOpen();
        item.content.destroy();
        item.content = null;
        body.replaceChildren();
      }
    });
    item.destroy = () => {
      if (item.content) item.content.destroy();
    };
    item.update(r);
    return item;
  }

  async function load() {
    if (disposed) return;
    clearTimeout(pollTimer);
    pollTimer = null;
    let data;
    try {
      data = await get(`/api/recordings?pageId=${encodeURIComponent(pageId)}`);
    } catch (e) {
      if (disposed) return;
      if (!items.size) list.replaceChildren(h('div', { class: 'alert alert-error', text: e.message }));
      schedule(true);
      return;
    }
    if (disposed) return;
    const arr = Array.isArray(data) ? data : [];
    const seen = new Set();
    const ordered = [];
    for (const r of arr) {
      seen.add(r.id);
      let item = items.get(r.id);
      if (item) item.update(r);
      else {
        item = createItem(r);
        items.set(r.id, item);
      }
      ordered.push(item.el);
    }
    for (const [id, item] of items) {
      if (!seen.has(id)) {
        item.destroy();
        items.delete(id);
      }
    }
    setChildren(list, ordered);
    empty.hidden = arr.length > 0;
    schedule(arr.some((r) => isInProgress(r.status)));
  }

  function schedule(needed) {
    if (disposed || !needed) return;
    pollTimer = setTimeout(load, POLL_MS);
  }

  const onRecorderEvent = (e) => {
    const d = e.detail || {};
    if (d.pageId === pageId || items.has(d.id)) load();
  };
  window.addEventListener('studynote:recording-started', onRecorderEvent);
  window.addEventListener('studynote:recording-stopped', onRecorderEvent);
  window.addEventListener('studynote:recording-ended', onRecorderEvent);

  list.appendChild(h('p', { class: 'hint', text: '불러오는 중…' }));
  load();

  return {
    cleanup() {
      disposed = true;
      clearTimeout(pollTimer);
      window.removeEventListener('studynote:recording-started', onRecorderEvent);
      window.removeEventListener('studynote:recording-stopped', onRecorderEvent);
      window.removeEventListener('studynote:recording-ended', onRecorderEvent);
      for (const item of items.values()) item.destroy();
      items.clear();
    },
  };
}

// ---------- 공유받은 페이지의 녹음 (팀원용, 읽기 전용) ----------
// /api/recordings 는 관리자 전용이라 팀 API로 요약·받아쓰기만 읽는다. 녹음 시작·삭제·재요약은 없다.

export function mountSharedRecordingsSection(container, pageId) {
  let disposed = false;
  let pollTimer = null;
  const items = new Map();
  const list = h('div', { class: 'rec-list' });
  const section = h('section', { class: 'block-section recordings-section', hidden: true },
    h('div', { class: 'section-head' }, h('h2', { class: 'section-label', text: '녹음' })),
    list);
  container.appendChild(section);

  function createItem(r) {
    const item = { data: r, expanded: false, content: null, transcriptOpen: false, loading: false };
    const titleEl = h('span', { class: 'rec-item-title' });
    const badgeHost = h('span', { class: 'rec-item-badge' });
    const progressEl = h('span', { class: 'rec-item-progress' });
    const metaEl = h('span', { class: 'rec-item-date' });
    const head = h('button', { type: 'button', class: 'rec-item-head', 'aria-expanded': 'false' },
      h('span', { class: 'rec-chevron', 'aria-hidden': 'true' }, icon('chevron-right')), badgeHost, titleEl, progressEl, metaEl);
    const body = h('div', { class: 'rec-item-body', hidden: true });
    const el = h('div', { class: 'rec-item' }, h('div', { class: 'rec-item-row' }, head), body);
    item.el = el;

    const loadBody = async () => {
      if (item.loading) return;
      item.loading = true;
      try {
        const detail = await get(`/api/team/recordings/${item.data.id}`);
        if (disposed || !item.expanded) return;
        if (item.content) {
          item.transcriptOpen = item.content.isTranscriptOpen();
          item.content.destroy();
        }
        item.content = buildContent(detail, item.transcriptOpen);
        body.replaceChildren(item.content.el);
      } catch (e) {
        if (!disposed) body.replaceChildren(h('div', { class: 'alert alert-error', text: e.message }));
      } finally {
        item.loading = false;
      }
    };
    item.update = (data) => {
      const prevStatus = item.data.status;
      item.data = data;
      titleEl.textContent = data.title || '제목 없는 녹음';
      badgeHost.replaceChildren(statusBadge(data.status));
      metaEl.textContent = dateText(data.startedAt);
      progressEl.textContent = isInProgress(data.status) && (data.chunkTotal ?? 0) > 0 ? progressText(data) : '';
      if (item.expanded && prevStatus !== data.status) loadBody();
    };
    head.addEventListener('click', () => {
      item.expanded = !item.expanded;
      head.setAttribute('aria-expanded', String(item.expanded));
      el.classList.toggle('open', item.expanded);
      body.hidden = !item.expanded;
      if (item.expanded) {
        body.replaceChildren(h('p', { class: 'hint', text: '불러오는 중…' }));
        loadBody();
      } else if (item.content) {
        item.transcriptOpen = item.content.isTranscriptOpen();
        item.content.destroy();
        item.content = null;
        body.replaceChildren();
      }
    });
    item.destroy = () => {
      if (item.content) item.content.destroy();
    };
    item.update(r);
    return item;
  }

  async function load() {
    if (disposed) return;
    clearTimeout(pollTimer);
    pollTimer = null;
    let arr;
    try {
      const data = await get(`/api/team/pages/${encodeURIComponent(pageId)}/recordings`);
      arr = Array.isArray(data) ? data : [];
    } catch {
      if (!disposed && items.size) pollTimer = setTimeout(load, POLL_MS);
      return;
    }
    if (disposed) return;
    const seen = new Set();
    const ordered = [];
    for (const r of arr) {
      seen.add(r.id);
      let item = items.get(r.id);
      if (item) item.update(r);
      else {
        item = createItem(r);
        items.set(r.id, item);
      }
      ordered.push(item.el);
    }
    for (const [rid, item] of items) {
      if (!seen.has(rid)) {
        item.destroy();
        items.delete(rid);
      }
    }
    setChildren(list, ordered);
    // 녹음이 없으면 섹션을 아예 숨긴다 (팀원은 녹음을 만들 수 없으므로 빈 안내가 필요 없음)
    section.hidden = arr.length === 0;
    if (arr.some((r) => isInProgress(r.status))) pollTimer = setTimeout(load, POLL_MS);
  }

  load();

  return {
    cleanup() {
      disposed = true;
      clearTimeout(pollTimer);
      for (const item of items.values()) item.destroy();
      items.clear();
    },
  };
}

// ---------- 전체 녹음 목록 (#/recordings) ----------

export function renderRecordingList(root) {
  let disposed = false;
  let pollTimer = null;
  setDocTitle('모든 녹음');
  const newBtn = h('button', {
    type: 'button',
    class: 'btn btn-record',
    onclick: () => openRecorderDialog({}),
  }, h('span', { class: 'rec-dot', 'aria-hidden': 'true' }), h('span', { class: 'btn-label', text: '녹음 시작' }));
  setTopbar(breadcrumbs([{ label: '모든 녹음' }]), [newBtn]);

  const list = h('div', { class: 'row-list rec-table' }, h('p', { class: 'hint', text: '불러오는 중…' }));
  root.appendChild(h('div', { class: 'content list-view' },
    h('h1', { class: 'view-title', text: '모든 녹음' }),
    h('p', { class: 'lead', text: '녹음은 끝나면 받아쓰기와 요약이 자동으로 만들어집니다.' }),
    list));

  async function load() {
    clearTimeout(pollTimer);
    pollTimer = null;
    try {
      const data = await get('/api/recordings');
      if (disposed) return;
      const arr = Array.isArray(data) ? data : [];
      if (!arr.length) {
        list.replaceChildren(h('p', { class: 'hint', text: '아직 녹음이 없습니다.' }));
      } else {
        setChildren(list, arr.map((r) => {
          const page = r.pageId !== null && r.pageId !== undefined ? getNode(r.pageId) : null;
          return h('a', { class: 'row-link rec-row', href: `#/recordings/${r.id}` },
            h('span', { class: 'rec-row-status' }, statusBadge(r.status)),
            h('span', { class: 'rec-row-main' },
              h('span', { class: 'row-title', text: r.title || '제목 없는 녹음' }),
              page ? h('span', { class: 'rec-row-page' }, icon('page', 12), h('span', { text: page.title || '제목 없음' })) : null),
            h('span', { class: 'row-meta rec-row-progress', text: isInProgress(r.status) ? (r.status === 'RECORDING' && !(r.chunkTotal > 0) ? '' : progressText(r)) : (MODE_LABEL[r.mode] || r.mode || '') }),
            h('span', { class: 'row-meta rec-row-date', text: dateText(r.startedAt) }));
        }));
      }
      if (arr.some((r) => isInProgress(r.status))) pollTimer = setTimeout(load, POLL_MS);
    } catch (e) {
      if (disposed) return;
      list.replaceChildren(h('div', { class: 'alert alert-error', text: e.message }));
      pollTimer = setTimeout(load, POLL_MS);
    }
  }

  const onRecorderEvent = () => load();
  window.addEventListener('studynote:recording-started', onRecorderEvent);
  window.addEventListener('studynote:recording-ended', onRecorderEvent);
  load();

  return {
    cleanup() {
      disposed = true;
      clearTimeout(pollTimer);
      window.removeEventListener('studynote:recording-started', onRecorderEvent);
      window.removeEventListener('studynote:recording-ended', onRecorderEvent);
    },
  };
}

// ---------- 녹음 상세 (#/recordings/{id}) ----------

export function renderRecordingDetail(id, root) {
  let disposed = false;
  let pollTimer = null;
  let data = null;
  let content = null;
  let lastContentKey = '';

  const wrap = h('article', { class: 'content rec-detail' }, h('p', { class: 'loading', text: '불러오는 중…' }));
  root.appendChild(wrap);

  const crumbs = breadcrumbs([{ label: '모든 녹음', href: '#/recordings' }, { label: '녹음' }]);
  const titleInput = h('input', { type: 'text', class: 'page-title page-title-input rec-title-input', maxlength: '200', 'aria-label': '녹음 제목', placeholder: '제목 없는 녹음' });
  const titleStatus = h('span', { class: 'save-status' });
  const propsEl = h('dl', { class: 'props' });
  const progressHost = h('div', {});
  const localBox = h('div', { class: 'alert alert-info rec-local', hidden: true });
  const pageSelect = h('select', { class: 'input prop-select', 'aria-label': '연결 페이지' });
  const moreBtn = iconButton('more', '녹음 메뉴', { 'aria-haspopup': 'menu', 'aria-expanded': 'false' });
  const contentHost = h('div', {});
  setTopbar(crumbs, [titleStatus, moreBtn]);

  function buildPageOptions(selectedId) {
    const opts = [h('option', { value: '-1', text: '연결 안 함', selected: selectedId === null || selectedId === undefined })];
    let found = selectedId === null || selectedId === undefined;
    for (const { node, depth } of flattenTree()) {
      if (node.id === selectedId) found = true;
      opts.push(h('option', {
        value: String(node.id),
        text: `${'　'.repeat(depth)}${node.title || '제목 없음'}`,
        selected: node.id === selectedId,
      }));
    }
    if (!found) opts.push(h('option', { value: String(selectedId), text: `(페이지 #${selectedId})`, selected: true }));
    setChildren(pageSelect, opts);
  }

  function renderCrumbs() {
    const items = [{ label: '모든 녹음', href: '#/recordings' }];
    if (data.pageId !== null && data.pageId !== undefined) {
      const node = getNode(data.pageId);
      items.push({ label: node ? (node.title || '제목 없음') : '연결된 페이지', href: `#/pages/${data.pageId}` });
    }
    items.push({ label: data.title || '녹음' });
    fillBreadcrumbs(crumbs, items);
  }

  function prop(label, value) {
    return [h('dt', { text: label }), h('dd', {}, value)];
  }

  function renderMeta() {
    const statusValue = h('span', { class: 'prop-inline' }, statusBadge(data.status),
      data.status !== 'RECORDING' || (data.chunkTotal ?? 0) > 0 ? h('span', { class: 'prop-sub', text: progressText(data) }) : null);
    setChildren(propsEl, [
      prop('상태', statusValue),
      prop('방식', MODE_LABEL[data.mode] || data.mode || ''),
      prop('언어', data.language ? (LANGUAGE_LABEL[data.language] || data.language) : '자동 감지'),
      prop('시작', formatDateTime(data.startedAt)),
      data.endedAt ? prop('종료', formatDateTime(data.endedAt)) : null,
      data.status === 'RECORDING' && data.maxEndAt ? prop('최대', `${formatDateTime(data.maxEndAt)}까지`) : null,
      prop('연결 페이지', pageSelect),
    ]);
    setChildren(progressHost, isInProgress(data.status) && data.status !== 'RECORDING' ? progressBar(data) : null);

    const local = getActiveRecordingId() === data.id;
    const orphan = !local && data.status === 'RECORDING';
    localBox.hidden = !local && !orphan;
    if (orphan) {
      localBox.replaceChildren(
        h('span', { text: '이 브라우저에서 녹음하고 있지 않습니다. 녹음하던 탭을 새로고침했거나 닫았다면 여기서 이어서 녹음하거나 끝낼 수 있습니다.' }),
        h('span', { class: 'rec-local-actions' },
          h('button', {
            type: 'button',
            class: 'btn btn-small btn-primary',
            text: '이어서 녹음',
            onclick: resumeHere,
          }),
          h('button', {
            type: 'button',
            class: 'btn btn-small btn-danger',
            text: '끝내고 요약 만들기',
            onclick: forceEnd,
          })));
    } else if (local) {
      localBox.replaceChildren(h('span', { text: '이 브라우저에서 지금 녹음 중입니다.' }),
        h('button', {
          type: 'button',
          class: 'btn btn-small btn-danger',
          text: '녹음 종료',
          onclick: () => {
            if (window.confirm('녹음을 종료할까요?')) stopRecording();
          },
        }));
    }
  }

  function renderContent(force) {
    const key = `${data.status}|${data.summary ? data.summary.length : 0}|${data.transcript ? data.transcript.length : 0}|${data.error || ''}|${data.chunkDone}`;
    if (!force && key === lastContentKey) return;
    lastContentKey = key;
    let open = false;
    if (content) {
      open = content.isTranscriptOpen();
      content.destroy();
    }
    content = buildContent(data, open);
    contentHost.replaceChildren(content.el);
  }

  function renderAll() {
    setDocTitle(data.title || '녹음');
    if (document.activeElement !== titleInput) titleInput.value = data.title || '';
    if (document.activeElement !== pageSelect) buildPageOptions(data.pageId ?? null);
    renderCrumbs();
    renderMeta();
    renderContent(false);
  }

  async function saveTitle() {
    const value = titleInput.value.trim();
    if (!data || value === (data.title || '')) return;
    if (!value) {
      titleInput.value = data.title || '';
      return;
    }
    titleStatus.textContent = '저장 중…';
    try {
      data = await patch(`/api/recordings/${id}`, { title: value });
      titleStatus.textContent = '저장됨';
      if (!disposed) renderAll();
    } catch (e) {
      titleStatus.textContent = '저장 실패';
      toast(e.message, 'error');
    }
  }

  titleInput.addEventListener('keydown', (e) => {
    if (e.key === 'Enter' && !e.isComposing) {
      e.preventDefault();
      titleInput.blur();
    }
  });
  titleInput.addEventListener('blur', saveTitle);

  pageSelect.addEventListener('change', async () => {
    const value = Number(pageSelect.value);
    try {
      data = await patch(`/api/recordings/${id}`, { pageId: value });
      toast(value === -1 ? '페이지 연결을 해제했습니다' : '페이지에 연결했습니다');
      if (!disposed) renderAll();
    } catch (e) {
      toast(e.message, 'error');
      buildPageOptions(data.pageId ?? null);
    }
  });

  async function resumeHere(ev) {
    const btn = ev && ev.currentTarget;
    if (btn) btn.disabled = true;
    try {
      const info = (await fetchInterrupted()).find((r) => r.id === data.id);
      if (!info) {
        toast('이 녹음은 이어서 녹음할 수 없는 상태입니다', 'error');
        load();
        return;
      }
      await resumeRecording(info);
      toast('같은 녹음에 이어서 녹음합니다');
      if (!disposed) renderAll();
    } catch (e) {
      toast(e.message || String(e), 'error');
    } finally {
      if (btn) btn.disabled = false;
    }
  }

  async function forceEnd() {
    const msg = '서버에 올라온 조각까지만으로 녹음을 끝내고 받아쓰기·요약을 시작할까요?\n'
      + '다른 탭이나 다른 컴퓨터에서 아직 녹음 중이라면, 그쪽에서 이후에 올라오는 조각은 버려집니다.';
    if (!window.confirm(msg)) return;
    try {
      data = await post(`/api/recordings/${id}/end`, {});
      toast('녹음을 끝냈습니다. 받아쓰기가 끝나면 요약이 시작됩니다.');
      if (data && !disposed) renderAll();
      load();
    } catch (e) {
      toast(e.message, 'error');
    }
  }

  async function retrySummary() {
    try {
      data = await post(`/api/recordings/${id}/retry-summary`);
      toast('요약을 다시 만들도록 요청했습니다');
      if (data && !disposed) {
        renderAll();
      }
      load();
    } catch (e) {
      toast(e.message, 'error');
    }
  }

  async function deleteRecording() {
    if (getActiveRecordingId() === id) {
      toast('녹음 중인 녹음은 먼저 종료하세요', 'error');
      return;
    }
    if (!window.confirm(`"${data.title || '이 녹음'}"을(를) 삭제할까요? 받아쓰기와 요약도 함께 삭제됩니다.`)) return;
    try {
      const pageId = data.pageId;
      await del(`/api/recordings/${id}`);
      toast('녹음을 삭제했습니다');
      location.hash = pageId !== null && pageId !== undefined ? `#/pages/${pageId}` : '#/recordings';
    } catch (e) {
      toast(e.message, 'error');
    }
  }

  moreBtn.addEventListener('click', () => {
    if (!data) return;
    const local = getActiveRecordingId() === data.id;
    openMenu(moreBtn, [
      { label: '요약 다시 만들기', icon: 'retry', disabled: !(data.status === 'DONE' || data.status === 'FAILED'), onClick: retrySummary },
      data.pageId !== null && data.pageId !== undefined
        ? { label: '연결된 페이지 열기', icon: 'page', onClick: () => { location.hash = `#/pages/${data.pageId}`; } }
        : null,
      { separator: true },
      { label: '삭제', icon: 'trash', danger: true, disabled: local, onClick: deleteRecording },
    ], { align: 'right' });
  });

  async function load() {
    clearTimeout(pollTimer);
    pollTimer = null;
    try {
      const fresh = await get(`/api/recordings/${id}`);
      if (disposed) return;
      const first = data === null;
      data = fresh;
      if (first) {
        wrap.replaceChildren(
          h('header', { class: 'page-head' }, h('div', { class: 'page-kicker' }, icon('wave'), h('span', { text: '녹음' })), titleInput),
          propsEl,
          progressHost,
          localBox,
          contentHost);
      }
      renderAll();
      if (isInProgress(data.status)) pollTimer = setTimeout(load, POLL_MS);
    } catch (e) {
      if (disposed) return;
      if (data === null) {
        wrap.replaceChildren(
          h('h1', { class: 'view-title', text: e.status === 404 ? '녹음을 찾을 수 없습니다' : '녹음을 열 수 없습니다' }),
          h('p', { class: 'lead' }, e.status === 404 ? '' : e.message, ' ', h('a', { href: '#/recordings', text: '모든 녹음 보기' })));
      } else {
        pollTimer = setTimeout(load, POLL_MS);
      }
    }
  }

  // >>> v2
  const stopLiveText = watchLiveText(id, () => ({ data, content }));
  // <<< v2
  const onRecorderEvent = (e) => {
    if (e.detail && e.detail.id === id && data) {
      renderMeta();
      load();
    }
  };
  window.addEventListener('studynote:recording-stopped', onRecorderEvent);
  window.addEventListener('studynote:recording-ended', onRecorderEvent);
  load();

  return {
    async cleanup() {
      // >>> v2
      stopLiveText();
      // <<< v2
      disposed = true;
      clearTimeout(pollTimer);
      window.removeEventListener('studynote:recording-stopped', onRecorderEvent);
      window.removeEventListener('studynote:recording-ended', onRecorderEvent);
      if (content) content.destroy();
    },
  };
}
