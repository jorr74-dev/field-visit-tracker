import { api, serverNow } from '../api.js';
import { SAMPLE_LEGEND, drawSamples, drawSiteShape, fitTo, letterIcon, mapBlock, textNode } from '../map.js';
import {
  h, debounce, emptyState, field, flagChip, fmtDateTime, fmtDur, fmtIntervals, fmtPct, fmtTime, fmtTz,
  localMidnightMs, lotOnlySeconds, parseTimeInput, plainChip, repDayHref, showBanner, clearBanner, siteAddress,
  siteHref, STATUS_LABEL, statusChip, table, tierChip, timeInputValue, timeLegend, visitInsideSeconds,
  visitLotSeconds, yesNo, autoClosedChip, insideText, siteAnchor, staleEvidenceText,
  isManual, manualByline, manualSeconds, voidedChip,
} from '../util.js';
import { manualVisitForm, manualVoidForm } from '../manualform.js';

// One map per visit view; destroyed before each redraw (e.g. after a correction) and on navigation.
const mapBlocks = new WeakMap();

const KIND_LABEL = {
  LOT_ARRIVE: 'Arrived lot', INSIDE_ENTER: 'Went inside', INSIDE_EXIT: 'Came out', LOT_DEPART: 'Left lot',
  GAP_START: 'Tracking gap started', GAP_END: 'Tracking gap ended',
};
const SIGNAL_LABEL = {
  geo: 'GEO: position vs building shape', wifi: 'WI-FI: store access points seen', gnss: 'GNSS: satellite signal drop (roof overhead)',
  tablet_use: 'TABLET USE: rep used the tablet out of the car at the site',
};
const CLOSED_STATUSES = ['CONFIRMED', 'LOT_ONLY', 'UNVERIFIED', 'TRACKING_GAP'];

export async function renderVisit(root, { params, ctx }) {
  const visitId = params[0];
  root.append(h('h1', null, 'Visit'), h('p', { class: 'muted' }, 'Loading visit…'));
  const detail = await api('GET', `/mgr/visits/${encodeURIComponent(visitId)}`);
  if (!ctx.alive) return;
  draw(root, detail, ctx);
}

function siteLookup(detail) {
  const m = new Map();
  for (const s of detail.candidate_sites || []) if (s) m.set(s.site_id, s);
  if (detail.visit && detail.visit.site) m.set(detail.visit.site.site_id, detail.visit.site);
  return m;
}

function siteLabel(sites, id) {
  if (id == null) return '—';
  const s = sites.get(id);
  return s ? `${s.name} (${id})` : String(id);
}

const LONG_VISIT_S = 16 * 3600;

/** Long (>16 h) device visit: explain the scorecard hold and what releases it. Returns '' when not relevant. */
const FIELD_LABEL = {
  site_id: 'site', status: 'status', inside_intervals: 'inside spells', confirmed_as_recorded: 'confirmed as recorded',
};

function longVisitNote(v, ctx, onSaved) {
  const isLong = (v.flags || []).includes('LONG_VISIT')
    || (v.status !== 'OPEN' && typeof v.lot_seconds === 'number' && v.lot_seconds > LONG_VISIT_S);
  if (!isLong) return '';
  const fields = Array.isArray(v.corrected_fields) ? v.corrected_fields : [];
  const confirmed = fields.includes('confirmed_as_recorded');
  const released = confirmed || fields.includes('status') || fields.includes('inside_intervals');
  return h('section', { class: 'panel long-visit-note' },
    h('h2', null, plainChip(released ? 'LONG VISIT: HOLD RELEASED' : 'HELD: LONG VISIT, NEEDS REVIEW')),
    h('p', null, `This visit lasted ${fmtDur(v.lot_seconds)} on the property, over 16 hours. That usually means a tablet was left behind.`),
    released
      ? h('p', null, confirmed
        ? 'A manager confirmed this visit as recorded, so its inside time now counts in the scorecard\'s inside hours and averages.'
        : 'A manager has corrected this visit\'s status or inside time, so its inside time now counts in the scorecard\'s inside hours and averages.')
      : h('p', null, 'It still counts as a visit, but its inside time is held out of the scorecard\'s inside hours and averages. '
        + 'Release the hold in one of two ways: if the recorded times are right, use "Confirm as recorded" below; if they are '
        + 'wrong, correct the status or inside spells further down. Correcting only the site does not release the hold.'),
    fields.length ? h('p', { class: 'small muted' }, `Corrected so far: ${fields.map((f) => FIELD_LABEL[f] || f).join(', ')}.`) : '',
    released ? '' : confirmAsRecordedForm(v, ctx, onSaved));
}

