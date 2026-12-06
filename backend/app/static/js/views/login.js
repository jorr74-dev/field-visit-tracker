import { api, ApiError, session } from '../api.js';
import { h, showBanner, clearBanner } from '../util.js';

export async function renderLogin(root, { ctx, onLogin }) {
  const user = h('input', { id: 'login-user', name: 'username', autocomplete: 'username', required: true,
    autocapitalize: 'none', spellcheck: 'false', maxlength: '64' });
  const pass = h('input', { id: 'login-pass', name: 'password', type: 'password', autocomplete: 'current-password',
    required: true, maxlength: '256' });
  const btn = h('button', { type: 'submit', class: 'btn primary' }, 'Log in');
  const form = h('form', { class: 'panel login-form', novalidate: true },
    h('h1', null, 'Field Visit Tracker'),
    h('p', { class: 'muted' }, 'Manager dashboard. Sign in with your manager account.'),
    h('div', { class: 'field' }, h('label', { for: 'login-user' }, 'Username'), user),
    h('div', { class: 'field' }, h('label', { for: 'login-pass' }, 'Password'), pass),
    btn);

  form.addEventListener('submit', async (ev) => {
    ev.preventDefault();
    clearBanner();
    if (!user.value.trim() || !pass.value) {
      showBanner('Enter your username and password.');
      return;
    }
    btn.disabled = true;
    btn.textContent = 'Logging in…';
    try {
      const res = await api('POST', '/auth/login', {
        body: { username: user.value.trim(), password: pass.value }, noRedirect: true,
      });
      session.set(res.user, res.csrf_token);
      pass.value = '';
      onLogin();
    } catch (e) {
      if (!ctx.alive) return;
      pass.value = '';
      showBanner(e instanceof ApiError ? e.message : String(e));
      btn.disabled = false;
      btn.textContent = 'Log in';
      pass.focus();
    }
  });

  root.classList.add('view-login');
  root.append(form);
  setTimeout(() => user.focus(), 0);
}
