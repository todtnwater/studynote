// Notion 내보내기(zip) 가져오기 대화상자
import * as apiModule from './api.js';

const POLL_MS = 2000;
const MAX_ZIP_BYTES = 1024 * 1024 * 1024;

function readMeta(name) {
  const m = document.querySelector(`meta[name="${name}"]`);
  return m ? m.getAttribute('content') : null;
}

function el(tag, props, ...children) {
  const node = document.createElement(tag);
  if (props) {
    for (const [key, value] of Object.entries(props)) {
      if (value === null || value === undefined || value === false) continue;
      if (key === 'class') node.className = value;
      else if (key === 'text') node.textContent = value;
      else if (key === 'hidden' || key === 'disabled' || key === 'checked') node[key] = !!value;
      else node.setAttribute(key, value === true ? '' : String(value));
    }
  }
  for (const child of children) {
    if (child === null || child === undefined || child === false) continue;
    node.appendChild(child instanceof Node ? child : document.createTextNode(String(child)));
  }
  return node;
}

// api 인자: api.js 모듈(이름 있는 내보내기) 또는 그 default/객체. get이 없으면 fetch로 대신함.
function makeGetter(api) {
  const source = api && (api.default || api);
  if (source && typeof source.get === 'function') return (url) => source.get(url);
  if (source && typeof source.api === 'function') return (url) => source.api('GET', url);
  if (typeof source === 'function') return (url) => source('GET', url);
  return async (url) => {
    const res = await fetch(url, { headers: { Accept: 'application/json' }, credentials: 'same-origin' });
    if (res.status === 401) {
      location.href = '/login';
      throw new Error('로그인이 필요합니다');
    }
    const data = await res.json().catch(() => null);
    if (!res.ok) {
      const err = new Error((data && data.error) || `요청에 실패했습니다 (${res.status})`);
      err.status = res.status;
      throw err;
    }
    return data;
  };
}

// 큰 파일 업로드 진행률을 보여 주려고 XMLHttpRequest 사용 (CSRF 헤더 포함)
function uploadZip(file, parentId, onProgress) {
  let xhr = null;
  const promise = new Promise((resolve, reject) => {
    xhr = new XMLHttpRequest();
    xhr.open('POST', '/api/import/notion');
    xhr.setRequestHeader('Accept', 'application/json');
    const token = readMeta('_csrf');
    const header = readMeta('_csrf_header');
    if (token && header) xhr.setRequestHeader(header, token);
    xhr.upload.addEventListener('progress', (e) => {
      if (e.lengthComputable) onProgress(e.loaded / e.total);
    });
    xhr.addEventListener('load', () => {
      let data = null;
      try {
        data = xhr.responseText ? JSON.parse(xhr.responseText) : null;
      } catch {
        data = null;
      }
      if (xhr.status === 401) {
        location.href = '/login';
        reject(new Error('로그인이 필요합니다'));
        return;
      }
      if (xhr.status >= 200 && xhr.status < 300 && data && data.importId) {
        resolve(data.importId);
        return;
      }
      const message = data && typeof data.error === 'string' && data.error
        ? data.error
        : `업로드에 실패했습니다 (${xhr.status})`;
      reject(new Error(message));
    });
    xhr.addEventListener('error', () => reject(new Error('서버에 연결할 수 없습니다')));
    xhr.addEventListener('abort', () => {
      const err = new Error('업로드를 취소했습니다');
      err.name = 'AbortError';
      reject(err);
    });
    const form = new FormData();
    form.append('file', file);
    if (parentId !== null && parentId !== undefined) form.append('parentId', String(parentId));
    xhr.send(form);
  });
  return { promise, abort: () => xhr && xhr.abort() };
}

function notify(message, kind) {
  if (typeof apiModule.toast === 'function') apiModule.toast(message, kind);
}

