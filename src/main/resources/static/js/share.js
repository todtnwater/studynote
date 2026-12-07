// 공유 링크 화면 (로그인 없이 읽기 전용). 해시 라우팅: #/p/{pageId}, 기본은 공유한 페이지
import { h, icon, setChildren, isDarkMode, handleContentLinks, fillBreadcrumbs, formatDateTime } from './api.js';

const body = document.body;
const sidebar = document.getElementById('sidebar');
const treeEl = document.getElementById('tree');
const homeLink = document.getElementById('share-home');
const shareTitleEl = document.getElementById('share-title');
const avatarEl = document.getElementById('share-avatar');
const crumbsEl = document.getElementById('crumbs');
const ownerEl = document.getElementById('share-owner');
const view = document.getElementById('view');
const topbar = document.getElementById('topbar');
const menuBtn = document.getElementById('menu-btn');
const backdrop = document.getElementById('sidebar-backdrop');

const GONE_TITLE = '공유가 없거나 중지되었습니다';

function readToken() {
  const fromBody = body.dataset.token;
  if (fromBody) return fromBody;
  const m = location.pathname.match(/^\/s\/([A-Za-z0-9_-]+)/);
  return m ? m[1] : '';
}

const token = readToken();
const apiBase = `/api/public/shares/${encodeURIComponent(token)}`;

let site = null;
let byId = new Map();
let childrenOf = new Map();
let expanded = new Set();
let activeId = null;
let hasSidebar = false;
let viewers = [];
let routeToken = 0;

class FetchError extends Error {
  constructor(message, status) {
    super(message);
    this.status = status;
  }
}

async function fetchJson(url) {
  let res;
  try {
    // 로그인 쿠키는 보내지 않는다 (공개 화면은 로그인 상태와 상관없이 같게 보여야 함)
    res = await fetch(url, { headers: { Accept: 'application/json' }, credentials: 'omit' });
  } catch {
    throw new FetchError('서버에 연결할 수 없습니다', 0);
  }
  let data = null;
  try {
    data = await res.json();
  } catch {
    data = null;
  }
  if (!res.ok) {
    const message = data && typeof data.error === 'string' && data.error ? data.error : `요청에 실패했습니다 (${res.status})`;
    throw new FetchError(message, res.status);
  }
  return data;
}

// ---------- 사이드바 (모바일 서랍) ----------

function openSidebar() {
  if (!hasSidebar) return;
  body.classList.add('sidebar-open');
  menuBtn.setAttribute('aria-expanded', 'true');
}

function closeSidebar() {
  body.classList.remove('sidebar-open');
  menuBtn.setAttribute('aria-expanded', 'false');
}

menuBtn.addEventListener('click', () => {
  if (body.classList.contains('sidebar-open')) closeSidebar();
  else openSidebar();
});
backdrop.addEventListener('click', closeSidebar);
document.addEventListener('keydown', (e) => {
  if (e.key === 'Escape' && body.classList.contains('sidebar-open')) {
    closeSidebar();
    menuBtn.focus();
  }
});

const onScroll = () => topbar.classList.toggle('scrolled', window.scrollY > 4);
window.addEventListener('scroll', onScroll, { passive: true });

// ---------- 트리 (읽기 전용) ----------

function titleOf(node) {
  return (node && node.title) || '제목 없음';
}

function indexPages(pages) {
  byId = new Map(pages.map((p) => [p.id, p]));
  childrenOf = new Map();
  for (const p of pages) {
    if (p.id === site.rootPageId) continue;
    const key = p.parentId !== null && p.parentId !== undefined && byId.has(p.parentId) ? p.parentId : site.rootPageId;
    if (!childrenOf.has(key)) childrenOf.set(key, []);
    childrenOf.get(key).push(p);
  }
  for (const arr of childrenOf.values()) {
    arr.sort((a, b) => (a.sortOrder - b.sortOrder) || (a.id - b.id));
  }
}

function kidsOf(id) {
  return childrenOf.get(id) || [];
}

function expandTo(id) {
  let cur = byId.get(id);
  while (cur && cur.parentId !== null && cur.parentId !== undefined && byId.has(cur.parentId)) {
    expanded.add(cur.parentId);
    cur = byId.get(cur.parentId);
  }
}

function renderTree() {
  if (!hasSidebar) return;
  homeLink.classList.toggle('active', activeId === site.rootPageId);
  if (activeId === site.rootPageId) homeLink.setAttribute('aria-current', 'page');
  else homeLink.removeAttribute('aria-current');
  treeEl.replaceChildren(renderList(site.rootPageId, 0));
}

