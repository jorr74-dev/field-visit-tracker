import { api, getConfig, getReps } from '../api.js';
import {
  h, addDays, emptyState, FLAG_LABEL, FLAG_TYPES, flagChip, flagInfo, fmtIsoDate, fmtMin, fmtTime, fmtTz,
  isIsoDate, repDayHref, severityChip, timeLegend, todayIso, visitHref,
} from '../util.js';

export async function renderFlags(root, { query, ctx }) {
  const cfg = await getConfig().catch(() => null);
  if (!ctx.alive) return;
  const tz = cfg ? cfg.default_tz_offset_min : 0;
  const today = todayIso(tz);
  const to = isIsoDate(query.get('to')) ? query.get('to') : today;
  const from = isIsoDate(query.get('from')) ? query.get('from') : addDays(to, -6);
  const rep = query.get('rep') || '';
  const type = FLAG_TYPES.includes(query.get('type')) ? query.get('type') : '';

  const fromIn = h('input', { type: 'date', id: 'fl-from', value: from });
  const toIn = h('input', { type: 'date', id: 'fl-to', value: to });
  const repSel = h('select', { id: 'fl-rep' }, h('option', { value: '' }, 'All reps'));
  const typeSel = h('select', { id: 'fl-type' }, h('option', { value: '' }, 'All flag types'),
    FLAG_TYPES.map((t) => h('option', { value: t }, FLAG_LABEL[t])));
  typeSel.value = type;
  const withUntracked = query.get('untracked') === '1';
  const untrackedCb = h('input', { type: 'checkbox', id: 'fl-untracked', checked: withUntracked });
  const controls = h('form', { class: 'controls wrap', novalidate: true },
    h('label', { for: 'fl-from' }, 'From'), fromIn,
    h('label', { for: 'fl-to' }, 'To'), toIn,
    h('label', { for: 'fl-rep' }, 'Rep'), repSel,
    h('label', { for: 'fl-type' }, 'Type'), typeSel,
    h('label', { class: 'check', for: 'fl-untracked' }, untrackedCb, ' Show untracked reps'),
    h('button', { type: 'submit', class: 'btn primary' }, 'Apply'));
  controls.addEventListener('submit', (ev) => {
    ev.preventDefault();
    const p = new URLSearchParams();
    if (isIsoDate(fromIn.value)) p.set('from', fromIn.value);
    if (isIsoDate(toIn.value)) p.set('to', toIn.value);
    if (repSel.value) p.set('rep', repSel.value);
    if (typeSel.value) p.set('type', typeSel.value);
    if (untrackedCb.checked) p.set('untracked', '1');
    location.hash = `#/flags?${p.toString()}`;
  });

  const body = h('div', null, h('p', { class: 'muted' }, 'Loading…'));
  root.append(
    h('div', { class: 'view-head' }, h('div', null, h('h1', null, 'Flags'),
      h('p', { class: 'subtitle' }, `${fmtIsoDate(from)} to ${fmtIsoDate(to)}`))),
    h('p', { class: 'note-strong' }, 'Flags are review items, not penalties.'),
    withUntracked ? '' : h('p',{ class: 'muted small' }, 'Untracked reps are hidden unless you pick them as the rep or tick "Show untracked reps". Manual visits are never flagged.'),
    controls, body);

  const repNames = new Map();
  try {
    const reps = await getReps();
    for (const r of reps) {
      repNames.set(r.rep_id, r.name);
      repSel.append(h('option', { value: r.rep_id }, `${r.name} (${r.rep_id})${r.tracked === false ? ' · not tracked' : ''}`));
    }
    repSel.value = rep;
  } catch (e) { ctx.error(e); }
  if (!ctx.alive) return;

  const data = await api('GET', '/mgr/flags', {
    query: { date_from: from, date_to: to, rep_id: rep || undefined, type: type || undefined,
      include_untracked: withUntracked ? 'true' : undefined },
  });
  if (!ctx.alive) return;

  const items = data.items || [];
  const counts = data.counts || {};
  // Known types first in a fixed order, then any type the server sends that this page does not know yet.
  const allTypes = [...FLAG_TYPES];
  for (const t of [...Object.keys(counts), ...items.map((f) => f.type)]) {
    if (t != null && !allTypes.includes(t)) allTypes.push(t);
  }
  const summary = h('ul', { class: 'count-list' }, allTypes.map((t) => h('li', null, flagChip(t), ` ${counts[t] ?? 0}`)));
  if (items.length === 0) {
    body.replaceChildren(summary, emptyState('No flags in this range.'));
    return;
  }
  const flagTz = (f) => (typeof f.tz_offset_min === 'number' ? f.tz_offset_min : tz);
  const groups = allTypes.map((t) => [t, items.filter((f) => f.type === t)]).filter(([, list]) => list.length);
  body.replaceChildren(summary,
    timeLegend(items.map(flagTz)),
    ...groups.map(([t, list]) => h('section', { class: 'panel flag-group' },
      h('h2', null, flagChip(t), ` ${list.length}`),
      h('p', { class: 'muted' }, flagInfo(t) || 'No description for this flag type yet; see each item\'s detail.'),
      h('ul', { class: 'flag-items' }, list.map((f) => {
        const ftz = flagTz(f);
        return h('li', { class: 'flag-item' },
          h('div', { class: 'flag-main' },
            severityChip(f.severity), ' ',
            h('strong', null, f.date), ' · ', repNames.get(f.rep_id) || f.rep_id,
            f.site_name ? h('span', null, ' · ', h('strong', null, f.site_name)) : null),
          h('div', { class: 'small' },
            f.detail || '',
            f.start_ms != null ? ` · ${fmtTime(f.start_ms, ftz)}${f.end_ms != null ? ` – ${fmtTime(f.end_ms, ftz)}` : ''} (${fmtTz(ftz)})` : '',
            f.minutes != null ? ` · ${fmtMin(f.minutes)}` : '',
            f.count > 1 ? ` · ${f.count} reports` : '',
            f.device_id ? ` · tablet ${f.device_id}` : ''),
          h('div', { class: 'btn-row' },
            f.visit_id ? h('a', { class: 'btn small', href: visitHref(f.visit_id) }, 'Open visit') : null,
            h('a', { class: 'btn small', href: repDayHref(f.rep_id, f.date) }, 'Open rep day')));
      })))));
}
