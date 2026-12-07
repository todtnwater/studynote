// 사이드바 페이지 트리: 펼침 상태 저장, 하위 페이지 추가, 이동, 삭제
import { get, post, patch, del, h, openDialog, toast, icon, openMenu } from './api.js';
import { openShareDialog } from './share-dialog.js';
import { openTeamDialog } from './team.js';

const EXPANDED_KEY = 'studynote.tree.expanded';
const ROOT = 0;

let rootEl = null;
let nodes = [];
let byId = new Map();
let childrenOf = new Map();
let activeId = null;
let expanded = loadExpanded();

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

function index(list) {
  nodes = Array.isArray(list) ? list : [];
  byId = new Map(nodes.map((n) => [n.id, n]));
  childrenOf = new Map();
  for (const n of nodes) {
    const key = n.parentId !== null && n.parentId !== undefined && byId.has(n.parentId) ? n.parentId : ROOT;
    if (!childrenOf.has(key)) childrenOf.set(key, []);
    childrenOf.get(key).push(n);
  }
  for (const arr of childrenOf.values()) {
    arr.sort((a, b) => (a.sortOrder - b.sortOrder) || (a.id - b.id));
  }
}

export function initTree(el) {
  rootEl = el;
  rootEl.addEventListener('click', onTreeClick);
  return refreshTree();
}

export async function refreshTree() {
  const list = await get('/api/pages/tree');
  index(list);
  render();
  emit('studynote:tree-updated', { count: nodes.length });
  return nodes;
}

export function getTreeNodes() {
  return nodes;
}

export function getNode(id) {
  return byId.get(id) || null;
}

export function getChildren(parentId) {
  return childrenOf.get(parentId === null || parentId === undefined ? ROOT : parentId) || [];
}

export function getFirstRootId() {
  const roots = getChildren(null);
  return roots.length ? roots[0].id : null;
}

export function getDescendantIds(id) {
  const result = new Set();
  const stack = [id];
  while (stack.length) {
    const cur = stack.pop();
    for (const child of getChildren(cur)) {
      if (!result.has(child.id)) {
        result.add(child.id);
        stack.push(child.id);
      }
    }
  }
  return result;
}

// 깊이 우선 순서의 [{node, depth}] (exclude에 든 페이지와 그 아래는 제외)
export function flattenTree(exclude = new Set()) {
  const out = [];
  const walk = (parentKey, depth) => {
    for (const n of getChildren(parentKey)) {
      if (exclude.has(n.id)) continue;
      out.push({ node: n, depth });
      walk(n.id, depth + 1);
    }
  };
  walk(null, 0);
  return out;
}

export function setActivePage(id) {
  activeId = id;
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
  render();
  if (rootEl && id !== null) {
    const row = rootEl.querySelector('.tree-row.active');
    if (row && typeof row.scrollIntoView === 'function') row.scrollIntoView({ block: 'nearest' });
  }
}

export function updateTreeTitle(id, title) {
  const n = byId.get(id);
  if (n) n.title = title;
  if (!rootEl) return;
  const link = rootEl.querySelector(`a.tree-link[data-id="${id}"]`);
  if (link) link.textContent = title || '제목 없음';
}

function render() {
  if (!rootEl) return;
  rootEl.replaceChildren();
  if (!nodes.length) {
    rootEl.appendChild(h('p', { class: 'tree-empty', text: '아직 페이지가 없습니다.' }));
    return;
  }
  rootEl.appendChild(renderList(null, 0));
}

function renderList(parentId, depth) {
  const ul = h('ul', { class: 'tree-list', role: depth === 0 ? 'tree' : 'group' });
  for (const n of getChildren(parentId)) {
    const kids = getChildren(n.id);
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
      title,
      'aria-current': n.id === activeId ? 'page' : null,
      dataset: { id: String(n.id) },
      text: title,
    }),
    h('span', { class: 'tree-actions' },
      h('button', {
        type: 'button',
        class: 'tree-act',
        title: '더 보기',
        'aria-label': `${title} 메뉴`,
        'aria-haspopup': 'menu',
        'aria-expanded': 'false',
        dataset: { action: 'menu', id: String(n.id) },
      }, icon('more')),
      h('button', {
        type: 'button',
        class: 'tree-act',
        title: '하위 페이지 추가',
        'aria-label': `${title}에 하위 페이지 추가`,
        dataset: { action: 'add', id: String(n.id) },
      }, icon('plus'))));

    const li = h('li', { class: 'tree-item', role: 'treeitem', 'aria-expanded': kids.length ? String(isOpen) : null }, row);
    if (isOpen) li.appendChild(renderList(n.id, depth + 1));
    ul.appendChild(li);
  }
  return ul;
}

