// fetch 래퍼와 화면 공통 도우미 (DOM 생성, 대화상자, 알림, 형식 변환)

function readMeta(name) {
  const m = document.querySelector(`meta[name="${name}"]`);
  return m ? m.getAttribute('content') : null;
}

const csrfToken = readMeta('_csrf');
const csrfHeader = readMeta('_csrf_header');

export class ApiError extends Error {
  constructor(message, status, data) {
    super(message);
    this.name = 'ApiError';
    this.status = status;
    this.data = data;
  }
}

let redirectingToLogin = false;

function goLogin() {
  if (redirectingToLogin) return;
  redirectingToLogin = true;
  location.href = '/login';
}

export async function api(method, url, body, options = {}) {
  const headers = { Accept: 'application/json' };
  const init = { method, headers, credentials: 'same-origin' };
  if (method !== 'GET' && method !== 'HEAD' && csrfToken && csrfHeader) {
    headers[csrfHeader] = csrfToken;
  }
  if (body instanceof FormData) {
    init.body = body;
  } else if (body !== undefined) {
    headers['Content-Type'] = 'application/json';
    init.body = JSON.stringify(body);
  }
  if (options.signal) init.signal = options.signal;
  if (options.keepalive) init.keepalive = true;

  let res;
  try {
    res = await fetch(url, init);
  } catch (e) {
    if (e && e.name === 'AbortError') throw e;
    throw new ApiError('서버에 연결할 수 없습니다', 0);
  }

  if (res.status === 401 || (res.redirected && new URL(res.url).pathname === '/login')) {
    goLogin();
    throw new ApiError('로그인이 필요합니다', 401);
  }
  if (res.status === 204) return null;

  const text = await res.text();
  let data = null;
  if (text) {
    try {
      data = JSON.parse(text);
    } catch {
      data = null;
    }
  }
  if (!res.ok) {
    const message = data && typeof data.error === 'string' && data.error
      ? data.error
      : `요청에 실패했습니다 (${res.status})`;
    throw new ApiError(message, res.status, data);
  }
  return data;
}

export const get = (url, options) => api('GET', url, undefined, options);
export const post = (url, body, options) => api('POST', url, body, options);
export const put = (url, body, options) => api('PUT', url, body, options);
export const patch = (url, body, options) => api('PATCH', url, body, options);
export const del = (url, options) => api('DELETE', url, undefined, options);

// ---------- DOM 도우미 ----------

const PROP_KEYS = new Set(['value', 'checked', 'disabled', 'selected', 'hidden', 'open', 'multiple']);

export function h(tag, props) {
  const children = Array.prototype.slice.call(arguments, 2);
  const el = document.createElement(tag);
  if (props) {
    for (const [key, value] of Object.entries(props)) {
      if (value === null || value === undefined || value === false) continue;
      if (key === 'class') el.className = value;
      else if (key === 'text') el.textContent = value;
      else if (key === 'dataset') Object.assign(el.dataset, value);
      else if (key === 'style' && typeof value === 'object') Object.assign(el.style, value);
      else if (key.startsWith('on') && typeof value === 'function') el.addEventListener(key.slice(2).toLowerCase(), value);
      else if (PROP_KEYS.has(key)) el[key] = value;
      else el.setAttribute(key, value === true ? '' : String(value));
    }
  }
  appendChildren(el, children);
  return el;
}

function appendChildren(el, children) {
  for (const child of children) {
    if (child === null || child === undefined || child === false) continue;
    if (Array.isArray(child)) appendChildren(el, child);
    else if (child instanceof Node) el.appendChild(child);
    else el.appendChild(document.createTextNode(String(child)));
  }
}

export function setChildren(el, children) {
  el.replaceChildren();
  appendChildren(el, Array.isArray(children) ? children : [children]);
  return el;
}

export function isDarkMode() {
  return !!(window.matchMedia && window.matchMedia('(prefers-color-scheme: dark)').matches);
}

