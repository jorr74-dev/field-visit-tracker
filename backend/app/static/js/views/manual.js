import { manualVisitForm } from '../manualform.js';
import { h, isIsoDate, repDayHref, setFlash, visitHref } from '../util.js';

/** #/manual/new?rep=<id>&date=YYYY-MM-DD&tz=<minutes> */
export async function renderManualNew(root, { query, ctx, navigate }) {
  const rep = query.get('rep') || '';
  const date = isIsoDate(query.get('date')) ? query.get('date') : '';
  const tzRaw = query.get('tz');
  const tz = tzRaw !== null && tzRaw !== '' && Number.isInteger(Number(tzRaw)) ? Number(tzRaw) : undefined;
  const back = rep && date ? h('a', { href: repDayHref(rep, date) }, `← ${rep} · ${date}`) : h('a', { href: '#/today' }, '← Today');

  const form = manualVisitForm({
    ctx, mode: 'create', repId: rep, date, tz,
    onSaved: (resp) => {
      const v = resp.visit;
      setFlash(`Manual visit added for ${v.rep_id}.`);
      navigate(visitHref(v.visit_id));
    },
  });

  root.append(
    h('div', { class: 'view-head' }, h('div', null, h('p', { class: 'crumbs' }, back), h('h1', null, 'Add manual visit'))),
    h('p', { class: 'muted' }, 'Use this when a visit happened but the tablet did not record it (for example the tablet was left in the car, '
      + 'or the rep is not tracked). Manual visits are always labelled MANUAL with your name, and are counted separately from tracked visits.'),
    h('section', { class: 'panel' }, form));
}
