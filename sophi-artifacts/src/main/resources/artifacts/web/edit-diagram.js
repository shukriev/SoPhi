// Edits a diagram in place: select, rename, add, delete, connect, and move nodes in and out of groups.
// Every edit changes the source, re-runs the layout and calls onChange; positions aren't saved. Text is plain text.
import { renderDiagram } from './diagram.js';

const SVG = 'http://www.w3.org/2000/svg';

function newId(taken, prefix) {
  let id;
  do id = prefix + Math.random().toString(36).slice(2, 8); while (taken.has(id));
  return id;
}

function typing(ev) {
  const t = ev.target;
  return t && (t.tagName === 'INPUT' || t.tagName === 'TEXTAREA' || t.tagName === 'SELECT' || t.isContentEditable);
}

/** An <input> over [rect] (client coordinates); calls done(text) on Enter or blur, nothing on Escape. */
export function overlayInput(rect, value, done, multiline = false) {
  const input = document.createElement(multiline ? 'textarea' : 'input');
  input.className = 'overlay-input';
  input.value = value;
  input.style.left = `${rect.left + window.scrollX}px`;
  input.style.top = `${rect.top + window.scrollY}px`;
  input.style.width = `${Math.max(rect.width, 160)}px`;
  if (multiline) input.style.height = `${Math.max(rect.height, 80)}px`;
  document.body.append(input);
  let finished = false;
  const finish = (keep) => {
    if (finished) return;
    finished = true;
    const text = input.value;
    input.remove();
    if (keep) done(text);
  };
  input.addEventListener('keydown', (ev) => {
    ev.stopPropagation();
    if (ev.key === 'Escape') finish(false);
    else if (ev.key === 'Enter' && (!multiline || ev.metaKey || ev.ctrlKey)) { ev.preventDefault(); finish(true); }
  });
  input.addEventListener('blur', () => finish(true));
  input.focus();
  input.select?.();
  return input;
}

