// Draws a diagram source as SVG, laid out by dagre (window.dagre, vendored). Text goes in through textContent only.
const SVG = 'http://www.w3.org/2000/svg';
const FONT = '14px system-ui, -apple-system, "Segoe UI", Roboto, Ubuntu, Cantarell, sans-serif';
const LINE = 18;
const WRAP = 24;

let measureCtx = null;
export function textWidth(s) {
  if (!measureCtx) {
    measureCtx = document.createElement('canvas').getContext('2d');
    measureCtx.font = FONT;
  }
  return measureCtx.measureText(s).width;
}

/** Splits a label into lines of about WRAP characters, breaking long words. */
export function wrap(label) {
  const lines = [];
  let line = '';
  for (let word of String(label).split(/\s+/).filter(Boolean)) {
    while (word.length > WRAP) {
      if (line) { lines.push(line); line = ''; }
      lines.push(word.slice(0, WRAP));
      word = word.slice(WRAP);
    }
    if (!line) line = word;
    else if (line.length + 1 + word.length <= WRAP) line += ' ' + word;
    else { lines.push(line); line = word; }
  }
  if (line) lines.push(line);
  return lines.length ? lines : [''];
}

export function el(name, attrs = {}, parent = null) {
  const e = document.createElementNS(SVG, name);
  for (const [k, v] of Object.entries(attrs)) e.setAttribute(k, String(v));
  if (parent) parent.append(e);
  return e;
}

export function textBlock(parent, lines, x, y, cls) {
  const t = el('text', { x, y: y - ((lines.length - 1) * LINE) / 2, class: cls, 'text-anchor': 'middle', 'dominant-baseline': 'central' }, parent);
  lines.forEach((line, i) => {
    const span = el('tspan', { x, dy: i === 0 ? 0 : LINE }, t);
    span.textContent = line;
  });
  return t;
}

function size(lines, shape) {
  const w = Math.max(...lines.map(textWidth)) + 28;
  const h = lines.length * LINE + 20;
  if (shape === 'diamond') return { width: Math.max(w * 1.5, 80), height: Math.max(h * 1.6, 60) };
  if (shape === 'cylinder') return { width: Math.max(w, 80), height: h + 20 };
  return { width: Math.max(w, 60), height: Math.max(h, 40) };
}

function drawNode(parent, n, shape, id) {
  const { x, y, width: w, height: h } = n;
  const g = el('g', { class: `node shape-${shape}`, 'data-node': id }, parent);
  if (shape === 'diamond') {
    el('polygon', { points: `${x},${y - h / 2} ${x + w / 2},${y} ${x},${y + h / 2} ${x - w / 2},${y}` }, g);
  } else if (shape === 'cylinder') {
    const ry = 8;
    const top = y - h / 2 + ry;
    const bottom = y + h / 2 - ry;
    el('path', { d: `M${x - w / 2},${top} A${w / 2},${ry} 0 0 0 ${x + w / 2},${top} L${x + w / 2},${bottom} A${w / 2},${ry} 0 0 1 ${x - w / 2},${bottom} Z` }, g);
    el('path', { d: `M${x - w / 2},${top} A${w / 2},${ry} 0 0 0 ${x + w / 2},${top}`, class: 'rim' }, g);
  } else {
    const r = shape === 'round' ? Math.min(h / 2, 20) : 4;
    el('rect', { x: x - w / 2, y: y - h / 2, width: w, height: h, rx: r, ry: r }, g);
  }
  textBlock(g, n.lines, x, shape === 'cylinder' ? y + 4 : y, 'label');
}

// dagre ends edges on a node's bounding box; for a diamond, move the end onto its outline.
function onDiamond(node, toward) {
  const dx = toward.x - node.x;
  const dy = toward.y - node.y;
  const k = Math.abs(dx) / (node.width / 2) + Math.abs(dy) / (node.height / 2);
  return k === 0 ? toward : { x: node.x + dx / k, y: node.y + dy / k };
}

