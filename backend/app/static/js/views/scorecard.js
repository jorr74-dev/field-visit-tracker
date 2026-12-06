import { api, getConfig, getReps } from '../api.js';
import {
  h, addDays, downloadText, emptyState, fmtIsoDate, fmtNum, isIsoDate, siteHref, stat, tierChip, todayIso,
} from '../util.js';

const COLS = [
  { key: 'name', label: 'Account', type: 'text', csv: (r) => r.name ?? r.site_id },
  { key: 'tier', label: 'Tier', type: 'text', csv: (r) => r.tier ?? '' },
  { key: 'city', label: 'City', type: 'text', csv: (r) => r.city ?? '' },
  { key: 'rep_id', label: 'Rep', type: 'text', csv: (r) => r.rep_id ?? '' },
  { key: 'visit_count', label: 'Visits', type: 'num', csv: (r) => r.visit_count },
  { key: 'confirmed_visit_count', label: 'Confirmed', type: 'num', csv: (r) => r.confirmed_visit_count },
  { key: 'total_inside_hours', label: 'Inside hours', type: 'num', csv: (r) => fmtNum(r.total_inside_hours, 2) },
  { key: 'avg_inside_minutes', label: 'Avg inside min', type: 'num', csv: (r) => (r.avg_inside_minutes == null ? '' : fmtNum(r.avg_inside_minutes, 1)) },
  { key: 'last_visit_date', label: 'Last visit', type: 'text', csv: (r) => r.last_visit_date ?? '' },
  { key: 'lot_only_count', label: 'Lot-only stops', type: 'num', csv: (r) => r.lot_only_count },
  { key: 'auto_closed_no_entry_count', label: 'Auto-closed, no entry (not counted)', type: 'num',
    csv: (r) => r.auto_closed_no_entry_count ?? '' },
  { key: 'held_long_visit_hours', label: 'Held: long visit, needs review (h)', type: 'num',
    csv: (r) => (r.held_long_visit_hours == null ? '' : fmtNum(r.held_long_visit_hours, 2)) },
  { key: 'manual_visit_count', label: 'Manual visits', type: 'num', csv: (r) => r.manual_visit_count ?? '' },
  { key: 'manual_hours', label: 'Manual hours', type: 'num',
    csv: (r) => (r.manual_hours == null ? '' : fmtNum(r.manual_hours, 2)) },
];

/** CSV cell: neutralise spreadsheet formulas, then quote. */
export function csvCell(value) {
  let s = value === null || value === undefined ? '' : String(value);
  if (/^[=+\-@\t\r]/.test(s)) s = `'${s}`;
  return `"${s.replace(/"/g, '""')}"`;
}

