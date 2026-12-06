import { api, getConfig, noteServerNow, serverNow } from '../api.js';
import {
  h, addDays, emptyState, evidenceCapMs, flagChip, fmtDur, fmtHourLabel, fmtIntervals, fmtIsoDate, fmtMin, fmtPct,
  fmtTime, fmtTz, isIsoDate, lotOnlySeconds, plainChip, siteAddress, siteAnchor, stat, staleEvidenceText,
  statusChip, tierChip, timeLegend, visitHref, visitInsideSeconds, visitLotSeconds, repDayHref, autoClosedChip,
  flagInfo, insideText, severityChip, isManual, manualByline, manualSeconds,
} from '../util.js';
import { SAMPLE_LEGEND, drawSamples, drawSiteShape, fitTo, mapBlock, numberIcon, textNode } from '../map.js';

const HOUR = 3_600_000;

/** Auto-closed-with-no-entry count: server field if it ever appears, else counted from the visits' own flags. */
function autoClosedNoEntryCount(totals, visits) {
  if (totals && typeof totals.auto_closed_no_entry === 'number') return totals.auto_closed_no_entry;
  return visits.filter((v) => Array.isArray(v.flags) && v.flags.includes('AUTO_CLOSED_NO_ENTRY')).length;
}

/** End of an open span on the timeline: last evidence for OPEN visits, never before arrival. */
function openEnd(v, nowMs) {
  const cap = evidenceCapMs(v, nowMs);
  return typeof v.lot_arrive_ms === 'number' ? Math.max(cap, v.lot_arrive_ms) : cap;
}