function clipToDiamonds(points, from, to) {
  const pts = points.slice();
  if (pts.length < 2) return pts;
  if (from && from.shape === 'diamond') pts[0] = onDiamond(from, pts[1]);
  if (to && to.shape === 'diamond') pts[pts.length - 1] = onDiamond(to, pts[pts.length - 2]);
  return pts;
}

function groupDepth(groups) {
  const below = new Map();
  const depth = (id) => {
    if (below.has(id)) return below.get(id);
    const kids = groups.filter((g) => g.parent === id);
    const d = kids.length ? 1 + Math.max(...kids.map((k) => depth(k.id))) : 0;
    below.set(id, d);
    return d;
  };
  groups.forEach((g) => depth(g.id));
  return below;
}

/**
 * Lays out and draws [d] into [container]. Interactive diagrams zoom on wheel and pan on drag; when [editing], drags
 * that start on a node or a handle are left to the editor. Nodes and groups carry data-node / data-group ids.
 * Returns a cleanup function.
 */
export function renderDiagram(container, d, { interactive = true, editing = false } = {}) {
  const dagre = window.dagre;
  const groups = d.groups || [];
  const edges = d.edges || [];
  const depth = groupDepth(groups);
  // Group rectangles are drawn larger than dagre's cluster boxes (room for labels), so leave that much space.
  const groupSpace = groups.length ? 60 + 30 * Math.max(...depth.values()) : 0;
  const g = new dagre.graphlib.Graph({ compound: true, multigraph: true });
  g.setGraph({ rankdir: d.direction || 'TB', nodesep: 40 + groupSpace, ranksep: 60 + groupSpace, marginx: 40, marginy: 60 });
  g.setDefaultEdgeLabel(() => ({}));
  for (const grp of groups) g.setNode(`g:${grp.id}`, { label: grp.label });
  for (const grp of groups) if (grp.parent) g.setParent(`g:${grp.id}`, `g:${grp.parent}`);
  const defaultShape = d.type === 'mindmap' ? 'round' : 'box';
  for (const n of d.nodes) {
    const shape = n.shape || defaultShape;
    const lines = wrap(n.label);
    g.setNode(`n:${n.id}`, { lines, shape, ...size(lines, shape) });
    if (n.group) g.setParent(`n:${n.id}`, `g:${n.group}`);
  }
  edges.forEach((e, i) => {
    const lines = e.label ? wrap(e.label) : null;
    const label = lines ? { lines, width: Math.max(...lines.map(textWidth)) + 10, height: lines.length * LINE + 4, labelpos: 'c' } : {};
    g.setEdge(`n:${e.from}`, `n:${e.to}`, label, `e${i}`);
  });
  dagre.layout(g);

  const svg = el('svg', { class: `diagram type-${d.type}`, role: 'img' });
  const defs = el('defs', {}, svg);
  const marker = el('marker', { id: 'arrow', viewBox: '0 0 10 10', refX: 9, refY: 5, markerWidth: 8, markerHeight: 8, orient: 'auto-start-reverse' }, defs);
  el('path', { d: 'M0,0 L10,5 L0,10 z', class: 'arrowhead' }, marker);

  // Groups: outer first, padded so nested labels don't collide.
  const bounds = { minX: Infinity, minY: Infinity, maxX: -Infinity, maxY: -Infinity };
  const grow = (x1, y1, x2, y2) => {
    bounds.minX = Math.min(bounds.minX, x1); bounds.minY = Math.min(bounds.minY, y1);
    bounds.maxX = Math.max(bounds.maxX, x2); bounds.maxY = Math.max(bounds.maxY, y2);
  };
  const groupLayer = el('g', { class: 'groups' }, svg);
  [...groups].sort((a, b) => depth.get(b.id) - depth.get(a.id)).forEach((grp) => {
    const n = g.node(`g:${grp.id}`);
    if (!n || !n.width) return;
    const pad = 12 + 14 * depth.get(grp.id);
    const top = 30 + 30 * depth.get(grp.id);
    const x = n.x - n.width / 2 - pad;
    const y = n.y - n.height / 2 - top;
    const w = n.width + pad * 2;
    const h = n.height + top + pad;
    const box = el('g', { class: 'group', 'data-group': grp.id }, groupLayer);
    el('rect', { x, y, width: w, height: h, rx: 10, ry: 10 }, box);
    const t = el('text', { x: x + 12, y: y + 20, class: 'group-label' }, box);
    t.textContent = grp.label;
    grow(x, y, x + w, y + h);
  });

  const edgeLayer = el('g', { class: 'edges' }, svg);
  for (const e of g.edges()) {
    const data = g.edge(e);
    const pts = clipToDiamonds(data.points || [], g.node(e.v), g.node(e.w));
    if (!pts.length) continue;
    el('path', { d: pts.map((p, i) => `${i ? 'L' : 'M'}${p.x},${p.y}`).join(' '), class: 'edge', 'marker-end': 'url(#arrow)' }, edgeLayer);
    pts.forEach((p) => grow(p.x, p.y, p.x, p.y));
    if (data.lines) {
      const lg = el('g', { class: 'edge-label' }, edgeLayer);
      el('rect', { x: data.x - data.width / 2, y: data.y - data.height / 2, width: data.width, height: data.height, rx: 3 }, lg);
      textBlock(lg, data.lines, data.x, data.y, 'label');
    }
  }

  const nodeLayer = el('g', { class: 'nodes' }, svg);
  for (const n of d.nodes) {
    const node = g.node(`n:${n.id}`);
    drawNode(nodeLayer, node, node.shape, n.id);
    grow(node.x - node.width / 2, node.y - node.height / 2, node.x + node.width / 2, node.y + node.height / 2);
  }

  const m = 20;
  const fit = { x: bounds.minX - m, y: bounds.minY - m, w: bounds.maxX - bounds.minX + 2 * m, h: bounds.maxY - bounds.minY + 2 * m };
  let vb = { ...fit };
  const apply = () => svg.setAttribute('viewBox', `${vb.x} ${vb.y} ${vb.w} ${vb.h}`);
  svg.setAttribute('preserveAspectRatio', 'xMidYMid meet');
  apply();
  container.append(svg);
  if (!interactive) return () => {};

  // Zoom on wheel around the pointer, pan on drag, double-click to fit.
  const toGraph = (ev) => {
    const r = svg.getBoundingClientRect();
    const s = Math.max(vb.w / r.width, vb.h / r.height);
    const ox = vb.x - (r.width * s - vb.w) / 2;
    const oy = vb.y - (r.height * s - vb.h) / 2;
    return { x: ox + (ev.clientX - r.left) * s, y: oy + (ev.clientY - r.top) * s, s };
  };
  const onWheel = (ev) => {
    ev.preventDefault();
    const p = toGraph(ev);
    const k = Math.exp(ev.deltaY * 0.0015);
    vb = { x: p.x - (p.x - vb.x) * k, y: p.y - (p.y - vb.y) * k, w: vb.w * k, h: vb.h * k };
    apply();
  };
  let drag = null;
  const mine = (ev) => editing && ev.target.closest && ev.target.closest('.node, .handle, .group');
  const onDown = (ev) => { if (mine(ev)) return; drag = { x: ev.clientX, y: ev.clientY, vb: { ...vb }, s: toGraph(ev).s }; svg.setPointerCapture(ev.pointerId); svg.classList.add('dragging'); };
  const onMove = (ev) => {
    if (!drag) return;
    vb = { ...drag.vb, x: drag.vb.x - (ev.clientX - drag.x) * drag.s, y: drag.vb.y - (ev.clientY - drag.y) * drag.s };
    apply();
  };
  const onUp = () => { drag = null; svg.classList.remove('dragging'); };
  const onDbl = (ev) => { if (mine(ev)) return; vb = { ...fit }; apply(); };
  svg.addEventListener('wheel', onWheel, { passive: false });
  svg.addEventListener('pointerdown', onDown);
  svg.addEventListener('pointermove', onMove);
  svg.addEventListener('pointerup', onUp);
  svg.addEventListener('pointercancel', onUp);
  svg.addEventListener('dblclick', onDbl);
  return () => {};
}
