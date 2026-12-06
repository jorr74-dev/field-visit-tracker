// Shared helpers: DOM building (no innerHTML), time/duration formatting, text-first chips.

export function h(tag, attrs, ...children) {
  const el = document.createElement(tag);
  let value;
  if (attrs) {
    for (const [k, v] of Object.entries(attrs)) {
      if (v === undefined || v === null || v === false) continue;
      if (k === 'class') el.className = String(v);
      else if (k === 'text') el.textContent = String(v);
      else if (k === 'value') value = v;
      else if (k === 'checked') el.checked = !!v;
      else if (k === 'style' && typeof v === 'object') {
        for (const [sk, sv] of Object.entries(v)) el.style.setProperty(sk, String(sv));
      } else if (k.startsWith('on') && typeof v === 'function') {
        el.addEventListener(k.slice(2).toLowerCase(), v);
      } else if (v === true) el.setAttribute(k, '');
      else el.setAttribute(k, String(v));
    }
  }
  appendAll(el, children);
  if (value !== undefined) el.value = String(value);
  return el;
}

function appendAll(el, children) {
  for (const c of children) {
    if (c === null || c === undefined || c === false) continue;
    if (Array.isArray(c)) appendAll(el, c);
    else if (c instanceof Node) el.appendChild(c);
    else el.appendChild(document.createTextNode(String(c)));
  }
}

export function safeCls(s) {
  return String(s == null ? 'none' : s).replace(/[^A-Za-z0-9_-]/g, '');
}

export function debounce(fn, ms) {
  let t = null;
  return (...args) => {
    if (t) clearTimeout(t);
    t = setTimeout(() => { t = null; fn(...args); }, ms);
  };
}

// ------------------------------------------------------------------ banner

export function showBanner(message, kind = 'error') {
  const b = document.getElementById('banner');
  if (!b) return;
  const prefix = kind === 'ok' ? 'Done: ' : kind === 'info' ? 'Note: ' : 'Error: ';
  b.className = `banner banner-${safeCls(kind)}`;
  b.replaceChildren(
    h('span', { class: 'banner-msg' }, h('strong', null, prefix), String(message)),
    h('button', { type: 'button', class: 'btn small', onclick: clearBanner }, 'Dismiss'),
  );
  b.hidden = false;
}

// A message to show on the next route (e.g. "saved" before navigating to the new record).
let pendingFlash = null;
export function setFlash(message, kind = 'ok') { pendingFlash = { message, kind }; }
export function takeFlash() { const f = pendingFlash; pendingFlash = null; return f; }

export function clearBanner() {
  const b = document.getElementById('banner');
  if (!b) return;
  b.hidden = true;
  b.replaceChildren();
}

// ------------------------------------------------------------------ time

const MONTHS = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'];
const WEEKDAYS = ['Sun', 'Mon', 'Tue', 'Wed', 'Thu', 'Fri', 'Sat'];

export const pad2 = (n) => String(n).padStart(2, '0');

function shifted(ms, tz) {
  return new Date(Number(ms) + (Number(tz) || 0) * 60000);
}

const isNum = (x) => typeof x === 'number' && Number.isFinite(x);

/** 12-hour clock time of `ms` in the zone `tz` (minutes from UTC). */
export function fmtTime(ms, tz) {
  if (!isNum(ms)) return '—';
  const d = shifted(ms, tz);
  const H = d.getUTCHours();
  return `${H % 12 || 12}:${pad2(d.getUTCMinutes())} ${H < 12 ? 'AM' : 'PM'}`;
}

export function fmtHourLabel(ms, tz) {
  const d = shifted(ms, tz);
  const H = d.getUTCHours();
  return `${H % 12 || 12} ${H < 12 ? 'AM' : 'PM'}`;
}

export function fmtDateShort(ms, tz) {
  if (!isNum(ms)) return '—';
  const d = shifted(ms, tz);
  return `${MONTHS[d.getUTCMonth()]} ${d.getUTCDate()}, ${d.getUTCFullYear()}`;
}

export function fmtDateTime(ms, tz) {
  if (!isNum(ms)) return '—';
  return `${fmtDateShort(ms, tz)} ${fmtTime(ms, tz)}`;
}

export function fmtTz(tz) {
  const t = Number(tz) || 0;
  const a = Math.abs(t);
  return `UTC${t < 0 ? '−' : '+'}${pad2(Math.floor(a / 60))}:${pad2(a % 60)}`;
}

