// Draws a chart as SVG with no chart library: bar, line, area, pie, scatter, from inline data or a sheet's computed
// values. Colours are the dataviz skill's validated categorical palette (8 slots, fixed order; light and dark steps
// in viewer.css, picked by the deck theme or the system). Labels go in through textContent only.
import { evaluate, numText } from './formula.js';

const SVG = 'http://www.w3.org/2000/svg';
const W = 800;
const H = 450;
const MOVED = "This chart's data moved";

function el(tag, attrs, parent, text) {
  const e = document.createElementNS(SVG, tag);
  for (const [k, v] of Object.entries(attrs || {})) e.setAttribute(k, String(v));
  if (text != null) e.textContent = text;
  if (parent) parent.append(e);
  return e;
}

function h(tag, cls, text, parent) {
  const e = document.createElement(tag);
  if (cls) e.className = cls;
  if (text != null) e.textContent = text;
  if (parent) parent.append(e);
  return e;
}

/** Round axis values from [min] to [max], about [count] steps of 1, 2 or 5 × 10^n; with [zero], 0 is on the axis. */
export function ticks(min, max, count = 5, zero = true) {
  if (zero) { min = Math.min(0, min); max = Math.max(0, max); }
  if (min === max) { max = min + 1; if (!zero) min -= 1; }
  const range = max - min;
  let step = 10 ** Math.floor(Math.log10(range / count));
  for (const k of [1, 2, 5, 10]) if (range / (step * k) <= count + 1 + 1e-9) { step *= k; break; }
  const lo = Math.floor(min / step + 1e-9) * step;
  const hi = Math.ceil(max / step - 1e-9) * step;
  const out = [];
  for (let i = 0; lo + i * step <= hi + step / 2; i++) out.push(Number((lo + i * step).toPrecision(12)) || 0);
  return out;
}

/** An axis label: in full under 10,000, compact (10K, 400M) on an axis that reaches it. */
export function tickText(v, maxAbs, locale) {
  const opts = maxAbs >= 10000 ? { notation: 'compact', maximumFractionDigits: 1 } : { maximumFractionDigits: 2 };
  return new Intl.NumberFormat(locale, opts).format(v);
}

function label(v) {
  if (v == null) return '';
  if (v.t === 'n') return numText(v.v);
  if (v.t === 'b') return v.v ? 'TRUE' : 'FALSE';
  return v.v;
}

/** {labels, series: [{name, values}]} (null is a gap), or {moved: message} when the sheet or a column is gone. */
export async function chartData(chart, load) {
  if (chart.data) return { labels: chart.data.labels, series: chart.data.series.map((s) => ({ name: s.name, values: s.values })) };
  let sheet;
  try { sheet = await load(chart.sheet); } catch (e) { return { moved: `${MOVED}: sheet ${chart.sheet} no longer exists` }; }
  const names = (sheet.columns || []).map((c) => c.name);
  const missing = [chart.x, ...(chart.series || [])].filter((n) => n != null).find((n) => !names.includes(n));
  if (missing != null) return { moved: `${MOVED}: column "${missing}" no longer exists` };
  const values = evaluate(sheet);
  const col = (n) => values.map((row) => row[names.indexOf(n)]);
  return {
    labels: chart.x != null ? col(chart.x).map(label) : values.map((_, i) => String(i + 2)),
    series: chart.series.map((n) => ({ name: n, values: col(n).map((v) => (v?.t === 'n' ? v.v : null)) })),
  };
}

export function hasData(d) {
  return d.labels.length > 0 && d.series.some((s) => s.values.some((v) => v != null));
}

/**
 * Draws [chart] into [container]; [load](id) resolves a sheet source. Returns a cleanup function whose `ready`
 * promise settles once drawn. [interactive] false leaves out the hover layer and the table (exports, slides).
 */
export function renderChart(container, chart, { load, interactive = true } = {}) {
  const root = h('div', 'chart', null, container);
  const ready = chartData(chart, load).then((d) => {
    if (!root.isConnected && interactive) return;
    if (d.moved) { h('p', 'chart-message', d.moved, root); return; }
    draw(root, chart, d, interactive);
  });
  const stop = () => root.remove();
  stop.ready = ready;
  return stop;
}