export function setDocTitle(title) {
  document.title = title ? `${title} · StudyNote` : 'StudyNote';
}

// 에디터 미리보기·뷰어 안의 링크: #/ 내부 링크는 SPA 이동, 외부 링크는 새 탭
export function handleContentLinks(container) {
  container.addEventListener('click', (e) => {
    const target = e.target;
    if (!(target instanceof Element)) return;
    const a = target.closest('a[href]');
    if (!a || !container.contains(a)) return;
    if (a.closest('[contenteditable="true"]') && !(e.ctrlKey || e.metaKey)) return;
    const href = a.getAttribute('href') || '';
    if (href.startsWith('#/')) {
      e.preventDefault();
      e.stopPropagation();
      location.hash = href.slice(1);
      return;
    }
    if (href.startsWith('#')) return;
    e.preventDefault();
    e.stopPropagation();
    let url;
    try {
      url = new URL(a.href, location.href);
    } catch {
      return;
    }
    if (url.origin === location.origin) {
      window.open(url.href, '_blank', 'noopener');
      return;
    }
    if (url.protocol === 'http:' || url.protocol === 'https:' || url.protocol === 'mailto:') {
      const w = window.open(url.href, '_blank', 'noopener,noreferrer');
      if (w) w.opener = null;
    }
  }, true);
}

// ---------- 아이콘 (16px, 선 1.5, currentColor) ----------

const ICONS = {
  search: '<circle cx="7" cy="7" r="4.25"/><path d="M10.25 10.25L13.5 13.5"/>',
  plus: '<path d="M8 3.25v9.5M3.25 8h9.5"/>',
  more: '<circle cx="3.5" cy="8" r="1.1" fill="currentColor" stroke="none"/><circle cx="8" cy="8" r="1.1" fill="currentColor" stroke="none"/><circle cx="12.5" cy="8" r="1.1" fill="currentColor" stroke="none"/>',
  'chevron-right': '<path d="M6.25 4l4 4-4 4"/>',
  'chevron-down': '<path d="M4.5 6.25l3.5 3.5 3.5-3.5"/>',
  page: '<path d="M4.25 1.75h5l2.5 2.5v10h-7.5z"/><path d="M9.25 1.75v2.5h2.5M6.25 8h3.5M6.25 10.75h3.5"/>',
  mic: '<rect x="6" y="1.75" width="4" height="8" rx="2"/><path d="M3.5 7.75a4.5 4.5 0 0 0 9 0M8 12.25v2"/>',
  wave: '<path d="M2.5 7v2M5.25 5v6M8 2.5v11M10.75 5v6M13.5 7v2"/>',
  import: '<path d="M8 2.25v7.5M5 7l3 3 3-3M2.75 11v2.75h10.5V11"/>',
  menu: '<path d="M2.5 4.25h11M2.5 8h11M2.5 11.75h11"/>',
  stop: '<rect x="4" y="4" width="8" height="8" rx="1.5" fill="currentColor" stroke="none"/>',
  trash: '<path d="M2.75 4.25h10.5M6.25 4.25v-1.5h3.5v1.5M4.25 4.25l.6 9.5h6.3l.6-9.5"/>',
  move: '<path d="M2.5 8h8M8 5l3 3-3 3M13.5 2.75v10.5"/>',
  link: '<path d="M7 9a2.5 2.5 0 0 0 3.54 0l2-2A2.5 2.5 0 0 0 9 3.46l-.75.75"/><path d="M9 7a2.5 2.5 0 0 0-3.54 0l-2 2A2.5 2.5 0 0 0 7 12.54l.75-.75"/>',
  home: '<path d="M2.25 7.25L8 2.5l5.75 4.75"/><path d="M3.75 6.25v7h8.5v-7"/>',
  logout: '<path d="M6.5 13.25h-3v-10.5h3M10 5l3 3-3 3M13 8H6.5"/>',
  lock: '<rect x="3.25" y="7" width="9.5" height="6.25" rx="1.25"/><path d="M5.5 7V5a2.5 2.5 0 015 0v2"/>',
  key: '<circle cx="5.5" cy="10.5" r="2.5"/><path d="M7.25 8.75l5.5-5.5M10.5 5.5l1.5 1.5"/>',
  retry: '<path d="M13 8a5 5 0 1 1-1.46-3.54"/><path d="M12.5 2v3h-3"/>',
  close: '<path d="M4 4l8 8M12 4l-8 8"/>',
  share: '<path d="M8 10V2.25M5.25 5L8 2.25 10.75 5"/><path d="M5.5 7.25H3.75v6.5h8.5v-6.5H10.5"/>',
  globe: '<circle cx="8" cy="8" r="5.75"/><path d="M2.25 8h11.5M8 2.25c1.6 1.6 2.4 3.5 2.4 5.75S9.6 12.15 8 13.75M8 2.25C6.4 3.85 5.6 5.75 5.6 8s.8 4.15 2.4 5.75"/>',
  people: '<circle cx="6" cy="5.5" r="2.25"/><path d="M2 13c.4-2.3 2-3.5 4-3.5s3.6 1.2 4 3.5"/><path d="M11 4.25a2 2 0 010 3.5M12.5 9.75c.9.5 1.4 1.6 1.5 3.25"/>',
  copy: '<rect x="5.25" y="5.25" width="8" height="8" rx="1.5"/><path d="M10.75 5.25v-1.5a1 1 0 0 0-1-1h-6a1 1 0 0 0-1 1v6a1 1 0 0 0 1 1h1.5"/>',
};