/** Durations as "1h 05m" / "12m". */
export function fmtDur(seconds) {
  if (!isNum(seconds)) return '—';
  const total = Math.max(0, Math.round(seconds / 60));
  if (total < 60) return `${total}m`;
  return `${Math.floor(total / 60)}h ${pad2(total % 60)}m`;
}

export const fmtMin = (minutes) => (isNum(minutes) ? fmtDur(minutes * 60) : '—');

export function fmtAgo(ms, nowMs) {
  if (!isNum(ms)) return 'never';
  const s = (nowMs - ms) / 1000;
  if (s < 60) return 'under 1m ago';
  if (s < 48 * 3600) return `${fmtDur(s)} ago`;
  return `${Math.floor(s / 86400)}d ago`;
}

export function fmtPct(x) {
  return isNum(x) ? `${Math.round(x * 100)}%` : '—';
}

export function fmtNum(x, dp = 0) {
  return isNum(x) ? x.toFixed(dp) : '—';
}

export function isIsoDate(s) {
  return typeof s === 'string' && /^\d{4}-\d{2}-\d{2}$/.test(s);
}

export function addDays(iso, n) {
  const [y, m, d] = iso.split('-').map(Number);
  return new Date(Date.UTC(y, m - 1, d + n)).toISOString().slice(0, 10);
}

export function todayIso(tz) {
  return shifted(Date.now(), tz).toISOString().slice(0, 10);
}

export function fmtIsoDate(iso) {
  if (!isIsoDate(iso)) return String(iso || '—');
  const [y, m, d] = iso.split('-').map(Number);
  const t = new Date(Date.UTC(y, m - 1, d));
  return `${WEEKDAYS[t.getUTCDay()]} ${MONTHS[m - 1]} ${d}, ${y}`;
}

export function localMidnightMs(iso, tz) {
  const [y, m, d] = iso.split('-').map(Number);
  return Date.UTC(y, m - 1, d) - (Number(tz) || 0) * 60000;
}

/** "HH:MM:SS" (24 h) for <input type="time" step="1">. */
export function timeInputValue(ms, tz) {
  if (!isNum(ms)) return '';
  const d = shifted(ms, tz);
  return `${pad2(d.getUTCHours())}:${pad2(d.getUTCMinutes())}:${pad2(d.getUTCSeconds())}`;
}

/** Seconds since midnight from "HH:MM" or "HH:MM:SS"; null if invalid. */
export function parseTimeInput(s) {
  const m = /^(\d{1,2}):(\d{2})(?::(\d{2}))?$/.exec(String(s || '').trim());
  if (!m) return null;
  const H = Number(m[1]); const M = Number(m[2]); const S = Number(m[3] || 0);
  if (H > 23 || M > 59 || S > 59) return null;
  return H * 3600 + M * 60 + S;
}

// ------------------------------------------------------------------ visits

export function liveInsideSeconds(v, nowMs) {
  let s = 0;
  for (const iv of v.inside_intervals || []) {
    if (!Array.isArray(iv) || !isNum(iv[0])) continue;
    const end = isNum(iv[1]) ? iv[1] : nowMs;
    if (end > iv[0]) s += (end - iv[0]) / 1000;
  }
  return s;
}

export function isInsideNow(v) {
  const ivs = v.inside_intervals || [];
  return ivs.length > 0 && !isNum(ivs[ivs.length - 1][1]);
}

/**
 * Live timers stop at the visit's last evidence: `updated_at_ms` (server time the last event for this visit was
 * stored). A tablet that went quiet therefore does not keep accruing inside time on screen.
 */
export function evidenceCapMs(v, nowMs) {
  return v && isNum(v.updated_at_ms) ? Math.min(nowMs, v.updated_at_ms) : nowMs;
}

const STALE_EVIDENCE_MS = 15 * 60_000;

/** "last data 1:05 PM" when an OPEN visit's newest data is older than 15 min, else ''. */
export function staleEvidenceText(v, nowMs) {
  if (!v || v.status !== 'OPEN' || !isNum(v.updated_at_ms)) return '';
  return nowMs - v.updated_at_ms > STALE_EVIDENCE_MS ? `last data ${fmtTime(v.updated_at_ms, v.tz_offset_min)}` : '';
}