export async function renderRepDay(root, { params, ctx }) {
  const [repId, date] = params;
  const dateInput = h('input', { type: 'date', id: 'rep-date', value: date });
  dateInput.addEventListener('change', () => {
    if (isIsoDate(dateInput.value)) location.hash = repDayHref(repId, dateInput.value);
  });
  const title = h('h1', null, `${repId} · ${fmtIsoDate(date)}`);
  root.append(
    h('div', { class: 'view-head' },
      h('div', null, h('p', { class: 'crumbs' }, h('a', { href: `#/today?date=${date}` }, '← Today')), title),
      h('div', { class: 'controls' },
        h('a', { class: 'btn', href: repDayHref(repId, addDays(date, -1)) }, '← Previous day'),
        h('label', { for: 'rep-date' }, 'Date'), dateInput,
        h('a', { class: 'btn', href: repDayHref(repId, addDays(date, 1)) }, 'Next day →'))));
  const loadingEl = h('p', { class: 'muted' }, 'Loading…');
  root.append(loadingEl);

  const [data, cfg] = await Promise.all([
    api('GET', `/mgr/reps/${encodeURIComponent(repId)}/day`, { query: { date } }),
    getConfig().catch(() => null),
  ]);
  if (!ctx.alive) return;
  loadingEl.remove();

  const visits = data.visits || [];
  noteServerNow(data.now_ms); // ignored unless the server sends it; else the Date-header estimate is used
  const nowMs = serverNow();
  const dayTz = typeof data.tz_offset_min === 'number' ? data.tz_offset_min
    : visits.length ? visits[0].tz_offset_min : (cfg ? cfg.default_tz_offset_min : 0);
  const tzOf = (x) => (x && typeof x.tz_offset_min === 'number' ? x.tz_offset_min : dayTz);
  title.textContent = `${data.rep_name || repId} · ${fmtIsoDate(data.date)}`;
  if (data.rep_active === false) title.after(h('div', { class: 'chip-row' }, plainChip('REP INACTIVE')));
  root.querySelector('.view-head .controls').append(
    h('a', { class: 'btn primary', href: `#/manual/new?rep=${encodeURIComponent(repId)}&date=${encodeURIComponent(data.date)}&tz=${dayTz}` },
      'Add manual visit'));

  // ---------------------------------------------------------------- totals
  const t = data.totals || {};
  const firstVisit = visits.find((v) => typeof v.lot_arrive_ms === 'number');
  let lastDepart = null;
  for (const v of visits) {
    if (typeof v.lot_depart_ms === 'number' && (!lastDepart || v.lot_depart_ms > lastDepart.lot_depart_ms)) lastDepart = v;
  }
  const anyOpen = visits.some((v) => v.status === 'OPEN');
  const lotOnlyMin = typeof t.lot_minutes === 'number'
    ? Math.max(0, t.lot_minutes - (t.inside_minutes || 0)) : null;
  root.append(
    timeLegend([...visits.map((v) => v.tz_offset_min), ...(data.gaps || []).map(tzOf),
      ...(data.flags || []).map(tzOf), dayTz]),
    h('div', { class: 'totals' },
      stat('Confirmed visits', String(t.confirmed ?? 0)),
      stat('Total inside time', fmtMin(t.inside_minutes), 'stat-key'),
      stat('Total lot-only time', fmtMin(lotOnlyMin)),
      stat('First arrival', firstVisit ? fmtTime(firstVisit.lot_arrive_ms, firstVisit.tz_offset_min) : '—'),
      stat('Last departure', anyOpen ? 'Still on a site'
        : lastDepart ? fmtTime(lastDepart.lot_depart_ms, lastDepart.tz_offset_min) : '—'),
      stat('Visits counted', String(t.visits ?? 0)),
      stat('Lot-only stops', String(t.lot_only ?? 0)),
      stat('Unverified', String(t.unverified ?? 0)),
      stat('Auto-closed, no entry (not counted)', String(autoClosedNoEntryCount(t, visits))),
      stat('Manual visits (separate)', `${t.manual ?? visits.filter(isManual).length}`
        + `${typeof t.manual_minutes === 'number' && t.manual_minutes > 0 ? ` · ${fmtMin(t.manual_minutes)}` : ''}`)),
    h('p', { class: 'muted small' }, 'Inside, lot and visit totals are from the tablet only. Manual visits are entered by a manager and counted separately.'));

  // ---------------------------------------------------------------- day bar
  root.append(dayBar(data, visits, dayTz, nowMs));

  // ---------------------------------------------------------------- layout: list + map
  const list = h('ol', { class: 'stops' });
  const block = mapBlock('Map of stops for this day');
  const mapInfo = h('p', { class: 'map-info', 'aria-live': 'polite' },
    visits.length ? 'Select a stop to show its footprint and track samples.' : '');
  const layout = h('div', { class: 'split' },
    h('div', { class: 'split-main' }, h('h2', null, 'Stops'), list),
    h('div', { class: 'split-side' }, h('h2', null, 'Map'), block.wrap, mapInfo,
      h('p', { class: 'map-info' }, `${SAMPLE_LEGEND} Selected stop pin = larger, thick ring, "▶" before the number.`)));
  root.append(layout);

  if (visits.length === 0) {
    list.replaceWith(emptyState('No visits recorded for this day.'));
  }

  const map = block.init();
  ctx.onCleanup(block.destroy);
  const L = window.L;
  const markers = [];
  let selLayer = null;
  if (map) {
    selLayer = L.layerGroup().addTo(map);
    const pts = [];
    visits.forEach((v, i) => {
      const a = siteAnchor(v.site);
      if (!a) { markers.push(null); return; }
      pts.push(a);
      const m = L.marker(a, { icon: numberIcon(i + 1), keyboard: false, riseOnHover: true })
        .bindTooltip(textNode(`${i + 1}. ${v.site ? v.site.name : v.site_id}`, `Arrived ${fmtTime(v.lot_arrive_ms, v.tz_offset_min)}`))
        .addTo(map);
      m.on('click', () => { select(i, true); });
      markers.push(m);
    });
    if (pts.length) fitTo(map, pts);
    else if (visits.length) block.note.textContent = 'None of these stops has a site position to plot.';
  }

  const rows = [];
  const tickers = [];
  visits.forEach((v, i) => {
    const r = stopRow(v, i + 1, () => select(i, false), tickers, nowMs);
    rows.push(r);
    list.append(r.li);
  });
  if (tickers.length) {
    ctx.interval(() => { const n = serverNow(); for (const fn of tickers) fn(n); }, 1000);
  }

  // ---------------------------------------------------------------- flags + gaps text
  const flags = data.flags || [];
  const flagSec = h('section', { class: 'panel' }, h('h2', null, `Flags for this day (${flags.length})`),
    h('p', { class: 'muted small' }, 'Flags are review items, not penalties.'));
  if (flags.length === 0) flagSec.append(emptyState('No flags for this day.'));
  else {
    flagSec.append(h('ul', { class: 'plain-list' }, flags.map((f) => {
      const ftz = tzOf(f);
      return h('li', null,
        flagChip(f.type), ' ', severityChip(f.severity), ' ',
        f.site_name ? h('strong', null, f.site_name) : null, f.site_name ? ' · ' : null,
        f.detail || flagInfo(f.type),
        f.minutes != null ? ` · ${fmtMin(f.minutes)}` : '',
        f.count > 1 ? ` · ${f.count} reports` : '',
        f.start_ms != null ? ` · ${fmtTime(f.start_ms, ftz)}${f.end_ms != null ? ` – ${fmtTime(f.end_ms, ftz)}` : ''}` : '',
        f.device_id ? ` · tablet ${f.device_id}` : '',
        f.visit_id ? h('span', null, ' · ', h('a', { href: visitHref(f.visit_id) }, 'Open visit')) : null);
    })));
  }
  const gaps = data.gaps || [];
  const gapSec = h('section', { class: 'panel' }, h('h2', null, `Tracking gaps (${gaps.length})`));
  if (gaps.length === 0) gapSec.append(emptyState('No tracking gaps recorded for this day.'));
  else {
    gapSec.append(h('ul', { class: 'plain-list' }, gaps.map((g) => {
      const gtz = tzOf(g);
      const kind = g.kind === 'TRACKING_GAP' ? 'GAP DURING VISIT' : g.kind === 'HEARTBEAT_GAP' ? 'NO HEARTBEAT' : String(g.kind || 'GAP');
      return h('li', null,
        plainChip(kind, 'hatch-chip'), ' ',
        `${fmtTime(g.start_ms, gtz)} – ${g.end_ms != null ? fmtTime(g.end_ms, gtz) : 'ongoing'}`,
        g.end_ms != null ? ` (${fmtDur((g.end_ms - g.start_ms) / 1000)})` : '',
        gtz !== dayTz ? ` (${fmtTz(gtz)})` : '',
        g.visit_id ? h('span', null, ' · ', h('a', { href: visitHref(g.visit_id) }, 'Open visit')) : null);
    })),
    h('p', { class: 'muted small' }, 'Missing telemetry is not a missed visit.'));
  }
  root.append(h('div', { class: 'two-col' }, flagSec, gapSec));

  // ---------------------------------------------------------------- selection
  // Track samples are cached only for this page view; every navigation/reload refetches the day and visits.
  const detailCache = new Map();
  let selected = -1;

  async function select(i, fromMap) {
    selected = i;
    rows.forEach((r, j) => {
      r.li.classList.toggle('selected', j === i);
      r.btn.setAttribute('aria-pressed', j === i ? 'true' : 'false');
    });
    markers.forEach((m, j) => {
      if (!m) return;
      m.setIcon(numberIcon(j + 1, j === i));
      m.setZIndexOffset(j === i ? 1000 : 0);
    });
    if (fromMap) rows[i].li.scrollIntoView({ block: 'nearest', behavior: 'smooth' });
    const v = visits[i];
    const name = v.site ? v.site.name : v.site_id;
    mapInfo.textContent = `Selected: stop ${i + 1}, ${name}.`;
    if (!map) return;
    selLayer.clearLayers();
    const pts = drawSiteShape(selLayer, v.site);
    if (isManual(v)) {
      mapInfo.textContent = `Selected: stop ${i + 1}, ${name}. MANUAL visit: entered by a manager, so there are no track samples.`;
      fitTo(map, pts, 18);
      return;
    }
    let detail = detailCache.get(v.visit_id);
    if (!detail) {
      mapInfo.textContent = `Selected: stop ${i + 1}, ${name}. Loading track samples…`;
      try {
        detail = await api('GET', `/mgr/visits/${encodeURIComponent(v.visit_id)}`);
        detailCache.set(v.visit_id, detail);
      } catch (e) {
        if (ctx.alive && selected === i) {
          mapInfo.textContent = `Selected: stop ${i + 1}, ${name}. Track samples could not be loaded.`;
          ctx.error(e);
        }
        return;
      }
    }
    if (!ctx.alive || selected !== i) return;
    const samples = detail.track_samples || [];
    pts.push(...drawSamples(selLayer, samples, v.tz_offset_min));
    const nIn = samples.filter((s) => s.state === 'INSIDE').length;
    mapInfo.textContent = `Selected: stop ${i + 1}, ${name}. ${samples.length} track sample${samples.length === 1 ? '' : 's'}: `
      + `${nIn} INSIDE (filled), ${samples.length - nIn} other (hollow).`;
    fitTo(map, pts, 18);
  }
}

