// Draws a flow (a BPMN-style process) as SVG, left to right, laid out by dagre. Starts and ends are circles (an end's
// is thick), tasks rounded boxes with a type badge, gateways diamonds (× one way, + all ways), a wait a double circle
// with a clock. Conditions show on links. Steps carry data-step ids; setRunState colours them. Text via textContent only.
import { wrap, el, textBlock, textWidth } from './diagram.js';

const BADGE = { agent: '✦', tool: '⚙', user: '👤' };
const START = '__start';
const LINE = 18;

function sizeOf(step, lines) {
  if (step.type === 'exclusive' || step.type === 'parallel') return { width: 50, height: 50 };
  if (step.type === 'wait' || step.type === 'end') return { width: 36, height: 36 };
  const w = Math.max(...lines.map(textWidth)) + 40;
  return { width: Math.max(w, 110), height: Math.max(lines.length * LINE + 28, 64) };
}

function linkLabel(l) {
  if (l.condition) return l.condition;
  if (l.ask) return `ask: ${l.ask}`;
  return l.default ? 'otherwise' : '';
}

function first(f) {
  const targets = new Set([...(f.links || []).map((l) => l.to), ...f.steps.map((s) => s.onError).filter(Boolean)]);
  const roots = f.steps.filter((s) => !targets.has(s.id));
  return roots.length === 1 ? roots[0] : null;
}

/**
 * Lays out and draws flow [f] into [container]. Returns {cleanup, positions, setRunState}: positions() gives each
 * step's box (top-left x, y, w, h) for a BPMN export; setRunState({step: state}) marks steps started, done, failed or
 * waiting.
 */
