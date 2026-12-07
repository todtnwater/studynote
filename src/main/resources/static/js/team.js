// 팀 공유: 사이드바 "공유받은 페이지", 참여 요청 배지, 팀원 초대·관리 대화상자, #/team 화면
import {
  get, post, patch, del, h, setChildren, openDialog, toast, icon, iconButton, formatDateTime,
  setDocTitle, setTopbar, breadcrumbs,
} from './api.js';
import { openPageLinkPicker } from './search.js';

const EXPANDED_KEY = 'studynote.team.expanded';
const ROLE_LABEL = { EDIT: '편집 가능', VIEW: '읽기 전용' };
const ROLE_SHORT = { EDIT: '편집', VIEW: '읽기' };

let sectionEl = null;
let treeEl = null;
let roots = [];
let byId = new Map();
let childrenOf = new Map();
let activeId = null;
let expanded = loadExpanded();
let lastRequests = [];
let loadedOnce = false;

function loadExpanded() {
  try {
    const raw = localStorage.getItem(EXPANDED_KEY);
    const arr = raw ? JSON.parse(raw) : [];
    return new Set(Array.isArray(arr) ? arr.map(Number).filter(Number.isFinite) : []);
  } catch {
    return new Set();
  }
}

function saveExpanded() {
  try {
    const alive = Array.from(expanded).filter((id) => byId.has(id));
    localStorage.setItem(EXPANDED_KEY, JSON.stringify(alive));
  } catch {
    // 저장소를 쓸 수 없는 환경이면 펼침 상태만 기억하지 않음
  }
}

function emit(name, detail) {
  window.dispatchEvent(new CustomEvent(name, { detail }));
}

export async function copyText(text) {
  try {
    if (navigator.clipboard && window.isSecureContext) {
      await navigator.clipboard.writeText(text);
      return true;
    }
  } catch {
    // 아래 방식으로 다시 시도
  }
  const ta = h('textarea', { class: 'sr-only', readonly: true, 'aria-hidden': 'true' });
  ta.value = text;
  document.body.appendChild(ta);
  let ok = false;
  try {
    ta.select();
    ok = document.execCommand('copy');
  } catch {
    ok = false;
  }
  ta.remove();
  return ok;
}

function initial(name) {
  const s = (name || '?').trim();
  return s ? Array.from(s)[0].toUpperCase() : '?';
}

function inviteUrl(status) {
  return status && status.enabled && status.url ? `${location.origin}${status.url}` : '';
}

// ---------- 사이드바: 공유받은 페이지 ----------

function index(list) {
  roots = Array.isArray(list) ? list : [];
  byId = new Map();
  childrenOf = new Map();
  for (const root of roots) {
    for (const p of root.pages || []) {
      byId.set(p.id, {
        id: p.id,
        parentId: p.parentId,
        title: p.title,
        sortOrder: p.sortOrder,
        rootId: root.rootId,
        role: root.role,
        ownerName: root.ownerName,
      });
    }
  }
  for (const n of byId.values()) {
    if (n.parentId === null || n.parentId === undefined || !byId.has(n.parentId)) continue;
    if (!childrenOf.has(n.parentId)) childrenOf.set(n.parentId, []);
    childrenOf.get(n.parentId).push(n);
  }
  for (const arr of childrenOf.values()) arr.sort((a, b) => (a.sortOrder - b.sortOrder) || (a.id - b.id));
}

export function initTeamTree(section, tree) {
  sectionEl = section;
  treeEl = tree;
  treeEl.addEventListener('click', (e) => {
    const target = e.target;
    if (!(target instanceof Element)) return;
    const btn = target.closest('button[data-action="toggle"]');
    if (!btn) return;
    e.preventDefault();
    const id = Number(btn.dataset.id);
    if (expanded.has(id)) expanded.delete(id);
    else expanded.add(id);
    saveExpanded();
    render();
    const again = treeEl.querySelector(`button[data-action="toggle"][data-id="${id}"]`);
    if (again) again.focus();
  });
  return refreshTeamTree();
}

