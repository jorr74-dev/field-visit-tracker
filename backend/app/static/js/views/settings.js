import { api, session, setConfigCache } from '../api.js';
import { h, clearBanner, emptyState, field, fmtDateTime, fmtTz, showBanner, table } from '../util.js';

const WEEKDAYS = [[1, 'Mon'], [2, 'Tue'], [3, 'Wed'], [4, 'Thu'], [5, 'Fri'], [6, 'Sat'], [7, 'Sun']];

// [key, integer?, min, max, unit, plain meaning]. Ranges mirror the server; the server stays authoritative.
const ENGINE_FIELDS = [
  ['near_radius_m', true, 50, 5000, 'm', 'Distance from an account at which the tablet switches to precise, frequent GPS.'],
  ['stop_speed_mps', false, 0.1, 10, 'm/s', 'Below this speed the rep counts as stopped (1.5 m/s is a slow walk).'],
  ['lot_arrive_dwell_s', true, 1, 3600, 's', 'How long the rep must be stopped inside the lot circle before "arrived lot" is recorded. Filters out drive-bys.'],
  ['inside_enter_score', false, 0, 1, 'score', 'Inside score (0 to 1) needed to count as inside the building.'],
  ['inside_exit_score', false, 0, 1, 'score', 'Inside score below which the rep counts as having come out. Must be lower than the enter score.'],
  ['inside_enter_dwell_s', true, 1, 3600, 's', 'How long the score must stay high before "went inside" is recorded. The time is backdated to the start.'],
  ['inside_exit_dwell_s', true, 1, 3600, 's', 'How long the score must stay low before "came out" is recorded. Also backdated.'],
  ['score_ema_alpha', false, 0.01, 1, 'factor', 'Smoothing of the inside score. Lower = steadier but slower to react.'],
  ['lot_depart_grace_s', true, 1, 3600, 's', 'How long the rep must be off the property (or driving) before "left lot" is recorded.'],
  ['gap_timeout_s', true, 30, 7200, 's', 'No location fix for this long during a stop starts a tracking gap.'],
  ['gap_close_visit_s', true, 60, 86400, 's', 'A tracking gap this long closes the visit as TRACKING GAP. Must be longer than the gap timeout.'],
  ['ambiguous_margin_score', false, 0, 1, 'score', 'If two nearby accounts score within this margin, the visit is marked ambiguous until the rep picks one.'],
  ['cn0_drop_db', false, 0.5, 40, 'dB', 'Drop in satellite signal strength counted as full evidence of a roof overhead.'],
  ['wifi_strong_dbm', true, -120, 0, 'dBm', 'A store access point at or above this signal strength is strong evidence of being inside.'],
  ['wifi_learn_min_dbm', true, -120, 0, 'dBm', 'Weakest signal at which an access point can be learned for a store.'],
  ['wifi_learn_min_scans', true, 1, 100, 'scans', 'Scans an access point must appear in during a visit before it is proposed for learning.'],
  ['wifi_learn_min_inside_s', true, 0, 86400, 's', 'Minimum inside time on a visit before its Wi-Fi is proposed for learning.'],
  ['track_sample_min_interval_s', true, 1, 3600, 's', 'Minimum time between uploaded location samples near an account.'],
  ['possible_inside_score', false, 0.2, 0.9, 'score', 'Score at or above which time counts as "possibly inside". Enough possibly-inside time makes a stop UNVERIFIED ("could not confirm entry") instead of LOT ONLY. Lower than the enter score.'],
  ['possible_inside_min_s', true, 60, 3600, 's', 'Total possibly-inside time needed before a stop with no confirmed entry is marked UNVERIFIED rather than LOT ONLY.'],
  ['possible_inside_run_s', true, 0, 600, 's', 'A stretch of possibly-inside readings must last at least this long before any of it counts. Filters out brief GPS jumps.'],
  ['latch_release_min_m', true, 5, 100, 'm', 'After driving, the tablet treats the rep as still in the car until location fixes are at least this far from where the car stopped (and at least 1.5 times the fix\'s accuracy).'],
  ['latch_release_fixes', true, 1, 20, 'fixes', 'How many such fixes in a row, away from where the car stopped, are needed before the rep counts as having left the car.'],
  ['latch_release_hold_s', true, 0, 300, 's', 'Those far-from-the-car fixes must cover at least this much time before the rep counts as having left the car. Stops one GPS jump from releasing.'],
  ['latch_relatch_fixes', true, 1, 20, 'fixes', 'How many fixes in a row back near where the car stopped make the tablet treat the rep as in the car again.'],
  ['relatch_stay_s', true, 0, 600, 's', 'After the rep was detected walking away, a return to the car must last at least this long before they count as in the car again. Fetching something from the car does not end the visit.'],
  ['latch_release_steps', true, 3, 100, 'steps', 'Number of footsteps (from the tablet\'s step sensor) within the window below that counts as "got out and walked".'],
  ['latch_release_steps_window_s', true, 5, 300, 's', 'Time window for counting those footsteps.'],
  ['parked_drop_db', false, 2.0, 6.0, 'dB', 'After the rep gets out and walks, satellite signal this much weaker than it was at the parked car counts as being under a roof (inside). Must be at least 1.0 dB above the return value below.'],
  ['parked_return_window_s', true, 60, 180, 's', 'How long after a walk the tablet checks whether satellite signal is back to the level at the parked car (meaning the rep went back outside to the car).'],
  ['parked_return_db', false, 1.0, 3.0, 'dB', 'Signal within this much of the parked-car level, over that window, counts as "back outside": the inside spell then ends when the walk started. Must be at least 1.0 dB below the drop value above.'],
  ['armed_latch_after_s', true, 30, 600, 's','When the phone first reports "in a vehicle", the rep counts as driving only after this long with no walking or footsteps. Avoids treating a brief misreading as driving.'],
  ['tablet_use_min_s', true, 30, 1800, 's', 'If the rep uses the tablet out of the car at a site for at least this long, the stop is never LOT ONLY, and the store\'s Wi-Fi may be learned from it.'],
  ['seed_min_geo', false, 0, 1, 'score', 'Minimum average position score (0 to 1: how well the fixes sit on the building) required before Wi-Fi seen during tablet use is learned for the store.'],
  ['gnss_baseline_min_speed_mps', false, 1, 10, 'm/s', 'Satellite signal strength is recorded as the "outdoor baseline" only while moving faster than this (3 m/s ≈ 11 km/h), i.e. while driving.'],
];