const SVG_NS = 'http://www.w3.org/2000/svg';

export function icon(name, size = 16) {
  const svg = document.createElementNS(SVG_NS, 'svg');
  svg.setAttribute('viewBox', '0 0 16 16');
  svg.setAttribute('width', String(size));
  svg.setAttribute('height', String(size));
  svg.setAttribute('fill', 'none');
  svg.setAttribute('stroke', 'currentColor');
  svg.setAttribute('stroke-width', '1.5');
  svg.setAttribute('stroke-linecap', 'round');
  svg.setAttribute('stroke-linejoin', 'round');
  svg.setAttribute('aria-hidden', 'true');
  svg.setAttribute('focusable', 'false');
  svg.setAttribute('class', `icon icon-${name}`);
  svg.innerHTML = ICONS[name] || '';
  return svg;
}

// 아이콘만 있는 버튼 (aria-label 필수)
export function iconButton(name, label, props = {}) {
  const cls = props.class ? `icon-btn ${props.class}` : 'icon-btn';
  return h('button', { type: 'button', title: label, ...props, class: cls, 'aria-label': label }, icon(name));
}

// ---------- 팝오버 메뉴 ----------

let menuState = null;

export function closeMenu(restoreFocus = false) {
  const st = menuState;
  if (!st) return;
  menuState = null;
  document.removeEventListener('pointerdown', st.onPointer, true);
  document.removeEventListener('keydown', st.onKey, true);
  window.removeEventListener('resize', st.onDismiss);
  document.removeEventListener('scroll', st.onScroll, true);
  st.menu.remove();
  st.anchor.setAttribute('aria-expanded', 'false');
  st.anchor.classList.remove('menu-open');
  const holder = st.anchor.closest('.tree-row');
  if (holder) holder.classList.remove('menu-open');
  if (restoreFocus && st.anchor.isConnected) st.anchor.focus();
}

export function isMenuOpenFor(anchor) {
  return !!menuState && menuState.anchor === anchor;
}