function draw(root, chart, d, interactive) {
  const svg = el('svg', { viewBox: `0 0 ${W} ${H}`, role: 'img', class: 'chart-svg', preserveAspectRatio: 'xMidYMid meet' }, root);
  el('title', {}, svg, chart.title || 'Chart');
  el('rect', { x: 0, y: 0, width: W, height: H, class: 'surface' }, svg);
  let top = 16;
  if (chart.title) { el('text', { x: 16, y: 32, class: 'title' }, svg, chart.title); top = 48; }
  if (!hasData(d)) {
    el('text', { x: W / 2, y: H / 2, class: 'empty', 'text-anchor': 'middle' }, svg, 'No data');
    return;
  }
  const names = chart.type === 'pie' ? pieSlices(d).map((s) => s.name) : d.series.map((s) => s.name);
  if (names.length > 1) top = legend(svg, names, top, chart.type === 'line' ? 'line' : 'rect');
  const tip = interactive ? h('div', 'chart-tip', null, root) : null;
  if (tip) tip.hidden = true;
  const show = (ev, title, rows) => {
    if (!tip) return;
    tip.replaceChildren();
    h('div', 'tip-title', title, tip);
    for (const [i, name, value] of rows) {
      const row = h('div', 'tip-row', null, tip);
      h('span', `key s${i % 8}`, null, row);
      h('strong', null, value, row);
      h('span', 'tip-name', name, row);
    }
    tip.hidden = false;
    const box = root.getBoundingClientRect();
    tip.style.left = `${Math.min(ev.clientX - box.left + 12, box.width - tip.offsetWidth - 4)}px`;
    tip.style.top = `${ev.clientY - box.top + 12}px`;
  };
  const hide = () => { if (tip) tip.hidden = true; };
  const fmt = new Intl.NumberFormat(undefined, { maximumFractionDigits: 10 });
  const plot = { svg, top, show, hide, fmt };
  if (chart.type === 'pie') pie(plot, d);
  else if (chart.type === 'scatter') scatter(plot, d);
  else cartesian(plot, d, chart.type, chart.stacked && chart.type !== 'line');
  if (interactive) table(root, d);
}

function legend(svg, names, y, mark) {
  let x = 16;
  const g = el('g', { class: 'legend' }, svg);
  names.forEach((n, i) => {
    const w = Math.min(n.length, 24) * 7 + 28;
    if (x + w > W - 16) { x = 16; y += 20; }
    if (mark === 'line') el('line', { x1: x, y1: y + 6, x2: x + 12, y2: y + 6, class: `stroke s${i % 8}` }, g);
    else el('rect', { x, y: y + 1, width: 10, height: 10, rx: 2, class: `fill s${i % 8}` }, g);
    el('text', { x: x + 16, y: y + 10 }, g, n.length > 24 ? `${n.slice(0, 23)}…` : n);
    x += w;
  });
  return y + 28;
}

/** The value axis: ticks, gridlines, labels; returns y(v) and the plot box. */
function yAxis(plot, min, max, bottom) {
  const t = ticks(min, max);
  const maxAbs = Math.max(...t.map(Math.abs));
  const texts = t.map((v) => tickText(v, maxAbs));
  const left = 16 + Math.max(...texts.map((s) => s.length)) * 7 + 8;
  const lo = t[0];
  const hi = t[t.length - 1];
  const y = (v) => bottom - ((v - lo) / (hi - lo)) * (bottom - plot.top);
  const g = el('g', { class: 'axis' }, plot.svg);
  t.forEach((v, i) => {
    el('line', { x1: left, x2: W - 16, y1: y(v), y2: y(v), class: v === 0 ? 'baseline' : 'grid' }, g);
    el('text', { x: left - 8, y: y(v) + 4, 'text-anchor': 'end' }, g, texts[i]);
  });
  return { y, left, right: W - 16, bottom };
}

function xLabels(plot, labels, xAt, bottom) {
  const g = el('g', { class: 'axis' }, plot.svg);
  const every = Math.max(1, Math.ceil(labels.length / 12));
  labels.forEach((l, i) => {
    if (i % every) return;
    el('text', { x: xAt(i), y: bottom + 18, 'text-anchor': 'middle' }, g, l.length > 14 ? `${l.slice(0, 13)}…` : l);
  });
}