/** POST /mgr/visits/{id}/confirm-as-recorded: changes no value, releases the long-visit hold. */
function confirmAsRecordedForm(v, ctx, onSaved) {
  const reason = h('input', { type: 'text', id: 'car-reason', maxlength: '1000',
    placeholder: 'e.g. rep confirmed a full-day stock count at this store' });
  const btn = h('button', { type: 'submit', class: 'btn primary' }, 'Confirm as recorded…');
  const box = h('div', { class: 'confirm-box', hidden: true, role: 'region', 'aria-label': 'Confirm as recorded' });
  const form = h('form', { class: 'form', novalidate: true },
    h('h3', null, 'Confirm as recorded'),
    h('p', { class: 'small' }, 'Use this when the long visit really happened as the tablet recorded it. It changes no times and '
      + 'no status: it only records your confirmation and reason, which releases the hold so the inside time counts in the scorecard.'),
    field('Reason (required)', reason, 'Kept in the corrections history.'),
    h('div', { class: 'btn-row' }, btn), box);
  form.addEventListener('submit', (ev) => {
    ev.preventDefault();
    clearBanner();
    const why = reason.value.trim();
    if (!why) { showBanner('A reason is required to confirm a long visit as recorded.'); reason.focus(); return; }
    const yes = h('button', { type: 'button', class: 'btn primary' }, 'Yes, confirm as recorded');
    const no = h('button', { type: 'button', class: 'btn' }, 'Cancel');
    box.replaceChildren(
      h('p', null, `Confirm this ${fmtDur(v.lot_seconds)} visit as recorded? Inside time ${fmtDur(v.inside_seconds)} will count in the scorecard. No times change.`),
      h('p', null, h('strong', null, 'Reason: '), why),
      h('div', { class: 'btn-row' }, yes, no));
    box.hidden = false;
    btn.disabled = true;
    no.addEventListener('click', () => { box.hidden = true; btn.disabled = false; btn.focus(); });
    yes.addEventListener('click', async () => {
      yes.disabled = true; no.disabled = true;
      try {
        const resp = await api('POST', `/mgr/visits/${encodeURIComponent(v.visit_id)}/confirm-as-recorded`, { body: { reason: why } });
        if (!ctx.alive) return;
        onSaved(resp);
      } catch (e) {
        ctx.error(e);
        box.hidden = true; btn.disabled = false;
      }
    });
    yes.focus();
  });
  return form;
}

function wifiSourceSummary(props) {
  const LABEL = { CONFIRMED_VISIT: 'CONFIRMED VISIT', TABLET_IN_USE: 'TABLET IN USE' };
  const counts = new Map();
  for (const p of props || []) {
    const k = p.source || 'CONFIRMED_VISIT';
    counts.set(k, (counts.get(k) || 0) + 1);
  }
  if (!counts.size) return '';
  return ` (${[...counts].map(([k, n]) => `${LABEL[k] || k}: ${n}`).join(', ')})`;
}