export async function refreshTeamTree() {
  const list = await get('/api/team/tree');
  index(list);
  if (!loadedOnce) expandTo(activeId);
  loadedOnce = true;
  render();
  emit('studynote:team-tree-updated', { count: roots.length });
  return roots;
}

export function getTeamRoots() {
  return roots;
}

export function getTeamNode(id) {
  return byId.get(id) || null;
}

export function updateTeamTitle(id, title) {
  const n = byId.get(id);
  if (n) n.title = title;
  if (!treeEl) return;
  const link = treeEl.querySelector(`a.tree-link[data-id="${id}"]`);
  if (link) link.textContent = title || '제목 없음';
}

export function setTeamActivePage(id) {
  activeId = id;
  expandTo(id);
  render();
}

// 열린 페이지의 조상을 펼친다 (트리를 늦게 받아도 refreshTeamTree가 다시 부름)
function expandTo(id) {
  if (id !== null && byId.has(id)) {
    let cur = byId.get(id);
    let changed = false;
    while (cur && cur.parentId !== null && cur.parentId !== undefined && byId.has(cur.parentId)) {
      if (!expanded.has(cur.parentId)) {
        expanded.add(cur.parentId);
        changed = true;
      }
      cur = byId.get(cur.parentId);
    }
    if (changed) saveExpanded();
  }
}

function render() {
  if (!treeEl) return;
  const empty = roots.length === 0;
  if (sectionEl) sectionEl.hidden = empty;
  treeEl.hidden = empty;
  if (empty) {
    treeEl.replaceChildren();
    return;
  }
  const ul = h('ul', { class: 'tree-list', role: 'tree' });
  for (const root of roots) {
    const node = byId.get(root.rootId);
    if (node) renderNode(ul, node, 0, true);
  }
  treeEl.replaceChildren(ul);
}

function renderNode(parentUl, n, depth, isRoot) {
  const kids = childrenOf.get(n.id) || [];
  const isOpen = kids.length > 0 && expanded.has(n.id);
  const title = n.title || '제목 없음';
  const toggle = kids.length
    ? h('button', {
      type: 'button',
      class: `tree-toggle${isOpen ? ' open' : ''}`,
      'aria-label': isOpen ? `${title} 접기` : `${title} 펼치기`,
      'aria-expanded': isOpen ? 'true' : 'false',
      dataset: { action: 'toggle', id: String(n.id) },
    }, icon('chevron-right'))
    : h('span', { class: 'tree-toggle tree-glyph', 'aria-hidden': 'true' }, icon('page'));
  const row = h('div', {
    class: `tree-row${n.id === activeId ? ' active' : ''}`,
    style: { paddingLeft: `${4 + depth * 12}px` },
  },
  toggle,
  h('a', {
    class: 'tree-link',
    href: `#/pages/${n.id}`,
    title: isRoot ? `${title} · ${n.ownerName || ''}님의 페이지` : title,
    'aria-current': n.id === activeId ? 'page' : null,
    dataset: { id: String(n.id) },
    text: title,
  }),
  isRoot && n.role === 'VIEW' ? h('span', { class: 'tree-hint', text: '읽기', title: '읽기 전용으로 공유받음' }) : null);
  const li = h('li', { class: 'tree-item', role: 'treeitem', 'aria-expanded': kids.length ? String(isOpen) : null }, row);
  if (isOpen) {
    const ul = h('ul', { class: 'tree-list', role: 'group' });
    for (const kid of kids) renderNode(ul, kid, depth + 1, false);
    li.appendChild(ul);
  }
  parentUl.appendChild(li);
}

