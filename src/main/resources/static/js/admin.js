// 관리자 화면: 가입 신청 승인·거절, 계정 정지·해제
import { get, post, patch, del, h, toast, setDocTitle, setTopbar, breadcrumbs, formatDateTime, openDialog } from './api.js';

const STATUS_LABEL = {
  ACTIVE: '사용 중',
  PENDING: '승인 대기',
  DISABLED: '정지',
};

export async function refreshPendingBadge() {
  const badge = document.getElementById('pending-badge');
  if (!badge) return;
  try {
    const res = await get('/api/admin/pending-count');
    const count = res && typeof res.count === 'number' ? res.count : 0;
    badge.textContent = String(count);
    badge.hidden = count === 0;
    badge.title = count ? `승인 대기 ${count}명` : '';
  } catch {
    badge.hidden = true;
  }
}

export function renderAdmin(root) {
  let disposed = false;
  setDocTitle('사용자 관리');
  setTopbar(breadcrumbs([{ label: '사용자 관리' }]), null);

  const listHost = h('div', {}, h('p', { class: 'muted', text: '불러오는 중…' }));
  root.appendChild(h('div', { class: 'content admin-view' },
    h('h1', { class: 'view-title', text: '사용자 관리' }),
    h('p', { class: 'lead', text: '가입 신청을 승인해야 로그인할 수 있습니다. 승인된 사용자는 각자 자기 페이지만 봅니다. 녹음은 "녹음 허용"을 켠 사용자만 할 수 있고, 하루 10시간까지입니다. 받아쓰기·요약은 관리자 녹음이 항상 먼저 처리됩니다.' }),
    listHost));

  async function act(button, fn, doneMessage) {
    button.disabled = true;
    try {
      await fn();
      toast(doneMessage, 'info');
      await load();
      refreshPendingBadge();
    } catch (e) {
      toast(e.message, 'error');
      button.disabled = false;
    }
  }

  function actionButtons(u) {
    if (u.self) return [h('span', { class: 'admin-sub', text: '나' })];
    if (u.role === 'ADMIN') return [h('span', { class: 'admin-sub', text: '관리자' })];
    const buttons = [];
    if (u.status === 'PENDING') {
      const approve = h('button', { type: 'button', class: 'btn btn-small btn-primary', text: '승인' });
      approve.addEventListener('click', () => act(approve,
        () => patch(`/api/admin/users/${u.id}`, { status: 'ACTIVE' }),
        `${u.displayName} 님을 승인했습니다`));
      const reject = h('button', { type: 'button', class: 'btn btn-small btn-danger', text: '거절' });
      reject.addEventListener('click', () => {
        if (!window.confirm(`${u.displayName}(${u.username}) 님의 가입 신청을 거절할까요? 신청 정보가 삭제됩니다.`)) return;
        act(reject, () => del(`/api/admin/users/${u.id}`), '가입 신청을 거절했습니다');
      });
      buttons.push(approve, reject);
    } else if (u.status === 'ACTIVE') {
      const disable = h('button', { type: 'button', class: 'btn btn-small', text: '정지' });
      disable.addEventListener('click', () => {
        if (!window.confirm(`${u.displayName} 님의 계정을 정지할까요? 바로 로그아웃되고, 페이지는 그대로 남습니다.`)) return;
        act(disable, () => patch(`/api/admin/users/${u.id}`, { status: 'DISABLED' }), '계정을 정지했습니다');
      });
      buttons.push(disable);
    } else if (u.status === 'DISABLED') {
      const enable = h('button', { type: 'button', class: 'btn btn-small', text: '정지 해제' });
      enable.addEventListener('click', () => act(enable,
        () => patch(`/api/admin/users/${u.id}`, { status: 'ACTIVE' }),
        '정지를 해제했습니다'));
      buttons.push(enable);
    }
    if (u.status === 'ACTIVE' || u.status === 'DISABLED') {
      const reset = h('button', { type: 'button', class: 'btn btn-small', text: '비번 초기화' });
      reset.addEventListener('click', async () => {
        if (!window.confirm(`${u.displayName} 님의 비밀번호를 임시 비밀번호로 바꿀까요? 지금 쓰던 비밀번호는 더 이상 안 됩니다.`)) return;
        reset.disabled = true;
        try {
          const res = await post(`/api/admin/users/${u.id}/reset-password`, {});
          showTemporaryPassword(u, res.temporaryPassword);
        } catch (e) {
          toast(e.message, 'error');
        } finally {
          reset.disabled = false;
        }
      });
      buttons.push(reset);
    }
    return buttons;
  }

  function showTemporaryPassword(u, temporary) {
    const input = h('input', { type: 'text', class: 'input mono', readOnly: true, value: temporary, 'aria-label': '임시 비밀번호' });
    openDialog({
      title: '임시 비밀번호',
      body: [
        h('p', { text: `${u.displayName}(${u.username}) 님에게 아래 비밀번호를 전달하세요. 이 창을 닫으면 다시 볼 수 없습니다.` }),
        input,
        h('p', { class: 'muted', text: '이 비밀번호로 로그인하면 바로 새 비밀번호를 정하는 화면이 뜹니다.' }),
      ],
      actions: [
        {
          label: '복사',
          onClick: async () => {
            try {
              await navigator.clipboard.writeText(temporary);
            } catch {
              input.select();
              document.execCommand('copy');
            }
            toast('임시 비밀번호를 복사했습니다', 'info');
            return false;
          },
        },
        { label: '닫기', primary: true },
      ],
    });
    setTimeout(() => input.select(), 0);
  }

  function recordCell(u) {
    if (u.self || u.role === 'ADMIN') return h('span', { class: 'admin-sub', text: '항상' });
    if (u.status === 'PENDING') return h('span', { class: 'admin-sub', text: '—' });
    const box = h('input', { type: 'checkbox', checked: !!u.canRecord, 'aria-label': `${u.displayName} 녹음 허용` });
    box.addEventListener('change', async () => {
      const want = box.checked;
      box.disabled = true;
      try {
        await patch(`/api/admin/users/${u.id}`, { canRecord: want });
        u.canRecord = want;
        toast(want
          ? `${u.displayName} 님의 녹음을 허용했습니다. 새로고침하면 녹음 버튼이 보입니다`
          : `${u.displayName} 님의 녹음 허용을 껐습니다. 이미 만든 녹음은 그대로 남습니다`, 'info');
      } catch (e) {
        box.checked = !want;
        toast(e.message, 'error');
      } finally {
        box.disabled = false;
      }
    });
    return h('label', { class: 'rec-toggle' }, box, h('span', { text: '허용' }));
  }

  function row(u) {
    const statusClass = `pill status-${(u.status || 'unknown').toLowerCase()}`;
    return h('tr', {},
      h('td', {},
        h('div', { text: u.displayName }),
        h('div', { class: 'admin-sub', text: u.username })),
      h('td', {}, h('span', { class: statusClass, text: STATUS_LABEL[u.status] || u.status })),
      h('td', {}, recordCell(u)),
      h('td', { class: 'num hide-mobile', text: String(u.pageCount) }),
      h('td', { class: 'hide-mobile admin-sub', text: formatDateTime(u.createdAt) }),
      h('td', {}, h('div', { class: 'admin-actions' }, actionButtons(u))));
  }

  async function load() {
    let users;
    try {
      users = await get('/api/admin/users');
    } catch (e) {
      if (disposed) return;
      listHost.replaceChildren(h('div', { class: 'alert alert-error', text: `사용자 목록을 불러오지 못했습니다: ${e.message}` }));
      return;
    }
    if (disposed) return;
    const order = { PENDING: 0, ACTIVE: 1, DISABLED: 2 };
    users.sort((a, b) => ((order[a.status] ?? 9) - (order[b.status] ?? 9)) || (a.id - b.id));
    listHost.replaceChildren(h('table', { class: 'admin-table' },
      h('thead', {}, h('tr', {},
        h('th', { text: '이름' }),
        h('th', { text: '상태' }),
        h('th', { text: '녹음' }),
        h('th', { class: 'num hide-mobile', text: '페이지' }),
        h('th', { class: 'hide-mobile', text: '가입일' }),
        h('th', {}))),
      h('tbody', {}, users.map(row))));
  }

  load();

  return {
    cleanup() {
      disposed = true;
    },
  };
}