function historyTable(detail, tz) {
  const hist = detail.history || [];
  if (!hist.length) return emptyState('No history entries for this visit.');
  const ACTION = { 'manual_visit.create': 'CREATED', 'manual_visit.edit': 'EDITED', 'manual_visit.void': 'VOIDED' };
  const fmtField = (k, val) => {
    if (val === null || val === undefined) return 'none';
    if ((k === 'start_ms' || k === 'end_ms') && typeof val === 'number') return fmtDateTime(val, tz);
    if (k === 'tz_offset_min' && typeof val === 'number') return fmtTz(val);
    return typeof val === 'string' || typeof val === 'number' ? String(val) : JSON.stringify(val);
  };
  const LABEL = { site_id: 'Account', start_ms: 'Start', end_ms: 'End', tz_offset_min: 'Zone' };
  return table(['When', 'Who', 'Action', 'Changes', 'Reason'], hist.map((x) => {
    const d = x.detail || {};
    const ch = d.changes && typeof d.changes === 'object' ? Object.entries(d.changes) : [];
    return h('tr', null,
      h('td', null, fmtDateTime(x.created_at_ms, tz)),
      h('td', null, x.username || '—'),
      h('td', null, plainChip(ACTION[x.action] || String(x.action || '—'))),
      h('td', null, ch.length
        ? ch.map(([k, c]) => h('div', null, `${LABEL[k] || k}: ${fmtField(k, c && c.old)} → ${fmtField(k, c && c.new)}`))
        : '—'),
      h('td', null, d.reason || '—'));
  }));
}

function drawManual(root, detail, ctx) {
  const v = detail.visit;
  const tz = v.tz_offset_min;
  const site = v.site;
  const secs = manualSeconds(v);
  const redraw = (msg) => (resp) => { draw(root, resp, ctx); showBanner(msg, 'ok'); };

  const head = h('div', { class: 'view-head' },
    h('div', null,
      h('p', { class: 'crumbs' }, h('a', { href: repDayHref(v.rep_id, v.local_date) }, `← ${v.rep_id} · ${v.local_date}`)),
      h('h1', null, site ? site.name : `Manual visit at deleted site (${v.site_id})`),
      h('div', { class: 'chip-row' }, tierChip(site ? site.tier : null), statusChip('MANUAL'), voidedChip(v), manualByline(v)),
      site ? h('p', { class: 'muted' }, siteAddress(site), ' · ', h('a', { href: siteHref(site.site_id) }, 'Edit site')) : null));

  const rows = [
    ['Rep', v.rep_id],
    ['Account', site ? `${site.name} (${v.site_id})` : String(v.site_id)],
    ['Start', fmtDateTime(v.lot_arrive_ms, tz)],
    ['End', fmtDateTime(v.lot_depart_ms, tz)],
    ['Duration', fmtDur(secs)],
    ['Zone', fmtTz(tz)],
    ['Entered by', v.entered_by || '—'],
    ['Reason', v.manual_reason || '—'],
    ['Voided', v.voided ? `YES, by ${v.voided_by || '—'} on ${fmtDateTime(v.voided_at_ms, tz)}` : 'NO'],
  ];
  const info = h('section', { class: 'panel' }, h('h2', null, 'Manual visit'),
    h('p', { class: 'muted small' }, 'Entered by a manager, not recorded by a tablet. Inside time is not measured for manual visits; '
      + 'they are counted separately from tracked visits and never as confirmed.'),
    table(['Field', 'Value'], rows.map(([k, val]) => h('tr', null, h('th', { scope: 'row' }, k), h('td', null, val)))));

  const histSec = h('section', { class: 'panel' }, h('h2', null, 'History'), historyTable(detail, tz));
  const parts = [head, timeLegend([tz]), info, histSec];
  if (!v.voided) {
    parts.push(
      h('section', { class: 'panel' }, h('h2', null, 'Edit this manual visit'),
        manualVisitForm({ ctx, mode: 'edit', visit: v, onSaved: redraw('Manual visit updated.') })),
      h('section', { class: 'panel' }, h('h2', null, 'Void this manual visit'),
        manualVoidForm({ ctx, visit: v, onSaved: redraw('Manual visit voided.') })));
  } else {
    parts.push(h('p', { class: 'note-strong' }, 'This manual visit is voided: it no longer appears on Today, rep day, flags or the scorecard.'));
  }
  const prev = mapBlocks.get(root);
  if (prev) { prev.destroy(); mapBlocks.delete(root); }
  root.replaceChildren(...parts);
}