/** Edits diagram [source] in [container]. onChange(source) after each edit; onSelect(item | null). Returns cleanup. */
export function editDiagram(container, source, { onChange, onSelect }) {
  const d = structuredClone(source);
  d.edges = d.edges || [];
  d.groups = d.groups || [];
  let selected = null; // {type: 'node' | 'group', id}
  let svg = null;

  const nodeOf = (id) => d.nodes.find((n) => n.id === id);
  const groupOf = (id) => d.groups.find((g) => g.id === id);
  const toSvg = (ev) => new DOMPoint(ev.clientX, ev.clientY).matrixTransform(svg.getScreenCTM().inverse());

  function changed() {
    draw();
    onChange(structuredClone(d));
  }

  function select(item) {
    selected = item;
    svg?.querySelectorAll('.selected').forEach((e) => e.classList.remove('selected'));
    svg?.querySelector('.handle')?.remove();
    if (!item) return onSelect(null);
    const label = item.type === 'node' ? nodeOf(item.id)?.label : groupOf(item.id)?.label;
    if (label == null) { selected = null; return onSelect(null); }
    const el = svg.querySelector(item.type === 'node' ? `[data-node="${CSS.escape(item.id)}"]` : `[data-group="${CSS.escape(item.id)}"]`);
    el?.classList.add('selected');
    if (item.type === 'node' && el) {
      // The handle to drag an arrow from, at the bottom middle of the node.
      const b = el.getBBox();
      const handle = document.createElementNS(SVG, 'circle');
      handle.setAttribute('class', 'handle');
      handle.setAttribute('cx', String(b.x + b.width / 2));
      handle.setAttribute('cy', String(b.y + b.height));
      handle.setAttribute('r', '7');
      svg.append(handle);
    }
    onSelect({ type: item.type, id: item.id, label });
  }

  function draw() {
    container.replaceChildren();
    renderDiagram(container, d, { interactive: true, editing: true });
    svg = container.querySelector('svg.diagram');
    svg.classList.add('editing');
    svg.addEventListener('pointerdown', onDown);
    svg.addEventListener('dblclick', onDbl);
    if (selected) select(selected);
  }

  function rename(item) {
    const target = item.type === 'node' ? nodeOf(item.id) : groupOf(item.id);
    const el = svg.querySelector(item.type === 'node' ? `[data-node="${CSS.escape(item.id)}"]` : `[data-group="${CSS.escape(item.id)}"] text`);
    if (!target || !el) return;
    overlayInput(el.getBoundingClientRect(), target.label, (text) => {
      const label = text.trim();
      if (label && label !== target.label) { target.label = label; changed(); }
    });
  }

  function addBox() {
    const taken = new Set([...d.nodes.map((n) => n.id), ...d.groups.map((g) => g.id)]);
    const from = selected?.type === 'node' ? nodeOf(selected.id) : null;
    const node = { id: newId(taken, 'n'), label: 'New box' };
    if (from?.group) node.group = from.group;
    else if (selected?.type === 'group') node.group = selected.id;
    d.nodes.push(node);
    if (from) d.edges.push({ from: from.id, to: node.id });
    selected = { type: 'node', id: node.id };
    changed();
    rename(selected);
  }

  function removeSelected() {
    if (!selected) return;
    if (selected.type === 'node') {
      d.nodes = d.nodes.filter((n) => n.id !== selected.id);
      d.edges = d.edges.filter((e) => e.from !== selected.id && e.to !== selected.id);
    } else {
      const g = groupOf(selected.id);
      if (!g) return;
      d.groups = d.groups.filter((x) => x.id !== g.id);
      d.groups.forEach((x) => { if (x.parent === g.id) x.parent = g.parent; });
      d.nodes.forEach((n) => { if (n.group === g.id) n.group = g.parent; });
      d.groups.forEach((x) => { if (x.parent == null) delete x.parent; });
      d.nodes.forEach((n) => { if (n.group == null) delete n.group; });
    }
    selected = null;
    onSelect(null);
    changed();
  }

  function hit(ev, skip) {
    if (skip) skip.style.pointerEvents = 'none';
    const under = document.elementFromPoint(ev.clientX, ev.clientY);
    if (skip) skip.style.pointerEvents = '';
    return {
      node: under?.closest?.('[data-node]')?.getAttribute('data-node') ?? null,
      group: under?.closest?.('[data-group]')?.getAttribute('data-group') ?? null,
    };
  }

  function onDown(ev) {
    if (ev.button !== 0) return;
    const handle = ev.target.closest('.handle');
    const nodeEl = ev.target.closest('[data-node]');
    const groupEl = ev.target.closest('[data-group]');
    if (!handle && !nodeEl) {
      if (groupEl) select({ type: 'group', id: groupEl.getAttribute('data-group') });
      else select(null);
      return;
    }
    ev.preventDefault();
    svg.setPointerCapture(ev.pointerId);
    const start = toSvg(ev);
    const startClient = { x: ev.clientX, y: ev.clientY };
    let moved = false;
    let line = null;
    const id = handle ? selected.id : nodeEl.getAttribute('data-node');
    if (!handle) select({ type: 'node', id });
    const dragged = handle ? null : svg.querySelector(`[data-node="${CSS.escape(id)}"]`);
    if (handle) {
      line = document.createElementNS(SVG, 'line');
      line.setAttribute('class', 'edge drawing');
      line.setAttribute('x1', String(start.x));
      line.setAttribute('y1', String(start.y));
      line.setAttribute('x2', String(start.x));
      line.setAttribute('y2', String(start.y));
      svg.append(line);
    }
    const move = (e) => {
      if (Math.hypot(e.clientX - startClient.x, e.clientY - startClient.y) > 4) moved = true;
      const p = toSvg(e);
      if (line) { line.setAttribute('x2', String(p.x)); line.setAttribute('y2', String(p.y)); }
      else if (moved) dragged.setAttribute('transform', `translate(${p.x - start.x} ${p.y - start.y})`);
    };
    const up = (e) => {
      svg.removeEventListener('pointermove', move);
      svg.removeEventListener('pointerup', up);
      svg.removeEventListener('pointercancel', up);
      line?.remove();
      if (!moved || e.type === 'pointercancel') { dragged?.removeAttribute('transform'); return; }
      const at = hit(e, dragged || svg.querySelector('.handle'));
      if (line) {
        if (at.node && at.node !== id && !d.edges.some((x) => x.from === id && x.to === at.node)) {
          d.edges.push({ from: id, to: at.node });
          changed();
        }
        return;
      }
      const node = nodeOf(id);
      // Dropped on another node: join its group. On a group: join that group. On empty space: leave any group.
      const into = at.node ? nodeOf(at.node)?.group ?? null : at.group;
      if ((node.group ?? null) !== into) {
        if (into) node.group = into; else delete node.group;
        changed();
      } else {
        dragged.removeAttribute('transform');
      }
    };
    svg.addEventListener('pointermove', move);
    svg.addEventListener('pointerup', up);
    svg.addEventListener('pointercancel', up);
  }

  function onDbl(ev) {
    const nodeEl = ev.target.closest('[data-node]');
    const groupEl = ev.target.closest('[data-group]');
    if (nodeEl) rename({ type: 'node', id: nodeEl.getAttribute('data-node') });
    else if (groupEl) rename({ type: 'group', id: groupEl.getAttribute('data-group') });
  }

  function onKey(ev) {
    if (typing(ev) || ev.metaKey || ev.ctrlKey || ev.altKey) return;
    if (ev.key === '+') { ev.preventDefault(); addBox(); }
    else if (ev.key === 'Delete' || ev.key === 'Backspace') { ev.preventDefault(); removeSelected(); }
    else if (ev.key === 'Enter' && selected) { ev.preventDefault(); rename(selected); }
    else if (ev.key === 'Escape') select(null);
  }

  document.addEventListener('keydown', onKey);
  draw();
  return () => {
    document.removeEventListener('keydown', onKey);
    document.querySelectorAll('.overlay-input').forEach((e) => e.remove());
  };
}