/** Bar (grouped or stacked), line and area. */
function cartesian(plot, d, type, stacked) {
  const n = d.labels.length;
  const bottom = H - 36;
  const stacks = d.labels.map((_, i) => {
    let pos = 0;
    let neg = 0;
    return d.series.map((s) => {
      const v = s.values[i];
      if (v == null) return null;
      if (!stacked) return [0, v];
      const from = v >= 0 ? pos : neg;
      if (v >= 0) pos += v; else neg += v;
      return [from, from + v];
    });
  });
  const all = stacks.flat().filter(Boolean).flat();
  const ax = yAxis(plot, Math.min(...all), Math.max(...all), bottom);
  const band = (ax.right - ax.left) / n;
  const xAt = (i) => ax.left + band * (i + 0.5);
  xLabels(plot, d.labels, xAt, bottom);
  const g = el('g', { class: 'marks' }, plot.svg);
  const rows = (i) => d.series.map((s, k) => [k, s.name, s.values[i] == null ? '–' : plot.fmt.format(s.values[i])]);

  if (type === 'bar') {
    const groups = stacked ? 1 : d.series.length;
    const w = Math.max(1, Math.min(24, (band * 0.8) / groups - 2));
    d.series.forEach((s, k) => stacks.forEach((st, i) => {
      const seg = st[k];
      if (!seg || seg[0] === seg[1]) return;
      const x = xAt(i) - (groups * (w + 2) - 2) / 2 + (stacked ? 0 : k * (w + 2));
      const bar = el('path', { d: barPath(x, w, ax.y(seg[0]), ax.y(seg[1]), stacked ? 0 : 4), class: `fill s${k % 8}`, tabindex: 0 }, g);
      const on = (ev) => plot.show(ev, d.labels[i], [[k, s.name, plot.fmt.format(s.values[i])]]);
      bar.addEventListener('pointermove', on);
      bar.addEventListener('focus', (ev) => on({ clientX: bar.getBoundingClientRect().x, clientY: bar.getBoundingClientRect().y }));
      bar.addEventListener('pointerleave', plot.hide);
      bar.addEventListener('blur', plot.hide);
    }));
    return;
  }

  d.series.forEach((s, k) => {
    const pts = stacks.map((st, i) => (st[k] ? [xAt(i), ax.y(st[k][1]), ax.y(st[k][0])] : null));
    const runs = [];
    let run = [];
    for (const p of pts) { if (p) run.push(p); else if (run.length) { runs.push(run); run = []; } }
    if (run.length) runs.push(run);
    for (const r of runs) {
      if (type === 'area') {
        const upper = r.map(([x, y]) => `${x},${y}`);
        const lower = r.slice().reverse().map(([x, , y0]) => `${x},${y0}`);
        el('polygon', { points: [...upper, ...lower].join(' '), class: `area s${k % 8}` }, g);
      }
      el('polyline', { points: r.map(([x, y]) => `${x},${y}`).join(' '), class: `stroke s${k % 8}` }, g);
      if (n <= 50) for (const [x, y] of r) el('circle', { cx: x, cy: y, r: 4, class: `dot s${k % 8}` }, g);
    }
  });
  // The crosshair finds the X: one tooltip with every series at the nearest label.
  const cross = el('line', { y1: plot.top, y2: bottom, class: 'crosshair', visibility: 'hidden' }, g);
  const hit = el('rect', { x: ax.left, y: plot.top, width: ax.right - ax.left, height: bottom - plot.top, class: 'hit' }, g);
  hit.addEventListener('pointermove', (ev) => {
    const box = plot.svg.getBoundingClientRect();
    const k = W / box.width;
    const sx = (ev.clientX - box.left) * k;
    const i = Math.max(0, Math.min(n - 1, Math.round((sx - ax.left) / band - 0.5)));
    cross.setAttribute('x1', xAt(i));
    cross.setAttribute('x2', xAt(i));
    cross.setAttribute('visibility', 'visible');
    plot.show(ev, d.labels[i], rows(i));
  });
  hit.addEventListener('pointerleave', () => { cross.setAttribute('visibility', 'hidden'); plot.hide(); });
}

