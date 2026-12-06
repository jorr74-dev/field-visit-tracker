// Fetch wrapper: same-origin cookie session, CSRF header on every state-changing call, 401 -> login.
// The CSRF token and user live only in memory (never localStorage).

const BASE = 'api/v1';

let currentUser = null;
let csrfToken = null;
let unauthorizedHandler = () => {};
let configPromise = null;
let repsPromise = null;

export const session = {
  get user() { return currentUser; },
  get csrf() { return csrfToken; },
  get isAdmin() { return !!currentUser && currentUser.role === 'admin'; },
  set(user, csrf) { currentUser = user; csrfToken = csrf; },
  clear() { currentUser = null; csrfToken = null; configPromise = null; repsPromise = null; },
};

export function setUnauthorizedHandler(fn) { unauthorizedHandler = fn; }

// ------------------------------------------------------------------ server clock
// Live timers use server time, not the viewer's clock. Every response's Date header gives a coarse estimate
// (1 s resolution); a body `now_ms` (Today board) refines it via noteServerNow().
let skewMs = 0;

export function serverNow() { return Date.now() + skewMs; }

export function noteServerNow(ms) {
  if (typeof ms === 'number' && Number.isFinite(ms)) skewMs = ms - Date.now();
}

function noteDateHeader(res) {
  const dh = res.headers.get('Date');
  if (!dh) return;
  const t = Date.parse(dh);
  if (Number.isFinite(t)) {
    const est = t + 500 - Date.now(); // header is truncated to the second: assume mid-second
    if (Math.abs(est - skewMs) > 1500) skewMs = est;
  }
}

export class ApiError extends Error {
  constructor(status, message) {
    super(message);
    this.name = 'ApiError';
    this.status = status;
  }
}

function detailMessage(data) {
  if (!data || data.detail === undefined || data.detail === null) return '';
  const d = data.detail;
  if (typeof d === 'string') return d;
  if (Array.isArray(d)) {
    return d.map((e) => {
      if (!e || typeof e !== 'object') return String(e);
      const loc = Array.isArray(e.loc) ? e.loc.filter((x) => x !== 'body' && x !== 'query').join('.') : '';
      return `${loc ? `${loc}: ` : ''}${e.msg || 'invalid'}`;
    }).join('; ');
  }
  try { return JSON.stringify(d); } catch { return 'request failed'; }
}

/**
 * api('GET', '/mgr/today', {query: {date}})
 * opts.body: JSON body. opts.noRedirect: do not jump to the login view on 401.
 */
export async function api(method, path, opts = {}) {
  const m = method.toUpperCase();
  let url = BASE + path;
  if (opts.query) {
    const p = new URLSearchParams();
    for (const [k, v] of Object.entries(opts.query)) {
      if (v !== undefined && v !== null && v !== '') p.set(k, String(v));
    }
    const qs = p.toString();
    if (qs) url += `?${qs}`;
  }
  const headers = { Accept: 'application/json' };
  if (opts.body !== undefined) headers['Content-Type'] = 'application/json';
  if (m !== 'GET' && m !== 'HEAD' && csrfToken) headers['X-CSRF-Token'] = csrfToken;

  let res;
  try {
    res = await fetch(url, {
      method: m,
      headers,
      credentials: 'same-origin',
      cache: 'no-store',
      body: opts.body !== undefined ? JSON.stringify(opts.body) : undefined,
    });
  } catch {
    throw new ApiError(0, 'Could not reach the server. Check the connection and try again.');
  }

  noteDateHeader(res);
  let data = null;
  const text = await res.text();
  if (text) {
    try { data = JSON.parse(text); } catch { data = null; }
  }

  if (res.status === 401 && !opts.noRedirect) {
    session.clear();
    unauthorizedHandler();
    throw new ApiError(401, detailMessage(data) || 'Not logged in');
  }
  if (!res.ok) {
    let msg = detailMessage(data) || `Request failed (HTTP ${res.status})`;
    if (res.status === 429) {
      const ra = Number(res.headers.get('Retry-After'));
      if (Number.isFinite(ra) && ra > 0) msg += ` (about ${Math.ceil(ra / 60)} min)`;
    }
    throw new ApiError(res.status, msg);
  }
  return data;
}

/** Cached GET /mgr/config (default time zone, work hours). */
export function getConfig(force = false) {
  if (force || !configPromise) {
    configPromise = api('GET', '/mgr/config').catch((e) => { configPromise = null; throw e; });
  }
  return configPromise;
}

export function setConfigCache(cfg) { configPromise = Promise.resolve(cfg); }

/** Cached GET /mgr/reps items. */
export function getReps(force = false) {
  if (force || !repsPromise) {
    repsPromise = api('GET', '/mgr/reps').then((r) => r.items || []).catch((e) => { repsPromise = null; throw e; });
  }
  return repsPromise;
}

export function invalidateReps() { repsPromise = null; }