// items: [{ label, icon, danger, disabled, onClick } | { separator: true } | null]
export function openMenu(anchor, items, { align = 'left' } = {}) {
  if (isMenuOpenFor(anchor)) {
    closeMenu(true);
    return null;
  }
  closeMenu();
  const menu = h('div', { class: 'menu', role: 'menu' });
  for (const it of items) {
    if (!it) continue;
    if (it.separator) {
      menu.appendChild(h('div', { class: 'menu-sep', role: 'separator' }));
      continue;
    }
    const btn = h('button', {
      type: 'button',
      class: `menu-item${it.danger ? ' danger' : ''}`,
      role: 'menuitem',
      disabled: !!it.disabled,
    }, it.icon ? icon(it.icon) : null, h('span', { class: 'menu-label', text: it.label }));
    btn.addEventListener('click', () => {
      closeMenu(true);
      if (it.onClick) it.onClick();
    });
    menu.appendChild(btn);
  }
  document.body.appendChild(menu);

  const r = anchor.getBoundingClientRect();
  const mw = menu.offsetWidth;
  const mh = menu.offsetHeight;
  let left = align === 'right' ? r.right - mw : r.left;
  left = Math.max(8, Math.min(left, window.innerWidth - mw - 8));
  let top = r.bottom + 4;
  if (top + mh > window.innerHeight - 8 && r.top - mh - 4 > 8) top = r.top - mh - 4;
  menu.style.left = `${Math.round(left)}px`;
  menu.style.top = `${Math.round(top)}px`;

  const focusables = () => Array.from(menu.querySelectorAll('.menu-item:not(:disabled)'));
  const st = {
    anchor,
    menu,
    onPointer: (e) => {
      if (!menu.contains(e.target) && !anchor.contains(e.target)) closeMenu();
    },
    onKey: (e) => {
      if (e.key === 'Escape') {
        e.preventDefault();
        e.stopPropagation();
        closeMenu(true);
      } else if (e.key === 'ArrowDown' || e.key === 'ArrowUp') {
        e.preventDefault();
        const list = focusables();
        if (!list.length) return;
        const i = list.indexOf(document.activeElement);
        const next = e.key === 'ArrowDown' ? (i + 1) % list.length : (i - 1 + list.length) % list.length;
        list[next].focus();
      } else if (e.key === 'Tab') {
        closeMenu();
      }
    },
    onDismiss: () => closeMenu(),
    onScroll: (e) => {
      if (!menu.contains(e.target)) closeMenu();
    },
  };
  menuState = st;
  anchor.setAttribute('aria-expanded', 'true');
  anchor.classList.add('menu-open');
  const holder = anchor.closest('.tree-row');
  if (holder) holder.classList.add('menu-open');
  document.addEventListener('pointerdown', st.onPointer, true);
  document.addEventListener('keydown', st.onKey, true);
  window.addEventListener('resize', st.onDismiss);
  document.addEventListener('scroll', st.onScroll, true);
  const first = focusables()[0];
  if (first) first.focus({ preventScroll: true });
  return { close: () => closeMenu() };
}

// ---------- 상단 바 (브레드크럼 + 동작 버튼) ----------

// items: [{ label, href }] — 마지막 항목은 현재 위치(링크 아님)
export function breadcrumbs(items) {
  const nav = h('nav', { class: 'breadcrumbs', 'aria-label': '위치' });
  fillBreadcrumbs(nav, items);
  return nav;
}

export function fillBreadcrumbs(nav, items) {
  const parts = [];
  items.forEach((it, i) => {
    if (i > 0) parts.push(h('span', { class: 'crumb-sep', 'aria-hidden': 'true', text: '/' }));
    const last = i === items.length - 1;
    if (it.href && !last) parts.push(h('a', { class: 'crumb', href: it.href, text: it.label }));
    else parts.push(h('span', { class: 'crumb crumb-current', 'aria-current': last ? 'page' : null, text: it.label }));
  });
  nav.replaceChildren(...parts);
}

export function setTopbar(left, right) {
  const slot = document.getElementById('topbar-slot');
  if (!slot) return;
  slot.replaceChildren(
    h('div', { class: 'topbar-left' }, left || null),
    h('div', { class: 'topbar-right' }, right || null));
}

// ---------- 대화상자 ----------