/** A bar from y0 (baseline) to y1, its data end rounded by [r]. */
function barPath(x, w, y0, y1, r) {
  const up = y1 < y0;
  const k = Math.min(r, w / 2, Math.abs(y1 - y0));
  const s = up ? 1 : -1;
  return `M${x},${y0} V${y1 + s * k} Q${x},${y1} ${x + k},${y1} H${x + w - k} Q${x + w},${y1} ${x + w},${y1 + s * k} V${y0} Z`;
}

function scatter(plot, d) {
  const bottom = H - 36;
  const xs = d.labels.map(Number);
  const vals = d.series.flatMap((s) => s.values.filter((v) => v != null));
  const ax = yAxis(plot, Math.min(...vals), Math.max(...vals), bottom);
  const xt = ticks(Math.min(...xs), Math.max(...xs), 5, false);
  const xMax = Math.max(...xt.map(Math.abs));
  const x = (v) => ax.left + ((v - xt[0]) / (xt[xt.length - 1] - xt[0])) * (ax.right - ax.left);
  const g = el('g', { class: 'axis' }, plot.svg);
  for (const v of xt) el('text', { x: x(v), y: bottom + 18, 'text-anchor': 'middle' }, g, tickText(v, xMax));
  const marks = el('g', { class: 'marks' }, plot.svg);
  d.series.forEach((s, k) => s.values.forEach((v, i) => {
    if (v == null || !Number.isFinite(xs[i])) return;
    el('circle', { cx: x(xs[i]), cy: ax.y(v), r: 4, class: `dot s${k % 8}` }, marks);
    const hit = el('circle', { cx: x(xs[i]), cy: ax.y(v), r: 12, class: 'hit' }, marks);
    hit.addEventListener('pointermove', (ev) => plot.show(ev, `${d.labels[i]}`, [[k, s.name, plot.fmt.format(v)]]));
    hit.addEventListener('pointerleave', plot.hide);
  }));
}

/** Pie slices: positive values only; past 8, the smallest fold into "Other" (8 validated colours). */
function pieSlices(d) {
  const s = d.labels.map((name, i) => ({ name, value: d.series[0].values[i] })).filter((x) => x.value > 0);
  if (s.length <= 8) return s;
  const sorted = s.slice().sort((a, b) => b.value - a.value);
  return [...sorted.slice(0, 7), { name: 'Other', value: sorted.slice(7).reduce((t, x) => t + x.value, 0) }];
}

function pie(plot, d) {
  const slices = pieSlices(d);
  const total = slices.reduce((t, x) => t + x.value, 0);
  const cx = W / 2;
  const cy = (plot.top + H - 16) / 2;
  const r = Math.max(40, Math.min(W / 2, (H - 16 - plot.top) / 2) - 8);
  const g = el('g', { class: 'marks' }, plot.svg);
  let a = -Math.PI / 2;
  slices.forEach((s, i) => {
    const b = a + (s.value / total) * Math.PI * 2;
    const p = (t) => `${cx + r * Math.cos(t)},${cy + r * Math.sin(t)}`;
    const shape = slices.length === 1
      ? el('circle', { cx, cy, r, class: `fill slice s${i}` }, g)
      : el('path', { d: `M${cx},${cy} L${p(a)} A${r},${r} 0 ${b - a > Math.PI ? 1 : 0} 1 ${p(b)} Z`, class: `fill slice s${i}` }, g);
    const share = `${plot.fmt.format(s.value)} (${Math.round((s.value / total) * 100)}%)`;
    shape.addEventListener('pointermove', (ev) => plot.show(ev, s.name, [[i, d.series[0].name, share]]));
    shape.addEventListener('pointerleave', plot.hide);
    a = b;
  });
}

/** The data as a table under the chart, so no value depends on colour or hover. */
function table(root, d) {
  const details = h('details', 'chart-table', null, root);
  h('summary', null, 'Data table', details);
  const t = h('table', null, null, details);
  const head = h('tr', null, null, h('thead', null, null, t));
  h('th', null, '', head);
  d.series.forEach((s) => h('th', null, s.name, head));
  const body = h('tbody', null, null, t);
  const fmt = new Intl.NumberFormat(undefined, { maximumFractionDigits: 10 });
  d.labels.forEach((l, i) => {
    const tr = h('tr', null, null, body);
    h('th', null, l, tr);
    d.series.forEach((s) => h('td', null, s.values[i] == null ? '' : fmt.format(s.values[i]), tr));
  });
}