// 편집 팀원이 공유 페이지 아래에 하위 페이지를 만든다 (주인의 트리에 들어감)
export async function createSharedChild(parentId) {
  const detail = await post('/api/pages', { parentId, title: null });
  expanded.add(parentId);
  saveExpanded();
  await refreshTeamTree();
  emit('studynote:pages-changed', { id: detail.id });
  location.hash = `#/pages/${detail.id}`;
  return detail;
}

// ---------- 참여 요청 배지 ----------

export async function refreshTeamBadge() {
  const badge = document.getElementById('team-badge');
  try {
    const list = await get('/api/team/requests');
    lastRequests = Array.isArray(list) ? list : [];
  } catch {
    lastRequests = [];
  }
  if (badge) {
    const count = lastRequests.length;
    badge.textContent = String(count);
    badge.hidden = count === 0;
    badge.title = count ? `참여 요청 ${count}건` : '';
  }
  emit('studynote:team-requests', { requests: lastRequests });
  return lastRequests;
}

export function getLastRequests() {
  return lastRequests;
}

// ---------- 공통 줄 ----------

function who(name, sub) {
  return h('span', { class: 'team-who' },
    h('span', { class: 'team-name', text: name }),
    sub ? h('span', { class: 'team-sub' }, sub) : null);
}

function avatar(name) {
  return h('span', { class: 'team-avatar', 'aria-hidden': 'true', text: initial(name) });
}

async function runButton(button, task) {
  button.disabled = true;
  try {
    await task();
  } catch (e) {
    toast(e.message, 'error');
    button.disabled = false;
  }
}

// 참여 요청 한 줄: 편집으로 승인 / 읽기로 승인 / 거절. showPage면 페이지 제목도 보여 준다
export function requestRow(r, { showPage = true, onDone } = {}) {
  const approve = (role, button) => runButton(button, async () => {
    await patch(`/api/pages/${r.pageId}/members/${r.userId}`, { status: 'ACTIVE', role });
    toast(`${r.displayName} 님을 ${role === 'EDIT' ? '편집' : '읽기'} 권한으로 승인했습니다`);
    await refreshTeamBadge();
    if (onDone) onDone();
  });
  const editBtn = h('button', { type: 'button', class: 'btn btn-small btn-primary', text: '편집으로 승인' });
  const viewBtn = h('button', { type: 'button', class: 'btn btn-small', text: '읽기로 승인' });
  const rejectBtn = h('button', { type: 'button', class: 'btn btn-small btn-danger', text: '거절' });
  editBtn.addEventListener('click', () => approve('EDIT', editBtn));
  viewBtn.addEventListener('click', () => approve('VIEW', viewBtn));
  rejectBtn.addEventListener('click', () => {
    if (!window.confirm(`${r.displayName}(${r.username}) 님의 참여 요청을 거절할까요?`)) return;
    runButton(rejectBtn, async () => {
      await del(`/api/pages/${r.pageId}/members/${r.userId}`);
      toast('참여 요청을 거절했습니다');
      await refreshTeamBadge();
      if (onDone) onDone();
    });
  });
  const sub = [h('span', { text: r.username })];
  if (showPage) {
    sub.push(h('span', { class: 'team-dot', 'aria-hidden': 'true', text: '·' }),
      h('a', { class: 'team-page-link', href: `#/pages/${r.pageId}`, text: r.pageTitle || '제목 없음' }));
  }
  sub.push(h('span', { class: 'team-dot', 'aria-hidden': 'true', text: '·' }),
    h('span', { text: formatDateTime(r.createdAt) }));
  return h('div', { class: 'team-row' },
    avatar(r.displayName),
    who(r.displayName, sub),
    h('div', { class: 'team-actions' }, editBtn, viewBtn, rejectBtn));
}