function renderList(parentId, depth) {
  const ul = h('ul', { class: 'tree-list', role: depth === 0 ? 'tree' : 'group' });
  for (const n of kidsOf(parentId)) {
    const kids = kidsOf(n.id);
    const isOpen = kids.length > 0 && expanded.has(n.id);
    const title = titleOf(n);
    const toggle = kids.length
      ? h('button', {
        type: 'button',
        class: `tree-toggle${isOpen ? ' open' : ''}`,
        'aria-label': isOpen ? `${title} 접기` : `${title} 펼치기`,
        'aria-expanded': isOpen ? 'true' : 'false',
        dataset: { id: String(n.id) },
      }, icon('chevron-right'))
      : h('span', { class: 'tree-toggle tree-glyph', 'aria-hidden': 'true' }, icon('page'));
    const row = h('div', {
      class: `tree-row${n.id === activeId ? ' active' : ''}`,
      style: { paddingLeft: `${4 + depth * 12}px` },
    },
    toggle,
    h('a', {
      class: 'tree-link',
      href: `#/p/${n.id}`,
      title,
      'aria-current': n.id === activeId ? 'page' : null,
      text: title,
    }));
    const li = h('li', { class: 'tree-item', role: 'treeitem', 'aria-expanded': kids.length ? String(isOpen) : null }, row);
    if (isOpen) li.appendChild(renderList(n.id, depth + 1));
    ul.appendChild(li);
  }
  return ul;
}

treeEl.addEventListener('click', (e) => {
  const target = e.target;
  if (!(target instanceof Element)) return;
  const toggle = target.closest('button.tree-toggle');
  if (toggle) {
    e.preventDefault();
    const id = Number(toggle.dataset.id);
    if (expanded.has(id)) expanded.delete(id);
    else expanded.add(id);
    renderTree();
    const again = treeEl.querySelector(`button.tree-toggle[data-id="${id}"]`);
    if (again) again.focus();
    return;
  }
  if (target.closest('a.tree-link')) closeSidebar();
});
homeLink.addEventListener('click', () => closeSidebar());

// ---------- 본문 ----------

function destroyViewers() {
  for (const v of viewers) {
    try {
      v.destroy();
    } catch {
      // 이미 정리됨
    }
  }
  viewers = [];
}

