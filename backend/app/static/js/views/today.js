import { api, noteServerNow, serverNow } from '../api.js';
import {
  h, emptyState, fmtAgo, fmtDur, fmtMin, fmtTime, fmtIsoDate, isIsoDate, isInsideNow, staleEvidenceText,
  visitInsideSeconds, repDayHref, stat, statusChip, tierChip, timeLegend, trackingChip, trackingInfo, yesNo, fmtTz,
} from '../util.js';

const REFRESH_MS = 60_000;

export async function renderToday(root, { query, ctx }) {
  const dateParam = isIsoDate(query.get('date')) ? query.get('date') : '';
  const withUntracked = query.get('untracked') === '1';
  const dateInput = h('input', { type: 'date', id: 'today-date', value: dateParam });
  const untrackedCb = h('input', { type: 'checkbox', id: 'today-untracked', checked: withUntracked });
  const go = () => {
    const p = new URLSearchParams();
    if (isIsoDate(dateInput.value)) p.set('date', dateInput.value);
    if (untrackedCb.checked) p.set('untracked', '1');
    const qs = p.toString();
    location.hash = qs ? `#/today?${qs}` : '#/today';
  };
  dateInput.addEventListener('change', go);
  untrackedCb.addEventListener('change', go);
  const refreshBtn = h('button', { type: 'button', class: 'btn' }, 'Refresh now');
  const status = h('span', { class: 'muted small', 'aria-live': 'polite' });
  const subtitle = h('p', { class: 'subtitle' });
  const legend = h('div');
  const grid = h('div', { class: 'cards', 'aria-live': 'off' });
  const manualLink = h('a', { class: 'btn primary', href: '#/manual/new' }, 'Add manual visit');

  root.append(
    h('div', { class: 'view-head' },
      h('div', null, h('h1', null, 'Today'), subtitle),
      h('div', { class: 'controls' },
        h('label', { for: 'today-date' }, 'Date'), dateInput,
        h('label', { class: 'check', for: 'today-untracked' }, untrackedCb, ' Show untracked reps'),
        refreshBtn, manualLink, status)),
    legend,
    grid,
  );

  let data = null;
  let noEntryByRep = null; // Map rep_id -> count of AUTO_CLOSED_NO_ENTRY flags, or null if unavailable
  let tickers = [];
  const now = serverNow;

  function tick() {
    const t = now();
    for (const fn of tickers) fn(t);
  }

  function metaItem(label, valueEl) {
    return h('div', { class: 'meta-item' }, h('span', { class: 'meta-label' }, label), valueEl);
  }

  function card(rep) {
    const hl = rep.device_health || {};
    const c = rep.counts || {};
    const info = trackingInfo(hl.tracking_state);

    const hbEl = h('span', { class: 'meta-value' });
    const hbMs = hl.last_heartbeat_ms;
    tickers.push((t) => { hbEl.textContent = hbMs == null ? 'never' : fmtAgo(hbMs, t); });

    const battery = hl.battery_pct == null ? '—' : `${hl.battery_pct}%`;

    let openBlock;
    const ov = rep.open_visit;
    if (ov) {
      const tz = ov.tz_offset_min;
      const inside = isInsideNow(ov);
      const timer = h('span', { class: 'live-timer' });
      const staleEl = h('span', { class: 'stale-note' });
      tickers.push((t) => {
        timer.textContent = fmtDur(visitInsideSeconds(ov, t)); // capped at the visit's last evidence
        staleEl.textContent = staleEvidenceText(ov, t);
      });
      const site = ov.site;
      const startedOtherDay = ov.local_date && ov.local_date !== data.date;
      // Always shown, whatever the tracking state: OUTSIDE WORK HOURS describes the tablet, not the visit.
      openBlock = h('div', { class: 'open-visit' },
        h('div', { class: 'open-head' },
          h('span', { class: `chip ${inside ? 'loc-inside' : 'loc-lot'}` }, inside ? 'INSIDE NOW' : 'ON LOT NOW'),
          statusChip(ov.status)),
        h('div', { class: 'open-site' }, tierChip(site ? site.tier : null), ' ',
          h('span', null, site ? site.name : `Unknown site (${ov.site_id})`)),
        h('div', { class: 'open-timer' }, h('span', { class: 'muted' }, 'Inside time '), timer, ' ', staleEl),
        h('div', { class: 'small muted' }, `Arrived lot ${startedOtherDay ? `${fmtIsoDate(ov.local_date)} ` : ''}${fmtTime(ov.lot_arrive_ms, tz)}`),
        hl.tracking_state === 'OUTSIDE_WORK_HOURS'
          ? h('div', { class: 'small' }, 'Visit still open outside work hours.') : null);
    } else {
      openBlock = h('div', { class: 'open-visit none muted' }, 'No open visit');
    }

    return h('a', { class: 'card rep-card', href: repDayHref(rep.rep_id, data.date),
      title: `${info.help ? `${info.help} ` : ''}Open the day timeline.` },
    h('div', { class: 'card-head' },
      h('h2', { class: 'card-title' }, rep.rep_name || rep.rep_id),
      trackingChip(hl.tracking_state)),
    h('div', { class: 'meta' },
      metaItem('Last heartbeat', hbEl),
      metaItem('Battery', h('span', { class: 'meta-value' }, battery)),
      metaItem('Battery optimisation exempt', h('span', { class: 'meta-value' }, yesNo(hl.battery_optimization_exempt))),
      metaItem('Tablets', h('span', { class: 'meta-value' }, String(hl.device_count ?? 0))),
      metaItem('Tracked', h('span', { class: 'meta-value' }, rep.tracked === false ? 'NO' : 'YES')),
      typeof hl.tz_offset_min === 'number' ? metaItem('Zone', h('span', { class: 'meta-value' }, fmtTz(hl.tz_offset_min))) : null),
    openBlock,
    h('div', { class: 'counts' },
      stat('Confirmed visits', String(c.confirmed ?? 0)),
      stat('Inside time', fmtMin(c.inside_minutes), 'stat-key'),
      stat('Lot-only stops', String(c.lot_only ?? 0)),
      stat('Flags', String(rep.flag_count ?? 0))),
    h('div', { class: 'small muted' },
      `Visits counted ${c.visits ?? 0} · Unverified ${c.unverified ?? 0} · Tracking gap ${c.tracking_gap ?? 0} · Open ${c.open ?? 0}`
      + ` · Auto-closed, no entry (not counted) ${noEntryText(rep)}`),
    h('div', { class: 'small' },
      `Manual visits (separate, entered by managers) ${c.manual ?? 0}`
      + `${typeof c.manual_minutes === 'number' && c.manual_minutes > 0 ? ` · ${fmtMin(c.manual_minutes)}` : ''}`));
  }

  function noEntryText(rep) {
    const c = rep.counts || {};
    if (typeof c.auto_closed_no_entry === 'number') return String(c.auto_closed_no_entry);
    if (!noEntryByRep) return '—';
    return String(noEntryByRep.get(rep.rep_id) || 0);
  }

  // Today counts carry no auto-closed-no-entry field, so count the AUTO_CLOSED_NO_ENTRY flags for the same day.
  async function loadNoEntry(day) {
    try {
      const res = await api('GET', '/mgr/flags', { query: { date_from: day, date_to: day, type: 'AUTO_CLOSED_NO_ENTRY',
        include_untracked: withUntracked ? 'true' : undefined } });
      const m = new Map();
      for (const f of res.items || []) m.set(f.rep_id, (m.get(f.rep_id) || 0) + 1);
      return m;
    } catch {
      return null; // shown as "—"; the board itself still works
    }
  }

  function draw() {
    tickers = [];
    subtitle.textContent = fmtIsoDate(data.date);
    const reps = data.reps || [];
    const tzs = reps.map((r) => (r.open_visit ? r.open_visit.tz_offset_min : null));
    legend.replaceChildren(timeLegend(tzs));
    if (reps.length === 0) {
      grid.replaceChildren(emptyState(withUntracked
        ? 'No active reps. Add a rep under Devices & enrolment.'
        : 'No active tracked reps. Tick "Show untracked reps" to include reps whose tracking is off.'));
      return;
    }
    grid.replaceChildren(...reps.map(card));
    tick();
  }

  let loading = false;
  async function load() {
    if (loading) return;
    loading = true;
    refreshBtn.disabled = true;
    try {
      const d = await api('GET', '/mgr/today', { query: { date: dateParam || undefined,
        include_untracked: withUntracked ? 'true' : undefined } });
      if (!ctx.alive) return;
      noteServerNow(d.now_ms);
      const needNoEntry = (d.reps || []).some((r) => !(r.counts && typeof r.counts.auto_closed_no_entry === 'number'));
      noEntryByRep = needNoEntry ? await loadNoEntry(d.date) : null;
      if (!ctx.alive) return;
      data = d;
      if (!dateInput.value) dateInput.value = d.date;
      manualLink.setAttribute('href', `#/manual/new?date=${encodeURIComponent(d.date)}`);
      draw();
      status.textContent = `Refreshed ${new Date().toLocaleTimeString([], { hour: 'numeric', minute: '2-digit' })}; auto-refresh every 60 s`;
    } catch (e) {
      ctx.error(e);
      status.textContent = 'Refresh failed';
    } finally {
      loading = false;
      refreshBtn.disabled = false;
    }
  }

  refreshBtn.addEventListener('click', load);
  ctx.interval(load, REFRESH_MS);
  ctx.interval(tick, 1000);
  grid.append(h('p', { class: 'muted' }, 'Loading…'));
  await load();
}