/** Inside seconds to display: live (capped at last evidence) for OPEN visits, server figure otherwise. */
export function visitInsideSeconds(v, nowMs) {
  return v.status === 'OPEN' ? liveInsideSeconds(v, evidenceCapMs(v, nowMs)) : v.inside_seconds;
}

export function visitLotSeconds(v, nowMs) {
  if (v.status === 'OPEN' && isNum(v.lot_arrive_ms) && !isNum(v.lot_depart_ms)) {
    return Math.max(0, (evidenceCapMs(v, nowMs) - v.lot_arrive_ms) / 1000);
  }
  return v.lot_seconds;
}

export function lotOnlySeconds(lotS, insideS) {
  if (!isNum(lotS)) return null;
  return Math.max(0, lotS - (isNum(insideS) ? insideS : 0));
}

export function fmtIntervals(ivs, tz) {
  if (!Array.isArray(ivs) || ivs.length === 0) return 'none';
  return ivs.map((iv) => `${fmtTime(iv[0], tz)} – ${isNum(iv[1]) ? fmtTime(iv[1], tz) : 'still inside'}`).join(', ');
}

export function siteAnchor(site) {
  if (!site) return null;
  if (site.entrance && isNum(site.entrance.lat) && isNum(site.entrance.lon)) return [site.entrance.lat, site.entrance.lon];
  const c = footprintCentroid(site.footprint);
  if (c) return c;
  if (isNum(site.lat) && isNum(site.lon)) return [site.lat, site.lon];
  return null;
}

export function footprintCentroid(fp) {
  if (!Array.isArray(fp) || fp.length < 3) return null;
  let ring = fp;
  const a = fp[0]; const b = fp[fp.length - 1];
  if (a[0] === b[0] && a[1] === b[1]) ring = fp.slice(0, -1);
  if (ring.length === 0) return null;
  let lat = 0; let lon = 0;
  for (const p of ring) { lat += Number(p[0]); lon += Number(p[1]); }
  return [lat / ring.length, lon / ring.length];
}

export function siteAddress(site) {
  if (!site) return '';
  const parts = [site.address, site.city, [site.state, site.zip].filter(Boolean).join(' ')].filter(Boolean);
  return parts.join(', ');
}

// ------------------------------------------------------------------ chips (text first, colour second)

export const STATUS_LABEL = {
  OPEN: 'OPEN', CONFIRMED: 'CONFIRMED', LOT_ONLY: 'LOT ONLY', UNVERIFIED: 'UNVERIFIED', TRACKING_GAP: 'TRACKING GAP',
  MANUAL: 'MANUAL',
};

export const isManual = (v) => !!v && (v.source === 'manual' || v.status === 'MANUAL');

/** Manual visits: duration is lot_arrive..lot_depart (inside time is always 0 for them). */
export function manualSeconds(v) {
  if (isNum(v.lot_arrive_ms) && isNum(v.lot_depart_ms)) return Math.max(0, (v.lot_depart_ms - v.lot_arrive_ms) / 1000);
  return isNum(v.lot_seconds) ? v.lot_seconds : null;
}

/** "Entered by craig" (manual visits only), else null. */
export function manualByline(v) {
  if (!isManual(v)) return null;
  return h('span', { class: 'byline' }, `entered by ${v.entered_by || 'unknown user'}`);
}

export function voidedChip(v) {
  return v && v.voided ? h('span', { class: 'chip voided' }, 'VOIDED') : null;
}

export function statusChip(status) {
  const label = STATUS_LABEL[status] || String(status || 'UNKNOWN');
  return h('span', { class: `chip status st-${safeCls(status)}` }, h('span', { class: 'sr-only' }, 'Status: '), label);
}

export function tierChip(tier) {
  const t = ['A', 'B', 'C', 'O'].includes(tier) ? tier : null;
  return h('span', { class: `chip tier tier-${t || 'none'}`, title: t ? `Tier ${t}` : 'No tier' },
    h('span', { class: 'sr-only' }, 'Tier '), t || '–');
}

export const TRACKING_LABEL = {
  OK: 'TRACKING',
  STALE: 'NO HEARTBEAT 30+ MIN',
  LOCATION_OFF: 'LOCATION OFF',
  PERMISSION_MISSING: 'PERMISSION MISSING',
  NOT_TRACKING: 'NOT TRACKING',
  NO_DATA: 'NO DATA YET',
  NO_DEVICE: 'NO DEVICE',
  OUTSIDE_WORK_HOURS: 'OUTSIDE WORK HOURS',
  NOT_TRACKED: 'NOT TRACKED',
};