const ENGINE_LOOKUP = new Map(ENGINE_FIELDS.map((f) => [f[0], f]));

/** "Work window: 07:00 to 01:00 next day (18 h)". Windows may cross midnight; only start == end is invalid. */
function describeWindow(startVal, endVal) {
  const ws = String(startVal || '').slice(0, 5); const we = String(endVal || '').slice(0, 5);
  const m = /^([01]\d|2[0-3]):([0-5]\d)$/;
  const a = m.exec(ws); const b = m.exec(we);
  if (!a || !b) return 'Work window: enter a start and an end time.';
  if (ws === we) return 'Work window: start and end are the same time, which is not allowed.';
  const sMin = Number(a[1]) * 60 + Number(a[2]);
  const eMin = Number(b[1]) * 60 + Number(b[2]);
  const nextDay = eMin < sMin;
  const len = (nextDay ? eMin + 1440 : eMin) - sMin;
  const lenText = `${Math.floor(len / 60)} h${len % 60 ? ` ${String(len % 60).padStart(2, '0')} min` : ''}`;
  return `Work window: ${ws} to ${we}${nextDay ? ' next day' : ''} (${lenText})`
    + `${nextDay ? '. Time after midnight counts toward the day the window started.' : '.'}`;
}

/**
 * Engine keys to show: every key the server reports (defaults, effective, overrides), known keys first in a
 * fixed order, then any key this page has no description for, under its raw name. None can go missing.
 */
function engineKeys(cfg) {
  const fromServer = new Set([
    ...Object.keys(cfg.engine_defaults || {}), ...Object.keys(cfg.engine_effective || {}),
    ...Object.keys(cfg.engine_overrides || {}),
  ]);
  const known = ENGINE_FIELDS.map((f) => f[0]).filter((k) => fromServer.has(k));
  const extra = [...fromServer].filter((k) => !ENGINE_LOOKUP.has(k)).sort();
  return [...known, ...extra];
}

export async function renderSettings(root, { ctx }) {
  root.append(h('div', { class: 'view-head' }, h('h1', null, 'Settings')));
  const cfgHost = h('div', null, h('p', { class: 'muted' }, 'Loading…'));
  root.append(cfgHost);
  const usersHost = h('div');
  if (session.isAdmin) root.append(usersHost);

  const cfg = await api('GET', '/mgr/config');
  if (!ctx.alive) return;
  setConfigCache(cfg);
  drawConfig(cfgHost, cfg, ctx);
  if (session.isAdmin) await drawUsers(usersHost, ctx);
}

