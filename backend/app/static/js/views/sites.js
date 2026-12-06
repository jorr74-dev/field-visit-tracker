import { api, getConfig, getReps, session } from '../api.js';
import {
  h, clearBanner, debounce, emptyState, field, fmtDateTime, fmtTz, footprintCentroid, plainChip, showBanner, siteAddress,
  siteHref, table, tierChip,
} from '../util.js';
import { fitTo, letterIcon, mapBlock, textNode } from '../map.js';

const PAGE_SIZE = 100;

function qualityChip(q) {
  const t = q === 'UNIT' || q === 'BUILDING' ? q : 'NONE';
  return h('span', { class: `chip fq fq-${t}` }, t);
}

// ---------------------------------------------------------------------------- list

export async function renderSites(root, { query, ctx }) {
  const state = {
    q: query.get('q') || '',
    rep: query.get('rep') || '',
    active: ['true', 'false'].includes(query.get('active')) ? query.get('active') : '',
    page: Math.max(1, parseInt(query.get('page') || '1', 10) || 1),
    seeded: query.get('seeded') === '1',
  };
  const seededCb = h('input', { type: 'checkbox', id: 'st-seeded', checked: state.seeded });
  const qIn = h('input', { type: 'search', id: 'st-q', value: state.q, placeholder: 'Name, address, city or site id', maxlength: '100' });
  const repSel = h('select', { id: 'st-rep' }, h('option', { value: '' }, 'All reps'));
  const actSel = h('select', { id: 'st-active' },
    h('option', { value: '' }, 'Active and inactive'), h('option', { value: 'true' }, 'Active only'),
    h('option', { value: 'false' }, 'Inactive only'));
  actSel.value = state.active;
  const status = h('p', { class: 'muted small', 'aria-live': 'polite' });
  const host = h('div');
  const pager = h('div', { class: 'btn-row' });

  root.append(
    h('div', { class: 'view-head' }, h('h1', null, 'Sites')),
    h('div', { class: 'controls wrap' },
      h('label', { for: 'st-q' }, 'Search'), qIn,
      h('label', { for: 'st-rep' }, 'Rep'), repSel,
      h('label', { for: 'st-active' }, 'Show'), actSel,
      h('label', { class: 'check', for: 'st-seeded' }, seededCb, ' Seeded by tablet use only')),
    h('p', { class: 'small muted' }, '"Seeded by tablet use" counts Wi-Fi networks learned from a rep using the tablet at that store '
      + '(one session is enough), so these stores are worth a spot-check. Each site\'s page lists the networks.'),
    status, host, pager);

  getReps().then((reps) => {
    if (!ctx.alive) return;
    for (const r of reps) repSel.append(h('option', { value: r.rep_id }, `${r.name} (${r.rep_id})`));
    repSel.value = state.rep;
  }).catch((e) => ctx.error(e));

  let seq = 0;
  async function load() {
    // A debounced search can fire after the user has left this view: never touch the URL or DOM then.
    if (!ctx.alive) return;
    const p = new URLSearchParams();
    if (state.q) p.set('q', state.q);
    if (state.rep) p.set('rep', state.rep);
    if (state.active) p.set('active', state.active);
    if (state.page > 1) p.set('page', String(state.page));
    if (state.seeded) p.set('seeded', '1');
    const qs = p.toString();
    history.replaceState(null, '', `#/sites${qs ? `?${qs}` : ''}`);
    const my = ++seq;
    status.textContent = 'Loading…';
    const base = { q: state.q || undefined, rep_id: state.rep || undefined, active: state.active || undefined };
    try {
      if (!state.seeded) {
        const res = await api('GET', '/mgr/sites', { query: { ...base, page: state.page, page_size: PAGE_SIZE } });
        if (!ctx.alive || my !== seq) return;
        draw(res.items || [], res.total || 0, res.sites_version, '');
        return;
      }
      // The server has no "seeded" filter: read the matching list in large pages and filter on
      // wifi_tablet_seeded_count here (list rows only; no per-site detail requests).
      const BIG = 500; const MAX_PAGES = 20;
      let all = []; let total = 0; let version = null; let pageNo = 1;
      for (; pageNo <= MAX_PAGES; pageNo += 1) {
        const res = await api('GET', '/mgr/sites', { query: { ...base, page: pageNo, page_size: BIG } });
        if (!ctx.alive || my !== seq) return;
        all = all.concat(res.items || []);
        total = res.total || 0; version = res.sites_version;
        if (all.length >= total || !(res.items || []).length) break;
      }
      const seeded = all.filter((s) => (s.wifi_tablet_seeded_count || 0) > 0);
      const pages = Math.max(1, Math.ceil(seeded.length / PAGE_SIZE));
      if (state.page > pages) state.page = pages;
      const slice = seeded.slice((state.page - 1) * PAGE_SIZE, state.page * PAGE_SIZE);
      const partial = all.length < total ? ` Only the first ${all.length} of ${total} sites were checked.` : '';
      draw(slice, seeded.length, version, ` · seeded by tablet use, out of ${all.length} sites checked.${partial}`);
    } catch (e) {
      if (my === seq) { status.textContent = ''; ctx.error(e); }
    }
  }

  function draw(items, total, version, note) {
    const pages = Math.max(1, Math.ceil(total / PAGE_SIZE));
    status.textContent = `${total} site${total === 1 ? '' : 's'} · page ${state.page} of ${pages} · sites version ${version}${note}`;
    if (items.length === 0) {
      host.replaceChildren(emptyState(state.seeded ? 'No sites with Wi-Fi seeded by tablet use match.'
        : state.q ? 'No sites match this search.' : 'No sites loaded yet.'));
    } else {
      host.replaceChildren(table(['Account', 'Tier', 'Address', 'Rep', 'Footprint', 'Learned Wi-Fi', 'Seeded by tablet use', 'Entrance pin', 'Status'],
        items.map((s) => h('tr', null,
          h('td', null, h('a', { href: siteHref(s.site_id) }, s.name || s.site_id), h('div', { class: 'small muted' }, s.site_id)),
          h('td', null, tierChip(s.tier)),
          h('td', null, siteAddress(s)),
          h('td', null, s.rep_id || '—'),
          h('td', null, qualityChip(s.footprint_quality)),
          h('td', { class: 'num' }, String((s.wifi || []).length)),
          h('td', { class: 'num' }, typeof s.wifi_tablet_seeded_count === 'number'
            ? (s.wifi_tablet_seeded_count > 0 ? `${s.wifi_tablet_seeded_count} (check)` : '0') : '—'),
          h('td', null, s.entrance ? 'SET' : 'NOT SET'),
          h('td', null, s.active ? plainChip('ACTIVE', 'ok-chip') : plainChip('INACTIVE'))))));
    }
    pager.replaceChildren(
      h('button', { type: 'button', class: 'btn', disabled: state.page <= 1,
        onclick: () => { state.page -= 1; load(); } }, '← Previous page'),
      h('button', { type: 'button', class: 'btn', disabled: state.page >= pages,
        onclick: () => { state.page += 1; load(); } }, 'Next page →'));
  }

  qIn.addEventListener('input', debounce(() => { state.q = qIn.value.trim(); state.page = 1; load(); }, 300));
  repSel.addEventListener('change', () => { state.rep = repSel.value; state.page = 1; load(); });
  actSel.addEventListener('change', () => { state.active = actSel.value; state.page = 1; load(); });
  seededCb.addEventListener('change', () => { state.seeded = seededCb.checked; state.page = 1; load(); });
  await load();
}