// 승인된 팀원 한 줄: 역할 선택 + 내보내기
function memberRow(pageId, m, { onDone } = {}) {
  const select = h('select', { class: 'input team-role', 'aria-label': `${m.displayName} 권한` },
    h('option', { value: 'EDIT', text: '편집 가능', selected: m.role === 'EDIT' }),
    h('option', { value: 'VIEW', text: '읽기 전용', selected: m.role !== 'EDIT' }));
  select.addEventListener('change', async () => {
    const role = select.value;
    select.disabled = true;
    try {
      await patch(`/api/pages/${pageId}/members/${m.userId}`, { role });
      m.role = role;
      toast(`${m.displayName} 님을 ${ROLE_LABEL[role]}(으)로 바꿨습니다`);
    } catch (e) {
      toast(e.message, 'error');
      select.value = m.role;
    } finally {
      select.disabled = false;
    }
  });
  const removeBtn = h('button', { type: 'button', class: 'btn btn-small', text: '내보내기' });
  removeBtn.addEventListener('click', () => {
    if (!window.confirm(`${m.displayName} 님을 팀에서 내보낼까요? 이 페이지와 하위 페이지를 더 이상 볼 수 없습니다.`)) return;
    runButton(removeBtn, async () => {
      await del(`/api/pages/${pageId}/members/${m.userId}`);
      toast('팀원을 내보냈습니다');
      if (onDone) onDone();
    });
  });
  return h('div', { class: 'team-row' },
    avatar(m.displayName),
    who(m.displayName, [h('span', { text: m.username }),
      h('span', { class: 'team-dot', 'aria-hidden': 'true', text: '·' }),
      h('span', { text: `${formatDateTime(m.createdAt)} 요청` })]),
    h('div', { class: 'team-actions' }, select, removeBtn));
}

// 초대 링크 줄: 켜기/끄기 스위치, 링크 복사, 새 링크
function inviteBlock(pageId, status, { onChange, compact = false } = {}) {
  let busy = false;
  const toggle = h('input', { type: 'checkbox', class: 'switch', role: 'switch', checked: !!status.enabled, 'aria-label': '초대 링크' });
  const urlInput = h('input', { type: 'text', class: 'input share-url', readonly: true, spellcheck: 'false', 'aria-label': '초대 링크 주소', value: inviteUrl(status) });
  const copyBtn = h('button', { type: 'button', class: 'btn btn-primary share-copy' }, icon('copy'), h('span', { text: '링크 복사' }));
  const regenBtn = h('button', { type: 'button', class: 'btn share-copy', title: '새 링크를 만들면 예전 링크는 바로 막힙니다' }, icon('retry'), h('span', { text: '새 링크' }));
  const linkRow = h('div', { class: 'share-link', hidden: !status.enabled }, urlInput, copyBtn, regenBtn);
  const desc = h('span', { class: 'share-row-desc' });
  const syncDesc = () => {
    desc.textContent = status.enabled
      ? '링크를 받은 사람이 로그인 후 참여를 요청할 수 있습니다'
      : '꺼짐 · 새 참여 요청을 받지 않습니다';
  };
  syncDesc();

  const apply = (next) => {
    status = next;
    toggle.checked = !!status.enabled;
    urlInput.value = inviteUrl(status);
    linkRow.hidden = !status.enabled;
    syncDesc();
    if (onChange) onChange(status);
  };
  const run = async (task) => {
    if (busy) return;
    busy = true;
    toggle.disabled = true;
    copyBtn.disabled = true;
    regenBtn.disabled = true;
    try {
      await task();
    } catch (e) {
      toast(e.message, 'error');
      toggle.checked = !!status.enabled;
    } finally {
      busy = false;
      toggle.disabled = false;
      copyBtn.disabled = false;
      regenBtn.disabled = false;
    }
  };
  toggle.addEventListener('change', () => {
    if (toggle.checked) {
      run(async () => apply(await post(`/api/pages/${pageId}/invite`)));
      return;
    }
    if (!window.confirm('초대 링크를 끌까요?\n지금 링크로는 더 이상 참여를 요청할 수 없습니다. 이미 승인된 팀원은 그대로입니다.')) {
      toggle.checked = true;
      return;
    }
    run(async () => {
      await del(`/api/pages/${pageId}/invite`);
      apply({ enabled: false, url: null });
    });
  });
  regenBtn.addEventListener('click', () => {
    if (!window.confirm('새 링크를 만들까요?\n예전 링크는 바로 막힙니다. 이미 승인된 팀원은 그대로입니다.')) return;
    run(async () => {
      apply(await post(`/api/pages/${pageId}/invite`));
      toast('새 초대 링크를 만들었습니다');
    });
  });
  copyBtn.addEventListener('click', async () => {
    const ok = await copyText(urlInput.value);
    toast(ok ? '초대 링크를 복사했습니다' : '복사하지 못했습니다. 링크를 직접 선택해 복사하세요', ok ? 'info' : 'error');
  });
  urlInput.addEventListener('focus', () => urlInput.select());

  const label = h('label', { class: `share-row${compact ? ' share-row-compact' : ''}` },
    h('span', { class: 'share-row-icon', 'aria-hidden': 'true' }, icon('link')),
    h('span', { class: 'share-row-text' },
      h('span', { class: 'share-row-title', text: '초대 링크' }),
      desc),
    toggle);
  return h('div', { class: 'team-invite' }, label, linkRow);
}