function manualRow(v, n, onSelect) {
  const tz = v.tz_offset_min;
  const site = v.site;
  const btn = h('button', { type: 'button', class: 'stop-select', 'aria-pressed': 'false', onclick: onSelect,
    title: 'Show this stop on the map' },
  h('span', { class: 'stop-num', 'aria-hidden': 'true' }, String(n)),
  h('span', { class: 'sr-only' }, `Stop ${n}: `),
  h('span', { class: 'stop-name' }, site ? site.name : `Deleted site (${v.site_id})`));
  const li = h('li', { class: 'stop stop-manual' },
    h('div', { class: 'stop-head' }, btn, tierChip(site ? site.tier : null), statusChip('MANUAL'), manualByline(v)),
    site ? h('div', { class: 'stop-addr muted' }, siteAddress(site)) : null,
    h('div', { class: 'stop-body' },
      h('dl', { class: 'stop-times' },
        h('div', null, h('dt', null, 'Start'), h('dd', null, fmtTime(v.lot_arrive_ms, tz))),
        h('div', null, h('dt', null, 'End'), h('dd', null, fmtTime(v.lot_depart_ms, tz))),
        h('div', null, h('dt', null, 'Went inside / came out'), h('dd', null, 'not measured (manual)'))),
      h('div', { class: 'stop-inside' }, h('span', { class: 'big-num' }, fmtDur(manualSeconds(v))),
        h('span', { class: 'big-label' }, 'manual time')),
      h('dl', { class: 'stop-more' },
        h('div', null, h('dt', null, 'Reason'), h('dd', null, v.manual_reason || '—')))),
    h('div', { class: 'stop-actions' }, h('a', { class: 'btn small', href: visitHref(v.visit_id) }, 'Visit details, edit or void')));
  return { li, btn };
}