function draw(root, detail, ctx) {
  if (isManual(detail.visit)) { drawManual(root, detail, ctx); return; }
  const v = detail.visit;
  const dv = detail.device_view || {};
  const tz = v.tz_offset_min;
  const sites = siteLookup(detail);
  const now = serverNow();
  const site = v.site;

  const head = h('div', { class: 'view-head' },
    h('div', null,
      h('p', { class: 'crumbs' }, h('a', { href: repDayHref(v.rep_id, v.local_date) }, `← ${v.rep_id} · ${v.local_date}`)),
      h('h1', null, site ? site.name : `Visit at deleted site (${v.site_id})`),
      h('div', { class: 'chip-row' }, tierChip(site ? site.tier : null), statusChip(v.status), autoClosedChip(v),
        v.corrected ? plainChip('CORRECTED') : null, v.ambiguous ? plainChip('AMBIGUOUS SITE') : null,
        ...(v.flags || []).map(flagChip)),
      site ? h('p', { class: 'muted' }, siteAddress(site), ' · ', h('a', { href: siteHref(site.site_id) }, 'Edit site')) : null));

  // effective vs device view
  // OPEN visits: live figures capped at the last evidence (same rule for both columns, so they compare fairly).
  const insS = visitInsideSeconds(v, now);
  const lotS = visitLotSeconds(v, now);
  const dInsS = visitInsideSeconds(dv, now);
  const dLotS = visitLotSeconds(dv, now);
  const stale = staleEvidenceText(v, now);
  const rowsDef = [
    ['Site', siteLabel(sites, v.site_id), siteLabel(sites, dv.site_id)],
    ['Status', STATUS_LABEL[v.status] || v.status, STATUS_LABEL[dv.status] || dv.status],
    ['Arrived lot', fmtTime(v.lot_arrive_ms, tz), fmtTime(dv.lot_arrive_ms, tz)],
    ['Inside spells', fmtIntervals(v.inside_intervals, tz), fmtIntervals(dv.inside_intervals, tz)],
    ['Left lot', v.lot_depart_ms != null ? fmtTime(v.lot_depart_ms, tz) : 'still on lot',
      dv.lot_depart_ms != null ? fmtTime(dv.lot_depart_ms, tz) : 'still on lot'],
    ['Inside time', `${insideText(v, insS)}${stale ? ` (${stale})` : ''}`,
      `${insideText(dv, dInsS)}${stale ? ` (${stale})` : ''}`],
    ['Auto-closed', v.auto_closed === true ? `YES: no data for 24 h, closed ${fmtDateTime(v.auto_closed_at_ms, tz)}` : 'NO',
      dv.auto_closed === true ? `YES: no data for 24 h, closed ${fmtDateTime(dv.auto_closed_at_ms, tz)}` : 'NO'],
    ['Lot time (total on property)', fmtDur(lotS), fmtDur(dLotS)],
    ['Lot-only time', fmtDur(lotOnlySeconds(lotS, insS)), fmtDur(lotOnlySeconds(dLotS, dInsS))],
    ['Confidence', fmtPct(v.confidence), fmtPct(dv.confidence)],
    ['Ambiguous site', yesNo(v.ambiguous), yesNo(dv.ambiguous)],
    ['Tracking gap time', fmtDur(v.gap_seconds), fmtDur(dv.gap_seconds)],
  ];
  const effTable = table(['Field', 'Effective (shown everywhere)', 'Device-derived'],
    rowsDef.map(([f, a, b]) => h('tr', { class: a !== b ? 'diff' : '' },
      h('th', { scope: 'row' }, f), h('td', null, a), h('td', null, b, a !== b ? h('span', { class: 'chip neutral small-chip' }, 'DIFFERS') : null))));
  const effSec = h('section', { class: 'panel' }, h('h2', null, 'Effective view'),
    h('p', { class: 'muted small' }, `Rep ${v.rep_id} · tablet ${v.device_id} · local date ${v.local_date} · zone ${fmtTz(tz)}. `
      + 'Effective = device data with manager corrections applied.'),
    effTable);

  // signals + candidates
  const sigs = v.signals_used || [];
  const sigSec = h('section', { class: 'panel' }, h('h2', null, 'Signals used'),
    sigs.length ? h('ul', { class: 'plain-list' }, sigs.map((s) => h('li', null, SIGNAL_LABEL[s] || String(s).toUpperCase())))
      : emptyState('No inside signals recorded for this visit.'));
  const cands = v.candidates || [];
  if (v.ambiguous || cands.length > 1) {
    sigSec.append(h('h3', null, 'Candidate sites'),
      cands.length ? table(['Site', 'Inside score', 'Distance'], cands.map((c) => h('tr', null,
        h('td', null, siteLabel(sites, c.site_id)),
        h('td', null, typeof c.score === 'number' ? c.score.toFixed(2) : '—'),
        h('td', null, typeof c.distance_m === 'number' ? `${Math.round(c.distance_m)} m` : '—'))))
        : emptyState('No candidates were reported.'));
  }

  // transitions
  const tr = detail.transitions || [];
  const trSec = h('section', { class: 'panel' }, h('h2', null, 'Raw transitions'),
    tr.length ? table(['Time', 'Event', 'Site', 'Score', 'Decided at', 'Received by server'], tr.map((e) => h('tr', null,
      h('td', null, fmtTime(e.t_ms, e.tz_offset_min)),
      h('td', null, KIND_LABEL[e.kind] || String(e.kind)),
      h('td', null, siteLabel(sites, e.site_id)),
      h('td', null, typeof e.score === 'number' ? e.score.toFixed(2) : '—'),
      h('td', null, fmtTime(e.detected_at_ms, e.tz_offset_min)),
      h('td', null, fmtDateTime(e.received_at_ms, e.tz_offset_min)))))
      : emptyState('No transitions received for this visit.'),
    h('p', { class: 'muted small' }, `${(detail.track_samples || []).length} track samples, `
      + `${(detail.visit_closed_events || []).length} visit-closed reports, `
      + `${(detail.wifi_proposals || []).length} Wi-Fi proposals received`
      + `${wifiSourceSummary(detail.wifi_proposals)}.`));

  const confirms = detail.rep_confirms || [];
  if (confirms.length) {
    trSec.append(h('h3', null, 'Rep confirmations'), h('ul', { class: 'plain-list' }, confirms.map((c) => h('li', null,
      `${fmtTime(c.t_ms, c.tz_offset_min)}: rep chose ${siteLabel(sites, c.site_id)}`, c.note ? ` · note: ${c.note}` : ''))));
  }

  // corrections history
  const corr = detail.corrections || [];
  const fmtVal = (fieldName, val) => {
    if (fieldName === 'status') return STATUS_LABEL[val] || String(val);
    if (fieldName === 'site_id') return siteLabel(sites, val);
    if (fieldName === 'inside_intervals') return fmtIntervals(val, tz);
    if (fieldName === 'confirmed_as_recorded') return val === true ? 'YES (no times changed)' : val == null ? '—' : String(val);
    return typeof val === 'string' ? val : JSON.stringify(val);
  };
  const corrSec = h('section', { class: 'panel' }, h('h2', null, 'Corrections history'),
    corr.length ? table(['When', 'Who', 'Field', 'From', 'To', 'Reason'], corr.map((c) => h('tr', null,
      h('td', null, fmtDateTime(c.created_at_ms, tz)),
      h('td', null, c.username),
      h('td', null, FIELD_LABEL[c.field] || c.field),
      h('td', null, fmtVal(c.field, c.old_value)),
      h('td', null, fmtVal(c.field, c.new_value)),
      h('td', null, c.reason))))
      : emptyState('No corrections. This visit shows exactly what the tablet recorded.'));

  const formSec = correctionForm(detail, sites, ctx, (resp) => {
    draw(root, resp, ctx);
    const n = (resp.created || []).length;
    showBanner(`Correction saved (${n} field${n === 1 ? '' : 's'} changed).`, 'ok');
  });

  // map: site shape + anchor pin + track samples (filled = INSIDE, hollow = other)
  const prev = mapBlocks.get(root);
  if (prev) prev.destroy();
  const block = mapBlock('Map of this visit\'s site and track samples', 'map-short');
  mapBlocks.set(root, block);
  const samples = detail.track_samples || [];
  const nIn = samples.filter((s) => s.state === 'INSIDE').length;
  const mapSec = h('section', { class: 'panel' }, h('h2', null, 'Map'), block.wrap,
    h('p', { class: 'map-info' }, `${samples.length} track sample${samples.length === 1 ? '' : 's'}: `
      + `${nIn} INSIDE (filled), ${samples.length - nIn} other (hollow). ${SAMPLE_LEGEND}`));

  const longNote = longVisitNote(v, ctx, (resp) => {
    draw(root, resp, ctx);
    showBanner('Visit confirmed as recorded: no times changed, and the long-visit hold is released.', 'ok');
  });
  root.replaceChildren(head, timeLegend([tz]), longNote, h('div', { class: 'two-col' }, effSec, mapSec),
    h('div', { class: 'two-col' }, sigSec, corrSec), trSec, formSec);

  const map = block.init();
  ctx.onCleanup(() => block.destroy());
  if (map) {
    const L = window.L;
    const layer = L.layerGroup().addTo(map);
    const pts = drawSiteShape(layer, site);
    const a = siteAnchor(site);
    if (a) {
      L.marker(a, { icon: letterIcon('S', 'pin-addr'), keyboard: false })
        .bindTooltip(textNode(site ? site.name : 'Site', 'Site anchor (entrance, footprint centre or address)')).addTo(layer);
    }
    pts.push(...drawSamples(layer, samples, tz));
    if (pts.length) fitTo(map, pts, 18);
    else block.note.textContent = 'No site position or track samples to plot for this visit.';
  }
}