// ---------- 페이지별 "팀원 초대·관리" 대화상자 ----------

export function openTeamDialog(pageId, { title } = {}) {
  const inviteHost = h('div', {}, h('p', { class: 'hint', text: '불러오는 중…' }));
  const requestsHost = h('div', {});
  const membersHost = h('div', {});
  let disposed = false;

  async function load() {
    let invite;
    let members;
    try {
      [invite, members] = await Promise.all([
        get(`/api/pages/${pageId}/invite`),
        get(`/api/pages/${pageId}/members`),
      ]);
    } catch (e) {
      if (!disposed) inviteHost.replaceChildren(h('div', { class: 'alert alert-error', text: e.message }));
      return;
    }
    if (disposed) return;
    if (!inviteHost.dataset.ready) {
      inviteHost.dataset.ready = '1';
      inviteHost.replaceChildren(inviteBlock(pageId, invite));
    }
    const arr = Array.isArray(members) ? members : [];
    const pending = arr.filter((m) => m.status === 'PENDING');
    const active = arr.filter((m) => m.status === 'ACTIVE');
    setChildren(requestsHost, pending.length ? [
      h('h3', { class: 'team-dialog-label', text: `참여 요청 ${pending.length}` }),
      h('div', { class: 'team-list' }, pending.map((m) => requestRow({
        pageId, userId: m.userId, username: m.username, displayName: m.displayName, createdAt: m.createdAt,
      }, { showPage: false, onDone: load }))),
    ] : []);
    setChildren(membersHost, [
      h('h3', { class: 'team-dialog-label', text: `팀원 ${active.length}` }),
      active.length
        ? h('div', { class: 'team-list' }, active.map((m) => memberRow(pageId, m, { onDone: load })))
        : h('p', { class: 'hint team-empty', text: '아직 팀원이 없습니다. 초대 링크를 켜고 팀원에게 보내세요.' }),
    ]);
  }

  const ref = openDialog({
    title: '팀원 초대·관리',
    body: [
      title ? h('div', { class: 'modal-context' }, icon('page'), h('span', { class: 'share-page-title', text: title })) : null,
      inviteHost,
      requestsHost,
      membersHost,
      h('p', { class: 'share-note' },
        '하위 페이지도 함께 공유됩니다. 편집 팀원은 내용 수정과 하위 페이지 추가만 할 수 있고, 삭제·이동·공유 설정은 주인만 할 수 있습니다. ',
        h('a', { href: '#/team', class: 'team-note-link', text: '팀 공유 전체 보기' })),
    ],
    actions: [{ label: '완료', primary: true }],
    className: 'modal-team',
    onClose: () => {
      disposed = true;
    },
  });
  ref.dialog.addEventListener('click', (e) => {
    const target = e.target;
    if (target instanceof Element && target.closest('a[href^="#/"]')) ref.close();
  });
  load();
  return ref;
}