export function pageMenuItems(id, { onLink = null } = {}) {
  return [
    onLink ? { label: '페이지 링크 넣기', icon: 'link', onClick: onLink } : null,
    { label: '하위 페이지 추가', icon: 'plus', onClick: () => createPage(id).catch((err) => toast(err.message, 'error')) },
    { label: '이동', icon: 'move', onClick: () => openMoveDialog(id) },
    { label: '공유', icon: 'share', onClick: () => openPageShare(id) },
    { label: '팀원 초대·관리', icon: 'people', onClick: () => openPageTeam(id) },
    { separator: true },
    { label: '삭제', icon: 'trash', danger: true, onClick: () => deletePage(id).catch((err) => toast(err.message, 'error')) },
  ];
}

export function openPageShare(id) {
  const node = byId.get(id);
  return openShareDialog(id, { title: node ? (node.title || '제목 없음') : null });
}

export function openPageTeam(id) {
  const node = byId.get(id);
  return openTeamDialog(id, { title: node ? (node.title || '제목 없음') : null });
}

function onTreeClick(e) {
  const target = e.target;
  if (!(target instanceof Element)) return;
  const btn = target.closest('button[data-action]');
  if (!btn) return;
  e.preventDefault();
  const id = Number(btn.dataset.id);
  const action = btn.dataset.action;
  if (action === 'toggle') {
    if (expanded.has(id)) expanded.delete(id);
    else expanded.add(id);
    saveExpanded();
    render();
    const again = rootEl.querySelector(`button[data-action="toggle"][data-id="${id}"]`);
    if (again) again.focus();
  } else if (action === 'menu') {
    openMenu(btn, pageMenuItems(id));
  } else if (action === 'add') {
    createPage(id).catch((err) => toast(err.message, 'error'));
  }
}

export async function createPage(parentId) {
  const detail = await post('/api/pages', { parentId: parentId ?? null, title: null });
  if (parentId !== null && parentId !== undefined) {
    expanded.add(parentId);
    saveExpanded();
  }
  await refreshTree();
  emit('studynote:pages-changed', { id: detail.id });
  location.hash = `#/pages/${detail.id}`;
  return detail;
}

function currentRoutePageId() {
  const m = location.hash.match(/^#\/pages\/(\d+)/);
  return m ? Number(m[1]) : null;
}

export async function deletePage(id) {
  const node = byId.get(id);
  const title = node ? (node.title || '제목 없음') : '이 페이지';
  const descendants = getDescendantIds(id);
  const extra = descendants.size ? `\n하위 페이지 ${descendants.size}개도 함께 삭제됩니다.` : '';
  if (!window.confirm(`"${title}" 페이지를 삭제할까요?${extra}\n연결된 녹음은 삭제되지 않고 연결만 해제됩니다.`)) return false;

  const parentId = node ? node.parentId : null;
  await del(`/api/pages/${id}`);
  const removed = new Set(descendants);
  removed.add(id);
  emit('studynote:pages-deleted', { ids: Array.from(removed) });
  await refreshTree();
  emit('studynote:pages-changed', { id });

  const current = currentRoutePageId();
  if (current !== null && removed.has(current)) {
    location.hash = parentId !== null && parentId !== undefined && byId.has(parentId) ? `#/pages/${parentId}` : '#/';
  }
  toast('페이지를 삭제했습니다');
  return true;
}

export function openMoveDialog(id) {
  const node = byId.get(id);
  if (!node) return;
  const exclude = getDescendantIds(id);
  exclude.add(id);
  const currentParent = node.parentId ?? null;

  const list = h('div', { class: 'move-list', role: 'listbox' });
  let dialogRef = null;

  const choose = async (destId) => {
    const sortOrder = getChildren(destId).filter((n) => n.id !== id).length;
    try {
      await patch(`/api/pages/${id}/move`, { parentId: destId, sortOrder });
      if (destId !== null) {
        expanded.add(destId);
        saveExpanded();
      }
      await refreshTree();
      setActivePage(activeId);
      emit('studynote:pages-changed', { id });
      toast('페이지를 옮겼습니다');
      if (dialogRef) dialogRef.close();
    } catch (err) {
      toast(err.message, 'error');
    }
  };

  const option = (label, destId, depth) => {
    const isCurrent = destId === currentParent;
    return h('button', {
      type: 'button',
      class: `move-option ${isCurrent ? 'current' : ''}`.trim(),
      disabled: isCurrent,
      style: { paddingLeft: `${10 + depth * 16}px` },
      onclick: () => choose(destId),
    }, icon(destId === null ? 'home' : 'page'),
    h('span', { class: 'move-option-label', text: label }),
    isCurrent ? h('span', { class: 'move-option-note', text: '현재 위치' }) : null);
  };

  list.appendChild(option('최상위', null, 0));
  for (const { node: n, depth } of flattenTree(exclude)) {
    list.appendChild(option(n.title || '제목 없음', n.id, depth + 1));
  }

  dialogRef = openDialog({
    title: `"${node.title || '제목 없음'}" 옮기기`,
    body: [h('p', { class: 'muted small', text: '새 부모 페이지를 고르세요. 맨 뒤에 붙습니다.' }), list],
    actions: [{ label: '취소' }],
    className: 'modal-move',
  });
}