export function openDialog({ title, body, actions = [], className = '', onClose, dismissible = true } = {}) {
  const bodyEl = h('div', { class: 'modal-body' }, body);
  const actionsEl = h('div', { class: 'modal-actions' });
  const dialog = h('dialog', { class: `modal ${className}`.trim() },
    h('div', { class: 'modal-inner' },
      title ? h('h2', { class: 'modal-title', text: title }) : null,
      bodyEl,
      actionsEl));

  let closed = false;
  const close = () => {
    if (closed) return;
    closed = true;
    if (dialog.open) dialog.close();
    dialog.remove();
    if (onClose) onClose();
  };

  let primaryBtn = null;
  for (const action of actions) {
    const btn = h('button', {
      type: 'button',
      class: `btn ${action.primary ? 'btn-primary' : ''} ${action.danger ? 'btn-danger' : ''}`.trim(),
      text: action.label,
    });
    btn.addEventListener('click', async () => {
      if (!action.onClick) {
        close();
        return;
      }
      btn.disabled = true;
      try {
        const result = await action.onClick({ close, button: btn, dialog });
        if (result !== false) close();
      } finally {
        btn.disabled = false;
      }
    });
    if (action.primary) primaryBtn = btn;
    actionsEl.appendChild(btn);
  }

  dialog.addEventListener('cancel', (e) => {
    e.preventDefault();
    if (dismissible) close();
  });
  dialog.addEventListener('click', (e) => {
    if (e.target === dialog && dismissible) close();
  });
  dialog.addEventListener('keydown', (e) => {
    if (e.key === 'Enter' && primaryBtn && !e.isComposing && e.target instanceof HTMLInputElement
      && e.target.type !== 'radio' && e.target.type !== 'checkbox') {
      e.preventDefault();
      primaryBtn.click();
    }
  });

  document.body.appendChild(dialog);
  dialog.showModal();
  return { dialog, close, body: bodyEl };
}

// ---------- 알림 ----------

let toastHost = null;

export function toast(message, kind = 'info', ms = 4000) {
  if (!toastHost) {
    toastHost = h('div', { class: 'toast-host', role: 'status', 'aria-live': 'polite' });
    document.body.appendChild(toastHost);
  }
  const el = h('div', { class: `toast toast-${kind}`, text: message });
  toastHost.appendChild(el);
  setTimeout(() => {
    el.classList.add('toast-out');
    setTimeout(() => el.remove(), 300);
  }, ms);
}

// ---------- 형식 변환 ----------

// 서버는 타임존 없는 ISO 문자열(서울 기준)을 보냄 → 문자열 그대로 잘라 표시
export function formatDateTime(iso) {
  if (!iso || typeof iso !== 'string') return '';
  return iso.slice(0, 16).replace('T', ' ');
}

export function parseLocalIso(iso) {
  if (!iso || typeof iso !== 'string') return NaN;
  const m = iso.match(/^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2})(?::(\d{2}))?/);
  if (!m) return NaN;
  return new Date(Number(m[1]), Number(m[2]) - 1, Number(m[3]), Number(m[4]), Number(m[5]), Number(m[6] || 0)).getTime();
}

export function formatDuration(ms) {
  const total = Math.max(0, Math.floor(ms / 1000));
  const hh = Math.floor(total / 3600);
  const mm = Math.floor((total % 3600) / 60);
  const ss = total % 60;
  return `${String(hh).padStart(2, '0')}:${String(mm).padStart(2, '0')}:${String(ss).padStart(2, '0')}`;
}

// 관리자 여부 (서버가 body data-admin에 넣어줌). 화면 표시용이고, 실제 권한은 서버가 검사한다.
export function isAdmin() {
  return document.body.dataset.admin === 'true';
}

// 녹음 가능 여부 (관리자이거나 관리자가 녹음을 허락한 사용자). 화면 표시용이고, 녹음 시작은 서버가 다시 검사한다.
export function canRecord() {
  return document.body.dataset.canRecord === 'true';
}
