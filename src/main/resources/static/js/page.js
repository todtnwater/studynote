// 페이지 화면: 제목, Toast UI 에디터, 자동 저장, 브레드크럼, 하위 페이지, 녹음 섹션
import {
  get, put, api, h, setChildren, toast, isDarkMode, handleContentLinks, setDocTitle, isAdmin, canRecord,
  icon, iconButton, openMenu, setTopbar, breadcrumbs, fillBreadcrumbs, openDialog,
} from './api.js';
import { updateTreeTitle, createPage, pageMenuItems } from './tree.js';
import { mountRecordingsSection, mountSharedRecordingsSection } from './recordings.js';
import { updateTeamTitle, createSharedChild, copyText } from './team.js';
import { openShareDialog, fetchShareStatus } from './share-dialog.js';
import { openRecorderDialog } from './recorder.js';
import { openPageLinkPicker } from './search.js';

const SAVE_DELAY_MS = 1500;
const MAX_CONTENT = 2000000;

function escapeLinkText(text) {
  return text.replace(/([\\[\]])/g, '\\$1');
}

async function uploadImage(blob) {
  const fd = new FormData();
  const name = blob.name || `image.${(blob.type || 'image/png').split('/')[1] || 'png'}`;
  fd.append('file', blob, name);
  const res = await api('POST', '/api/uploads/images', fd);
  return res.url;
}

