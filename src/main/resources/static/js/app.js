// 앱 초기화와 해시 라우터
import { h, setChildren, toast, setDocTitle, setTopbar, breadcrumbs, openMenu, closeMenu, icon, isAdmin, canRecord } from './api.js';
import { renderAdmin, refreshPendingBadge } from './admin.js';
import { renderJobs } from './jobs.js';
import { openChangePasswordDialog, checkMustChangePassword } from './account.js';
import { initTree, setActivePage, createPage, refreshTree, getChildren } from './tree.js';
import { openNotionImportDialog } from './import.js';
import { renderPage } from './page.js';
import { renderSearch } from './search.js';
import { renderRecordingDetail, renderRecordingList } from './recordings.js';
import {
  initTeamTree, refreshTeamTree, setTeamActivePage, refreshTeamBadge, getLastRequests, requestRow, getTeamRoots, renderTeam,
} from './team.js';
import { initRecorder } from './recorder.js';

const view = document.getElementById('view');
const treeEl = document.getElementById('tree');
const teamSectionEl = document.getElementById('team-section');
const teamTreeEl = document.getElementById('team-tree');
const topbar = document.getElementById('topbar');
const searchForm = document.getElementById('search-form');
const searchInput = document.getElementById('search-input');
const menuBtn = document.getElementById('menu-btn');
const backdrop = document.getElementById('sidebar-backdrop');
const newPageBtn = document.getElementById('new-page-btn');
const recorderBar = document.getElementById('recorder-bar');
const notionImportBtn = document.getElementById('notion-import-btn');
const wsBtn = document.getElementById('ws-btn');
const wsAvatar = document.getElementById('ws-avatar');
const logoutForm = document.getElementById('logout-form');
const displayNameEl = document.getElementById('display-name');

const displayName = (displayNameEl && displayNameEl.textContent.trim()) || '나';
if (wsAvatar) wsAvatar.textContent = Array.from(displayName)[0].toUpperCase();

let current = null;
let routeToken = 0;
let treeReady = Promise.resolve();

// ---------- 사이드바 (모바일 오버레이) ----------

const narrow = window.matchMedia('(max-width: 799px)');

function openSidebar() {
  document.body.classList.add('sidebar-open');
  menuBtn.setAttribute('aria-expanded', 'true');
}

function closeSidebar() {
  document.body.classList.remove('sidebar-open');
  menuBtn.setAttribute('aria-expanded', 'false');
}

menuBtn.addEventListener('click', () => {
  if (document.body.classList.contains('sidebar-open')) closeSidebar();
  else openSidebar();
});
backdrop.addEventListener('click', closeSidebar);
// 이미 그 화면에 있으면 hashchange가 안 일어나므로, 사이드바 링크를 누르면 여기서 바로 닫는다
document.querySelectorAll('.sb-quick a.sb-row[href]').forEach((a) => {
  a.addEventListener('click', () => closeSidebar());
});
document.addEventListener('keydown', (e) => {
  if (e.key === 'Escape' && document.body.classList.contains('sidebar-open') && !document.querySelector('.menu')) {
    closeSidebar();
    menuBtn.focus();
  }
  if ((e.ctrlKey || e.metaKey) && !e.altKey && (e.key === 'k' || e.key === 'K')) {
    e.preventDefault();
    if (narrow.matches) openSidebar();
    searchInput.focus();
    searchInput.select();
  }
});

// ---------- 작업 공간 메뉴 ----------

wsBtn.addEventListener('click', () => {
  openMenu(wsBtn, [
    { label: '비밀번호 변경', icon: 'lock', onClick: () => openChangePasswordDialog() },
    { label: '로그아웃', icon: 'logout', onClick: () => logoutForm.submit() },
  ]);
});

// ---------- 검색 ----------

searchForm.addEventListener('submit', (e) => {
  e.preventDefault();
  const q = searchInput.value.trim();
  if (!q) return;
  searchInput.blur();
  location.hash = `#/search?q=${encodeURIComponent(q)}`;
});
searchInput.addEventListener('keydown', (e) => {
  if (e.key === 'Escape') {
    e.stopPropagation();
    searchInput.value = '';
    searchInput.blur();
  }
});

function addRootPage() {
  createPage(null).catch((err) => toast(err.message, 'error'));
}