export function renderFlow(container, f, { editing = false } = {}) {
  const dagre = window.dagre;
  const g = new dagre.graphlib.Graph({ multigraph: true });
  g.setGraph({ rankdir: 'LR', nodesep: 50, ranksep: 70, marginx: 40, marginy: 60 });
  g.setDefaultEdgeLabel(() => ({}));
  g.setNode(START, { width: 36, height: 36, lines: [] });
  for (const s of f.steps) {
    const lines = wrap(s.label);
    g.setNode(s.id, { step: s, lines, ...sizeOf(s, lines) });
  }
  const edges = [];
  const start = first(f);
  if (start) edges.push({ from: START, to: start.id, label: '' });
  (f.links || []).forEach((l) => edges.push({ from: l.from, to: l.to, label: linkLabel(l) }));
  f.steps.filter((s) => s.onError && g.hasNode(s.onError)).forEach((s) => edges.push({ from: s.id, to: s.onError, label: 'on error', error: true }));
  edges.forEach((e, i) => {
    if (!g.hasNode(e.from) || !g.hasNode(e.to)) return;
    const lines = e.label ? wrap(e.label) : null;
    const label = lines ? { lines, width: Math.max(...lines.map(textWidth)) + 10, height: lines.length * LINE + 4, labelpos: 'c' } : {};
    g.setEdge(e.from, e.to, { ...label, error: !!e.error }, `e${i}`);
  });
  dagre.layout(g);

  const svg = el('svg', { class: `diagram flow${editing ? ' editing' : ''}`, role: 'img' });
  const defs = el('defs', {}, svg);
  const marker = el('marker', { id: 'arrow', viewBox: '0 0 10 10', refX: 9, refY: 5, markerWidth: 8, markerHeight: 8, orient: 'auto-start-reverse' }, defs);
  el('path', { d: 'M0,0 L10,5 L0,10 z', class: 'arrowhead' }, marker);
  const box = { minX: Infinity, minY: Infinity, maxX: -Infinity, maxY: -Infinity };
  const grow = (x1, y1, x2, y2) => {
    box.minX = Math.min(box.minX, x1); box.minY = Math.min(box.minY, y1);
    box.maxX = Math.max(box.maxX, x2); box.maxY = Math.max(box.maxY, y2);
  };

  const edgeLayer = el('g', { class: 'edges' }, svg);
  for (const e of g.edges()) {
    const data = g.edge(e);
    const pts = data.points || [];
    if (!pts.length) continue;
    el('path', { d: pts.map((p, i) => `${i ? 'L' : 'M'}${p.x},${p.y}`).join(' '), class: data.error ? 'edge error' : 'edge', 'marker-end': 'url(#arrow)' }, edgeLayer);
    pts.forEach((p) => grow(p.x, p.y, p.x, p.y));
    if (data.lines) {
      const lg = el('g', { class: 'edge-label' }, edgeLayer);
      el('rect', { x: data.x - data.width / 2, y: data.y - data.height / 2, width: data.width, height: data.height, rx: 3 }, lg);
      textBlock(lg, data.lines, data.x, data.y, 'label');
    }
  }

  const nodeLayer = el('g', { class: 'nodes' }, svg);
  const s0 = g.node(START);
  el('circle', { cx: s0.x, cy: s0.y, r: 18, class: 'start' }, el('g', { class: 'node event' }, nodeLayer));
  grow(s0.x - 18, s0.y - 18, s0.x + 18, s0.y + 18);
  for (const s of f.steps) {
    const n = g.node(s.id);
    const { x, y, width: w, height: h } = n;
    const grp = el('g', { class: `node step type-${s.type}`, 'data-step': s.id }, nodeLayer);
    let below = false;
    if (s.type === 'exclusive' || s.type === 'parallel') {
      el('polygon', { points: `${x},${y - h / 2} ${x + w / 2},${y} ${x},${y + h / 2} ${x - w / 2},${y}` }, grp);
      textBlock(grp, [s.type === 'exclusive' ? '×' : '+'], x, y, 'mark');
      below = true;
    } else if (s.type === 'end') {
      el('circle', { cx: x, cy: y, r: 18, class: 'end' }, grp);
      below = true;
    } else if (s.type === 'wait') {
      el('circle', { cx: x, cy: y, r: 18 }, grp);
      el('circle', { cx: x, cy: y, r: 14, class: 'inner' }, grp);
      textBlock(grp, ['◷'], x, y, 'mark');
      below = true;
    } else {
      el('rect', { x: x - w / 2, y: y - h / 2, width: w, height: h, rx: 10, ry: 10 }, grp);
      textBlock(grp, [BADGE[s.type] || ''], x - w / 2 + 12, y - h / 2 + 12, 'badge');
      textBlock(grp, n.lines, x, y + 4, 'label');
    }
    if (below) textBlock(grp, n.lines, x, y + h / 2 + 8 + (n.lines.length * LINE) / 2, 'label');
    grow(x - Math.max(w, 120) / 2, y - h / 2, x + Math.max(w, 120) / 2, y + h / 2 + (below ? n.lines.length * LINE + 12 : 0));
  }

  const m = 20;
  svg.setAttribute('viewBox', `${box.minX - m} ${box.minY - m} ${box.maxX - box.minX + 2 * m} ${box.maxY - box.minY + 2 * m}`);
  svg.setAttribute('preserveAspectRatio', 'xMidYMid meet');
  container.append(svg);

  return {
    cleanup: () => {},
    positions: () => Object.fromEntries(f.steps.map((s) => {
      const n = g.node(s.id);
      return [s.id, { x: Math.round(n.x - n.width / 2), y: Math.round(n.y - n.height / 2), w: n.width, h: n.height }];
    })),
    setRunState: (states) => {
      for (const node of svg.querySelectorAll('[data-step]')) {
        node.classList.remove('run-started', 'run-done', 'run-failed', 'run-waiting');
        const st = (states || {})[node.getAttribute('data-step')];
        if (st === 'started' || st === 'retry') node.classList.add('run-started');
        else if (st === 'done') node.classList.add('run-done');
        else if (st === 'failed') node.classList.add('run-failed');
        else if (st === 'asked' || st === 'unsure') node.classList.add('run-waiting');
      }
    },
    svg,
  };
}