// ---------- #/team 화면 ----------

export function renderTeam(root) {
  let disposed = false;
  const openCards = new Set();
  setDocTitle('팀 공유');
  const startBtn = h('button', { type: 'button', class: 'btn btn-small' }, icon('plus'), '페이지 공유 시작');
  setTopbar(breadcrumbs([{ label: '팀 공유' }]), null);

  const requestsHost = h('div', {}, h('p', { class: 'hint', text: '불러오는 중…' }));
  const mineHost = h('div', {});
  const sharedHost = h('div', {});
  root.appendChild(h('div', { class: 'content list-view team-view' },
    h('h1', { class: 'view-title', text: '팀 공유' }),
    h('p', { class: 'lead', text: '페이지를 팀원과 함께 보고 고칩니다. 초대 링크를 보내면 팀원이 참여를 요청하고, 내가 승인하면 그 페이지와 하위 페이지가 공유됩니다.' }),
    h('section', { class: 'block-section team-section' },
      h('div', { class: 'section-head' }, h('h2', { class: 'section-label', text: '참여 요청' })),
      requestsHost),
    h('section', { class: 'block-section team-section' },
      h('div', { class: 'section-head' }, h('h2', { class: 'section-label', text: '내가 공유한 페이지' }), startBtn),
      mineHost),
    h('section', { class: 'block-section team-section' },
      h('div', { class: 'section-head' }, h('h2', { class: 'section-label', text: '공유받은 페이지' })),
      sharedHost)));

  startBtn.addEventListener('click', async () => {
    const picked = await openPageLinkPicker({ title: '공유할 페이지 고르기' });
    if (!picked || disposed) return;
    try {
      const status = await get(`/api/pages/${picked.id}/invite`);
      if (!status.enabled) await post(`/api/pages/${picked.id}/invite`);
      openCards.add(picked.id);
      toast(`"${picked.title}" 초대 링크를 만들었습니다`);
      await load();
    } catch (e) {
      toast(e.message, 'error');
    }
  });

  function mineCard(item) {
    const members = (item.members || []).filter((m) => m.status === 'ACTIVE');
    const pendingCount = (item.members || []).length - members.length;
    const open = openCards.has(item.pageId);
    const toggleBtn = h('button', {
      type: 'button',
      class: `team-card-toggle${open ? ' open' : ''}`,
      'aria-expanded': String(open),
    }, icon('chevron-right'), h('span', { text: `팀원 ${members.length}명${pendingCount ? ` · 요청 ${pendingCount}` : ''}` }));
    const statePill = h('span', { class: `pill ${item.invite && item.invite.enabled ? 'status-active' : 'status-disabled'}`, text: item.invite && item.invite.enabled ? '링크 켜짐' : '링크 꺼짐' });
    const body = h('div', { class: 'team-card-body', hidden: !open },
      inviteBlock(item.pageId, item.invite || { enabled: false, url: null }, {
        compact: true,
        onChange: (st) => {
          item.invite = st;
          statePill.className = `pill ${st.enabled ? 'status-active' : 'status-disabled'}`;
          statePill.textContent = st.enabled ? '링크 켜짐' : '링크 꺼짐';
        },
      }),
      members.length
        ? h('div', { class: 'team-list' }, members.map((m) => memberRow(item.pageId, m, { onDone: load })))
        : h('p', { class: 'hint team-empty', text: '아직 승인된 팀원이 없습니다.' }));
    toggleBtn.addEventListener('click', () => {
      const next = body.hidden;
      body.hidden = !next;
      toggleBtn.classList.toggle('open', next);
      toggleBtn.setAttribute('aria-expanded', String(next));
      if (next) openCards.add(item.pageId);
      else openCards.delete(item.pageId);
    });
    return h('div', { class: 'team-card' },
      h('div', { class: 'team-card-head' },
        icon('page'),
        h('a', { class: 'team-card-title', href: `#/pages/${item.pageId}`, text: item.title || '제목 없음' }),
        statePill,
        toggleBtn),
      body);
  }

  function sharedRow(s) {
    const pending = s.status === 'PENDING';
    const btn = h('button', { type: 'button', class: 'btn btn-small', text: pending ? '요청 취소' : '나가기' });
    btn.addEventListener('click', () => {
      const msg = pending
        ? `"${s.title}" 참여 요청을 취소할까요?`
        : `"${s.title}"에서 나갈까요? 다시 보려면 초대 링크로 다시 요청해야 합니다.`;
      if (!window.confirm(msg)) return;
      runButton(btn, async () => {
        await del(`/api/team/memberships/${s.pageId}`);
        toast(pending ? '요청을 취소했습니다' : '공유받은 페이지에서 나갔습니다');
        await Promise.all([load(), refreshTeamTree().catch(() => null)]);
      });
    });
    const titleEl = pending
      ? h('span', { class: 'team-name', text: s.title || '제목 없음' })
      : h('a', { class: 'team-name team-page-link', href: `#/pages/${s.pageId}`, text: s.title || '제목 없음' });
    return h('div', { class: 'team-row' },
      h('span', { class: 'team-page-icon', 'aria-hidden': 'true' }, icon('page')),
      h('span', { class: 'team-who' }, titleEl,
        h('span', { class: 'team-sub' }, h('span', { text: `${s.ownerName}님의 페이지` }))),
      h('div', { class: 'team-actions' },
        pending
          ? h('span', { class: 'pill status-pending', text: '승인 대기' })
          : h('span', { class: `pill ${s.role === 'EDIT' ? 'status-active' : 'status-disabled'}`, text: ROLE_LABEL[s.role] || s.role }),
        btn));
  }

  async function load() {
    let data;
    try {
      data = await get('/api/team/overview');
    } catch (e) {
      if (!disposed) requestsHost.replaceChildren(h('div', { class: 'alert alert-error', text: e.message }));
      return;
    }
    if (disposed) return;
    const requests = data.requests || [];
    shownRequestCount = requests.length;
    const mine = data.myShared || [];
    const shared = data.sharedWithMe || [];
    setChildren(requestsHost, requests.length
      ? h('div', { class: 'team-list' }, requests.map((r) => requestRow(r)))
      : h('p', { class: 'hint team-empty', text: '새 요청이 없습니다.' }));
    setChildren(mineHost, mine.length
      ? h('div', { class: 'team-cards' }, mine.map(mineCard))
      : h('p', { class: 'hint team-empty', text: '아직 공유한 페이지가 없습니다. "페이지 공유 시작"으로 초대 링크를 만드세요.' }));
    setChildren(sharedHost, shared.length
      ? h('div', { class: 'team-list' }, shared.map(sharedRow))
      : h('p', { class: 'hint team-empty', text: '공유받은 페이지가 없습니다. 팀원에게 초대 링크를 받아 여세요.' }));
  }

  // 배지 새로고침(1분마다)이 요청 수 변화를 알려 줄 때만 다시 그린다 (편집 중인 선택 상자를 흔들지 않게)
  let shownRequestCount = -1;
  const onRequests = (e) => {
    const list = (e.detail && e.detail.requests) || [];
    if (list.length !== shownRequestCount) load();
  };
  window.addEventListener('studynote:team-requests', onRequests);
  load();

  return {
    cleanup() {
      disposed = true;
      window.removeEventListener('studynote:team-requests', onRequests);
    },
  };
}

export { ROLE_LABEL, ROLE_SHORT };