export function openNotionImportDialog({ api = apiModule, parentId = null, onDone } = {}) {
  const getJson = makeGetter(api);
  const hasParent = parentId !== null && parentId !== undefined && parentId !== '';

  const fileInput = el('input', { type: 'file', accept: '.zip,application/zip', id: 'notion-import-file' });
  const radioName = `notion-import-target-${Date.now()}`;
  const topRadio = el('input', { type: 'radio', name: radioName, value: 'top', checked: true });
  const hereRadio = el('input', { type: 'radio', name: radioName, value: 'here', disabled: !hasParent });

  const errorBox = el('div', { class: 'alert alert-error', role: 'alert', hidden: true });
  const statusLine = el('p', { class: 'hint', 'aria-live': 'polite' });
  const progress = el('progress', { max: '100', hidden: true });
  const counts = el('p', { hidden: true });
  const warnTitle = el('p', { class: 'muted', hidden: true });
  const warnList = el('ul', { class: 'muted', hidden: true });
  const bgNote = el('p', { class: 'muted', hidden: true, text: '이 창을 닫아도 서버에서 가져오기가 계속 진행됩니다.' });

  const startBtn = el('button', { type: 'button', class: 'btn btn-primary', text: '가져오기' });
  const closeBtn = el('button', { type: 'button', class: 'btn', text: '닫기' });

  const body = el('div', { class: 'modal-body' },
    el('p', { class: 'hint', text: 'Notion에서 내보내기 → 형식 "Markdown & CSV", "하위 페이지 포함"과 "하위 페이지용 폴더 만들기"를 켜고 받은 .zip 파일을 고르세요. (최대 1GB)' }),
    el('label', { class: 'file-drop', for: 'notion-import-file' },
      el('span', { class: 'file-drop-title', text: 'zip 파일 고르기' }),
      fileInput),
    el('div', { class: 'radio-group', role: 'radiogroup', 'aria-label': '가져올 위치' },
      el('label', { class: 'choice' }, topRadio, el('span', { class: 'choice-text' }, el('span', { class: 'choice-title', text: '최상위에 가져오기' }))),
      el('label', { class: 'choice' }, hereRadio, el('span', { class: 'choice-text' },
        el('span', { class: 'choice-title', text: '현재 페이지 아래에 가져오기' }),
        hasParent ? null : el('span', { class: 'choice-desc', text: '열린 페이지 없음' })))),
    errorBox,
    statusLine,
    progress,
    counts,
    bgNote,
    warnTitle,
    warnList);

  const dialog = el('dialog', { class: 'modal' },
    el('div', { class: 'modal-inner' },
      el('h2', { class: 'modal-title', text: '노션 가져오기' }),
      body,
      el('div', { class: 'modal-actions' }, closeBtn, startBtn)));

  let phase = 'idle'; // idle | uploading | running | done | failed
  let upload = null;
  let pollTimer = null;
  let importId = null;
  let dialogOpen = true;
  let doneCalled = false;

  function showError(message) {
    errorBox.textContent = message;
    errorBox.hidden = false;
  }

  function clearError() {
    errorBox.textContent = '';
    errorBox.hidden = true;
  }

  function setInputsDisabled(disabled) {
    fileInput.disabled = disabled;
    topRadio.disabled = disabled;
    hereRadio.disabled = disabled || !hasParent;
    startBtn.disabled = disabled;
  }

  function render(s) {
    counts.hidden = false;
    counts.textContent = `만든 페이지 ${s.pagesCreated}개, 저장한 파일 ${s.filesStored}개`;
    const warnings = Array.isArray(s.warnings) ? s.warnings : [];
    warnList.replaceChildren(...warnings.map((w) => el('li', { text: String(w) })));
    warnTitle.hidden = warnings.length === 0;
    warnList.hidden = warnings.length === 0;
    warnTitle.textContent = `경고 ${warnings.length}건`;
  }

  function finish(s) {
    stopPolling();
    progress.hidden = true;
    bgNote.hidden = true;
    if (s.status === 'DONE') {
      phase = 'done';
      statusLine.textContent = '가져오기를 마쳤습니다.';
      const roots = Array.isArray(s.rootPageIds) ? s.rootPageIds : [];
      if (!dialogOpen) notify(`Notion 가져오기 완료: 페이지 ${s.pagesCreated}개`, 'success');
      if (!doneCalled && typeof onDone === 'function') {
        doneCalled = true;
        try {
          onDone(roots);
        } catch (e) {
          console.error(e);
        }
      }
    } else {
      phase = 'failed';
      statusLine.textContent = '가져오기에 실패했습니다.';
      showError(s.error || '가져오기에 실패했습니다');
      if (!dialogOpen) notify(`Notion 가져오기 실패: ${s.error || ''}`, 'error');
      setInputsDisabled(false);
    }
  }

  function stopPolling() {
    if (pollTimer) {
      clearTimeout(pollTimer);
      pollTimer = null;
    }
  }

  async function poll() {
    pollTimer = null;
    try {
      const s = await getJson(`/api/import/${encodeURIComponent(importId)}`);
      if (!s) throw new Error('상태를 읽을 수 없습니다');
      if (dialogOpen) render(s);
      if (s.status === 'RUNNING') {
        if (dialogOpen) {
          statusLine.textContent = '가져오는 중… (페이지가 많으면 몇 분 걸릴 수 있습니다)';
          clearError();
        }
        pollTimer = setTimeout(poll, POLL_MS);
        return;
      }
      if (!dialogOpen) render(s);
      finish(s);
    } catch (e) {
      if (e && (e.status === 404 || e.status === 401)) {
        phase = 'failed';
        if (dialogOpen) showError(e.message || '가져오기 작업을 찾을 수 없습니다');
        return;
      }
      if (dialogOpen) showError(`상태 확인 실패, 다시 시도합니다: ${e && e.message ? e.message : e}`);
      pollTimer = setTimeout(poll, POLL_MS * 2);
    }
  }

  async function start() {
    clearError();
    const file = fileInput.files && fileInput.files[0];
    if (!file) {
      showError('zip 파일을 고르세요');
      return;
    }
    if (!/\.zip$/i.test(file.name)) {
      showError('zip 파일만 가져올 수 있습니다');
      return;
    }
    if (file.size > MAX_ZIP_BYTES) {
      showError('zip 파일은 1GB 이하만 가져올 수 있습니다');
      return;
    }
    const target = hereRadio.checked && hasParent ? parentId : null;
    setInputsDisabled(true);
    phase = 'uploading';
    progress.hidden = false;
    progress.value = 0;
    statusLine.textContent = '올리는 중… 0%';
    upload = uploadZip(file, target, (ratio) => {
      const pct = Math.round(ratio * 100);
      progress.value = pct;
      statusLine.textContent = `올리는 중… ${pct}%`;
    });
    try {
      importId = await upload.promise;
    } catch (e) {
      upload = null;
      phase = 'idle';
      progress.hidden = true;
      if (e && e.name === 'AbortError') return;
      statusLine.textContent = '';
      showError(e && e.message ? e.message : '업로드에 실패했습니다');
      setInputsDisabled(false);
      return;
    }
    upload = null;
    phase = 'running';
    progress.removeAttribute('value');
    bgNote.hidden = false;
    statusLine.textContent = '가져오는 중…';
    poll();
  }

  function close() {
    if (phase === 'uploading') {
      // eslint-disable-next-line no-alert
      if (!window.confirm('업로드를 취소하고 닫을까요?')) return;
      if (upload) upload.abort();
    }
    dialogOpen = false;
    if (phase !== 'running') stopPolling();
    if (dialog.open) dialog.close();
    dialog.remove();
  }

  startBtn.addEventListener('click', start);
  closeBtn.addEventListener('click', close);
  dialog.addEventListener('cancel', (e) => {
    e.preventDefault();
    close();
  });

  document.body.appendChild(dialog);
  dialog.showModal();
  return { close };
}