newPageBtn.addEventListener('click', addRootPage);

function currentPageId() {
  const { parts } = parseHash();
  return parts[0] === 'pages' && /^\d+$/.test(parts[1] || '') ? Number(parts[1]) : null;
}

function openImport() {
  closeSidebar();
  openNotionImportDialog({
    parentId: currentPageId(),
    onDone: async (rootPageIds) => {
      try {
        await refreshTree();
      } catch (err) {
        toast(err.message, 'error');
      }
      if (rootPageIds && rootPageIds.length) {
        location.hash = `#/pages/${rootPageIds[0]}`;
      }
    },
  });
}

notionImportBtn.addEventListener('click', openImport);

// 스크롤하면 상단 바 아래에 얇은 선
const onScroll = () => topbar.classList.toggle('scrolled', window.scrollY > 4);
window.addEventListener('scroll', onScroll, { passive: true });

// ---------- 라우터 ----------

function parseHash() {
  const raw = location.hash.replace(/^#/, '') || '/';
  const qIndex = raw.indexOf('?');
  const path = qIndex >= 0 ? raw.slice(0, qIndex) : raw;
  const query = qIndex >= 0 ? raw.slice(qIndex + 1) : '';
  return { parts: path.split('/').filter(Boolean), params: new URLSearchParams(query) };
}

function renderHome(root) {
  setDocTitle('');
  setTopbar(breadcrumbs([{ label: '홈' }]), null);
  const wrap = h('div', { class: 'content home-view' });
  root.appendChild(wrap);

  const draw = () => {
    const requests = getLastRequests();
    const shared = getTeamRoots();
    const roots = getChildren(null);
    const pageRows = roots.map((n) => {
      const count = getChildren(n.id).length;
      return h('a', { class: 'row-link', href: `#/pages/${n.id}` },
        icon('page'),
        h('span', { class: 'row-title', text: n.title || '제목 없음' }),
        count ? h('span', { class: 'row-meta', text: `하위 페이지 ${count}개` }) : null);
    });
    setChildren(wrap, [
      h('h1', { class: 'view-title', text: `${displayName}의 노트` }),
      h('p', { class: 'lead', text: roots.length
        ? (canRecord()
          ? '왼쪽에서 페이지를 고르거나 새 페이지를 만드세요. 녹음은 받아쓰기와 요약이 되어 페이지 아래에 붙습니다.'
          : '왼쪽에서 페이지를 고르거나 새 페이지를 만드세요.')
        : '아직 페이지가 없습니다. 첫 페이지를 만들거나 노션에서 가져와 시작하세요.' }),
      h('div', { class: 'button-row' },
        h('button', { type: 'button', class: 'btn btn-primary', onclick: addRootPage }, icon('plus'), '새 페이지'),
        h('button', { type: 'button', class: 'btn', onclick: openImport }, icon('import'), '노션 가져오기')),
      requests.length ? h('section', { class: 'block-section team-section' },
        h('div', { class: 'section-head' },
          h('h2', { class: 'section-label', text: `참여 요청 ${requests.length}` }),
          h('a', { class: 'btn btn-small', href: '#/team', text: '팀 공유 관리' })),
        h('div', { class: 'team-list' }, requests.map((r) => requestRow(r)))) : null,
      roots.length ? h('section', { class: 'block-section' },
        h('h2', { class: 'section-label', text: '페이지' }),
        h('div', { class: 'row-list' }, pageRows)) : null,
      shared.length ? h('section', { class: 'block-section' },
        h('h2', { class: 'section-label', text: '공유받은 페이지' }),
        h('div', { class: 'row-list' }, shared.map((r) => h('a', { class: 'row-link', href: `#/pages/${r.rootId}` },
          icon('page'),
          h('span', { class: 'row-title', text: r.title || '제목 없음' }),
          h('span', { class: 'row-meta', text: `${r.ownerName}님 · ${r.role === 'EDIT' ? '편집' : '읽기'}` }))))) : null,
    ]);
  };
  draw();
  const onChanged = () => draw();
  window.addEventListener('studynote:tree-updated', onChanged);
  window.addEventListener('studynote:team-tree-updated', onChanged);
  window.addEventListener('studynote:team-requests', onChanged);
  return {
    cleanup() {
      window.removeEventListener('studynote:tree-updated', onChanged);
      window.removeEventListener('studynote:team-tree-updated', onChanged);
      window.removeEventListener('studynote:team-requests', onChanged);
    },
  };
}

function renderNotFound(root) {
  setDocTitle('');
  setTopbar(null, null);
  root.appendChild(h('div', { class: 'content' },
    h('h1', { class: 'view-title', text: '없는 주소입니다' }),
    h('p', { class: 'lead' }, h('a', { href: '#/', text: '홈으로 돌아가기' }))));
  return null;
}

async function route() {
  const token = ++routeToken;
  closeSidebar();
  closeMenu();

  const prev = current;
  current = null;
  if (prev && typeof prev.cleanup === 'function') {
    try {
      await prev.cleanup();
    } catch (e) {
      console.error('화면 정리 실패', e);
    }
  }
  if (token !== routeToken) return;

  view.replaceChildren();
  setTopbar(null, null);
  window.scrollTo(0, 0);
  onScroll();
  const { parts, params } = parseHash();

  if (parts[0] === 'search') {
    searchInput.value = params.get('q') || '';
  } else if (document.activeElement !== searchInput) {
    searchInput.value = '';
  }

  document.querySelectorAll('.sb-row[href]').forEach((a) => {
    const href = a.getAttribute('href');
    const active = parts.length === 0
      ? href === '#/'
      : parts.length === 1 && href === `#/${parts[0]}`;
    a.classList.toggle('active', active);
    if (active) a.setAttribute('aria-current', 'page');
    else a.removeAttribute('aria-current');
  });

  if (parts[0] === 'pages' && /^\d+$/.test(parts[1] || '')) {
    const id = Number(parts[1]);
    setActivePage(id);
    setTeamActivePage(id);
    current = renderPage(id, view);
    treeReady.then(() => {
      if (token === routeToken) setActivePage(id);
    });
    return;
  }

  setActivePage(null);
  setTeamActivePage(null);

  if (parts[0] === 'team' && !parts[1]) {
    current = renderTeam(view);
  } else if (parts[0] === 'search') {
    current = renderSearch(params.get('q') || '', view);
  } else if (parts[0] === 'recordings' && !canRecord()) {
    current = renderNotFound(view);
  } else if (parts[0] === 'recordings' && /^\d+$/.test(parts[1] || '')) {
    current = renderRecordingDetail(Number(parts[1]), view);
  } else if (parts[0] === 'recordings' && !parts[1]) {
    current = renderRecordingList(view);
  } else if (parts[0] === 'jobs' && !parts[1] && isAdmin()) {
    current = renderJobs(view);
  } else if (parts[0] === 'admin' && !parts[1] && isAdmin()) {
    current = renderAdmin(view);
  } else if (parts.length === 0) {
    await treeReady;
    if (token !== routeToken) return;
    view.replaceChildren();
    current = renderHome(view);
  } else {
    current = renderNotFound(view);
  }
}

// 좁은 화면에서 사이드바가 닫혀 있어도 녹음 중임을 메뉴 버튼에 표시
window.addEventListener('studynote:recorder', (e) => {
  const st = e.detail ? e.detail.status : 'idle';
  document.body.classList.toggle('is-recording', st === 'recording' || st === 'stopping');
});

// ---------- 시작 ----------

if (canRecord()) {
  initRecorder(recorderBar);
}
if (isAdmin()) {
  refreshPendingBadge();
  setInterval(refreshPendingBadge, 60000);
}
treeReady = initTree(treeEl).catch((e) => {
  treeEl.replaceChildren(h('div', { class: 'alert alert-error', text: `페이지 목록을 불러오지 못했습니다: ${e.message}` }));
});
initTeamTree(teamSectionEl, teamTreeEl).catch(() => {
  // 공유받은 페이지를 못 읽어도 내 페이지는 그대로 쓴다
});
refreshTeamBadge();
// 참여 요청 배지와 공유받은 페이지 목록은 1분마다 새로 (승인되면 사이드바에 나타나도록)
setInterval(() => {
  refreshTeamBadge();
  refreshTeamTree().catch(() => null);
}, 60000);
window.addEventListener('hashchange', route);
route();
checkMustChangePassword();