// 내부 링크: 공유 범위 안이면 #/p/{id}로, 밖이면 글자만 남긴다. 외부 링크는 새 탭.
function rewriteLinks(container) {
  for (const a of Array.from(container.querySelectorAll('a[href]'))) {
    const href = a.getAttribute('href') || '';
    const m = href.match(/^#\/pages\/(\d+)(?:[/?#].*)?$/);
    if (m) {
      const id = Number(m[1]);
      if (byId.has(id)) {
        a.setAttribute('href', `#/p/${id}`);
      } else {
        const span = document.createElement('span');
        span.className = 'share-dead-link';
        span.title = '공유되지 않은 페이지';
        span.textContent = a.textContent;
        a.replaceWith(span);
      }
      continue;
    }
    if (href.startsWith('#')) continue;
    a.setAttribute('target', '_blank');
    a.setAttribute('rel', 'noopener noreferrer');
  }
}

function mountViewer(host, markdown) {
  const options = {
    el: host,
    viewer: true,
    initialValue: markdown,
    usageStatistics: false,
  };
  if (isDarkMode()) options.theme = 'dark';
  const v = toastui.Editor.factory(options);
  viewers.push(v);
  rewriteLinks(host);
  return v;
}

function renderChildren(children) {
  if (!children || !children.length) return null;
  return h('section', { class: 'block-section children-section' },
    h('h2', { class: 'section-label', text: '하위 페이지' }),
    h('div', { class: 'row-list' }, children.map((c) => h('a', { class: 'row-link', href: `#/p/${c.id}` },
      icon('page'),
      h('span', { class: 'row-title', text: titleOf(c) })))));
}

function renderRecordings(recordings) {
  if (!recordings || !recordings.length) return null;
  const single = recordings.length === 1;
  const list = h('div', { class: 'rec-list' });
  const pendingBuilds = [];
  for (const r of recordings) {
    let built = false;
    const summaryHost = h('div', { class: 'viewer-host rec-summary-body' });
    const itemBody = h('div', { class: 'rec-item-body', hidden: !single }, summaryHost);
    const head = h('button', { type: 'button', class: 'rec-item-head', 'aria-expanded': single ? 'true' : 'false' },
      h('span', { class: 'rec-chevron', 'aria-hidden': 'true' }, icon('chevron-right')),
      icon('wave'),
      h('span', { class: 'rec-item-title', text: r.title || '녹음' }),
      h('span', { class: 'rec-item-date', text: formatDateTime(r.startedAt) }));
    const item = h('div', { class: `rec-item${single ? ' open' : ''}` }, h('div', { class: 'rec-item-row' }, head), itemBody);
    const build = () => {
      if (built) return;
      built = true;
      try {
        mountViewer(summaryHost, r.summary || '');
      } catch (e) {
        console.error(e);
        summaryHost.textContent = r.summary || '';
      }
    };
    head.addEventListener('click', () => {
      const open = itemBody.hidden;
      itemBody.hidden = !open;
      item.classList.toggle('open', open);
      head.setAttribute('aria-expanded', String(open));
      if (open) build();
    });
    if (single) pendingBuilds.push(build);
    list.appendChild(item);
  }
  const section = h('section', { class: 'block-section recordings-section' },
    h('h2', { class: 'section-label', text: '녹음 요약' }),
    list);
  return { section, after: () => pendingBuilds.forEach((fn) => fn()) };
}

function renderPage(page) {
  const title = titleOf(page);
  document.title = title;
  const items = (page.breadcrumbs || []).map((b) => ({ label: titleOf(b), href: `#/p/${b.id}` }));
  items.push({ label: title });
  fillBreadcrumbs(crumbsEl, items);

  const viewerHost = h('div', { class: 'viewer-host page-body' });
  const recs = renderRecordings(page.recordings);
  const wrap = h('article', { class: 'content share-view' },
    h('header', { class: 'page-head' }, h('h1', { class: 'page-title', text: title })),
    viewerHost,
    renderChildren(page.children),
    recs ? recs.section : null);
  setChildren(view, wrap);

  const content = page.content || '';
  if (!content.trim()) {
    viewerHost.appendChild(h('p', { class: 'share-empty-body', text: '비어 있는 페이지입니다.' }));
  } else {
    try {
      mountViewer(viewerHost, content);
      handleContentLinks(viewerHost);
    } catch (e) {
      console.error(e);
      viewerHost.appendChild(h('div', { class: 'alert alert-error', text: '본문을 표시하지 못했습니다. 새로고침해 보세요.' }));
    }
  }
  if (recs) {
    recs.after();
    recs.section.querySelectorAll('.rec-summary-body').forEach((el) => handleContentLinks(el));
  }
}

function showProblem(error) {
  destroyViewers();
  const gone = !error || error.status === 404;
  closeSidebar();
  if (gone) {
    hasSidebar = false;
    sidebar.hidden = true;
    menuBtn.hidden = true;
    body.classList.add('share-solo');
    ownerEl.textContent = '';
    crumbsEl.replaceChildren();
  }
  document.title = gone ? GONE_TITLE : '페이지를 불러오지 못했습니다';
  setChildren(view, h('div', { class: 'share-empty' },
    h('span', { class: 'share-empty-icon', 'aria-hidden': 'true' }, icon(gone ? 'link' : 'retry', 28)),
    h('h1', { class: 'share-empty-title', text: gone ? GONE_TITLE : '페이지를 불러오지 못했습니다' }),
    h('p', { class: 'share-empty-text', text: gone
      ? '링크 주소가 잘못되었거나, 공유한 사람이 공유를 중지했습니다.'
      : (error.message || '잠시 후 다시 시도하세요.') }),
    gone ? null : h('button', { type: 'button', class: 'btn share-retry', onclick: () => location.reload() }, '다시 시도')));
}

function routeId() {
  const m = location.hash.match(/^#\/p\/(\d+)$/);
  const id = m ? Number(m[1]) : null;
  if (id !== null && byId.has(id)) return id;
  if (location.hash && location.hash !== '#/' && location.hash !== '#') {
    history.replaceState(null, '', `${location.pathname}${location.search}#/p/${site.rootPageId}`);
  }
  return site.rootPageId;
}

async function route() {
  if (!site) return;
  const token = ++routeToken;
  closeSidebar();
  const id = routeId();
  activeId = id;
  expandTo(id);
  renderTree();
  try {
    const page = await fetchJson(`${apiBase}/pages/${id}`);
    if (token !== routeToken) return;
    destroyViewers();
    window.scrollTo(0, 0);
    onScroll();
    renderPage(page);
  } catch (e) {
    if (token !== routeToken) return;
    showProblem(e);
  }
}

async function init() {
  if (!token) {
    showProblem(null);
    return;
  }
  try {
    site = await fetchJson(apiBase);
  } catch (e) {
    showProblem(e);
    return;
  }
  const pages = Array.isArray(site.pages) ? site.pages : [];
  indexPages(pages);
  hasSidebar = !!site.includeChildren && pages.length > 1;
  sidebar.hidden = !hasSidebar;
  menuBtn.hidden = !hasSidebar;
  body.classList.toggle('share-solo', !hasSidebar);
  const shareTitle = site.title || '제목 없음';
  shareTitleEl.textContent = shareTitle;
  avatarEl.textContent = Array.from(shareTitle.trim() || 'S')[0].toUpperCase();
  homeLink.setAttribute('href', `#/p/${site.rootPageId}`);
  homeLink.title = shareTitle;
  ownerEl.textContent = site.ownerName ? `${site.ownerName}님이 공유한 페이지` : '공유된 페이지';
  ownerEl.title = ownerEl.textContent;
  expanded = new Set();
  window.addEventListener('hashchange', route);
  await route();
}

init();