export const TRACKING_HELP = {
  OK: 'Tablet is reporting and tracking.',
  STALE: 'No heartbeat from the tablet for over 30 minutes.',
  LOCATION_OFF: 'The tablet reported location turned off.',
  PERMISSION_MISSING: 'The tablet reported a missing location permission.',
  NOT_TRACKING: 'The tablet reported that tracking is not running.',
  NO_DATA: 'A tablet is enrolled but has never sent a heartbeat.',
  NO_DEVICE: 'No active tablet is enrolled for this rep.',
  OUTSIDE_WORK_HOURS: 'Outside the configured work hours for the rep\'s time zone; tracking is off by design.',
  NOT_TRACKED: 'Tracking is switched off for this rep: their tablets stop collecting and anything they send is refused.',
};

/** Server-reported tracking state as text. Unknown states render as their raw text. */
export function trackingInfo(state) {
  const raw = state == null || state === '' ? 'UNKNOWN' : String(state);
  const cls = state === 'OK' ? 'tr-ok'
    : state === 'OUTSIDE_WORK_HOURS' ? 'tr-idle'
      : (state === 'NO_DEVICE' || state === 'NO_DATA' || state === 'NOT_TRACKED') ? 'tr-none'
        : Object.prototype.hasOwnProperty.call(TRACKING_LABEL, raw) ? 'tr-warn' : 'tr-idle';
  return {
    label: Object.prototype.hasOwnProperty.call(TRACKING_LABEL, raw) ? TRACKING_LABEL[raw] : raw,
    cls,
    help: Object.prototype.hasOwnProperty.call(TRACKING_HELP, raw) ? TRACKING_HELP[raw] : '',
  };
}

export function trackingChip(state) {
  const info = trackingInfo(state);
  return h('span', { class: `chip tracking ${info.cls}`, title: info.help || null }, info.label);
}

export const FLAG_TYPES = ['LOT_ONLY', 'SHORT_VISIT', 'UNVERIFIED', 'AUTO_CLOSED_NO_ENTRY', 'LONG_VISIT', 'TRACKING_UNAVAILABLE',
  'MOCK_LOCATION', 'BATTERY_OPTIMIZATION_NOT_EXEMPT', 'ACTIVITY_PERMISSION_MISSING'];

export const FLAG_LABEL = {
  LOT_ONLY: 'LOT ONLY', SHORT_VISIT: 'SHORT VISIT', UNVERIFIED: 'UNVERIFIED',
  TRACKING_UNAVAILABLE: 'TRACKING UNAVAILABLE', MOCK_LOCATION: 'MOCK LOCATION',
  BATTERY_OPTIMIZATION_NOT_EXEMPT: 'BATTERY OPTIMISATION NOT EXEMPT',
  ACTIVITY_PERMISSION_MISSING: 'ACTIVITY PERMISSION MISSING',
  AUTO_CLOSED_NO_ENTRY: 'AUTO-CLOSED, NO ENTRY',
  LONG_VISIT: 'LONG VISIT',
};

const own = (obj, k) => k != null && Object.prototype.hasOwnProperty.call(obj, k);

export function flagLabel(type) {
  return own(FLAG_LABEL, type) ? FLAG_LABEL[type] : String(type == null ? 'UNKNOWN' : type);
}

export const SEVERITY_LABEL = { high: 'HIGH', medium: 'REVIEW', low: 'LOW' };
const SEVERITY_HELP = {
  high: 'High: look at this first.',
  medium: 'Review: worth checking.',
  low: 'Low: informational.',
};

export function severityChip(sev) {
  const label = own(SEVERITY_LABEL, sev) ? SEVERITY_LABEL[sev] : String(sev == null ? 'UNKNOWN' : sev).toUpperCase();
  return h('span', { class: `chip sev sev-${safeCls(sev)}`, title: own(SEVERITY_HELP, sev) ? SEVERITY_HELP[sev] : null },
    h('span', { class: 'sr-only' }, 'Severity: '), label);
}

/** "AUTO-CLOSED" chip for visits the server closed after 24 h without data; null otherwise. */
export function autoClosedChip(v) {
  // Read fresh from each response; a visit reopened by late data comes back OPEN with auto_closed false.
  if (!v || v.auto_closed !== true || v.status === 'OPEN') return null;
  return h('span', { class: 'chip neutral auto-closed', title: 'The server closed this visit after 24 hours with no data from the tablet.' },
    'AUTO-CLOSED (no data for 24 h)');
}