function stopRow(v, n, onSelect, tickers, nowMs) {
  if (isManual(v)) return manualRow(v, n, onSelect);
  const tz = v.tz_offset_min;
  const site = v.site;
  const ivs = v.inside_intervals || [];
  const firstIn = ivs.length ? ivs[0][0] : null;
  const lastOut = ivs.length ? ivs[ivs.length - 1][1] : null;
  const stillInside = ivs.length > 0 && lastOut == null;

  const btn = h('button', { type: 'button', class: 'stop-select', 'aria-pressed': 'false', onclick: onSelect,
    title: 'Show this stop on the map' },
  h('span', { class: 'stop-num', 'aria-hidden': 'true' }, String(n)),
  h('span', { class: 'sr-only' }, `Stop ${n}: `),
  h('span', { class: 'stop-name' }, site ? site.name : `Deleted site (${v.site_id})`));

  const insideEl = h('span', { class: 'big-num' });
  const staleEl = h('span', { class: 'stale-note' });
  const lotOnlyEl = h('dd');
  const update = (now) => {
    const ins = visitInsideSeconds(v, now);
    const txt = insideText(v, ins);
    insideEl.textContent = txt;
    insideEl.classList.toggle('big-num-text', txt !== fmtDur(ins));
    lotOnlyEl.textContent = fmtDur(lotOnlySeconds(visitLotSeconds(v, now), ins));
    staleEl.textContent = staleEvidenceText(v, now);
  };
  update(nowMs);
  if (v.status === 'OPEN') tickers.push(update);

  const flags = v.flags || [];
  const li = h('li', { class: 'stop' },
    h('div', { class: 'stop-head' }, btn, tierChip(site ? site.tier : null), statusChip(v.status),
      autoClosedChip(v), v.corrected ? plainChip('CORRECTED') : null, v.ambiguous ? plainChip('AMBIGUOUS SITE') : null),
    site ? h('div', { class: 'stop-addr muted' }, siteAddress(site)) : null,
    h('div', { class: 'stop-body' },
      h('dl', { class: 'stop-times' },
        h('div', null, h('dt', null, 'Arrived lot'), h('dd', null, fmtTime(v.lot_arrive_ms, tz))),
        h('div', { class: 'key' }, h('dt', null, 'Went inside'), h('dd', null, firstIn != null ? fmtTime(firstIn, tz) : v.status === 'UNVERIFIED' ? 'not confirmed' : 'never')),
        h('div', { class: 'key' }, h('dt', null, 'Came out'), h('dd', null, stillInside ? 'still inside' : lastOut != null ? fmtTime(lastOut, tz) : '—')),
        h('div', null, h('dt', null, 'Left lot'), h('dd', null, v.lot_depart_ms != null ? fmtTime(v.lot_depart_ms, tz) : 'still on lot'))),
      h('div', { class: 'stop-inside' }, insideEl, h('span', { class: 'big-label' }, 'inside'), staleEl),
      h('dl', { class: 'stop-more' },
        h('div', null, h('dt', null, 'Lot-only time'), lotOnlyEl),
        h('div', null, h('dt', null, 'Confidence'), h('dd', null, fmtPct(v.confidence))),
        h('div', null, h('dt', null, 'Flags'), h('dd', null, flags.length ? flags.map(flagChip) : 'none')))),
    ivs.length > 1 ? h('p', { class: 'small muted' }, `${ivs.length} inside spells: ${fmtIntervals(ivs, tz)}`) : null,
    h('div', { class: 'stop-actions' }, h('a', { class: 'btn small', href: visitHref(v.visit_id) }, 'Visit details')));
  return { li, btn };
}