function drawConfig(host, cfg, ctx) {
  const dayBoxes = WEEKDAYS.map(([n, label]) => {
    const cb = h('input', { type: 'checkbox', value: String(n), checked: (cfg.work_days || []).includes(n) });
    return { n, cb, el: h('label', { class: 'check day-check' }, cb, ` ${label}`) };
  });
  const start = h('input', { type: 'time', id: 'cf-start', value: cfg.work_start, step: '60' });
  const end = h('input', { type: 'time', id: 'cf-end', value: cfg.work_end, step: '60' });
  const hb = h('input', { type: 'number', id: 'cf-hb', min: '60', max: '3600', step: '1', value: cfg.heartbeat_interval_s });
  const tzIn = h('input', { type: 'number', id: 'cf-tz', min: '-840', max: '840', step: '1', value: cfg.default_tz_offset_min });
  const windowText = h('p', { class: 'note-strong', 'aria-live': 'polite' });
  const updateWindowText = () => { windowText.textContent = describeWindow(start.value, end.value); };
  start.addEventListener('input', updateWindowText);
  end.addEventListener('input', updateWindowText);
  updateWindowText();
  const tzHint = h('span', { class: 'small muted' }, fmtTz(cfg.default_tz_offset_min));
  tzIn.addEventListener('input', () => { tzHint.textContent = Number.isInteger(Number(tzIn.value)) ? fmtTz(Number(tzIn.value)) : ''; });

  const overrides = cfg.engine_overrides || {};
  const defaults = cfg.engine_defaults || {};
  const effective = cfg.engine_effective || {};
  const engInputs = new Map();
  const has = (obj, k) => Object.prototype.hasOwnProperty.call(obj, k);
  const engRows = engineKeys(cfg).map((key) => {
    const known = ENGINE_LOOKUP.get(key);
    // Unknown (newer) server keys: no client-side range; the server validates and its error is shown.
    const [, isInt, min, max, unit, meaning] = known
      || [key, false, null, null, '', 'No description in this dashboard yet; the server checks the allowed range when you save.'];
    const inp = h('input', { type: 'number', step: isInt ? '1' : 'any', min: min == null ? null : String(min),
      max: max == null ? null : String(max), value: has(overrides, key) ? overrides[key] : '', placeholder: 'default',
      'aria-label': `${key} override`, class: 'num-in' });
    engInputs.set(key, { inp, isInt, min, max });
    return h('tr', { class: has(overrides, key) ? 'diff' : '' },
      h('th', { scope: 'row' }, h('code', null, key), h('div', { class: 'small muted' }, meaning)),
      h('td', { class: 'num' }, `${has(defaults, key) ? defaults[key] : '—'}${unit ? ` ${unit}` : ''}`),
      h('td', null, inp),
      h('td', { class: 'num' }, `${has(effective, key) ? effective[key] : '—'}`,
        has(overrides, key) ? h('span', { class: 'chip neutral small-chip' }, 'OVERRIDDEN') : null),
      h('td', { class: 'small muted' }, min == null ? 'checked by server' : `${min} to ${max}`));
  });

  // Parked pair: the server requires effective return <= effective drop - 1.0 dB (override, else default).
  const PAIR_HINT = 'Hint: return must be at least 1.0 dB below drop (parked_return_db ≤ parked_drop_db − 1.0; a box left empty uses its default).';
  const pairNote = h('p', { class: 'small', 'aria-live': 'polite' });
  const effOf = (key) => {
    const e = engInputs.get(key);
    if (e && e.inp.value.trim() !== '') return Number(e.inp.value);
    return has(defaults, key) ? Number(defaults[key]) : NaN;
  };
  function updatePairNote() {
    if (!engInputs.has('parked_drop_db') || !engInputs.has('parked_return_db')) { pairNote.textContent = ''; return; }
    const drop = effOf('parked_drop_db'); const ret = effOf('parked_return_db');
    if (!Number.isFinite(drop) || !Number.isFinite(ret)) { pairNote.textContent = PAIR_HINT; return; }
    const ok = ret <= drop - 1.0 + 1e-9;
    pairNote.textContent = `Parked pair: drop ${drop} dB, return ${ret} dB: ${ok ? 'OK' : 'NOT ALLOWED'}. ${PAIR_HINT}`;
    pairNote.className = ok ? 'small' : 'small note-strong';
  }
  for (const k of ['parked_drop_db', 'parked_return_db']) {
    const e = engInputs.get(k);
    if (e) e.inp.addEventListener('input', updatePairNote);
  }
  updatePairNote();

  const saveBtn = h('button', { type: 'submit', class: 'btn primary' }, 'Save settings');
  const form = h('form', { class: 'form', novalidate: true },
    h('section', { class: 'panel' }, h('h2', null, 'Work days and hours'),
      h('fieldset', { class: 'fieldset' }, h('legend', null, 'Work days'),
        h('p', { class: 'small muted' }, 'Days the tablets track. On other days the tracking service stays off.'),
        h('div', { class: 'day-row' }, dayBoxes.map((d) => d.el))),
      h('div', { class: 'grid-2' },
        field('Work start (24 h, tablet local time)', start, 'Tracking starts at this time on each tablet\'s own clock.'),
        field('Work end (24 h, tablet local time)', end, 'Tracking stops at this time. An end earlier than the start means '
          + 'the next day (for example 07:00 to 01:00); the window then belongs to the day it starts. Start and end cannot be equal.')),
      windowText,
      field('Heartbeat interval (seconds)', hb, 'How often each tablet checks in with battery and permission status (60 to 3600). A rep is flagged when no heartbeat arrives for 30 minutes during work hours.'),
      h('div', { class: 'field' }, h('label', { for: 'cf-tz' }, 'Default time zone offset (minutes from UTC)'), tzIn, tzHint,
        h('div', { class: 'help' }, 'Used to decide "today" and work hours for reps whose tablet has never reported. Arizona is −420. Range −840 to 840.'))),
    h('section', { class: 'panel' }, h('h2', null, 'Detection engine overrides'),
      h('p', { class: 'small muted' }, 'Leave a box empty to use the default. Tablets receive the effective values on their next config fetch. Change these only for a specific reason.'),
      pairNote,
      table(['Setting and meaning', 'Default', 'Override', 'Effective now', 'Allowed'], engRows, 'eng-table')),
    h('div', { class: 'btn-row' }, saveBtn));

  form.addEventListener('submit', async (ev) => {
    ev.preventDefault();
    clearBanner();
    const workDays = dayBoxes.filter((d) => d.cb.checked).map((d) => d.n);
    if (!workDays.length) { showBanner('Pick at least one work day.'); return; }
    const hm = /^([01]\d|2[0-3]):[0-5]\d$/;
    const ws = (start.value || '').slice(0, 5); const we = (end.value || '').slice(0, 5);
    if (!hm.test(ws) || !hm.test(we)) { showBanner('Work start and end must be times (HH:MM).'); return; }
    if (ws === we) { showBanner('Work start and end cannot be the same time.'); end.focus(); return; }
    const hbv = Number(hb.value);
    if (!Number.isInteger(hbv) || hbv < 60 || hbv > 3600) { showBanner('Heartbeat interval must be a whole number from 60 to 3600.'); hb.focus(); return; }
    const tzv = Number(tzIn.value);
    if (tzIn.value === '' || !Number.isInteger(tzv) || tzv < -840 || tzv > 840) { showBanner('Default time zone offset must be a whole number from −840 to 840.'); tzIn.focus(); return; }
    const eng = {};
    for (const [key, { inp, isInt, min, max }] of engInputs) {
      if (inp.value.trim() === '') continue;
      const x = Number(inp.value);
      const outOfRange = min != null && max != null && (x < min || x > max);
      if (!Number.isFinite(x) || (isInt && !Number.isInteger(x)) || outOfRange) {
        showBanner(min != null
          ? `${key} must be ${isInt ? 'a whole number' : 'a number'} from ${min} to ${max}, or empty for the default.`
          : `${key} must be a number, or empty for the default.`);
        inp.focus();
        return;
      }
      eng[key] = x;
    }
    const body = { work_days: workDays, work_start: ws, work_end: we, heartbeat_interval_s: hbv,
      default_tz_offset_min: tzv, engine_overrides: eng };
    saveBtn.disabled = true;
    saveBtn.textContent = 'Saving…';
    try {
      const out = await api('PUT', '/mgr/config', { body });
      if (!ctx.alive) return;
      setConfigCache(out);
      drawConfig(host, out, ctx);
      showBanner('Settings saved.', 'ok');
    } catch (e) {
      // The server's own message is shown as-is; for the parked pair, add the plain-language rule.
      if (ctx.alive && e && e.status === 422 && /parked_(drop|return)_db/.test(e.message || '')) {
        showBanner(`${e.message} ${PAIR_HINT}`);
        updatePairNote();
      } else {
        ctx.error(e);
      }
      saveBtn.disabled = false;
      saveBtn.textContent = 'Save settings';
    }
  });

  host.replaceChildren(form);
}