export function renderPage(id, root) {
  let disposed = false;
  let deleted = false;
  let editor = null;
  let viewer = null;
  let mode = 'view';
  let recSection = null;
  let detail = null;
  // 'OWNER' | 'EDIT' | 'VIEW' (서버가 정함. 화면 표시용이고 실제 검사는 서버)
  let access = 'OWNER';
  // 다른 사람이 먼저 저장해서 409를 받은 상태. 자동 저장을 멈추고 사용자가 고르게 한다
  let conflict = false;
  let conflictDialog = null;

  let dirty = false;
  let timer = null;
  let saving = null;
  let lastSaved = { title: '', content: '' };

  const wrap = h('article', { class: 'content page-view' }, h('p', { class: 'loading', text: '불러오는 중…' }));
  root.appendChild(wrap);

  const crumbs = breadcrumbs([]);
  // 제목: 읽기 모드는 h1, 편집 모드는 똑같이 생긴 textarea (긴 제목도 줄바꿈)
  const titleInput = h('textarea', {
    class: 'page-title page-title-input',
    rows: '1',
    maxlength: '200',
    placeholder: '제목 없음',
    'aria-label': '페이지 제목',
    spellcheck: 'false',
  });
  const titleHeading = h('h1', { class: 'page-title page-title-read' });
  const statusEl = h('button', { type: 'button', class: 'save-status', disabled: true, text: '' });
  const editorHost = h('div', { class: 'editor-host page-body' });
  const viewerHost = h('div', { class: 'viewer-host page-body', title: '더블클릭하면 편집' });
  const modeBtn = h('button', { type: 'button', class: 'btn mode-btn', text: '편집' });
  const recBtn = h('button', {
    type: 'button',
    class: 'btn btn-record',
    title: '이 페이지에 연결해 녹음',
    'aria-label': '이 페이지에 연결해 녹음',
    onclick: () => openRecorderDialog({ pageId: id, pageTitle: currentTitle() }),
  }, h('span', { class: 'rec-dot', 'aria-hidden': 'true' }), h('span', { class: 'btn-label', text: '녹음' }));
  const moreBtn = iconButton('more', '페이지 메뉴', { 'aria-haspopup': 'menu', 'aria-expanded': 'false' });
  const shareChip = h('button', {
    type: 'button',
    class: 'share-chip',
    title: '공유 설정',
    hidden: true,
    onclick: () => openShareDialog(id, { title: currentTitle() }),
  }, icon('globe', 14), h('span', { text: '공유 중' }));
  const memberChip = h('span', { class: 'member-chip', hidden: true }, icon('people', 14), h('span', { class: 'member-chip-text' }));
  const childrenBox = h('section', { class: 'block-section children-section', hidden: true });
  const recHost = h('div', {});

  let statusKind = 'saved';
  function setStatus(kind, text) {
    statusKind = kind;
    statusEl.hidden = mode === 'view' && kind === 'saved';
    statusEl.textContent = text;
    statusEl.className = `save-status save-${kind}`;
    statusEl.disabled = kind !== 'error';
    statusEl.title = kind === 'error' ? '눌러서 다시 저장' : '';
  }

  function canEdit() {
    return access === 'OWNER' || access === 'EDIT';
  }

  function isOwner() {
    return access === 'OWNER';
  }

  function currentTitle() {
    const t = titleInput.value.trim();
    return t || '제목 없음';
  }

  function currentContent() {
    return editor ? editor.getMarkdown() : lastSaved.content;
  }

  function markDirty() {
    if (disposed || deleted) return;
    if (conflict) {
      setStatus('error', '충돌 · 저장 안 됨');
      statusEl.title = '다른 사람이 먼저 수정했습니다. 눌러서 해결하기';
      return;
    }
    const title = currentTitle();
    const content = currentContent();
    if (title === lastSaved.title && content === lastSaved.content) {
      dirty = false;
      clearTimeout(timer);
      timer = null;
      if (!saving) setStatus('saved', '저장됨');
      return;
    }
    dirty = true;
    setStatus('pending', '편집 중');
    clearTimeout(timer);
    timer = setTimeout(() => {
      timer = null;
      save();
    }, SAVE_DELAY_MS);
  }

  async function save() {
    clearTimeout(timer);
    timer = null;
    if (saving) {
      try {
        await saving;
      } catch {
        // 이전 저장 실패는 아래에서 다시 시도
      }
    }
    if (conflict) {
      openConflictDialog();
      return;
    }
    if (!dirty || deleted || !detail) return;
    const title = currentTitle();
    const content = currentContent();
    if (content.length > MAX_CONTENT) {
      setStatus('error', '저장 실패: 내용이 너무 깁니다');
      return;
    }
    dirty = false;
    setStatus('saving', '저장 중…');
    saving = put(`/api/pages/${id}`, { title, content, version: detail.version })
      .then((d) => {
        lastSaved = { title, content };
        if (d) {
          detail.updatedAt = d.updatedAt;
          detail.version = d.version;
          updateTreeTitle(id, d.title);
          updateTeamTitle(id, d.title);
        }
        if (!disposed && !dirty) setStatus('saved', '저장됨');
      })
      .catch((e) => {
        if (deleted) return;
        if (e && e.status === 409) {
          enterConflict();
          return;
        }
        dirty = true;
        if (!disposed) {
          setStatus('error', '저장 실패 · 다시 시도');
          statusEl.title = `${e.message} — 눌러서 다시 저장`;
        }
        else toast(`저장 실패: ${e.message}`, 'error');
      })
      .finally(() => {
        saving = null;
      });
    await saving;
  }

  statusEl.addEventListener('click', () => {
    if (conflict) {
      openConflictDialog();
      return;
    }
    dirty = true;
    save();
  });

  // ---------- 동시 편집 충돌 (409) ----------

  function enterConflict() {
    conflict = true;
    dirty = false;
    clearTimeout(timer);
    timer = null;
    if (disposed) {
      toast('다른 사람이 먼저 수정해서 저장하지 못했습니다', 'error');
      return;
    }
    setStatus('error', '충돌 · 저장 안 됨');
    statusEl.title = '다른 사람이 먼저 수정했습니다. 눌러서 해결하기';
    openConflictDialog();
  }

  function openConflictDialog() {
    if (conflictDialog || disposed) return;
    conflictDialog = openDialog({
      title: '다른 사람이 먼저 수정했습니다',
      body: [
        h('p', { text: '이 페이지를 연 뒤에 다른 사람(또는 다른 탭)이 먼저 저장해서, 지금 고친 내용은 저장되지 않았습니다.' }),
        h('p', { class: 'muted', text: '내 내용을 클립보드에 복사해 두고 최신본을 연 다음, 필요한 부분을 다시 붙여 넣으세요. 닫으면 저장이 멈춘 채로 계속 볼 수 있습니다.' }),
      ],
      actions: [
        { label: '닫기' },
        {
          label: '내 내용 복사하고 최신본 보기',
          primary: true,
          onClick: async () => {
            const ok = await copyText(currentContent());
            toast(ok ? '내 내용을 클립보드에 복사했습니다' : '복사하지 못했습니다. 최신본을 열기 전에 직접 복사하세요', ok ? 'info' : 'error');
            if (!ok) return false;
            await reloadLatest();
            return true;
          },
        },
      ],
      className: 'modal-conflict',
      onClose: () => {
        conflictDialog = null;
      },
    });
  }

  async function reloadLatest() {
    let fresh;
    try {
      fresh = await get(`/api/pages/${id}`);
    } catch (e) {
      toast(`최신본을 불러오지 못했습니다: ${e.message}`, 'error');
      return;
    }
    if (disposed) return;
    detail = fresh;
    access = fresh.access || access;
    conflict = false;
    dirty = false;
    clearTimeout(timer);
    timer = null;
    lastSaved = { title: fresh.title || '제목 없음', content: fresh.content || '' };
    titleInput.value = fresh.title && fresh.title !== '제목 없음' ? fresh.title : '';
    updateTreeTitle(id, lastSaved.title);
    updateTeamTitle(id, lastSaved.title);
    setDocTitle(lastSaved.title);
    // 에디터는 새로 만든다 (setMarkdown은 변환 차이로 바로 "편집 중"이 되어 저장이 다시 나갈 수 있음)
    if (editor) {
      try {
        editor.destroy();
      } catch {
        // 이미 정리됨
      }
      editor = null;
      editorHost.replaceChildren();
    }
    mode = 'view';
    showViewerContent(lastSaved.content);
    applyMode();
    setStatus('saved', '저장됨');
    renderCrumbs();
    renderChildren();
    toast('최신본을 불러왔습니다');
  }

  function fitTitle() {
    titleInput.style.height = 'auto';
    titleInput.style.height = `${titleInput.scrollHeight}px`;
  }

  function syncTitleHeading() {
    const t = titleInput.value.trim();
    titleHeading.textContent = t || '제목 없음';
    titleHeading.classList.toggle('is-empty', !t);
  }

  titleInput.addEventListener('input', () => {
    if (/[\r\n]/.test(titleInput.value)) titleInput.value = titleInput.value.replace(/[\r\n]+/g, ' ');
    fitTitle();
    syncTitleHeading();
    const t = currentTitle();
    updateTreeTitle(id, t);
    updateTeamTitle(id, t);
    setDocTitle(t);
    if (detail) renderCrumbs();
    markDirty();
  });
  titleInput.addEventListener('keydown', (e) => {
    if (e.key === 'Enter' && !e.isComposing) {
      e.preventDefault();
      if (editor) editor.focus();
    }
  });

  function renderCrumbs() {
    const items = (detail.breadcrumbs || []).map((b) => ({ label: b.title || '제목 없음', href: `#/pages/${b.id}` }));
    items.push({ label: currentTitle() });
    fillBreadcrumbs(crumbs, items);
  }

  function renderChildren() {
    const kids = detail.children || [];
    childrenBox.hidden = kids.length === 0;
    setChildren(childrenBox, [
      h('h2', { class: 'section-label', text: '하위 페이지' }),
      h('div', { class: 'row-list' }, kids.map((c) => h('a', { class: 'row-link', href: `#/pages/${c.id}` },
        icon('page'),
        h('span', { class: 'row-title', text: c.title || '제목 없음' })))),
    ]);
  }

  function addChild() {
    const task = isOwner() ? createPage(id) : createSharedChild(id);
    task.catch((e) => toast(e.message, 'error'));
  }

  async function insertPageLink() {
    if (!editor) return;
    const picked = await openPageLinkPicker({ excludeId: null });
    if (!picked || disposed || !editor) return;
    const url = `#/pages/${picked.id}`;
    if (editor.isMarkdownMode()) {
      editor.insertText(`[${escapeLinkText(picked.title)}](${url})`);
    } else {
      editor.exec('addLink', { linkUrl: url, linkText: picked.title });
    }
    editor.focus();
  }

  function buildViewer(content) {
    const options = {
      el: viewerHost,
      viewer: true,
      initialValue: content,
      usageStatistics: false,
    };
    if (isDarkMode()) options.theme = 'dark';
    viewer = toastui.Editor.factory(options);
    handleContentLinks(viewerHost);
  }

  function renderEmptyViewer() {
    if (!canEdit()) {
      setChildren(viewerHost, h('p', { class: 'viewer-empty viewer-empty-static', text: '비어 있는 페이지입니다.' }));
      return;
    }
    setChildren(viewerHost, h('button', {
      type: 'button',
      class: 'viewer-empty',
      text: '비어 있는 페이지입니다. 눌러서 작성하세요.',
      onclick: () => enterEdit(),
    }));
  }

  function showViewerContent(content) {
    if (!content.trim()) {
      if (viewer) {
        try {
          viewer.destroy();
        } catch {
          // 이미 정리됨
        }
        viewer = null;
      }
      renderEmptyViewer();
      return;
    }
    if (viewer) {
      viewer.setMarkdown(content);
    } else {
      setChildren(viewerHost, []);
      buildViewer(content);
    }
  }

  function applyMode() {
    const editing = mode === 'edit';
    editorHost.hidden = !editing;
    viewerHost.hidden = editing;
    titleInput.hidden = !editing;
    titleHeading.hidden = editing;
    syncTitleHeading();
    statusEl.hidden = !editing && statusKind === 'saved';
    modeBtn.textContent = editing ? '완료' : '편집';
    modeBtn.title = editing ? '저장하고 읽기 모드로' : '이 페이지 편집';
    modeBtn.classList.toggle('btn-primary', editing);
    wrap.classList.toggle('is-editing', editing);
    if (editing) requestAnimationFrame(fitTitle);
  }

  function enterEdit() {
    if (disposed || deleted || !detail || mode === 'edit' || !canEdit()) return;
    mode = 'edit';
    applyMode();
    if (!editor) {
      try {
        buildEditor(lastSaved.content);
      } catch (e) {
        console.error(e);
        setChildren(editorHost, h('div', { class: 'alert alert-error', text: '에디터를 불러오지 못했습니다. 네트워크를 확인하고 새로고침하세요.' }));
      }
    }
    if (editor) editor.focus();
  }

  async function exitEdit() {
    if (mode !== 'edit') return;
    if (conflict) {
      openConflictDialog();
      return;
    }
    if (dirty || timer) {
      dirty = true;
      await save();
    }
    if (disposed) return;
    mode = 'view';
    showViewerContent(currentContent());
    applyMode();
  }

  modeBtn.addEventListener('click', () => {
    if (mode === 'edit') exitEdit();
    else enterEdit();
  });
  moreBtn.addEventListener('click', () => {
    const onLink = mode === 'edit' ? () => insertPageLink() : null;
    if (isOwner()) {
      openMenu(moreBtn, pageMenuItems(id, { onLink }), { align: 'right' });
      return;
    }
    // 편집 팀원: 링크 넣기와 하위 페이지 추가만 (삭제·이동·공유는 주인만)
    openMenu(moreBtn, [
      onLink ? { label: '페이지 링크 넣기', icon: 'link', onClick: onLink } : null,
      { label: '하위 페이지 추가', icon: 'plus', onClick: () => addChild() },
    ], { align: 'right' });
  });
  viewerHost.addEventListener('dblclick', (e) => {
    if (e.target.closest('a')) return;
    const sel = window.getSelection ? window.getSelection() : null;
    if (sel && sel.removeAllRanges) sel.removeAllRanges();
    enterEdit();
  });
  titleHeading.addEventListener('dblclick', () => {
    if (mode === 'view') {
      enterEdit();
      titleInput.focus();
    }
  });
  document.addEventListener('keydown', onKeydown);
  function onKeydown(e) {
    if (disposed) return;
    // Ctrl/Cmd+Enter: 편집 ↔ 완료, Ctrl/Cmd+S: 바로 저장
    if ((e.ctrlKey || e.metaKey) && e.key === 'Enter') {
      if (!canEdit()) return;
      e.preventDefault();
      if (mode === 'edit') exitEdit();
      else enterEdit();
    } else if ((e.ctrlKey || e.metaKey) && (e.key === 's' || e.key === 'S') && mode === 'edit') {
      e.preventDefault();
      dirty = true;
      save();
    }
  }

  function buildEditor(content) {
    const options = {
      el: editorHost,
      height: 'auto',
      minHeight: '240px',
      initialEditType: 'wysiwyg',
      hideModeSwitch: true,
      previewStyle: 'tab',
      toolbarItems: [
        ['heading', 'bold', 'italic', 'strike'],
        ['hr', 'quote'],
        ['ul', 'ol', 'task'],
        ['table', 'image', 'link'],
        ['code', 'codeblock'],
      ],
      initialValue: content,
      usageStatistics: false,
      language: 'ko-KR',
      placeholder: '내용을 입력하세요. 이미지는 붙여넣거나 끌어다 놓으면 올라갑니다.',
      hooks: {
        addImageBlobHook: (blob, callback) => {
          setStatus('saving', '이미지 올리는 중…');
          uploadImage(blob)
            .then((url) => {
              const alt = (blob.name || 'image').replace(/\.[^.]+$/, '');
              callback(url, alt);
            })
            .catch((e) => {
              toast(`이미지 업로드 실패: ${e.message}`, 'error');
              setStatus(dirty ? 'pending' : 'saved', dirty ? '편집 중' : '저장됨');
            });
          return false;
        },
      },
      events: {
        change: () => markDirty(),
      },
    };
    if (isDarkMode()) options.theme = 'dark';
    editor = new toastui.Editor(options);
    handleContentLinks(editorHost);
  }

  async function refreshMeta() {
    if (disposed || deleted || !detail) return;
    try {
      const fresh = await get(`/api/pages/${id}`);
      if (disposed) return;
      detail.breadcrumbs = fresh.breadcrumbs;
      detail.children = fresh.children;
      detail.parentId = fresh.parentId;
      renderCrumbs();
      renderChildren();
    } catch {
      // 삭제 직후 등은 무시
    }
  }

  async function load() {
    try {
      detail = await get(`/api/pages/${id}`);
    } catch (e) {
      if (disposed) return;
      setDocTitle('페이지 없음');
      setTopbar(breadcrumbs([{ label: '페이지 없음' }]), null);
      setChildren(wrap, [
        h('h1', { class: 'view-title', text: e.status === 404 ? '페이지를 찾을 수 없습니다' : '페이지를 열 수 없습니다' }),
        h('p', { class: 'lead' }, e.status === 404 ? '' : e.message, ' ', h('a', { href: '#/', text: '홈으로 돌아가기' })),
      ]);
      return;
    }
    if (disposed) return;
    access = detail.access || 'OWNER';
    lastSaved = { title: detail.title || '제목 없음', content: detail.content || '' };
    titleInput.value = detail.title && detail.title !== '제목 없음' ? detail.title : '';
    setDocTitle(detail.title || '제목 없음');

    if (isOwner()) {
      setTopbar(crumbs, canRecord()
        ? [shareChip, statusEl, recBtn, modeBtn, moreBtn]
        : [shareChip, statusEl, modeBtn, moreBtn]);
      fetchShareStatus(id)
        .then((st) => {
          if (!disposed) shareChip.hidden = !(st && st.enabled);
        })
        .catch(() => {
          // 공유 상태를 못 읽어도 페이지는 그대로 쓴다
        });
    } else {
      const owner = detail.ownerName || '다른 사용자';
      const roleText = access === 'EDIT' ? '편집 가능' : '읽기 전용';
      memberChip.querySelector('.member-chip-text').textContent = `${owner}님의 페이지 · ${roleText}`;
      memberChip.title = `${owner}님이 공유한 페이지입니다 (${roleText})`;
      memberChip.hidden = false;
      if (access !== 'EDIT') viewerHost.removeAttribute('title');
      setTopbar(crumbs, access === 'EDIT'
        ? [memberChip, statusEl, modeBtn, moreBtn]
        : [memberChip]);
    }
    syncTitleHeading();

    setChildren(wrap, [
      h('header', { class: 'page-head' }, titleHeading, titleInput),
      viewerHost,
      editorHost,
      childrenBox,
      recHost,
    ]);
    setStatus('saved', '저장됨');
    renderCrumbs();
    renderChildren();

    const isNewPage = (!detail.title || detail.title === '제목 없음') && !(detail.content || '').trim();
    try {
      showViewerContent(detail.content || '');
    } catch (e) {
      console.error(e);
      setChildren(viewerHost, h('div', { class: 'alert alert-error', text: '본문을 불러오지 못했습니다. 네트워크를 확인하고 새로고침하세요.' }));
    }
    applyMode();
    if (isOwner()) {
      recSection = canRecord() ? mountRecordingsSection(recHost, id, currentTitle) : null;
    } else {
      recSection = mountSharedRecordingsSection(recHost, id);
    }
    if (isNewPage && canEdit()) {
      enterEdit();
      titleInput.focus();
      titleInput.select();
    }
  }

  const onPagesChanged = () => refreshMeta();
  const onPagesDeleted = (e) => {
    const ids = (e.detail && e.detail.ids) || [];
    if (ids.includes(id)) {
      deleted = true;
      dirty = false;
      clearTimeout(timer);
      timer = null;
    }
  };
  const onShareChanged = (e) => {
    const d = e.detail || {};
    if (d.pageId === id) shareChip.hidden = !(d.status && d.status.enabled);
  };
  const onVisibility = () => {
    if (document.visibilityState === 'hidden' && !conflict && (dirty || timer)) save();
  };
  const onBeforeUnload = (e) => {
    if (deleted) return;
    if (conflict && editor && currentContent() !== lastSaved.content) {
      e.preventDefault();
      e.returnValue = '';
      return;
    }
    if ((dirty || saving) && !conflict) {
      save();
      e.preventDefault();
      e.returnValue = '';
    }
  };
  window.addEventListener('studynote:pages-changed', onPagesChanged);
  window.addEventListener('studynote:share-changed', onShareChanged);
  window.addEventListener('studynote:pages-deleted', onPagesDeleted);
  document.addEventListener('visibilitychange', onVisibility);
  window.addEventListener('beforeunload', onBeforeUnload);

  load();

  return {
    async cleanup() {
      window.removeEventListener('studynote:pages-changed', onPagesChanged);
      window.removeEventListener('studynote:share-changed', onShareChanged);
      window.removeEventListener('studynote:pages-deleted', onPagesDeleted);
      document.removeEventListener('visibilitychange', onVisibility);
      window.removeEventListener('beforeunload', onBeforeUnload);
      document.removeEventListener('keydown', onKeydown);
      if (conflictDialog) conflictDialog.close();
      if (!deleted && !conflict && editor && (dirty || timer || saving)) {
        dirty = dirty || !!timer;
        await save();
      }
      disposed = true;
      if (recSection) recSection.cleanup();
      if (editor) {
        try {
          editor.destroy();
        } catch {
          // 이미 정리됨
        }
        editor = null;
      }
      if (viewer) {
        try {
          viewer.destroy();
        } catch {
          // 이미 정리됨
        }
        viewer = null;
      }
    },
  };
}
