// 내 계정: 비밀번호 변경, 임시 비밀번호로 로그인했을 때 변경 강제
import { get, post, h, toast, openDialog } from './api.js';

function passwordField(label, autocomplete) {
  const input = h('input', { type: 'password', autocomplete, required: true, maxlength: '72' });
  const wrap = h('label', { class: 'field' }, h('span', { text: label }), input);
  return { wrap, input };
}

export function openChangePasswordDialog({ forced = false } = {}) {
  const current = passwordField(forced ? '임시 비밀번호' : '현재 비밀번호', 'current-password');
  const next = passwordField('새 비밀번호 (8자 이상)', 'new-password');
  const confirm = passwordField('새 비밀번호 확인', 'new-password');
  const errorBox = h('div', { class: 'alert alert-error', hidden: true });

  const body = [
    forced
      ? h('p', { class: 'muted', text: '관리자가 비밀번호를 초기화했습니다. 계속 쓰려면 새 비밀번호를 정하세요.' })
      : null,
    errorBox,
    current.wrap,
    next.wrap,
    confirm.wrap,
  ];

  function showError(message) {
    errorBox.textContent = message;
    errorBox.hidden = false;
  }

  const actions = [];
  if (!forced) actions.push({ label: '취소' });
  actions.push({
    label: '비밀번호 바꾸기',
    primary: true,
    onClick: async () => {
      errorBox.hidden = true;
      const cur = current.input.value;
      const pw = next.input.value;
      if (!cur) {
        showError(forced ? '임시 비밀번호를 입력하세요.' : '현재 비밀번호를 입력하세요.');
        current.input.focus();
        return false;
      }
      if (pw.length < 8) {
        showError('새 비밀번호는 8자 이상이어야 합니다.');
        next.input.focus();
        return false;
      }
      if (pw !== confirm.input.value) {
        showError('새 비밀번호 확인이 일치하지 않습니다.');
        confirm.input.focus();
        return false;
      }
      try {
        await post('/api/me/password', { currentPassword: cur, newPassword: pw });
      } catch (e) {
        showError(e.message);
        return false;
      }
      toast('비밀번호를 바꿨습니다', 'info');
      return true;
    },
  });

  const { dialog } = openDialog({
    title: '비밀번호 변경',
    body,
    actions,
    className: 'password-dialog',
    dismissible: !forced,
  });
  setTimeout(() => current.input.focus(), 0);
  return dialog;
}

export async function checkMustChangePassword() {
  try {
    const me = await get('/api/me');
    if (me && me.mustChangePassword) openChangePasswordDialog({ forced: true });
  } catch {
    // 확인 실패는 무시 (다음 접속 때 다시 확인)
  }
}
