// Manual visits (batch 4): create / edit form and void form. Times are entered in the rep's zone.
import { api, getConfig, getReps, session } from './api.js';
import {
  h, clearBanner, debounce, field, fmtDur, fmtIsoDate, fmtTime, fmtTz, isIsoDate, localMidnightMs,
  parseTimeInput, showBanner, table, timeInputValue, todayIso,
} from './util.js';

const DAY_MS = 86_400_000;
const MAX_SPAN_MS = 16 * 3_600_000;
const FUTURE_SLACK_MS = 5 * 60_000;

/** The rep's latest known zone: newest non-revoked tablet's tz_offset_min, else the configured default. */
export async function repTz(repId) {
  try {
    const r = await api('GET', '/mgr/devices', { query: { rep_id: repId } });
    const items = r.items || [];
    const live = items.filter((d) => !d.revoked);
    const pick = (live.length ? live : items).slice()
      .sort((a, b) => (b.last_heartbeat_ms || 0) - (a.last_heartbeat_ms || 0))[0];
    if (pick && typeof pick.tz_offset_min === 'number') return pick.tz_offset_min;
  } catch { /* fall back below */ }
  const cfg = await getConfig().catch(() => null);
  return cfg ? cfg.default_tz_offset_min : 0;
}

function hhmm(ms, tz) {
  const v = timeInputValue(ms, tz);
  return v.endsWith(':00') ? v.slice(0, 5) : v;
}

function localDateOf(ms, tz) {
  return new Date(ms + (Number(tz) || 0) * 60000).toISOString().slice(0, 10);
}

/**
 * mode 'create': opts.repId / opts.date / opts.tz are optional presets.
 * mode 'edit': opts.visit is the effective manual visit; rep is fixed.
 * opts.onSaved(detailResponse) after a successful save.
 */