/** Inside-time text: UNVERIFIED with 0 inside means "could not confirm entry", not "did not go in". */
export function insideText(v, seconds) {
  if (v && v.status === 'UNVERIFIED' && (!isNum(seconds) || Math.round(seconds) <= 0)) return 'Could not confirm entry';
  return fmtDur(seconds);
}

export const FLAG_INFO = {
  LOT_ONLY: 'Stopped on the property for 5 minutes or more but was never detected inside the building. '
    + 'Often the tablet was left in the car.',
  SHORT_VISIT: 'A confirmed visit with less than 10 minutes inside the building.',
  UNVERIFIED: 'Inside was detected, but with low confidence or between two neighbouring accounts. '
    + 'Check the visit and correct it if needed.',
  TRACKING_UNAVAILABLE: 'Tracking was not available during work hours: no heartbeat for over 30 minutes, '
    + 'location turned off, or location permission missing. Missing data is not a missed visit.',
  MOCK_LOCATION: 'The tablet reported a fake-location (mock GPS) source. Counted once per rep per day.',
  BATTERY_OPTIMIZATION_NOT_EXEMPT: 'Tracking may not start by itself each morning: battery optimisation exemption '
    + 'not granted on the tablet.',
  ACTIVITY_PERMISSION_MISSING: 'Activity permission missing: the tablet cannot tell driving from walking; '
    + 'detection is less reliable.',
  AUTO_CLOSED_NO_ENTRY: 'Visit auto-closed after 24 h with no data and no confirmed entry: not counted as a visit.',
  LONG_VISIT: 'Visit longer than 16 hours: check for a tablet left behind. Its inside time is held out of the scorecard\'s '
    + 'inside hours until a manager corrects the visit\'s status or inside time.',
};

export function flagInfo(type) {
  return own(FLAG_INFO, type) ? FLAG_INFO[type] : '';
}

export function flagChip(type) {
  return h('span', { class: `chip flag fl-${safeCls(type)}` }, flagLabel(type));
}

export function plainChip(text, cls = 'neutral') {
  return h('span', { class: `chip ${cls}` }, text);
}

export function yesNo(v) {
  if (v === true) return 'YES';
  if (v === false) return 'NO';
  return '—';
}

// ------------------------------------------------------------------ small components

export function emptyState(text) {
  return h('p', { class: 'empty' }, text);
}

export function stat(label, value, cls = '') {
  return h('div', { class: `stat ${cls}` }, h('div', { class: 'stat-value' }, value), h('div', { class: 'stat-label' }, label));
}

export function timeLegend(tzs) {
  const zones = [...new Set((tzs || []).filter((t) => isNum(t)))].map(fmtTz);
  const text = 'Times are shown in each visit\'s own local time, 12-hour clock'
    + (zones.length ? ` (zone${zones.length > 1 ? 's' : ''} on this page: ${zones.join(', ')}).` : '.');
  return h('p', { class: 'legend' }, text);
}

export function field(label, input, help) {
  const id = input.id || `f-${Math.random().toString(36).slice(2, 9)}`;
  input.id = id;
  const helpEl = help ? h('div', { class: 'help', id: `${id}-help` }, help) : null;
  if (helpEl) input.setAttribute('aria-describedby', helpEl.id);
  return h('div', { class: 'field' }, h('label', { for: id }, label), input, helpEl);
}

export function downloadText(filename, text, mime) {
  const blob = new Blob([text], { type: mime });
  const url = URL.createObjectURL(blob);
  const a = h('a', { href: url, download: filename, class: 'sr-only' });
  document.body.appendChild(a);
  a.click();
  a.remove();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}

export function repDayHref(repId, date) {
  return `#/rep/${encodeURIComponent(repId)}/${encodeURIComponent(date)}`;
}

export function visitHref(visitId) {
  return `#/visit/${encodeURIComponent(visitId)}`;
}

export function siteHref(siteId) {
  return `#/sites/${encodeURIComponent(siteId)}`;
}

export function table(headers, rows, cls = '') {
  return h('div', { class: 'table-wrap' },
    h('table', { class: `tbl ${cls}` },
      h('thead', null, h('tr', null, headers.map((x) => h('th', { scope: 'col' }, x)))),
      h('tbody', null, rows)));
}
