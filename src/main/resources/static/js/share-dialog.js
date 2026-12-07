// 페이지 공유 대화상자: 링크로 공유 켜기/끄기, 하위 페이지 포함, 링크 복사
import { get, post, del, h, icon, openDialog, toast } from './api.js';

const NOTE = '링크가 있는 사람은 로그인 없이 이 페이지를 볼 수 있습니다. 완료된 녹음의 요약도 함께 보입니다. '
  + '공유를 끄면 링크가 바로 막히고, 다시 켜면 새 링크가 만들어집니다.';

let seq = 0;

export function fetchShareStatus(pageId) {
  return get(`/api/pages/${pageId}/share`);
}

function emitChange(pageId, status) {
  window.dispatchEvent(new CustomEvent('studynote:share-changed', { detail: { pageId, status } }));
}

export function shareUrl(status) {
  return status && status.enabled && status.url ? `${location.origin}${status.url}` : '';
}

async function copyText(text, input) {
  try {
    if (navigator.clipboard && window.isSecureContext) {
      await navigator.clipboard.writeText(text);
      return true;
    }
  } catch {
    // 아래 방식으로 다시 시도
  }
  try {
    input.focus();
    input.select();
    return document.execCommand('copy');
  } catch {
    return false;
  }
}

export function openShareDialog(pageId, { title } = {}) {
  const n = ++seq;
  let status = null;
  let busy = false;

  const toggle = h('input', {
    type: 'checkbox',
    class: 'switch',
    role: 'switch',
    id: `share-toggle-${n}`,
    disabled: true,
  });
  const toggleDesc = h('span', { class: 'share-row-desc', text: '불러오는 중…' });
  const childBox = h('input', { type: 'checkbox', id: `share-children-${n}`, checked: true, disabled: true });
  const urlInput = h('input', {
    type: 'text',
    class: 'input share-url',
    readonly: true,
    spellcheck: 'false',
    'aria-label': '공유 링크',
  });
  const copyLabel = h('span', { text: '링크 복사' });
  const copyBtn = h('button', { type: 'button', class: 'btn btn-primary share-copy' }, icon('copy'), copyLabel);
  const linkRow = h('div', { class: 'share-link', hidden: true }, urlInput, copyBtn);
  const errorEl = h('div', { class: 'alert alert-error', role: 'alert', hidden: true });

  const body = [
    title ? h('div', { class: 'modal-context' }, icon('page'), h('span', { class: 'share-page-title', text: title })) : null,
    h('label', { class: 'share-row', for: toggle.id },
      h('span', { class: 'share-row-icon', 'aria-hidden': 'true' }, icon('globe')),
      h('span', { class: 'share-row-text' },
        h('span', { class: 'share-row-title', text: '링크로 공유' }),
        toggleDesc),
      toggle),
    h('label', { class: 'share-check', for: childBox.id }, childBox, h('span', { text: '하위 페이지 포함' })),
    linkRow,
    errorEl,
    h('p', { class: 'share-note', text: NOTE }),
  ];

  function showError(message) {
    errorEl.textContent = message;
    errorEl.hidden = !message;
  }

  function render() {
    const enabled = !!(status && status.enabled);
    toggle.checked = enabled;
    toggle.disabled = busy || !status;
    childBox.disabled = busy || !status;
    if (status) childBox.checked = !!status.includeChildren;
    toggleDesc.textContent = !status
      ? '불러오는 중…'
      : (enabled ? '링크가 있는 누구나 볼 수 있습니다' : '나만 볼 수 있습니다');
    linkRow.hidden = !enabled;
    urlInput.value = shareUrl(status);
    copyBtn.disabled = busy || !enabled;
  }

  async function run(task) {
    if (busy) return;
    busy = true;
    showError('');
    render();
    try {
      await task();
    } catch (e) {
      showError(e.message || '요청에 실패했습니다');
    } finally {
      busy = false;
      render();
    }
  }

  toggle.addEventListener('change', () => {
    if (!status) return;
    if (toggle.checked) {
      run(async () => {
        status = await post(`/api/pages/${pageId}/share`, { includeChildren: childBox.checked });
        emitChange(pageId, status);
      });
      return;
    }
    const ok = window.confirm('공유를 끌까요?\n지금 링크로는 더 이상 볼 수 없고, 다시 켜면 새 링크가 만들어집니다.');
    if (!ok) {
      toggle.checked = true;
      return;
    }
    run(async () => {
      await del(`/api/pages/${pageId}/share`);
      status = { enabled: false, url: null, includeChildren: childBox.checked };
      emitChange(pageId, status);
    });
  });

  childBox.addEventListener('change', () => {
    if (!status) return;
    if (!status.enabled) {
      status = { ...status, includeChildren: childBox.checked };
      return;
    }
    const wanted = childBox.checked;
    run(async () => {
      status = await post(`/api/pages/${pageId}/share`, { includeChildren: wanted });
      emitChange(pageId, status);
    });
  });

  let copiedTimer = null;
  copyBtn.addEventListener('click', async () => {
    const text = urlInput.value;
    if (!text) return;
    const ok = await copyText(text, urlInput);
    if (ok) {
      toast('링크를 복사했습니다');
      copyLabel.textContent = '복사됨';
      clearTimeout(copiedTimer);
      copiedTimer = setTimeout(() => {
        copyLabel.textContent = '링크 복사';
      }, 2000);
    } else {
      urlInput.focus();
      urlInput.select();
      toast('복사하지 못했습니다. 링크를 직접 선택해 복사하세요', 'error');
    }
  });
  urlInput.addEventListener('focus', () => urlInput.select());

  const ref = openDialog({
    title: '공유',
    body,
    actions: [{ label: '완료' }],
    className: 'modal-share',
    onClose: () => clearTimeout(copiedTimer),
  });

  render();
  fetchShareStatus(pageId)
    .then((s) => {
      status = s;
      render();
    })
    .catch((e) => {
      showError(e.message || '공유 상태를 불러오지 못했습니다');
    });

  return ref;
}