export function manualVisitForm(opts) {
  const { ctx, mode, onSaved } = opts;
  const editing = mode === 'edit';
  const v = editing ? opts.visit : null;
  const isAdmin = session.isAdmin;

  const repSel = h('select', { id: 'mv-rep' });
  const tzIn = h('input', { type: 'number', id: 'mv-tz', min: '-840', max: '840', step: '1' });
  const tzHint = h('span', { class: 'small muted' });
  const siteQ = h('input', { type: 'search', id: 'mv-site-q', maxlength: '100', placeholder: 'Search this rep\'s accounts' });
  const siteSel = h('select', { id: 'mv-site' });
  const siteStatus = h('p', { class: 'small muted', 'aria-live': 'polite' });
  const overrideCb = h('input', { type: 'checkbox', id: 'mv-override' });
  const dateIn = h('input', { type: 'date', id: 'mv-date' });
  const startIn = h('input', { type: 'time', id: 'mv-start', step: '60' });
  const endIn = h('input', { type: 'time', id: 'mv-end', step: '60' });
  const spanNote = h('p', { class: 'small', 'aria-live': 'polite' });
  const reasonIn = h('textarea', { id: 'mv-reason', rows: '2', maxlength: '1000', required: true });
  const reviewBtn = h('button', { type: 'submit', class: 'btn primary' }, editing ? 'Review changes' : 'Review manual visit');
  const confirmBox = h('div', { class: 'confirm-box', hidden: true, role: 'region', 'aria-label': 'Confirm manual visit' });

  const siteNames = new Map();
  const repId = () => (editing ? v.rep_id : repSel.value);
  const tzVal = () => Number(tzIn.value);

  function setTz(tz) {
    tzIn.value = String(tz);
    tzHint.textContent = ` ${fmtTz(tz)}`;
    updateSpan();
  }
  tzIn.addEventListener('input', () => {
    tzHint.textContent = Number.isInteger(tzVal()) ? ` ${fmtTz(tzVal())}` : '';
    updateSpan();
  });

  function addSiteOpt(s) {
    if (!s || [...siteSel.options].some((o) => o.value === s.site_id)) return;
    siteNames.set(s.site_id, s.name || s.site_id);
    siteSel.append(h('option', { value: s.site_id },
      `${s.name || s.site_id} (${s.site_id})${s.city ? ` · ${s.city}` : ''}${s.rep_id && s.rep_id !== repId() ? ` · rep ${s.rep_id}` : ''}`));
  }

  let siteSeq = 0;
  async function loadSites() {
    const rid = repId();
    const keep = siteSel.value;
    const my = ++siteSeq;
    if (!rid && !overrideCb.checked) {
      siteSel.replaceChildren(h('option', { value: '' }, 'Choose a rep first'));
      siteStatus.textContent = '';
      return;
    }
    siteStatus.textContent = 'Loading accounts…';
    try {
      const res = await api('GET', '/mgr/sites', { query: {
        q: siteQ.value.trim() || undefined,
        rep_id: overrideCb.checked ? undefined : rid,
        page_size: 200,
      } });
      if (!ctx.alive || my !== siteSeq) return;
      siteSel.replaceChildren(h('option', { value: '' }, 'Choose an account…'));
      if (editing && v.site) addSiteOpt({ ...v.site, rep_id: v.site.rep_id });
      for (const s of res.items || []) addSiteOpt(s);
      if (keep && [...siteSel.options].some((o) => o.value === keep)) siteSel.value = keep;
      const total = res.total || 0;
      siteStatus.textContent = `${(res.items || []).length} of ${total} account${total === 1 ? '' : 's'} listed`
        + (overrideCb.checked ? ' (all territories: admin override).' : ` in ${rid}'s territory.`)
        + (total > 200 ? ' Type to narrow the list.' : '');
    } catch (e) {
      if (my === siteSeq) { siteStatus.textContent = ''; ctx.error(e); }
    }
  }
  siteQ.addEventListener('input', debounce(() => { if (ctx.alive) loadSites(); }, 300));
  overrideCb.addEventListener('change', loadSites);

  function computeSpan() {
    if (!isIsoDate(dateIn.value)) return { error: 'Choose a date.' };
    const s = parseTimeInput(startIn.value);
    const e = parseTimeInput(endIn.value);
    if (s == null || e == null) return { error: 'Enter a start and an end time.' };
    const tz = tzVal();
    if (!Number.isInteger(tz) || tz < -840 || tz > 840) return { error: 'Zone must be a whole number of minutes from −840 to 840.' };
    const base = localMidnightMs(dateIn.value, tz);
    const start = base + s * 1000;
    let end = base + e * 1000;
    let nextDay = false;
    if (end <= start) { end += DAY_MS; nextDay = true; }
    return { start, end, tz, nextDay };
  }

  function updateSpan() {
    const sp = computeSpan();
    if (sp.error) { spanNote.textContent = ''; return; }
    spanNote.textContent = `Duration ${fmtDur((sp.end - sp.start) / 1000)}${sp.nextDay ? ' (ends the next day)' : ''}.`
      + (sp.end - sp.start >= MAX_SPAN_MS ? ' Too long: a manual visit must be shorter than 16 hours.' : '');
  }
  for (const el of [dateIn, startIn, endIn]) el.addEventListener('input', updateSpan);

  // ---------------------------------------------------------------- initial values
  if (editing) {
    const tz = typeof v.tz_offset_min === 'number' ? v.tz_offset_min : 0;
    dateIn.value = localDateOf(v.lot_arrive_ms, tz);
    startIn.value = hhmm(v.lot_arrive_ms, tz);
    endIn.value = hhmm(v.lot_depart_ms, tz);
    setTz(tz);
    loadSites().then(() => { if (ctx.alive) siteSel.value = v.site_id; });
  } else {
    repSel.append(h('option', { value: '' }, 'Choose a rep…'));
    getReps().then((reps) => {
      if (!ctx.alive) return;
      for (const r of reps) {
        repSel.append(h('option', { value: r.rep_id },
          `${r.name} (${r.rep_id})${r.active ? '' : ' · inactive'}${r.tracked === false ? ' · not tracked' : ''}`));
      }
      if (opts.repId && reps.some((r) => r.rep_id === opts.repId)) repSel.value = opts.repId;
      if (repSel.value) onRepChange(true);
    }).catch((e) => ctx.error(e));
    dateIn.value = isIsoDate(opts.date) ? opts.date : '';
    if (typeof opts.tz === 'number') setTz(opts.tz);
    repSel.addEventListener('change', () => onRepChange(false));
  }

  async function onRepChange(initial) {
    siteSel.value = '';
    loadSites();
    if (!repSel.value) return;
    if (initial && typeof opts.tz === 'number') return;
    const tz = await repTz(repSel.value);
    if (!ctx.alive) return;
    setTz(tz);
    if (!dateIn.value) dateIn.value = todayIso(tz);
  }

  // ---------------------------------------------------------------- form
  const form = h('form', { class: 'form', novalidate: true },
    editing
      ? h('p', null, h('strong', null, 'Rep: '), v.rep_id)
      : field('Rep', repSel, 'Manual visits can be added for tracked and untracked reps.'),
    h('div', { class: 'field' }, h('label', { for: 'mv-tz' }, 'Zone (minutes from UTC)'), h('div', null, tzIn, tzHint),
      h('div', { class: 'help' }, 'Start and end times below are in this zone: the rep\'s latest known zone (Arizona is −420).')),
    field('Find account', siteQ),
    field('Account', siteSel, editing ? null : 'Only this rep\'s accounts are listed.'),
    siteStatus,
    isAdmin ? h('div', { class: 'field' }, h('label', { class: 'check', for: 'mv-override' }, overrideCb,
      ' Admin: allow an account outside this rep\'s territory')) : null,
    h('div', { class: 'grid-2' },
      field('Date', dateIn),
      field('Start time', startIn),
      field('End time', endIn, 'An end time earlier than the start means the next day.')),
    spanNote,
    field('Reason (required)', reasonIn, 'Why this visit is entered by hand. Kept in the visit history.'),
    h('div', { class: 'btn-row' }, reviewBtn),
    confirmBox);

  form.addEventListener('submit', (ev) => {
    ev.preventDefault();
    clearBanner();
    const rid = repId();
    if (!rid) { showBanner('Choose a rep.'); repSel.focus(); return; }
    if (!siteSel.value) { showBanner('Choose an account.'); siteSel.focus(); return; }
    const sp = computeSpan();
    if (sp.error) { showBanner(sp.error); return; }
    if (sp.end - sp.start >= MAX_SPAN_MS) { showBanner('A manual visit must be shorter than 16 hours.'); return; }
    if (sp.end > Date.now() + FUTURE_SLACK_MS) { showBanner('A manual visit cannot end in the future.'); endIn.focus(); return; }
    const reason = reasonIn.value.trim();
    if (!reason) { showBanner('A reason is required.'); reasonIn.focus(); return; }

    let body;
    let rows;
    const siteText = (id) => `${siteNames.get(id) || id} (${id})`;
    const whenText = (ms, tz) => `${fmtIsoDate(localDateOf(ms, tz))} ${fmtTime(ms, tz)} (${fmtTz(tz)})`;
    if (editing) {
      body = { reason };
      rows = [];
      if (siteSel.value !== v.site_id) { body.site_id = siteSel.value; rows.push(['Account', siteText(v.site_id), siteText(siteSel.value)]); }
      if (sp.start !== v.lot_arrive_ms) { body.start_ms = sp.start; rows.push(['Start', whenText(v.lot_arrive_ms, v.tz_offset_min), whenText(sp.start, sp.tz)]); }
      if (sp.end !== v.lot_depart_ms) { body.end_ms = sp.end; rows.push(['End', whenText(v.lot_depart_ms, v.tz_offset_min), whenText(sp.end, sp.tz)]); }
      if (sp.tz !== v.tz_offset_min) { body.tz_offset_min = sp.tz; rows.push(['Zone', fmtTz(v.tz_offset_min), fmtTz(sp.tz)]); }
      if (!rows.length) { showBanner('Nothing to change.', 'info'); return; }
    } else {
      body = { rep_id: rid, site_id: siteSel.value, start_ms: sp.start, end_ms: sp.end, tz_offset_min: sp.tz, reason };
      rows = [['Rep', '', rid], ['Account', '', siteText(siteSel.value)], ['Start', '', whenText(sp.start, sp.tz)],
        ['End', '', whenText(sp.end, sp.tz)], ['Duration', '', fmtDur((sp.end - sp.start) / 1000)]];
    }
    if (isAdmin && overrideCb.checked) {
      body.override_territory = true;
      rows.push(['Territory check', '', 'overridden by admin']);
    }

    const yes = h('button', { type: 'button', class: 'btn primary' }, editing ? 'Save changes' : 'Add manual visit');
    const back = h('button', { type: 'button', class: 'btn' }, 'Go back');
    confirmBox.replaceChildren(
      h('h3', null, editing ? 'Confirm these changes' : 'Confirm this manual visit'),
      editing
        ? table(['Field', 'From', 'To'], rows.map(([f, a, b]) => h('tr', null, h('th', { scope: 'row' }, f), h('td', null, a), h('td', null, b))))
        : table(['Field', 'Value'], rows.map(([f, , b]) => h('tr', null, h('th', { scope: 'row' }, f), h('td', null, b)))),
      h('p', null, h('strong', null, 'Reason: '), reason),
      h('p', { class: 'small muted' }, 'Manual visits are shown with a MANUAL label and your name. They are never counted as tracked or confirmed visits.'),
      h('div', { class: 'btn-row' }, yes, back));
    confirmBox.hidden = false;
    reviewBtn.disabled = true;
    back.addEventListener('click', () => { confirmBox.hidden = true; reviewBtn.disabled = false; reviewBtn.focus(); });
    yes.addEventListener('click', async () => {
      yes.disabled = true; back.disabled = true;
      yes.textContent = 'Saving…';
      try {
        const resp = editing
          ? await api('PATCH', `/mgr/visits/${encodeURIComponent(v.visit_id)}/manual`, { body })
          : await api('POST', '/mgr/visits/manual', { body });
        if (!ctx.alive) return;
        onSaved(resp);
      } catch (e) {
        ctx.error(e);
        yes.disabled = false; back.disabled = false;
        yes.textContent = editing ? 'Save changes' : 'Add manual visit';
      }
    });
    yes.focus();
  });

  if (!editing && !opts.repId) loadSites();
  return form;
}