export async function renderScorecard(root, { query, ctx }) {
  const cfg = await getConfig().catch(() => null);
  if (!ctx.alive) return;
  const today = todayIso(cfg ? cfg.default_tz_offset_min : 0);
  const to = isIsoDate(query.get('to')) ? query.get('to') : today;
  const from = isIsoDate(query.get('from')) ? query.get('from') : addDays(to, -29);
  const rep = query.get('rep') || '';
  const unvisited = query.get('unvisited') !== '0';

  const fromIn = h('input', { type: 'date', id: 'sc-from', value: from });
  const toIn = h('input', { type: 'date', id: 'sc-to', value: to });
  const repSel = h('select', { id: 'sc-rep' }, h('option', { value: '' }, 'All reps'));
  const unvisitedCb = h('input', { type: 'checkbox', id: 'sc-unv', checked: unvisited });
  const filterIn = h('input', { type: 'search', id: 'sc-filter', placeholder: 'Filter accounts in the table' });
  const exportBtn = h('button', { type: 'button', class: 'btn' }, 'Export CSV');
  const controls = h('form', { class: 'controls wrap', novalidate: true },
    h('label', { for: 'sc-from' }, 'From'), fromIn,
    h('label', { for: 'sc-to' }, 'To'), toIn,
    h('label', { for: 'sc-rep' }, 'Rep'), repSel,
    h('label', { class: 'check' }, unvisitedCb, ' Include accounts with no visits'),
    h('button', { type: 'submit', class: 'btn primary' }, 'Apply'));
  controls.addEventListener('submit', (ev) => {
    ev.preventDefault();
    const p = new URLSearchParams();
    if (isIsoDate(fromIn.value)) p.set('from', fromIn.value);
    if (isIsoDate(toIn.value)) p.set('to', toIn.value);
    if (repSel.value) p.set('rep', repSel.value);
    if (!unvisitedCb.checked) p.set('unvisited', '0');
    location.hash = `#/scorecard?${p.toString()}`;
  });

  const summary = h('div');
  const tableHost = h('div');
  root.append(
    h('div', { class: 'view-head' }, h('div', null, h('h1', null, 'Scorecard'),
      h('p', { class: 'subtitle' }, `${fmtIsoDate(from)} to ${fmtIsoDate(to)}`))),
    controls, summary,
    h('div', { class: 'controls' }, h('label', { for: 'sc-filter' }, 'Filter'), filterIn, exportBtn),
    tableHost);

  getReps().then((reps) => {
    if (!ctx.alive) return;
    for (const r of reps) repSel.append(h('option', { value: r.rep_id }, `${r.name} (${r.rep_id})`));
    repSel.value = rep;
  }).catch((e) => ctx.error(e));

  tableHost.append(h('p', { class: 'muted' }, 'Loading…'));
  const data = await api('GET', '/mgr/scorecard', {
    query: { date_from: from, date_to: to, rep_id: rep || undefined, include_unvisited: unvisited ? 'true' : 'false' },
  });
  if (!ctx.alive) return;

  const t = data.totals || {};
  summary.replaceChildren(
    h('p', { class: 'orders-note' }, `Orders: ${data.orders_connected ? 'connected' : 'not connected'}`),
    h('div', { class: 'totals' },
      stat('Visits', String(t.visit_count ?? 0)),
      stat('Confirmed', String(t.confirmed_visit_count ?? 0)),
      stat('Inside hours', fmtNum(t.total_inside_hours, 2), 'stat-key'),
      stat('Lot-only stops', String(t.lot_only_count ?? 0)),
      stat('Open now', String(t.open_visit_count ?? 0)),
      stat('Auto-closed, no entry (not counted)', String(t.auto_closed_no_entry_count ?? 0)),
      stat('Held: long visit, needs review',
        `${fmtNum(t.held_long_visit_hours ?? 0, 2)} h · ${t.held_long_visit_count ?? 0} visit${(t.held_long_visit_count ?? 0) === 1 ? '' : 's'}`),
      stat('Manual visits (separate)', String(t.manual_visit_count ?? 0)),
      stat('Manual hours (separate)', fmtNum(t.manual_hours ?? 0, 2)),
      stat('Accounts visited', `${t.sites_visited ?? 0} of ${t.sites_listed ?? 0}`)),
    h('p', { class: 'muted small' }, 'Visits = confirmed + unverified + tracking-gap visits (lot-only and open stops are counted separately; '
      + 'visits auto-closed after 24 h with no data and no confirmed entry are not counted and are listed in their own column). '
      + 'Inside hours and averages use closed visits only. Visits longer than 16 h (flag LONG VISIT) still count as visits, but their '
      + 'inside time is held out of Inside hours and averages ("Held: long visit, needs review") until a manager corrects the '
      + 'visit\'s status or inside time. Manual visits (entered by a manager) are shown in their own '
      + 'columns and are never added into Visits, Confirmed or Inside hours.'));

  const all = data.sites || [];
  let sortKey = null;
  let sortDir = 1;
  let visible = all.slice();

  function compute() {
    const f = filterIn.value.trim().toLowerCase();
    let rows = all;
    if (f) {
      rows = rows.filter((r) => [r.name, r.site_id, r.city, r.address, r.rep_id]
        .some((x) => typeof x === 'string' && x.toLowerCase().includes(f)));
    }
    rows = rows.slice();
    if (sortKey) {
      const col = COLS.find((c) => c.key === sortKey);
      rows.sort((a, b) => {
        const x = a[sortKey]; const y = b[sortKey];
        const xn = x === null || x === undefined || x === ''; const yn = y === null || y === undefined || y === '';
        if (xn && yn) return 0;
        if (xn) return 1;
        if (yn) return -1;
        if (col.type === 'num') return (x - y) * sortDir;
        return String(x).localeCompare(String(y), undefined, { sensitivity: 'base', numeric: true }) * sortDir;
      });
    }
    visible = rows;
  }

  function cell(col, r) {
    switch (col.key) {
      case 'name': return h('td', null, h('a', { href: siteHref(r.site_id) }, r.name ?? r.site_id),
        r.active === false ? h('span', { class: 'chip neutral small-chip' }, 'INACTIVE') : null);
      case 'tier': return h('td', null, tierChip(r.tier));
      case 'total_inside_hours': return h('td', { class: 'num key' }, fmtNum(r.total_inside_hours, 2));
      case 'manual_hours': return h('td', { class: 'num' }, r.manual_hours == null ? '—' : fmtNum(r.manual_hours, 2));
      case 'held_long_visit_hours': return h('td', { class: 'num' },
        r.held_long_visit_hours == null ? '—' : fmtNum(r.held_long_visit_hours, 2),
        r.held_long_visit_count ? h('div', { class: 'small muted' }, `${r.held_long_visit_count} visit${r.held_long_visit_count === 1 ? '' : 's'} held`) : null);
      case 'avg_inside_minutes': return h('td', { class: 'num' }, r.avg_inside_minutes == null ? '—' : fmtNum(r.avg_inside_minutes, 1));
      case 'last_visit_date': return h('td', null, r.last_visit_date ?? 'never');
      default: return h('td', { class: col.type === 'num' ? 'num' : '' }, r[col.key] ?? '—');
    }
  }

  function drawTable() {
    compute();
    if (all.length === 0) {
      tableHost.replaceChildren(emptyState('No accounts or visits in this range.'));
      return;
    }
    const headRow = h('tr', null, COLS.map((c) => {
      const active = sortKey === c.key;
      const btn = h('button', { type: 'button', class: 'sort-btn' }, c.label,
        h('span', { class: 'sort-ind', 'aria-hidden': 'true' }, active ? (sortDir === 1 ? ' ▲' : ' ▼') : ''));
      btn.addEventListener('click', () => {
        if (sortKey === c.key) sortDir = -sortDir;
        else { sortKey = c.key; sortDir = c.type === 'num' ? -1 : 1; }
        drawTable();
        const again = tableHost.querySelector(`th[data-key="${c.key}"] button`);
        if (again) again.focus();
      });
      return h('th', { scope: 'col', 'data-key': c.key, class: c.type === 'num' ? 'num' : '',
        'aria-sort': active ? (sortDir === 1 ? 'ascending' : 'descending') : 'none' }, btn);
    }));
    const body = visible.length
      ? visible.map((r) => h('tr', null, COLS.map((c) => cell(c, r))))
      : [h('tr', null, h('td', { colspan: String(COLS.length) }, 'No accounts match the filter.'))];
    tableHost.replaceChildren(
      h('p', { class: 'muted small' }, `${visible.length} of ${all.length} accounts shown. Click a column heading to sort.`),
      h('div', { class: 'table-wrap' }, h('table', { class: 'tbl sortable' }, h('thead', null, headRow), h('tbody', null, body))));
  }

  filterIn.addEventListener('input', drawTable);
  exportBtn.addEventListener('click', () => {
    compute();
    const lines = [COLS.map((c) => csvCell(c.label)).join(',')];
    for (const r of visible) lines.push(COLS.map((c) => csvCell(c.csv(r))).join(','));
    const name = `scorecard_${from}_${to}${rep ? `_${rep.replace(/[^a-z0-9_.-]/gi, '')}` : ''}.csv`;
    downloadText(name, `﻿${lines.join('\r\n')}\r\n`, 'text/csv;charset=utf-8');
  });

  drawTable();
}