async function drawUsers(host, ctx) {
  host.replaceChildren(h('section', { class: 'panel' }, h('h2', null, 'Users (admin only)'), h('p', { class: 'muted' }, 'Loading…')));
  let items;
  try {
    items = (await api('GET', '/mgr/users')).items || [];
  } catch (e) { ctx.error(e); return; }
  if (!ctx.alive) return;
  const me = session.user ? session.user.id : null;

  const rows = items.map((u) => {
    const roleSel = h('select', { 'aria-label': `Role for ${u.username}` },
      h('option', { value: 'manager' }, 'manager'), h('option', { value: 'admin' }, 'admin'));
    roleSel.value = u.role;
    const activeCb = h('input', { type: 'checkbox', checked: u.active, 'aria-label': `${u.username} active` });
    const pw = h('input', { type: 'password', autocomplete: 'new-password', placeholder: 'new password (10+ chars)',
      'aria-label': `New password for ${u.username}`, maxlength: '256' });
    const save = h('button', { type: 'button', class: 'btn small' }, 'Save');
    if (u.id === me) { roleSel.disabled = true; activeCb.disabled = true; }
    save.addEventListener('click', async () => {
      clearBanner();
      const body = {};
      if (roleSel.value !== u.role) body.role = roleSel.value;
      if (activeCb.checked !== u.active) body.active = activeCb.checked;
      if (pw.value) {
        if (pw.value.length < 10) { showBanner('Passwords must be at least 10 characters.'); pw.focus(); return; }
        body.password = pw.value;
      }
      if (!Object.keys(body).length) { showBanner('Nothing to change for this user.', 'info'); return; }
      save.disabled = true;
      try {
        await api('PATCH', `/mgr/users/${encodeURIComponent(u.id)}`, { body });
        if (!ctx.alive) return;
        pw.value = '';
        showBanner(`User ${u.username} updated${body.password || body.active === false ? '; their sessions were ended' : ''}.`, 'ok');
        await drawUsers(host, ctx);
      } catch (e) { ctx.error(e); save.disabled = false; }
    });
    return h('tr', null,
      h('td', null, u.username, u.id === me ? h('span', { class: 'small muted' }, ' (you)') : null),
      h('td', null, roleSel),
      h('td', null, h('label', { class: 'check' }, activeCb, u.active ? ' ACTIVE' : ' INACTIVE')),
      h('td', null, fmtDateTime(u.created_at_ms, 0), ' UTC'),
      h('td', null, h('div', { class: 'btn-row' }, pw, save)));
  });

  const nu = h('input', { id: 'nu-name', maxlength: '64', autocapitalize: 'none', spellcheck: 'false', autocomplete: 'off' });
  const np = h('input', { id: 'nu-pass', type: 'password', autocomplete: 'new-password', maxlength: '256' });
  const nr = h('select', { id: 'nu-role' }, h('option', { value: 'manager' }, 'manager'), h('option', { value: 'admin' }, 'admin'));
  const addForm = h('form', { class: 'form inline-form', novalidate: true },
    field('Username', nu, 'Lowercase letters, digits, _ . - (2 to 64).'),
    field('Password', np, 'At least 10 characters.'),
    field('Role', nr, 'Managers use the dashboard; admins also manage users.'),
    h('div', { class: 'btn-row' }, h('button', { type: 'submit', class: 'btn primary' }, 'Add user')));
  addForm.addEventListener('submit', async (ev) => {
    ev.preventDefault();
    clearBanner();
    const username = nu.value.trim();
    if (!/^[a-z0-9_.-]{2,64}$/.test(username)) { showBanner('Username must be 2 to 64 lowercase letters, digits, _ . -'); nu.focus(); return; }
    if (np.value.length < 10) { showBanner('Password must be at least 10 characters.'); np.focus(); return; }
    try {
      await api('POST', '/mgr/users', { body: { username, password: np.value, role: nr.value } });
      if (!ctx.alive) return;
      showBanner(`User ${username} added.`, 'ok');
      await drawUsers(host, ctx);
    } catch (e) { ctx.error(e); }
  });

  host.replaceChildren(h('section', { class: 'panel' }, h('h2', null, 'Users (admin only)'),
    items.length ? table(['Username', 'Role', 'Status', 'Created', 'Password / save'], rows)
      : emptyState('No users.'),
    h('p', { class: 'small muted' }, 'You cannot change your own role or deactivate yourself.'),
    h('h3', null, 'Add a user'), addForm));
}