/** Void a manual visit: reason + confirm step. */
export function manualVoidForm({ ctx, visit, onSaved }) {
  const reasonIn = h('input', { type: 'text', id: 'mv-void-reason', maxlength: '1000', placeholder: 'e.g. entered twice' });
  const btn = h('button', { type: 'submit', class: 'btn danger' }, 'Void this visit…');
  const box = h('div', { class: 'confirm-box', hidden: true, role: 'region', 'aria-label': 'Confirm void' });
  const form = h('form', { class: 'form', novalidate: true },
    field('Reason (required)', reasonIn, 'Voiding removes the visit from Today, rep day and scorecard. The record and its history are kept.'),
    h('div', { class: 'btn-row' }, btn), box);
  form.addEventListener('submit', (ev) => {
    ev.preventDefault();
    clearBanner();
    const reason = reasonIn.value.trim();
    if (!reason) { showBanner('A reason is required to void a visit.'); reasonIn.focus(); return; }
    const yes = h('button', { type: 'button', class: 'btn danger' }, 'Yes, void it');
    const no = h('button', { type: 'button', class: 'btn' }, 'Cancel');
    box.replaceChildren(h('p', null, 'Void this manual visit? This cannot be undone from the dashboard.'),
      h('p', null, h('strong', null, 'Reason: '), reason), h('div', { class: 'btn-row' }, yes, no));
    box.hidden = false;
    btn.disabled = true;
    no.addEventListener('click', () => { box.hidden = true; btn.disabled = false; btn.focus(); });
    yes.addEventListener('click', async () => {
      yes.disabled = true; no.disabled = true;
      try {
        const resp = await api('POST', `/mgr/visits/${encodeURIComponent(visit.visit_id)}/void`, { body: { reason } });
        if (!ctx.alive) return;
        onSaved(resp);
      } catch (e) {
        ctx.error(e);
        box.hidden = true; btn.disabled = false;
      }
    });
    no.focus();
  });
  return form;
}
