// Hash router, header, session bootstrap.
import { api, ApiError, session, setUnauthorizedHandler } from './api.js';
import { h, showBanner, clearBanner, takeFlash } from './util.js';
import { renderLogin } from './views/login.js';
import { renderToday } from './views/today.js';
import { renderRepDay } from './views/repday.js';
import { renderVisit } from './views/visit.js';
import { renderManualNew } from './views/manual.js';
import { renderScorecard } from './views/scorecard.js';
import { renderFlags } from './views/flags.js';
import { renderSites, renderSiteEditor } from './views/sites.js';
import { renderDevices } from './views/devices.js';
import { renderSettings } from './views/settings.js';

const DATE = '(\\d{4}-\\d{2}-\\d{2})';
const ROUTES = [
  { re: /^\/login$/, view: renderLogin, pub: true, title: 'Log in' },
  { re: /^\/(?:today)?$/, view: renderToday, nav: 'today', title: 'Today' },
  { re: new RegExp(`^/rep/([^/]+)/${DATE}$`), view: renderRepDay, nav: 'today', title: 'Rep day' },
  { re: /^\/visit\/([^/]+)$/, view: renderVisit, nav: 'today', title: 'Visit' },
  { re: /^\/manual\/new$/, view: renderManualNew, nav: 'today', title: 'Add manual visit' },
  { re: /^\/scorecard$/, view: renderScorecard, nav: 'scorecard', title: 'Scorecard' },
  { re: /^\/flags$/, view: renderFlags, nav: 'flags', title: 'Flags' },
  { re: /^\/sites$/, view: renderSites, nav: 'sites', title: 'Sites' },
  { re: /^\/sites\/([^/]+)$/, view: renderSiteEditor, nav: 'sites', title: 'Site editor' },
  { re: /^\/devices$/, view: renderDevices, nav: 'devices', title: 'Devices & enrolment' },
  { re: /^\/settings$/, view: renderSettings, nav: 'settings', title: 'Settings' },
];

const main = document.getElementById('main');
let current = null;
let returnTo = null;

function parseHash() {
  const raw = location.hash.replace(/^#/, '') || '/today';
  const qi = raw.indexOf('?');
  const path = qi >= 0 ? raw.slice(0, qi) : raw;
  const query = new URLSearchParams(qi >= 0 ? raw.slice(qi + 1) : '');
  return { raw, path, query };
}

function makeCtx() {
  const cleanups = [];
  const ctx = {
    alive: true,
    onCleanup(fn) { cleanups.push(fn); },
    interval(fn, ms) {
      const id = setInterval(fn, ms);
      cleanups.push(() => clearInterval(id));
      return id;
    },
    error(err) {
      if (!ctx.alive) return;
      if (err instanceof ApiError && err.status === 401) return;
      showBanner(err && err.message ? err.message : String(err));
    },
    destroy() {
      ctx.alive = false;
      for (const fn of cleanups.splice(0)) {
        try { fn(); } catch (e) { console.error(e); }
      }
    },
  };
  return ctx;
}

export function navigate(hash) {
  if (location.hash === hash) route();
  else location.hash = hash;
}

function renderHeader(navKey) {
  const bar = document.getElementById('topbar');
  const who = document.getElementById('who');
  if (!session.user) {
    bar.hidden = true;
    return;
  }
  bar.hidden = false;
  who.textContent = `${session.user.username} (${session.user.role})`;
  for (const a of bar.querySelectorAll('[data-nav]')) {
    if (a.dataset.nav === navKey) a.setAttribute('aria-current', 'page');
    else a.removeAttribute('aria-current');
  }
}

async function route() {
  const { raw, path, query } = parseHash();
  let match = null;
  let params = [];
  for (const r of ROUTES) {
    const m = path.match(r.re);
    if (m) {
      match = r;
      try { params = m.slice(1).map((x) => decodeURIComponent(x)); } catch { match = null; }
      break;
    }
  }
  if (current) current.destroy();
  clearBanner();
  const flash = takeFlash();
  if (flash) showBanner(flash.message, flash.kind);
  const ctx = makeCtx();
  current = ctx;

  if (match && !match.pub && !session.user) {
    returnTo = raw;
    location.hash = '#/login';
    return;
  }
  if (match && match.pub && session.user) {
    location.hash = '#/today';
    return;
  }
  renderHeader(match ? match.nav : null);
  const container = h('section', { class: 'view' });
  main.replaceChildren(container);

  if (!match) {
    document.title = 'Not found · Field Visit Tracker';
    container.append(h('h1', null, 'Page not found'), h('p', null, h('a', { href: '#/today' }, 'Go to Today')));
    return;
  }
  document.title = `${match.title} · Field Visit Tracker`;
  try {
    await match.view(container, {
      params, query, ctx, navigate,
      onLogin: () => {
        const target = returnTo && !returnTo.startsWith('/login') ? `#${returnTo}` : '#/today';
        returnTo = null;
        navigate(target);
      },
    });
  } catch (e) {
    ctx.error(e);
  }
  if (ctx.alive) {
    const h1 = container.querySelector('h1');
    if (h1 && document.activeElement === document.body) {
      h1.tabIndex = -1;
      h1.focus({ preventScroll: true });
    }
  }
}

setUnauthorizedHandler(() => {
  renderHeader(null);
  const { raw, path } = parseHash();
  if (path !== '/login') {
    returnTo = raw;
    location.hash = '#/login';
  }
});

document.getElementById('logout').addEventListener('click', async () => {
  try {
    await api('POST', '/auth/logout', { noRedirect: true });
  } catch (e) {
    if (!(e instanceof ApiError && e.status === 401)) showBanner(e.message);
  }
  session.clear();
  renderHeader(null);
  navigate('#/login');
});

document.getElementById('skip').addEventListener('click', () => {
  const h1 = main.querySelector('h1');
  const target = h1 || main;
  target.tabIndex = -1;
  target.focus();
});

window.addEventListener('hashchange', route);

async function boot() {
  let bootError = null;
  try {
    const me = await api('GET', '/auth/me', { noRedirect: true });
    session.set(me.user, me.csrf_token);
  } catch (e) {
    if (!(e instanceof ApiError && e.status === 401)) bootError = e;
  }
  await route();
  if (bootError) showBanner(bootError.message);
}

boot();
