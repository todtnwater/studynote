// 검색 결과 화면과 "페이지 링크 넣기" 선택 팝업
import { get, h, setChildren, openDialog, setDocTitle, icon, setTopbar, breadcrumbs } from './api.js';
import { getNode, flattenTree } from './tree.js';
import { getTeamNode } from './team.js';

const KIND_LABEL = { PAGE: '페이지', RECORDING: '녹음' };

function tokensOf(q) {
  return (q || '')
    .replace(/[+\-<>()~*"@]/g, ' ')
    .split(/\s+/)
    .map((t) => t.trim())
    .filter(Boolean);
}

function escapeRegex(s) {
  return s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

// 텍스트 노드와 <mark> 요소만으로 하이라이트 (서버 문자열은 HTML로 해석하지 않음)
export function highlight(text, query) {
  const frag = document.createDocumentFragment();
  const source = text || '';
  const tokens = tokensOf(query).sort((a, b) => b.length - a.length);
  if (!tokens.length) {
    frag.appendChild(document.createTextNode(source));
    return frag;
  }
  const re = new RegExp(tokens.map(escapeRegex).join('|'), 'gi');
  let last = 0;
  let m;
  while ((m = re.exec(source)) !== null) {
    if (m[0].length === 0) {
      re.lastIndex += 1;
      continue;
    }
    if (m.index > last) frag.appendChild(document.createTextNode(source.slice(last, m.index)));
    const mark = document.createElement('mark');
    mark.textContent = m[0];
    frag.appendChild(mark);
    last = m.index + m[0].length;
  }
  if (last < source.length) frag.appendChild(document.createTextNode(source.slice(last)));
  return frag;
}

export function renderSearch(query, root) {
  let disposed = false;
  const controller = new AbortController();
  const q = (query || '').trim();
  setDocTitle(q ? `검색: ${q}` : '검색');

  setTopbar(breadcrumbs([{ label: '검색' }]), null);
  const results = h('div', { class: 'search-results' });
  const heading = h('h1', { class: 'view-title' });
  if (q) heading.append('“', h('span', { text: q }), '”');
  else heading.textContent = '검색';
  root.appendChild(h('div', { class: 'content search-view' }, heading, results));

  if (q.length < 2) {
    results.appendChild(h('p', { class: 'lead', text: '검색어를 2자 이상 입력하세요.' }));
  } else {
    results.appendChild(h('p', { class: 'lead', text: '검색 중…' }));
    get(`/api/search?q=${encodeURIComponent(q)}`, { signal: controller.signal })
      .then((data) => {
        if (disposed) return;
        const arr = Array.isArray(data) ? data : [];
        if (!arr.length) {
          setChildren(results, h('p', { class: 'lead', text: '검색 결과가 없습니다.' }));
          return;
        }
        setChildren(results, [
          h('p', { class: 'lead', text: `${arr.length}건${arr.length >= 50 ? ' (최대 50건까지 표시)' : ''}` }),
          h('div', { class: 'row-list' }, arr.map((r) => renderResult(r, q))),
        ]);
      })
      .catch((e) => {
        if (disposed || (e && e.name === 'AbortError')) return;
        setChildren(results, h('div', { class: 'alert alert-error', text: e.message }));
      });
  }

  return {
    cleanup() {
      disposed = true;
      controller.abort();
    },
  };
}

function renderResult(r, q) {
  const isPage = r.kind === 'PAGE';
  const hasPage = r.pageId !== null && r.pageId !== undefined;
  // 공유받은 페이지의 녹음은 녹음 화면(관리자 전용) 대신 그 페이지로 간다
  const href = isPage ? `#/pages/${r.id}` : (r.shared && hasPage ? `#/pages/${r.pageId}` : `#/recordings/${r.id}`);
  let context = null;
  if (!isPage && hasPage) {
    const node = getNode(r.pageId) || getTeamNode(r.pageId);
    context = h('span', { class: 'search-context' }, icon('page', 12), h('span', { text: node ? (node.title || '제목 없음') : `#${r.pageId}` }));
  }
  return h('a', { class: 'search-result', href },
    h('span', { class: 'search-kind', title: KIND_LABEL[r.kind] || r.kind }, icon(isPage ? 'page' : 'wave'),
      h('span', { class: 'sr-only', text: KIND_LABEL[r.kind] || r.kind })),
    h('span', { class: 'search-result-body' },
      h('span', { class: 'search-result-head' },
        h('span', { class: 'search-result-title' }, highlight(r.title || '제목 없음', q)),
        context,
        r.shared ? h('span', { class: 'search-shared', text: '공유받음' }) : null),
      r.snippet ? h('span', { class: 'search-snippet' }, highlight(r.snippet, q)) : null));
}

// 내 페이지 중에서 고르기 → {id, title} 또는 null
export function openPageLinkPicker({ excludeId = null, title = '페이지 링크 넣기' } = {}) {
  return new Promise((resolve) => {
    let picked = null;
    const input = h('input', { type: 'search', class: 'input', placeholder: '페이지 제목으로 찾기', 'aria-label': '페이지 검색' });
    const list = h('div', { class: 'move-list picker-list', role: 'listbox' });
    let dialogRef = null;

    const renderList = () => {
      const term = input.value.trim().toLowerCase();
      const all = flattenTree();
      const rows = [];
      for (const { node, depth } of all) {
        if (node.id === excludeId) continue;
        const title = node.title || '제목 없음';
        if (term && !title.toLowerCase().includes(term)) continue;
        rows.push(h('button', {
          type: 'button',
          class: 'move-option',
          style: { paddingLeft: `${10 + (term ? 0 : depth * 16)}px` },
          onclick: () => {
            picked = { id: node.id, title };
            if (dialogRef) dialogRef.close();
          },
        }, icon('page'), h('span', { class: 'move-option-label' }, highlight(title, term))));
        if (rows.length >= 200) break;
      }
      setChildren(list, rows.length ? rows : h('p', { class: 'hint pad', text: '맞는 페이지가 없습니다.' }));
    };
    input.addEventListener('input', renderList);
    input.addEventListener('keydown', (e) => {
      if (e.key === 'Enter' && !e.isComposing) {
        e.preventDefault();
        e.stopPropagation();
        const first = list.querySelector('button.move-option');
        if (first) first.click();
      }
    });
    renderList();

    dialogRef = openDialog({
      title,
      body: [input, list],
      actions: [{ label: '취소' }],
      className: 'modal-move',
      onClose: () => resolve(picked),
    });
    setTimeout(() => input.focus(), 0);
  });
}