/** "7:00 AM – 1:00 AM next day" when the window crosses midnight (it belongs to the day it starts). */
function windowText(ww, tz) {
  const off = (Number(tz) || 0) * 60000;
  const dayOf = (ms) => Math.floor((ms + off) / 86_400_000);
  const extra = dayOf(ww.end_ms) - dayOf(ww.start_ms);
  return `${fmtTime(ww.start_ms, tz)} – ${fmtTime(ww.end_ms, tz)}${extra === 1 ? ' next day' : extra > 1 ? ` (+${extra} days)` : ''}`;
}

function dayBar(data, visits, tz, nowMs) {
  const wrap = h('section', { class: 'panel daybar-panel' }, h('h2', null, 'Day bar'));
  const ww = data.work_window;
  let start = ww ? ww.start_ms : null;
  let end = ww ? ww.end_ms : null;
  for (const v of visits) {
    if (typeof v.lot_arrive_ms !== 'number') continue;
    const e = typeof v.lot_depart_ms === 'number' ? v.lot_depart_ms : openEnd(v, nowMs);
    start = start == null ? v.lot_arrive_ms : Math.min(start, v.lot_arrive_ms);
    end = end == null ? e : Math.max(end, e);
  }
  if (start == null || end == null || end <= start) {
    wrap.append(emptyState(ww ? 'No visits recorded for this day.' : 'Not a work day and no visits recorded.'));
    return wrap;
  }
  const off = (Number(tz) || 0) * 60000;
  start = Math.floor((start + off) / HOUR) * HOUR - off;
  end = Math.ceil((end + off) / HOUR) * HOUR - off;
  if (end <= start) end = start + HOUR;
  const span = end - start;
  const clamp = (x) => Math.min(Math.max(x, start), end);
  const pct = (x) => ((clamp(x) - start) / span) * 100;
  const seg = (a, b, cls, label) => {
    const left = pct(a);
    const width = Math.max(pct(b) - left, 0.35);
    return h('div', { class: `seg ${cls}`, style: { left: `${left}%`, width: `${width}%` }, title: label });
  };

  // Shapes, not shades: lot = thin outlined strip (no fill), inside = full-height solid block, gap = hatched.
  const nums = h('div', { class: 'daybar-nums', 'aria-hidden': 'true' });
  const lane = h('div', { class: 'daybar-lane' });
  if (ww) lane.append(seg(ww.start_ms, ww.end_ms, 'seg-window', `Work window ${windowText(ww, tz)}`));
  for (const g of data.gaps || []) {
    if (typeof g.start_ms !== 'number') continue;
    let b = g.end_ms;
    if (typeof b !== 'number') {
      const v = visits.find((x) => x.visit_id === g.visit_id);
      b = v && typeof v.lot_depart_ms === 'number' ? v.lot_depart_ms : Math.max(nowMs, g.start_ms);
    }
    const gtz = typeof g.tz_offset_min === 'number' ? g.tz_offset_min : tz;
    lane.append(seg(g.start_ms, b, 'seg-gap',
      `${g.kind === 'TRACKING_GAP' ? 'Tracking gap during visit' : 'No heartbeat'} ${fmtTime(g.start_ms, gtz)} – ${fmtTime(b, gtz)}`));
  }
  visits.forEach((v, i) => {
    if (typeof v.lot_arrive_ms !== 'number') return;
    const vEnd = typeof v.lot_depart_ms === 'number' ? v.lot_depart_ms : openEnd(v, nowMs);
    const name = v.site ? v.site.name : v.site_id;
    if (isManual(v)) {
      lane.append(seg(v.lot_arrive_ms, vEnd, 'seg-manual',
        `${i + 1}. ${name}: MANUAL visit ${fmtTime(v.lot_arrive_ms, v.tz_offset_min)} – ${fmtTime(vEnd, v.tz_offset_min)}`));
      const midM = (pct(v.lot_arrive_ms) + pct(vEnd)) / 2;
      nums.append(h('span', { class: 'daybar-num', style: { left: `${midM}%` } }, `${i + 1} M`));
      return;
    }
    lane.append(seg(v.lot_arrive_ms, vEnd, 'seg-lot',
      `${i + 1}. ${name}: on lot ${fmtTime(v.lot_arrive_ms, v.tz_offset_min)} – ${fmtTime(vEnd, v.tz_offset_min)}`));
    for (const iv of v.inside_intervals || []) {
      if (typeof iv[0] !== 'number') continue;
      const b = typeof iv[1] === 'number' ? iv[1] : Math.max(openEnd(v, nowMs), iv[0]);
      lane.append(seg(iv[0], b, 'seg-inside', `${i + 1}. ${name}: inside ${fmtTime(iv[0], v.tz_offset_min)} – ${fmtTime(b, v.tz_offset_min)}`));
    }
    const mid = (pct(v.lot_arrive_ms) + pct(vEnd)) / 2;
    nums.append(h('span', { class: 'daybar-num', style: { left: `${mid}%` } }, String(i + 1)));
  });
  if (nowMs > start && nowMs < end) {
    lane.append(h('div', { class: 'now-line', style: { left: `${pct(nowMs)}%` }, title: 'Now' }));
  }

  const ticks = h('div', { class: 'daybar-ticks', 'aria-hidden': 'true' });
  const hours = span / HOUR;
  const step = hours > 14 ? 2 : 1;
  for (let x = start; x <= end; x += HOUR * step) {
    ticks.append(h('span', { class: 'tick', style: { left: `${pct(x)}%` } }, fmtHourLabel(x, tz)));
  }

  wrap.append(
    h('div', { class: 'daybar', role: 'img',
      'aria-label': `Day bar from ${fmtTime(start, tz)} to ${fmtTime(end, tz)} with ${visits.length} stops. The stop list below has the same information as text.` },
    nums, lane, ticks),
    h('ul', { class: 'daybar-legend' },
      h('li', null, h('span', { class: 'sw sw-lot' }), 'Thin outlined strip = on the lot'),
      h('li', null, h('span', { class: 'sw sw-inside' }), 'Full-height solid block = inside the building'),
      h('li', null, h('span', { class: 'sw sw-gap' }), 'Diagonal hatching = tracking gap'),
      h('li', null, h('span', { class: 'sw-num' }, '3'), 'Number above = stop number in the list and on the map'),
      h('li', null, h('span', { class: 'sw sw-manual' }), 'Dotted box with "M" above = manual visit (entered by a manager)'),
      ww ? h('li', null, h('span', { class: 'sw sw-window' }), `Vertical end lines = work window ${windowText(ww, tz)}`)
        : h('li', null, 'Not a work day (no work window)'),
      h('li', null, h('span', { class: 'sw sw-now' }), 'Single thin vertical line = now')));
  return wrap;
}
