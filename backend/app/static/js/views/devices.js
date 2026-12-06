import { api, getConfig, getReps, invalidateReps, session } from '../api.js';
import {
  h, clearBanner, emptyState, field, fmtAgo, fmtDateTime, fmtTz, plainChip, showBanner, table, trackingChip, yesNo,
} from '../util.js';

const REP_ID_RE = /^[a-z0-9_.-]{1,64}$/;

export async function renderDevices(root, { ctx }) {
  const cfg = await getConfig().catch(() => null);
  if (!ctx.alive) return;
  const tz = cfg ? cfg.default_tz_offset_min : 0;
  const tzOf = (x) => (x && typeof x.tz_offset_min === 'number' ? x.tz_offset_min : tz);

  const devHost = h('div', null, h('p', { class: 'muted' }, 'Loading…'));
  const showRevoked = h('input', { type: 'checkbox', id: 'dv-revoked', checked: true });
  const repHost = h('div');
  const codeHost = h('div');
  const codeResult = h('div', { 'aria-live': 'polite' });

  // --------------------------------------------------------- rep add form
  const newRepId = h('input', { id: 'rp-id', maxlength: '64', autocapitalize: 'none', spellcheck: 'false', placeholder: 'e.g. maria' });
  const newRepName = h('input', { id: 'rp-name', maxlength: '200', placeholder: 'e.g. Maria' });
  const newRepTracked = h('input', { type: 'checkbox', id: 'rp-tracked', checked: true });
  const repForm = h('form', { class: 'form inline-form', novalidate: true },
    field('Rep id', newRepId, 'Lowercase letters, digits, _ . - (max 64). Cannot be changed later.'),
    field('Name', newRepName),
    h('div', { class: 'field' }, h('label', { class: 'check', for: 'rp-tracked' }, newRepTracked,
      ' Tracked (tablets record visits). Untick for a rep whose visits are only entered by hand.')),
    h('div', { class: 'btn-row' }, h('button', { type: 'submit', class: 'btn primary' }, 'Add rep')));
  repForm.addEventListener('submit', async (ev) => {
    ev.preventDefault();
    clearBanner();
    const id = newRepId.value.trim();
    const name = newRepName.value.trim();
    if (!REP_ID_RE.test(id)) { showBanner('Rep id must be lowercase letters, digits, _ . - (1 to 64 characters).'); newRepId.focus(); return; }
    if (!name) { showBanner('Enter the rep\'s name.'); newRepName.focus(); return; }
    try {
      await api('POST', '/mgr/reps', { body: { rep_id: id, name, tracked: newRepTracked.checked } });
      if (!ctx.alive) return;
      newRepId.value = '';
      newRepName.value = '';
      newRepTracked.checked = true;
      invalidateReps();
      showBanner(`Rep ${name} (${id}) added.`, 'ok');
      await loadReps();
    } catch (e) { ctx.error(e); }
  });

  // --------------------------------------------------------- enrol code form
  const codeRep = h('select', { id: 'ec-rep' });
  const codeNote = h('p', { class: 'small', 'aria-live': 'polite' });
  const codeBtn = h('button', { type: 'submit', class: 'btn primary' }, 'Create enrol code');
  const repTracked = new Map();
  const updateCodeNote = () => {
    const untracked = codeRep.value && repTracked.get(codeRep.value) === false;
    codeBtn.disabled = !!untracked;
    codeNote.textContent = untracked
      ? 'This rep is not tracked, so no tablet can be enrolled for them. Turn tracking on in the Reps list first.'
      : '';
  };
  codeRep.addEventListener('change', updateCodeNote);
  const codeForm = h('form', { class: 'form inline-form', novalidate: true },
    field('Rep', codeRep, 'The tablet enrolled with this code will belong to this rep. Untracked reps are listed but cannot get codes.'),
    codeNote,
    h('div', { class: 'btn-row' }, codeBtn));
  codeForm.addEventListener('submit', async (ev) => {
    ev.preventDefault();
    clearBanner();
    if (!codeRep.value) { showBanner('Choose a rep first.'); return; }
    if (repTracked.get(codeRep.value) === false) { updateCodeNote(); return; }
    try {
      const out = await api('POST', '/mgr/enroll-codes', { body: { rep_id: codeRep.value } });
      if (!ctx.alive) return;
      const dismiss = h('button', { type: 'button', class: 'btn' }, 'I have written it down, hide it');
      dismiss.addEventListener('click', () => codeResult.replaceChildren());
      codeResult.replaceChildren(h('div', { class: 'code-box' },
        h('p', null, `Enrol code for ${out.rep_id}:`),
        h('p', { class: 'code-big', 'aria-label': `Code ${String(out.code).split('').join(' ')}` }, out.code),
        h('p', null, `Expires ${fmtDateTime(out.expires_at_ms, tzOf(out))} (${fmtTz(tzOf(out))}, rep's zone). Single use.`),
        h('p', { class: 'note-strong' }, 'This code is shown only once. Enter it on the tablet now or write it down.'),
        dismiss));
      await loadCodes();
    } catch (e) { ctx.error(e); }
  });

  root.append(
    h('div', { class: 'view-head' }, h('h1', null, 'Devices & enrolment')),
    h('section', { class: 'panel' }, h('h2', null, 'Tablets'),
      h('div', { class: 'controls' }, h('label', { class: 'check', for: 'dv-revoked' }, showRevoked, ' Show revoked tablets')),
      devHost),
    h('div', { class: 'two-col' },
      h('section', { class: 'panel' }, h('h2', null, 'Enrol a tablet'), codeForm, codeResult,
        h('h3', null, 'Recent codes'), codeHost),
      h('section', { class: 'panel' }, h('h2', null, 'Reps'), repHost, h('h3', null, 'Add a rep'), repForm)),
    h('p', { class: 'legend' }, 'Tablet and enrol-code times are shown in that tablet\'s or rep\'s own zone (marked), 12-hour clock.'));

  const repNames = new Map();

  async function loadReps() {
    try {
      const reps = await getReps(true);
      if (!ctx.alive) return;
      repNames.clear();
      repTracked.clear();
      for (const r of reps) { repNames.set(r.rep_id, r.name); repTracked.set(r.rep_id, r.tracked !== false); }
      const prev = codeRep.value;
      codeRep.replaceChildren(h('option', { value: '' }, 'Choose a rep…'),
        ...reps.filter((r) => r.active).map((r) => h('option', { value: r.rep_id, disabled: r.tracked === false },
          `${r.name} (${r.rep_id})${r.tracked === false ? ' · NOT TRACKED: no codes' : ''}`)));
      codeRep.value = prev;
      updateCodeNote();
      repHost.replaceChildren(reps.length ? table(['Rep', 'Id', 'Status', 'Tracked', 'Tablets (active / all)', 'Sites', 'Action'],
        reps.map(repRow))
        : emptyState('No reps yet. Add one below.'));
    } catch (e) { ctx.error(e); }
  }

  async function patchRep(r, body, okMsg) {
    try {
      await api('PATCH', `/mgr/reps/${encodeURIComponent(r.rep_id)}`, { body });
      if (!ctx.alive) return true;
      invalidateReps();
      showBanner(okMsg, 'ok');
      await loadReps();
      return true;
    } catch (e) {
      ctx.error(e);
      return false;
    }
  }

  function repRow(r) {
    const nameCell = h('td', null, r.name);
    const action = h('td');
    function idle() {
      nameCell.replaceChildren(r.name);
      const rename = h('button', { type: 'button', class: 'btn small' }, 'Rename');
      const toggle = h('button', { type: 'button', class: `btn small${r.active ? ' danger' : ''}` },
        r.active ? 'Deactivate…' : 'Activate…');
      const tracked = r.tracked !== false;
      const trackBtn = h('button', { type: 'button', class: 'btn small' }, tracked ? 'Stop tracking…' : 'Start tracking…');
      rename.addEventListener('click', renameMode);
      toggle.addEventListener('click', confirmToggle);
      trackBtn.addEventListener('click', confirmTracked);
      const purgeBtn = session.isAdmin ? h('button', { type: 'button', class: 'btn small danger' }, 'Delete tracking data…') : null;
      if (purgeBtn) purgeBtn.addEventListener('click', () => openPurgeDialog(r, purgeBtn));
      action.replaceChildren(h('div', { class: 'btn-row' }, rename, toggle, trackBtn, purgeBtn));
    }
    function confirmTracked() {
      clearBanner();
      const next = r.tracked === false;
      const yes = h('button', { type: 'button', class: `btn small${next ? ' primary' : ' danger'}` },
        next ? 'Yes, start tracking' : 'Yes, stop tracking');
      const no = h('button', { type: 'button', class: 'btn small' }, 'Cancel');
      action.replaceChildren(
        h('p', { class: 'small' }, next
          ? `Start tracking ${r.name}? Their enrolled tablets start collecting again on their next config check, and you can create enrol codes for them.`
          : `Stop tracking ${r.name}? Their tablets stop collecting on their next config check, anything they still send is refused, `
            + 'and no new enrol codes can be created. Existing visits and manual visits are kept; manual visits can still be added. '
            + 'They are hidden from Today and Flags unless "Show untracked reps" is ticked.'),
        h('div', { class: 'btn-row' }, yes, no));
      no.addEventListener('click', idle);
      yes.addEventListener('click', async () => {
        yes.disabled = true; no.disabled = true;
        if (!(await patchRep(r, { tracked: next }, `Tracking ${next ? 'started' : 'stopped'} for ${r.name}.`))) idle();
      });
      no.focus();
    }
    function renameMode() {
      clearBanner();
      const inp = h('input', { type: 'text', maxlength: '200', value: r.name, 'aria-label': `New name for ${r.rep_id}` });
      const save = h('button', { type: 'button', class: 'btn small primary' }, 'Save name');
      const cancel = h('button', { type: 'button', class: 'btn small' }, 'Cancel');
      nameCell.replaceChildren(inp);
      action.replaceChildren(h('div', { class: 'btn-row' }, save, cancel));
      cancel.addEventListener('click', idle);
      const submit = async () => {
        const name = inp.value.trim();
        if (!name) { showBanner('The name must not be empty.'); inp.focus(); return; }
        if (name === r.name) { idle(); return; }
        save.disabled = true; cancel.disabled = true;
        if (!(await patchRep(r, { name }, `Rep ${r.rep_id} renamed to ${name}.`))) {
          save.disabled = false; cancel.disabled = false;
        }
      };
      save.addEventListener('click', submit);
      inp.addEventListener('keydown', (ev) => {
        if (ev.key === 'Enter') { ev.preventDefault(); submit(); }
        if (ev.key === 'Escape') { ev.preventDefault(); idle(); }
      });
      inp.focus();
      inp.select();
    }
    function confirmToggle() {
      clearBanner();
      const next = !r.active;
      const yes = h('button', { type: 'button', class: `btn small${next ? ' primary' : ' danger'}` },
        next ? 'Yes, activate' : 'Yes, deactivate');
      const no = h('button', { type: 'button', class: 'btn small' }, 'Cancel');
      action.replaceChildren(
        h('p', { class: 'small' }, next
          ? `Activate ${r.name}? They appear on the Today board again and can be given enrol codes.`
          : `Deactivate ${r.name}? They leave the Today board, get no device or health flags, and cannot be given new enrol codes. Their visit history is kept.`),
        h('div', { class: 'btn-row' }, yes, no));
      no.addEventListener('click', idle);
      yes.addEventListener('click', async () => {
        yes.disabled = true; no.disabled = true;
        if (!(await patchRep(r, { active: next }, `Rep ${r.name} ${next ? 'activated' : 'deactivated'}.`))) idle();
      });
      no.focus();
    }
    idle();
    return h('tr', { class: r.active ? '' : 'row-muted' }, nameCell, h('td', null, r.rep_id),
      h('td', null, r.active ? plainChip('ACTIVE', 'ok-chip') : plainChip('INACTIVE')),
      h('td', null, r.tracked === false ? plainChip('Tracked: NO', 'tr-none') : plainChip('Tracked: YES', 'ok-chip')),
      h('td', { class: 'num' }, `${r.active_device_count} / ${r.device_count}`),
      h('td', { class: 'num' }, String(r.site_count)),
      action);
  }

  // ------------------------------------------------------- purge (admin only)
  const PURGE_COUNT_LABEL = {
    visits: 'Tablet-recorded visits deleted',
    visit_corrections: 'Corrections on those visits deleted',
    events: 'Tablet events deleted (all kinds)',
    track_samples: '… of which track samples',
    heartbeats: '… of which heartbeats',
    wifi_proposals: 'Wi-Fi proposals deleted',
    devices: 'Tablets removed (tokens stop working)',
    enroll_codes: 'Enrol codes deleted',
    wifi_bssids_unlearned: 'Learned Wi-Fi networks removed from sites',
    manual_visits_kept: 'Manual visits kept',
    blacklist_cleared: 'Wi-Fi blocklist entries cleared (0 when the option was off)',
  };

  function openPurgeDialog(r, opener) {
    clearBanner();
    const input = h('input', { type: 'text', id: 'purge-confirm', autocomplete: 'off', autocapitalize: 'none', spellcheck: 'false' });
    const clearBl = h('input', { type: 'checkbox', id: 'purge-clear-bl' });
    const del = h('button', { type: 'button', class: 'btn danger', disabled: true }, 'Delete tracking data');
    const cancel = h('button', { type: 'button', class: 'btn' }, 'Cancel');
    const status = h('div', { 'aria-live': 'polite' });
    const body = h('div', null,
      h('h2', { id: 'purge-title' }, `Delete tracking data for ${r.name} (${r.rep_id})`),
      h('p', { class: 'note-strong' }, 'This cannot be undone.'),
      h('h3', null, 'Deleted'),
      h('ul', { class: 'plain-list' },
        h('li', null, 'All visits recorded by this rep\'s tablets, and any corrections made to them.'),
        h('li', null, 'All events from this rep\'s tablets: track samples, heartbeats, health reports, transitions and the rest. '
          + 'Flags based on them disappear.'),
        h('li', null, 'Wi-Fi proposals from this rep\'s tablets.'),
        h('li', null, 'This rep\'s tablets (their tokens stop working; they must be re-enrolled) and enrol codes.'),
        h('li', null, 'Learned Wi-Fi networks that no remaining proposal supports (removed from the sites).')),
      h('h3', null, 'Kept'),
      h('ul', { class: 'plain-list' },
        h('li', null, 'The rep record itself.'),
        h('li', null, 'Manual visits.'),
        h('li', null, 'Sites and Wi-Fi from the site import (imported networks are never removed).'),
        h('li', null, 'The Wi-Fi blocklist and this rep\'s hotspot blocks, unless you tick the option below.'),
        h('li', null, 'An audit entry recording who deleted what, with the counts.')),
      h('fieldset', { class: 'fieldset' }, h('legend', null, 'Optional'),
        h('label', { class: 'check', for: 'purge-clear-bl' }, clearBl, ' Also clear Wi-Fi blocklist entries that came from this rep'),
        h('p', { class: 'small muted' }, 'When ticked, the purge also removes every hotspot block for this rep\'s own territory, and any '
          + 'global blocklist entry (a network once seen at sites over 300 m apart) for which no proposal remains after this rep\'s data '
          + 'is gone. Entries that another rep\'s data contributed to are never cleared. Leave it unticked to keep all blocks.')),
      field(`Type the rep id "${r.rep_id}" to confirm`, input),
      h('div', { class: 'btn-row' }, del, cancel),
      status);
    const dlg = h('dialog', { class: 'dialog', 'aria-labelledby': 'purge-title' }, body);
    document.body.append(dlg);
    const close = () => {
      try { dlg.close(); } catch { /* not open */ }
      dlg.remove();
      if (opener && opener.isConnected) opener.focus();
    };
    ctx.onCleanup(close);
    dlg.addEventListener('cancel', (ev) => { ev.preventDefault(); close(); });
    input.addEventListener('input', () => { del.disabled = input.value.trim() !== r.rep_id; });
    cancel.addEventListener('click', close);
    del.addEventListener('click', async () => {
      if (input.value.trim() !== r.rep_id) return;
      del.disabled = true; cancel.disabled = true; input.disabled = true; clearBl.disabled = true;
      del.textContent = 'Deleting…';
      try {
        const out = await api('POST', `/mgr/reps/${encodeURIComponent(r.rep_id)}/purge-tracking`,
          { body: clearBl.checked
            ? { confirm_rep_id: r.rep_id, clear_blacklist_from_rep: true }
            : { confirm_rep_id: r.rep_id } });
        if (!ctx.alive) return;
        const counts = out.counts || {};
        const keys = [...Object.keys(PURGE_COUNT_LABEL).filter((k) => k in counts),
          ...Object.keys(counts).filter((k) => !(k in PURGE_COUNT_LABEL))];
        const done = h('button', { type: 'button', class: 'btn primary' }, 'Close');
        done.addEventListener('click', async () => {
          close();
          invalidateReps();
          await Promise.all([loadDevices(), loadReps(), loadCodes()]);
        });
        body.replaceChildren(
          h('h2', { id: 'purge-title' }, `Tracking data deleted for ${r.name} (${r.rep_id})`),
          h('p', null, `By ${out.purged_by || '—'} at ${fmtDateTime(out.purged_at_ms, tz)} (${fmtTz(tz)}).`),
          table(['What', 'Count'], keys.map((k) => h('tr', null,
            h('th', { scope: 'row' }, PURGE_COUNT_LABEL[k] || k), h('td', { class: 'num' }, String(counts[k]))))),
          h('div', { class: 'btn-row' }, done));
        done.focus();
      } catch (e) {
        status.replaceChildren(h('p', { class: 'banner banner-error' }, h('strong', null, 'Error: '), e.message || String(e)));
        del.textContent = 'Delete tracking data';
        cancel.disabled = false; input.disabled = false; clearBl.disabled = false;
        del.disabled = input.value.trim() !== r.rep_id;
      }
    });
    if (typeof dlg.showModal === 'function') dlg.showModal(); else dlg.setAttribute('open', '');
    input.focus();
  }

  async function loadCodes() {
    try {
      const res = await api('GET', '/mgr/enroll-codes');
      if (!ctx.alive) return;
      const items = (res.items || []).slice(0, 25);
      codeHost.replaceChildren(items.length ? table(['Code ends', 'Rep', 'Status', 'Created', 'Expires', 'Used'],
        items.map((c) => {
          const ctz = tzOf(c);
          return h('tr', null,
            h('td', null, `…${c.code_hint}`), h('td', null, c.rep_id),
            h('td', null, plainChip(String(c.status || 'UNKNOWN'), c.status === 'ACTIVE' ? 'ok-chip' : 'neutral')),
            h('td', null, `${fmtDateTime(c.created_at_ms, ctz)} by ${c.created_by || '—'}`),
            h('td', null, fmtDateTime(c.expires_at_ms, ctz), h('div', { class: 'small muted' }, fmtTz(ctz))),
            h('td', null, c.used_at_ms ? fmtDateTime(c.used_at_ms, ctz) : '—'));
        }))
        : emptyState('No enrol codes created yet.'));
    } catch (e) { ctx.error(e); }
  }

  async function loadDevices() {
    try {
      const res = await api('GET', '/mgr/devices', { query: { include_revoked: showRevoked.checked ? 'true' : 'false' } });
      if (!ctx.alive) return;
      const items = res.items || [];
      const now = Date.now();
      if (!items.length) {
        devHost.replaceChildren(emptyState('No tablets enrolled. Create an enrol code below and enter it on the tablet.'));
        return;
      }
      devHost.replaceChildren(table(['Rep', 'Tablet', 'Tracking', 'Last heartbeat', 'Battery', 'Health checks', 'Enrolled', 'Action'],
        items.map((d) => deviceRow(d, now))));
    } catch (e) { ctx.error(e); }
  }

  function deviceRow(d, now) {
    const hb = d.last_heartbeat || {};
    const dtz = typeof d.tz_offset_min === 'number' ? d.tz_offset_min
      : typeof d.last_tz_offset_min === 'number' ? d.last_tz_offset_min : tz;
    const boe = d.battery_optimization_exempt !== undefined ? d.battery_optimization_exempt : hb.battery_optimization_exempt;
    const action = h('td');
    function showRevoke() {
      if (d.revoked) {
        action.replaceChildren(plainChip('REVOKED'), h('div', { class: 'small muted' }, fmtDateTime(d.revoked_at_ms, dtz)));
        return;
      }
      const btn = h('button', { type: 'button', class: 'btn small danger' }, 'Revoke…');
      btn.addEventListener('click', () => {
        const yes = h('button', { type: 'button', class: 'btn small danger' }, 'Yes, revoke');
        const no = h('button', { type: 'button', class: 'btn small' }, 'Cancel');
        action.replaceChildren(h('p', { class: 'small' }, 'Revoke this tablet? It stops syncing immediately and must be re-enrolled.'),
          h('div', { class: 'btn-row' }, yes, no));
        no.addEventListener('click', () => { showRevoke(); });
        yes.addEventListener('click', async () => {
          yes.disabled = true; no.disabled = true;
          try {
            await api('POST', `/mgr/devices/${encodeURIComponent(d.device_id)}/revoke`);
            if (!ctx.alive) return;
            showBanner(`Tablet "${d.label || d.device_id}" revoked.`, 'ok');
            await Promise.all([loadDevices(), loadReps()]);
          } catch (e) {
            ctx.error(e);
            showRevoke();
          }
        });
        yes.focus();
      });
      action.replaceChildren(btn);
    }
    showRevoke();
    const checks = h('ul', { class: 'checks' },
      h('li', null, `Location on: ${yesNo(hb.location_enabled)}`),
      h('li', null, `Precise permission: ${yesNo(hb.fine_permission)}`),
      h('li', null, `Background permission: ${yesNo(hb.background_permission)}`),
      h('li', null, `Tracking running: ${yesNo(hb.tracking_active)}`),
      h('li', null, `Tablet says in work hours: ${yesNo(hb.in_work_window)}`),
      h('li', null, `Sampling: ${hb.sampling_mode || '—'} · Unsent queue: ${hb.queue_depth ?? '—'}`));
    const boeLine = h('p', { class: `small boe${boe === false ? ' boe-no' : ''}` },
      `Battery optimisation exempt: ${yesNo(boe)}`,
      boe === false ? h('span', { class: 'muted' }, ' (tracking may not start by itself each morning)') : null);
    // Top-level fields (null when the app did not send them); fall back to the raw heartbeat.
    const pick = (k) => (d[k] !== undefined ? d[k] : hb[k]);
    const step = pick('step_sensor');
    const hotspot = pick('hotspot_filter_active');
    const sensorLines = h('ul', { class: 'checks' },
      h('li', null, `Step sensor: ${step === true ? 'YES' : step === false ? 'NO' : 'not reported'}`),
      h('li', null, `Hotspot filter: ${hotspot === true ? 'ACTIVE' : hotspot === false ? 'idle' : 'not reported'}`));
    return h('tr', { class: d.revoked ? 'row-muted' : '' },
      h('td', null, d.rep_name || d.rep_id, h('div', { class: 'small muted' }, d.rep_id)),
      h('td', null, d.label || '(no label)', h('div', { class: 'small muted' }, `App ${d.app_version || '—'} · ${d.device_id}`)),
      h('td', null, d.revoked ? plainChip('REVOKED') : trackingChip(d.tracking_state)),
      h('td', null, d.last_heartbeat_ms ? fmtAgo(d.last_heartbeat_ms, now) : 'never',
        d.last_heartbeat_ms ? h('div', { class: 'small muted' }, `${fmtDateTime(d.last_heartbeat_ms, dtz)} (${fmtTz(dtz)})`) : null),
      h('td', { class: 'num' }, hb.battery_pct == null ? '—' : `${hb.battery_pct}%`),
      h('td', null, boeLine, sensorLines, d.last_heartbeat ? checks : 'No heartbeat yet'),
      h('td', null, fmtDateTime(d.created_at_ms, dtz)),
      action);
  }

  showRevoked.addEventListener('change', loadDevices);
  await Promise.all([loadDevices(), loadReps(), loadCodes()]);
}
