// Leaflet helpers. Leaflet is loaded as a classic script (window.L). Everything must degrade if it is
// missing or if tiles fail: views keep working without the map.
import { h, fmtTime, siteAnchor } from './util.js';

const TILE_URL = 'https://tile.openstreetmap.org/{z}/{x}/{y}.png';
const TILE_ATTRIBUTION = '&copy; <a href="https://www.openstreetmap.org/copyright">OpenStreetMap</a> contributors';

export function hasLeaflet() {
  return typeof window.L === 'object' && window.L !== null && typeof window.L.map === 'function';
}

/**
 * Builds a map block: {wrap, map, note}. `wrap` must be appended to the document by the caller BEFORE
 * calling `block.init()` so Leaflet can measure the container.
 */
export function mapBlock(label, cls = '') {
  const el = h('div', { class: `map ${cls}`, role: 'region', 'aria-label': label });
  const note = h('p', { class: 'map-note', 'aria-live': 'polite' });
  const wrap = h('div', { class: 'map-wrap' }, el, note);
  const block = { wrap, el, note, map: null };
  block.init = () => {
    if (!hasLeaflet()) {
      el.classList.add('map-missing');
      el.replaceChildren(h('p', null, 'Map unavailable: the map library did not load. Lists and timelines still work.'));
      return null;
    }
    const L = window.L;
    const map = L.map(el, { zoomControl: true, attributionControl: true });
    let warned = false;
    const tiles = L.tileLayer(TILE_URL, { maxZoom: 19, attribution: TILE_ATTRIBUTION });
    tiles.on('tileerror', () => {
      if (warned) return;
      warned = true;
      note.textContent = 'Map tiles failed to load (offline or blocked). Pins and shapes are still drawn.';
    });
    tiles.addTo(map);
    map.setView([39.5, -98.35], 4);
    setTimeout(() => { try { map.invalidateSize(); } catch { /* map removed */ } }, 0);
    block.map = map;
    return map;
  };
  block.destroy = () => {
    if (block.map) {
      try { block.map.remove(); } catch { /* ignore */ }
      block.map = null;
    }
  };
  return block;
}

/** Numbered pin built from DOM nodes (no HTML strings). Selected = bigger, thick double ring, "▶" prefix. */
export function numberIcon(n, selected = false) {
  const L = window.L;
  const inner = h('span', { class: `pin${selected ? ' pin-selected' : ''}` }, selected ? `▶${n}` : String(n));
  const size = selected ? 46 : 30;
  return L.divIcon({ className: 'pin-icon', html: inner, iconSize: [size, size], iconAnchor: [size / 2, size / 2] });
}

export const SAMPLE_LEGEND = 'Track samples: filled dot = INSIDE; hollow ring = any other state. '
  + 'Yellow outline = footprint; dashed circle = inside radius (no footprint).';

/** Footprint polygon, or the dashed inside-radius circle when there is none. Returns points for fitting. */
export function drawSiteShape(layer, site) {
  const L = window.L;
  const pts = [];
  if (!site) return pts;
  const a = siteAnchor(site);
  if (Array.isArray(site.footprint) && site.footprint.length >= 3) {
    const fp = site.footprint.map((p) => [p[0], p[1]]);
    L.polygon(fp, { color: '#ffd34d', weight: 3, fillOpacity: 0.12 }).addTo(layer);
    pts.push(...fp);
  } else if (a && typeof site.inside_radius_m === 'number') {
    L.circle(a, { radius: site.inside_radius_m, color: '#ffd34d', weight: 2, fillOpacity: 0.08, dashArray: '4 4' }).addTo(layer);
  }
  if (a) pts.push(a);
  return pts;
}

/** INSIDE samples are filled dots; every other state is a hollow ring (shape, not colour, carries meaning). */
export function drawSamples(layer, samples, tz) {
  const L = window.L;
  const pts = [];
  for (const s of samples || []) {
    if (typeof s.lat !== 'number' || typeof s.lon !== 'number') continue;
    const inside = s.state === 'INSIDE';
    const style = inside
      ? { radius: 5, weight: 1, color: '#ffffff', fill: true, fillColor: '#4ea1ff', fillOpacity: 1 }
      : { radius: 5, weight: 2, color: '#e6e9ee', fill: false };
    L.circleMarker([s.lat, s.lon], style)
      .bindTooltip(textNode(`${fmtTime(s.t_ms, tz)} · ${s.state || 'unknown state'} (${inside ? 'filled' : 'hollow'})`,
        typeof s.accuracy_m === 'number' ? `accuracy ±${Math.round(s.accuracy_m)} m` : '',
        typeof s.score === 'number' ? `inside score ${s.score.toFixed(2)}` : ''))
      .addTo(layer);
    pts.push([s.lat, s.lon]);
  }
  return pts;
}

export function letterIcon(text, cls) {
  const L = window.L;
  const inner = h('span', { class: `pin ${cls || ''}` }, text);
  return L.divIcon({ className: 'pin-icon', html: inner, iconSize: [30, 30], iconAnchor: [15, 15] });
}

/** Tooltip content as a DOM node so untrusted text is never parsed as HTML. */
export function textNode(...lines) {
  return h('div', { class: 'map-tip' }, lines.filter(Boolean).map((l) => h('div', null, l)));
}

export function fitTo(map, latlngs, singleZoom = 17) {
  const L = window.L;
  const pts = latlngs.filter((p) => Array.isArray(p) && Number.isFinite(p[0]) && Number.isFinite(p[1]));
  if (pts.length === 0) return;
  if (pts.length === 1) { map.setView(pts[0], singleZoom); return; }
  const b = L.latLngBounds(pts);
  map.fitBounds(b.pad(0.15), { maxZoom: 18 });
}