// ---------------------------------------------------------------------------- editor

const samePoint = (a, b) => (a == null && b == null)
  || (a != null && b != null && Number(a.lat) === Number(b.lat) && Number(a.lon) === Number(b.lon));
const sameFootprint = (a, b) => JSON.stringify(a || null) === JSON.stringify(b || null);

export async function renderSiteEditor(root, { params, ctx }) {
  const siteId = params[0];
  root.append(h('h1', null, 'Site editor'), h('p', { class: 'muted' }, 'Loading site…'));
  const [res, cfg] = await Promise.all([
    api('GET', `/mgr/sites/${encodeURIComponent(siteId)}`),
    getConfig().catch(() => null),
  ]);
  if (!ctx.alive) return;
  const tz = cfg ? cfg.default_tz_offset_min : 0;
  let site = res.site;

  // editable state
  let entrance = site.entrance ? { lat: site.entrance.lat, lon: site.entrance.lon } : null;
  let footprint = Array.isArray(site.footprint) ? site.footprint.map((p) => [p[0], p[1]]) : null;
  let draft = null;

  const title = h('h1', null, site.name || site.site_id);
  const chips = h('div', { class: 'chip-row' });
  const infoDl = h('dl', { class: 'kv' });
  const histHost = h('div');

  const lotIn = h('input', { type: 'number', id: 'se-lot', min: '20', max: '400', step: '1', inputmode: 'decimal' });
  const insIn = h('input', { type: 'number', id: 'se-ins', min: '3', max: '300', step: '1', inputmode: 'decimal' });
  const activeCb = h('input', { type: 'checkbox', id: 'se-active' });
  const qualSel = h('select', { id: 'se-fq' },
    h('option', { value: 'UNIT' }, 'UNIT: outline of this store\'s own unit'),
    h('option', { value: 'BUILDING' }, 'BUILDING: outline of the whole building'),
    h('option', { value: 'NONE' }, 'NONE: no footprint'));
  const reasonIn = h('input', { type: 'text', id: 'se-reason', maxlength: '1000', placeholder: 'e.g. drew the unit from the storefront' });
  const repSel = h('select', { id: 'se-rep' });
  const repConfirm = h('div', { class: 'confirm-box', hidden: true, role: 'region', 'aria-label': 'Confirm territory change' });
  const wifiHost = h('div');
  const blocksHost = h('div');
  const ownersHost = h('div');
  const repNames = new Map();
  const repLabel = (id) => (id ? `${repNames.get(id) || id} (${id})` : 'no rep');
  function fillRepSelect() {
    const opts = [h('option', { value: '' }, '— no rep assigned —')];
    const ids = new Set(repNames.keys());
    if (site.rep_id && !ids.has(site.rep_id)) ids.add(site.rep_id);
    for (const id of ids) opts.push(h('option', { value: id }, repLabel(id)));
    repSel.replaceChildren(...opts);
    repSel.value = site.rep_id || '';
  }
  getReps().then((reps) => {
    if (!ctx.alive) return;
    for (const r of reps) {
      repNames.set(r.rep_id, `${r.name}${r.active ? '' : ', inactive'}${r.tracked === false ? ', not tracked' : ''}`);
    }
    fillRepSelect();
  }).catch((e) => ctx.error(e));
  const entranceText = h('span');
  const fpText = h('span');
  const drawHelp = h('p', { class: 'small', 'aria-live': 'polite' });

  const btnPlaceEntrance = h('button', { type: 'button', class: 'btn small' }, 'Place entrance pin');
  const btnRemoveEntrance = h('button', { type: 'button', class: 'btn small' }, 'Remove entrance pin');
  const btnDraw = h('button', { type: 'button', class: 'btn small' }, 'Draw new footprint');
  const btnUndo = h('button', { type: 'button', class: 'btn small' }, 'Undo last point');
  const btnFinish = h('button', { type: 'button', class: 'btn small' }, 'Finish shape');
  const btnCancelDraw = h('button', { type: 'button', class: 'btn small' }, 'Cancel drawing');
  const btnClearFp = h('button', { type: 'button', class: 'btn small' }, 'Clear footprint');
  const saveBtn = h('button', { type: 'submit', class: 'btn primary' }, 'Save changes');
  const resetBtn = h('button', { type: 'button', class: 'btn' }, 'Discard edits');

  const block = mapBlock('Site map editor', 'map-tall');
  const form = h('form', { class: 'form panel', novalidate: true },
    h('h2', null, 'Edit'),
    h('fieldset', { class: 'fieldset' }, h('legend', null, 'Entrance pin (door)'),
      h('p', { class: 'small' }, 'Current: ', entranceText),
      h('p', { class: 'small muted' }, 'Drag the E pin on the map to the door. Distances are measured from the entrance when set.'),
      h('div', { class: 'btn-row' }, btnPlaceEntrance, btnRemoveEntrance)),
    h('fieldset', { class: 'fieldset' }, h('legend', null, 'Footprint (building outline)'),
      h('p', { class: 'small' }, 'Current: ', fpText),
      h('div', { class: 'btn-row' }, btnDraw, btnUndo, btnFinish, btnCancelDraw, btnClearFp),
      drawHelp,
      field('Footprint quality', qualSel, 'UNIT is best for strip-mall stores; BUILDING when only the whole building is known.')),
    field('Lot radius (m)', lotIn, 'Size of the property around the entrance (20–400 m). Stops inside this circle count as on the lot. Solid circle on the map.'),
    field('Inside radius (m)', insIn, 'Used only when there is no footprint: within this distance of the entrance counts as inside (3–300 m, smaller than the lot radius). Dashed circle.'),
    h('div', { class: 'field' }, h('label', { class: 'check', for: 'se-active' }, activeCb, ' Active (tablets track this site)')),
    field('Rep (territory)', repSel, 'Only this rep\'s tablets receive and track this site. Changing it moves the site to the other rep\'s territory (you will be asked to confirm).'),
    field('Reason (optional, kept in history)', reasonIn),
    h('div', { class: 'btn-row' }, saveBtn, resetBtn),
    repConfirm);

  root.replaceChildren(
    h('div', { class: 'view-head' }, h('div', null,
      h('p', { class: 'crumbs' }, h('a', { href: '#/sites' }, '← Sites')), title, chips)),
    h('div', { class: 'split split-editor' },
      h('div', { class: 'split-side' }, block.wrap,
        h('ul', { class: 'daybar-legend' },
          h('li', null, 'E = entrance pin (drag it)'), h('li', null, 'A = geocoded address point'),
          h('li', null, 'Yellow shape = footprint'), h('li', null, 'Solid circle = lot radius'),
          h('li', null, 'Dashed circle = inside radius'))),
      h('div', { class: 'split-main' }, form, h('section', { class: 'panel' }, h('h2', null, 'Details'), infoDl),
        h('section', { class: 'panel' }, h('h2', null, 'Learned Wi-Fi networks'), wifiHost),
        h('section', { class: 'panel' }, h('h2', null, 'Blocked as the rep\'s own hotspot'), blocksHost),
        h('section', { class: 'panel' }, h('h2', null, 'Ownership history'), ownersHost))),
    h('section', { class: 'panel' }, h('h2', null, 'Change history'), histHost));

  // ------------------------------------------------------------------ map
  const map = block.init();
  ctx.onCleanup(block.destroy);
  const L = window.L;
  let fpLayer = null; let draftLine = null; let draftDots = null; let lotCircle = null; let insCircle = null;
  let entMarker = null;
  if (map) {
    L.marker([site.lat, site.lon], { icon: letterIcon('A', 'pin-addr'), keyboard: false })
      .bindTooltip(textNode('Geocoded address point')).addTo(map);
    fpLayer = L.polygon([], { color: '#ffd34d', weight: 2, fillOpacity: 0.15 }).addTo(map);
    draftLine = L.polyline([], { color: '#4ea1ff', weight: 2, dashArray: '6 4' }).addTo(map);
    draftDots = L.layerGroup().addTo(map);
    lotCircle = L.circle([site.lat, site.lon], { radius: 1, color: '#4ea1ff', weight: 2, fill: false }).addTo(map);
    insCircle = L.circle([site.lat, site.lon], { radius: 1, color: '#e6e9ee', weight: 1.5, dashArray: '5 5', fill: false }).addTo(map);
    map.on('click', (e) => {
      if (!draft) return;
      draft.push([e.latlng.lat, e.latlng.lng]);
      redraw();
    });
    map.on('dblclick', () => { if (draft) finishDraw(); });
  } else {
    for (const b of [btnPlaceEntrance, btnDraw, btnUndo, btnFinish, btnCancelDraw]) b.disabled = true;
  }

  const anchor = () => {
    if (entrance) return [entrance.lat, entrance.lon];
    const c = footprintCentroid(footprint);
    return c || [site.lat, site.lon];
  };

  function placeEntranceMarker() {
    if (!map) return;
    if (entMarker) { map.removeLayer(entMarker); entMarker = null; }
    if (!entrance) return;
    entMarker = L.marker([entrance.lat, entrance.lon], { icon: letterIcon('E', 'pin-ent'), draggable: true, keyboard: true, title: 'Entrance pin' });
    entMarker.on('dragend', () => {
      const ll = entMarker.getLatLng();
      entrance = { lat: round6(ll.lat), lon: round6(ll.lng) };
      redraw();
    });
    entMarker.addTo(map);
  }

  function fillForm() {
    lotIn.value = String(site.lot_radius_m);
    insIn.value = String(site.inside_radius_m);
    activeCb.checked = !!site.active;
    qualSel.value = site.footprint_quality || 'NONE';
    reasonIn.value = '';
    repSel.value = site.rep_id || '';
    repConfirm.hidden = true;
    title.textContent = site.name || site.site_id;
    chips.replaceChildren(tierChip(site.tier), qualityChip(site.footprint_quality),
      site.active ? plainChip('ACTIVE', 'ok-chip') : plainChip('INACTIVE'));
    drawInfo();
  }

  function drawInfo() {
    const rows = [
      ['Site id', site.site_id], ['Address', siteAddress(site) || '—'], ['Rep (territory)', site.rep_id || '—'],
      ['Footprint source', site.footprint_source || '—'], ['Learned Wi-Fi access points', String((site.wifi || []).length)],
      ['Last updated', `${fmtDateTime(site.updated_at_ms, tz)}`],
    ];
    infoDl.replaceChildren(...rows.map(([k, v]) => h('div', null, h('dt', null, k), h('dd', null, v))));
  }

  function redraw() {
    entranceText.textContent = entrance ? `${entrance.lat.toFixed(6)}, ${entrance.lon.toFixed(6)}` : 'not set (using footprint centre or address point)';
    fpText.textContent = footprint ? `${footprint.length} points` : 'none';
    btnRemoveEntrance.disabled = !entrance;
    btnPlaceEntrance.disabled = !map || !!entrance;
    btnClearFp.disabled = !footprint || !!draft;
    btnDraw.disabled = !map || !!draft;
    btnUndo.disabled = !draft || draft.length === 0;
    btnFinish.disabled = !draft;
    btnCancelDraw.disabled = !draft;
    qualSel.disabled = !footprint;
    if (!footprint) qualSel.value = 'NONE';
    drawHelp.textContent = draft
      ? `Drawing: ${draft.length} point${draft.length === 1 ? '' : 's'}. Click the map to add corners; double-click (or Finish shape) to close it.`
      : '';
    if (!map) return;
    fpLayer.setLatLngs(footprint || []);
    draftLine.setLatLngs(draft || []);
    draftDots.clearLayers();
    for (const p of draft || []) L.circleMarker(p, { radius: 4, color: '#4ea1ff', fillOpacity: 1, interactive: false }).addTo(draftDots);
    const a = anchor();
    const lot = Number(lotIn.value); const ins = Number(insIn.value);
    lotCircle.setLatLng(a); insCircle.setLatLng(a);
    lotCircle.setRadius(Number.isFinite(lot) && lot > 0 ? lot : 1);
    insCircle.setRadius(Number.isFinite(ins) && ins > 0 ? ins : 1);
  }

  function startDraw() {
    draft = [];
    map.doubleClickZoom.disable();
    map.getContainer().classList.add('drawing');
    redraw();
  }
  function endDraw() {
    draft = null;
    map.doubleClickZoom.enable();
    map.getContainer().classList.remove('drawing');
  }
  function finishDraw() {
    // A double-click also fires two clicks: drop consecutive points within a few pixels of each other.
    const pts = [];
    for (const p of draft) {
      const last = pts[pts.length - 1];
      if (last && map.latLngToContainerPoint(last).distanceTo(map.latLngToContainerPoint(p)) < 5) continue;
      pts.push(p);
    }
    if (pts.length > 3 && map.latLngToContainerPoint(pts[0]).distanceTo(map.latLngToContainerPoint(pts[pts.length - 1])) < 5) pts.pop();
    if (pts.length < 3) {
      draft = pts;
      drawHelp.textContent = 'A footprint needs at least 3 corners. Keep clicking, or cancel drawing.';
      return;
    }
    footprint = pts.map((p) => [round6(p[0]), round6(p[1])]);
    endDraw();
    redraw();
  }

  btnPlaceEntrance.addEventListener('click', () => {
    const c = map.getCenter();
    entrance = { lat: round6(c.lat), lon: round6(c.lng) };
    placeEntranceMarker();
    redraw();
  });
  btnRemoveEntrance.addEventListener('click', () => { entrance = null; placeEntranceMarker(); redraw(); });
  btnDraw.addEventListener('click', startDraw);
  btnUndo.addEventListener('click', () => { if (draft && draft.length) { draft.pop(); redraw(); } });
  btnFinish.addEventListener('click', () => { if (draft) finishDraw(); });
  btnCancelDraw.addEventListener('click', () => { endDraw(); redraw(); });
  btnClearFp.addEventListener('click', () => { footprint = null; redraw(); });
  lotIn.addEventListener('input', redraw);
  insIn.addEventListener('input', redraw);

  function resetAll() {
    entrance = site.entrance ? { lat: site.entrance.lat, lon: site.entrance.lon } : null;
    footprint = Array.isArray(site.footprint) ? site.footprint.map((p) => [p[0], p[1]]) : null;
    if (draft && map) endDraw();
    draft = null;
    fillForm();
    placeEntranceMarker();
    redraw();
  }
  resetBtn.addEventListener('click', () => { clearBanner(); resetAll(); });

  form.addEventListener('submit', async (ev) => {
    ev.preventDefault();
    clearBanner();
    if (draft) { showBanner('Finish or cancel the footprint drawing first.'); return; }
    const lot = Number(lotIn.value); const ins = Number(insIn.value);
    if (!lotIn.value || !Number.isFinite(lot) || lot < 20 || lot > 400) { showBanner('Lot radius must be 20 to 400 m.'); lotIn.focus(); return; }
    if (!insIn.value || !Number.isFinite(ins) || ins < 3 || ins > 300) { showBanner('Inside radius must be 3 to 300 m.'); insIn.focus(); return; }
    if (ins >= lot) { showBanner('Inside radius must be smaller than the lot radius.'); insIn.focus(); return; }
    const body = {};
    if (!samePoint(entrance, site.entrance)) body.entrance = entrance;
    if (!sameFootprint(footprint, site.footprint)) body.footprint = footprint;
    if (footprint && qualSel.value !== 'NONE' && qualSel.value !== site.footprint_quality) body.footprint_quality = qualSel.value;
    if (lot !== Number(site.lot_radius_m)) body.lot_radius_m = lot;
    if (ins !== Number(site.inside_radius_m)) body.inside_radius_m = ins;
    if (activeCb.checked !== !!site.active) body.active = activeCb.checked;
    const newRep = repSel.value || null;
    if (newRep !== (site.rep_id || null)) {
      if (!newRep) { showBanner('A site cannot be left without a rep here: choose the rep that should own it.'); repSel.focus(); return; }
      body.rep_id = newRep;
    }
    if (Object.keys(body).length === 0) { showBanner('Nothing to save: no changes.', 'info'); return; }
    if (reasonIn.value.trim()) body.reason = reasonIn.value.trim();
    if (body.rep_id) { askRepConfirm(body); return; }
    await doSave(body);
  });

  function askRepConfirm(body) {
    const yes = h('button', { type: 'button', class: 'btn danger' }, 'Yes, move the site and save');
    const no = h('button', { type: 'button', class: 'btn' }, 'Cancel');
    repConfirm.replaceChildren(
      h('h3', null, 'Move this site to another rep?'),
      h('p', null, `From ${repLabel(site.rep_id)} to ${repLabel(body.rep_id)}.`),
      h('p', { class: 'small' }, `${repLabel(site.rep_id)}'s tablets stop tracking this site on their next sync, and new tablet `
        + `events for it from them are refused. ${repLabel(body.rep_id)}'s tablets start tracking it. Past visits are kept.`),
      h('div', { class: 'btn-row' }, yes, no));
    repConfirm.hidden = false;
    no.addEventListener('click', () => { repConfirm.hidden = true; repSel.focus(); });
    yes.addEventListener('click', async () => {
      yes.disabled = true; no.disabled = true;
      await doSave(body);
      repConfirm.hidden = true;
    });
    yes.focus();
  }

  async function doSave(body) {
    saveBtn.disabled = true;
    saveBtn.textContent = 'Saving…';
    try {
      const out = await api('PATCH', `/mgr/sites/${encodeURIComponent(site.site_id)}`, { body });
      if (!ctx.alive) return;
      site = out.site;
      resetAll();
      const rv = out.rep_sites_versions && typeof out.rep_sites_versions === 'object'
        ? Object.entries(out.rep_sites_versions).map(([r, n]) => `${r}: ${n}`).join(', ') : '';
      showBanner(`Site saved (sites version ${out.sites_version}${rv ? `; territory versions ${rv}` : ''}). `
        + 'Affected tablets pick up the change on their next sync.', 'ok');
      loadHistory();
    } catch (e) {
      ctx.error(e);
    } finally {
      saveBtn.disabled = false;
      saveBtn.textContent = 'Save changes';
    }
  }

  const WIFI_SOURCE_LABEL = { CONFIRMED_VISIT: 'CONFIRMED VISIT', TABLET_IN_USE: 'TABLET IN USE', IMPORTED: 'IMPORTED' };
  const WIFI_SOURCE_HELP = {
    CONFIRMED_VISIT: 'Seen strongly during at least two confirmed visits.',
    TABLET_IN_USE: 'Seen while the rep was using the tablet at this site.',
    IMPORTED: 'Came with the site import.',
  };
  function drawBlocks(blocks) {
    const items = Array.isArray(blocks) ? blocks : [];
    const intro = h('p', { class: 'small muted' }, 'Networks the server decided are this rep\'s own car, MiFi or phone hotspot '
      + '(seen by the rep at another site over 150 m away, or at 2+ other sites). They are blocked for the whole of '
      + `${repLabel(site.rep_id)}'s territory, not just this store.`);
    if (!items.length) { blocksHost.replaceChildren(intro, emptyState('No hotspot blocks for this rep.')); return; }
    blocksHost.replaceChildren(intro, table(['Network (BSSID)', 'Status', 'Why', 'Since', session.isAdmin ? 'Action' : ''],
      items.map((b) => {
        const action = h('td');
        const idle = () => {
          if (!session.isAdmin) { action.replaceChildren(''); return; }
          const btn = h('button', { type: 'button', class: 'btn small' }, 'Unblock…');
          btn.addEventListener('click', confirmUnblock);
          action.replaceChildren(btn);
        };
        function confirmUnblock() {
          clearBanner();
          const yes = h('button', { type: 'button', class: 'btn small danger' }, 'Yes, unblock');
          const no = h('button', { type: 'button', class: 'btn small' }, 'Cancel');
          action.replaceChildren(
            h('p', { class: 'small' }, `Unblock ${b.bssid} for ${repLabel(b.rep_id)}? The server puts it back on this rep's stores `
              + 'where earlier reports still justify it, and ignores the old reports that caused the block. Only fresh reports '
              + 'received after the unblock can block it again.'),
            h('div', { class: 'btn-row' }, yes, no));
          no.addEventListener('click', idle);
          yes.addEventListener('click', async () => {
            yes.disabled = true; no.disabled = true;
            try {
              const out = await api('DELETE', `/mgr/reps/${encodeURIComponent(b.rep_id)}/wifi-blocks/${encodeURIComponent(b.bssid)}`);
              if (!ctx.alive) return;
              // Restored sites: use the response if the server lists them; otherwise report this site only.
              const listed = Array.isArray(out && out.restored_site_ids) ? out.restored_site_ids
                : Array.isArray(out && out.site_ids) ? out.site_ids : null;
              let where;
              if (listed) {
                where = listed.length
                  ? `The network was put back on ${listed.length} site${listed.length === 1 ? '' : 's'}: ${listed.join(', ')}.`
                  : 'No site got the network back (no remaining report justifies it yet).';
              } else {
                const r2 = await api('GET', `/mgr/sites/${encodeURIComponent(site.site_id)}`);
                if (!ctx.alive) return;
                const here = ((r2.site && r2.site.wifi) || []).includes(out.bssid || b.bssid);
                where = `On this site the network is ${here ? 'back in the learned list' : 'not restored (no report here justifies it)'}. `
                  + 'The server does not yet report which of the rep\'s other sites got it back (it is recorded in the server\'s audit log).';
              }
              showBanner(`${out.bssid || b.bssid} unblocked for ${repLabel(b.rep_id)}. ${where} `
                + 'Fresh reports received from now on can block it again.', 'ok');
              loadHistory();
            } catch (e) { ctx.error(e); idle(); }
          });
          no.focus();
        }
        idle();
        return h('tr', null,
          h('td', null, h('code', null, b.bssid)),
          h('td', null, plainChip(`Blocked as ${b.rep_id}'s own hotspot`)),
          h('td', { class: 'small' }, b.reason || '—'),
          h('td', null, b.created_at_ms ? fmtDateTime(b.created_at_ms, tz) : '—'),
          action);
      })),
    session.isAdmin ? '' : h('p', { class: 'small muted' }, 'Only an admin can unblock a network.'));
  }

  function drawOwners(history, reassignment) {
    const items = Array.isArray(history) ? history.slice() : [];
    if (!items.length && reassignment && reassignment.prev_rep_id) {
      items.push({ rep_id: reassignment.prev_rep_id, reassigned_at_ms: reassignment.reassigned_at_ms });
    }
    const current = h('p', null, h('strong', null, 'Current rep: '), repLabel(site.rep_id));
    if (!items.length) { ownersHost.replaceChildren(current, emptyState('This site has not been moved between reps.')); return; }
    ownersHost.replaceChildren(current,
      h('ul', { class: 'plain-list' }, items.map((o) => h('li', null,
        `Previously ${repLabel(o.rep_id)}; moved away ${o.reassigned_at_ms ? fmtDateTime(o.reassigned_at_ms, tz) : 'at an unknown time'}.`))),
      h('p', { class: 'small muted' }, 'Newest first; the last 3 previous owners are kept. A previous owner\'s tablet may still deliver '
        + 'data from before the move, and finish a visit already in progress, if it arrives within 7 days of the move.'),
      h('p', { class: 'small muted' }, `Times in ${fmtTz(tz)} (server default zone).`));
  }

  function drawWifi(sources, wifiList) {
    const rows = Array.isArray(sources) ? sources.slice() : [];
    const known = new Set(rows.map((s) => s.bssid));
    for (const b of wifiList || []) if (!known.has(b)) rows.push({ bssid: b, source: null, learned_at_ms: null });
    if (!rows.length) { wifiHost.replaceChildren(emptyState('No Wi-Fi networks learned for this site yet.')); return; }
    const seeded = rows.filter((s) => s.source === 'TABLET_IN_USE').length;
    wifiHost.replaceChildren(
      h('p', { class: seeded ? 'note-strong' : 'small muted' },
        `Seeded by tablet use: ${seeded} of ${rows.length} network${rows.length === 1 ? '' : 's'}`
        + (seeded ? ' (learned from one session of the rep using the tablet here; worth a spot-check).' : '.')),
      table(['Network (BSSID)', 'How it was learned', 'Learned'], rows.map((s) => h('tr', null,
      h('td', null, h('code', null, s.bssid)),
      h('td', null, plainChip(s.source ? (WIFI_SOURCE_LABEL[s.source] || String(s.source)) : 'UNKNOWN'),
        h('div', { class: 'small muted' }, (s.source && WIFI_SOURCE_HELP[s.source]) || '')),
      h('td', null, s.learned_at_ms == null ? (s.source === 'IMPORTED' ? 'at import' : '—') : fmtDateTime(s.learned_at_ms, tz))))),
    h('p', { class: 'muted small' }, `Learned times in ${fmtTz(tz)} (server default zone).`));
  }

  function drawHistory(hist) {
    if (!hist.length) { histHost.replaceChildren(emptyState('No manager changes recorded for this site.')); return; }
    histHost.replaceChildren(table(['When', 'Who', 'Changes', 'Reason'], hist.slice().reverse().map((x) => {
      const ch = (x.detail && x.detail.changes) || {};
      const lines = Object.entries(ch).map(([k, v]) => h('div', null, `${k}: ${describe(v && v.old)} → ${describe(v && v.new)}`));
      return h('tr', null, h('td', null, fmtDateTime(x.created_at_ms, tz)), h('td', null, x.username || '—'),
        h('td', null, lines.length ? lines : x.action), h('td', null, (x.detail && x.detail.reason) || '—'));
    })), h('p', { class: 'muted small' }, `Times in ${fmtTz(tz)} (server default zone), 12-hour clock.`));
  }
  async function loadHistory() {
    try {
      const r = await api('GET', `/mgr/sites/${encodeURIComponent(site.site_id)}`);
      if (!ctx.alive) return;
      // The server changes these two itself (unblock, learning): keep the Details panel in step with the
      // lists below without touching unsaved edits in the form.
      if (r.site) { site.wifi = r.site.wifi; site.updated_at_ms = r.site.updated_at_ms; drawInfo(); }
      drawHistory(r.history || []);
      drawWifi(r.wifi_sources, r.site && r.site.wifi);
      drawBlocks(r.wifi_rep_blocks);
      drawOwners(r.owner_history, r.reassignment);
    } catch (e) { ctx.error(e); }
  }

  fillRepSelect();
  fillForm();
  placeEntranceMarker();
  redraw();
  drawHistory(res.history || []);
  drawWifi(res.wifi_sources, site.wifi);
  drawBlocks(res.wifi_rep_blocks);
  drawOwners(res.owner_history, res.reassignment);
  if (map) {
    const pts = [[site.lat, site.lon], anchor()];
    if (footprint) pts.push(...footprint);
    const lot = Number(site.lot_radius_m);
    if (Number.isFinite(lot)) {
      const b = L.latLng(anchor()).toBounds(lot * 2);
      pts.push([b.getSouth(), b.getWest()], [b.getNorth(), b.getEast()]);
    }
    fitTo(map, pts, 18);
  }
}

function round6(x) { return Math.round(x * 1e6) / 1e6; }

function describe(v) {
  if (v === null || v === undefined) return 'none';
  if (Array.isArray(v)) return `${v.length} points`;
  if (typeof v === 'object') {
    if ('lat' in v && 'lon' in v) return `${Number(v.lat).toFixed(5)}, ${Number(v.lon).toFixed(5)}`;
    return 'set';
  }
  if (typeof v === 'boolean') return v ? 'yes' : 'no';
  return String(v);
}