function correctionForm(detail, sites, ctx, onSaved) {
  const v = detail.visit;
  const tz = v.tz_offset_min;
  const sec = h('section', { class: 'panel' }, h('h2', null, 'Correct this visit'),
    h('p', { class: 'muted small' }, 'Corrections never overwrite the tablet\'s data; they are stored on top with your name and reason.'));

  // site
  const siteSel = h('select', { id: 'c-site' });
  const addOpt = (id, label) => {
    if ([...siteSel.options].some((o) => o.value === id)) return;
    siteSel.append(h('option', { value: id }, label));
  };
  addOpt(v.site_id, `${siteLabel(sites, v.site_id)} (current)`);
  for (const s of detail.candidate_sites || []) if (s) addOpt(s.site_id, siteLabel(sites, s.site_id));
  siteSel.value = v.site_id;
  const siteQ = h('input', { type: 'search', id: 'c-site-q', placeholder: 'Name, address, city or site id', maxlength: '100' });
  const siteQStatus = h('span', { class: 'muted small', 'aria-live': 'polite' });
  siteQ.addEventListener('input', debounce(async () => {
    const q = siteQ.value.trim();
    if (q.length < 2) { siteQStatus.textContent = ''; return; }
    try {
      const res = await api('GET', '/mgr/sites', { query: { q, page_size: 25 } });
      if (!ctx.alive) return;
      const items = res.items || [];
      for (const s of items) {
        sites.set(s.site_id, s);
        addOpt(s.site_id, `${s.name} (${s.site_id})${s.city ? ` · ${s.city}` : ''}`);
      }
      siteQStatus.textContent = `${items.length} match${items.length === 1 ? '' : 'es'} added to the list above.`;
    } catch (e) { ctx.error(e); }
  }, 300));

  // status
  const statusSel = h('select', { id: 'c-status' },
    h('option', { value: '' }, `No change (${STATUS_LABEL[v.status] || v.status})`),
    CLOSED_STATUSES.filter((s) => s !== v.status).map((s) => h('option', { value: s }, STATUS_LABEL[s])));

  // inside intervals
  let ivs = (v.inside_intervals || []).map((iv) => ({ start: iv[0], end: iv[1], bad: false }));
  let ivTouched = false;
  const ivList = h('div', { class: 'iv-list' });
  const toMs = (secs) => {
    let ms = localMidnightMs(v.local_date, tz) + secs * 1000;
    if (typeof v.lot_arrive_ms === 'number' && ms < v.lot_arrive_ms - 6 * 3_600_000) ms += 86_400_000;
    return ms;
  };
  function drawIvs() {
    const rows = ivs.map((iv, i) => {
      const s = h('input', { type: 'time', step: '1', value: timeInputValue(iv.start, tz), 'aria-label': `Spell ${i + 1} went inside` });
      const e = h('input', { type: 'time', step: '1', value: timeInputValue(iv.end, tz), 'aria-label': `Spell ${i + 1} came out` });
      s.addEventListener('change', () => {
        ivTouched = true;
        const x = parseTimeInput(s.value);
        iv.start = x == null ? null : toMs(x);
      });
      e.addEventListener('change', () => {
        ivTouched = true;
        const x = parseTimeInput(e.value);
        iv.end = x == null ? null : toMs(x);
      });
      return h('div', { class: 'iv-row' },
        h('span', { class: 'iv-n' }, `Spell ${i + 1}`),
        h('label', null, 'In ', s), h('label', null, 'Out ', e),
        h('button', { type: 'button', class: 'btn small', onclick: () => { ivTouched = true; ivs.splice(i, 1); drawIvs(); } }, 'Remove'));
    });
    ivList.replaceChildren(...(rows.length ? rows : [h('p', { class: 'muted small' }, 'No inside spells (inside time will be 0).')]));
  }
  drawIvs();
  const addIv = h('button', { type: 'button', class: 'btn small', onclick: () => {
    ivTouched = true;
    const base = ivs.length && typeof ivs[ivs.length - 1].end === 'number' ? ivs[ivs.length - 1].end : v.lot_arrive_ms;
    ivs.push({ start: base, end: typeof base === 'number' ? base + 10 * 60_000 : null });
    drawIvs();
  } }, 'Add inside spell');
  const resetIv = h('button', { type: 'button', class: 'btn small', onclick: () => {
    ivTouched = false;
    ivs = (v.inside_intervals || []).map((iv) => ({ start: iv[0], end: iv[1] }));
    drawIvs();
  } }, 'Reset spells');

  const reason = h('textarea', { id: 'c-reason', rows: '2', maxlength: '1000', required: true });
  const confirmBox = h('div', { class: 'confirm-box', hidden: true, role: 'region', 'aria-label': 'Confirm correction' });
  const reviewBtn = h('button', { type: 'submit', class: 'btn primary' }, 'Review correction');

  const form = h('form', { class: 'form', novalidate: true },
    field('Site', siteSel, 'Pick the account this visit was really at.'),
    field('Find another site', siteQ), siteQStatus,
    field('Status', statusSel, 'CONFIRMED = was inside; LOT ONLY = never went in; UNVERIFIED = unsure; TRACKING GAP = data missing.'),
    h('fieldset', { class: 'fieldset' }, h('legend', null, `Inside spells (times in ${fmtTz(tz)}, visit local date ${v.local_date})`),
      ivList, h('div', { class: 'btn-row' }, addIv, resetIv)),
    field('Reason (required)', reason, 'Shown in the corrections history.'),
    h('div', { class: 'btn-row' }, reviewBtn),
    confirmBox);

  function collect() {
    const body = {};
    const changes = [];
    if (siteSel.value && siteSel.value !== v.site_id) {
      body.site_id = siteSel.value;
      changes.push(['Site', siteLabel(sites, v.site_id), siteLabel(sites, siteSel.value)]);
    }
    if (statusSel.value) {
      body.status = statusSel.value;
      changes.push(['Status', STATUS_LABEL[v.status] || v.status, STATUS_LABEL[statusSel.value]]);
    }
    if (ivTouched) {
      for (let i = 0; i < ivs.length; i += 1) {
        const iv = ivs[i];
        if (typeof iv.start !== 'number' || typeof iv.end !== 'number') throw new Error(`Inside spell ${i + 1}: enter both times.`);
        if (iv.end <= iv.start) throw new Error(`Inside spell ${i + 1}: "out" must be after "in".`);
      }
      const next = ivs.map((iv) => [iv.start, iv.end]).sort((a, b) => a[0] - b[0]);
      for (let i = 1; i < next.length; i += 1) {
        if (next[i][0] < next[i - 1][1]) throw new Error('Inside spells must not overlap.');
      }
      const before = JSON.stringify(v.inside_intervals || []);
      if (JSON.stringify(next) !== before) {
        body.inside_intervals = next;
        changes.push(['Inside spells', fmtIntervals(v.inside_intervals, tz), fmtIntervals(next, tz)]);
      }
    }
    return { body, changes };
  }

  form.addEventListener('submit', (ev) => {
    ev.preventDefault();
    clearBanner();
    let res;
    try { res = collect(); } catch (e) { showBanner(e.message); return; }
    if (res.changes.length === 0) { showBanner('Nothing to correct: no field differs from the current view.'); return; }
    if (!reason.value.trim()) { showBanner('A reason is required.'); reason.focus(); return; }
    res.body.reason = reason.value.trim();
    const confirmBtn = h('button', { type: 'button', class: 'btn danger' }, 'Confirm correction');
    const backBtn = h('button', { type: 'button', class: 'btn' }, 'Go back');
    confirmBox.replaceChildren(
      h('h3', null, 'Confirm these changes'),
      table(['Field', 'From', 'To'], res.changes.map(([f, a, b]) => h('tr', null, h('th', { scope: 'row' }, f), h('td', null, a), h('td', null, b)))),
      h('p', null, h('strong', null, 'Reason: '), res.body.reason),
      h('div', { class: 'btn-row' }, confirmBtn, backBtn));
    confirmBox.hidden = false;
    reviewBtn.disabled = true;
    backBtn.addEventListener('click', () => { confirmBox.hidden = true; reviewBtn.disabled = false; reviewBtn.focus(); });
    confirmBtn.addEventListener('click', async () => {
      confirmBtn.disabled = true;
      backBtn.disabled = true;
      confirmBtn.textContent = 'Saving…';
      try {
        const resp = await api('POST', `/mgr/visits/${encodeURIComponent(v.visit_id)}/corrections`, { body: res.body });
        if (!ctx.alive) return;
        onSaved(resp);
      } catch (e) {
        ctx.error(e);
        confirmBtn.disabled = false;
        backBtn.disabled = false;
        confirmBtn.textContent = 'Confirm correction';
      }
    });
    confirmBtn.focus();
  });

  sec.append(form);
  return sec;
}
