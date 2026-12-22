// Shows a sheet as a grid: column letters, row numbers, the column names in row 1, computed values, and a formula
// bar for the selected cell. Numbers show in this computer's locale. Text goes in through textContent only.
import { evaluate, columnLetters } from './formula.js';

const ERRORS = {
  '#CYCLE': 'This cell refers back to itself through other cells.',
  '#REF': 'A cell this formula uses is not in the sheet.',
  '#DIV0': 'Division by zero.',
  '#NAME': 'An unknown function or name.',
  '#VALUE': 'A value of the wrong kind, or a formula that does not parse.',
  '#NUM': 'The result is too big, or not a real number.',
  '#DEPTH': 'This formula reaches through more than 500 cells.',
};

const ISO_DATE = /^\d{4}-\d{2}-\d{2}$/;

function h(tag, cls, text, parent) {
  const e = document.createElement(tag);
  if (cls) e.className = cls;
  if (text != null) e.textContent = text;
  if (parent) parent.append(e);
  return e;
}

/** How a computed value shows in a column of [type]: {text, cls, title}. */
export function shown(v, type) {
  if (v == null) return { text: '', cls: '' };
  if (v.t === 'e') return { text: v.v, cls: 'err', title: ERRORS[v.v] || v.v };
  if (v.t === 'b') return { text: v.v ? 'TRUE' : 'FALSE', cls: 'bool' };
  if (v.t === 'n') {
    const opts = type === 'currency' ? { minimumFractionDigits: 2, maximumFractionDigits: 2 } : { maximumFractionDigits: 10 };
    return { text: new Intl.NumberFormat(undefined, opts).format(v.v), cls: 'num' };
  }
  if (type === 'date' && ISO_DATE.test(v.v)) {
    const d = new Date(`${v.v}T00:00:00`);
    if (!Number.isNaN(d.getTime())) return { text: new Intl.DateTimeFormat(undefined, { dateStyle: 'medium' }).format(d), cls: 'date' };
  }
  return { text: v.v, cls: '' };
}

/**
 * Draws [sheet] into [container]. Options: onActivate(row, col) on double-click or Enter, onKey(ev) for keys the grid
 * doesn't use itself (return true when handled). Rows count as on screen: 1 is the names, data starts at 2.
 */
export function renderSheet(container, sheet, { onActivate, onKey } = {}) {
  const root = h('div', 'sheet', null, container);
  const bar = h('div', 'formula-bar', null, root);
  const name = h('span', 'cell-name', null, bar);
  const input = h('input', 'formula', null, bar);
  input.readOnly = true;
  input.setAttribute('aria-label', 'Cell contents');
  const scroller = h('div', 'grid', null, root);
  let data = sheet;
  let sel = { row: 2, col: 0 };
  let tds = [];

  const raw = (row, col) => (row === 1 ? data.columns[col]?.name : data.rows[row - 2]?.[col]) ?? '';
  const lastRow = () => data.rows.length + 1;

  function draw() {
    const values = evaluate(data);
    const table = h('table');
    const head = h('tr', null, null, h('thead', null, null, table));
    h('th', 'corner', null, head);
    data.columns.forEach((_, c) => h('th', null, columnLetters(c), head));
    const body = h('tbody', null, null, table);
    tds = [];
    for (let r = 1; r <= lastRow(); r++) {
      const tr = h('tr', r === 1 ? 'names' : null, null, body);
      h('th', null, String(r), tr);
      tds[r] = data.columns.map((col, c) => {
        const td = h('td', null, null, tr);
        td.dataset.row = r;
        td.dataset.col = c;
        if (r === 1) { td.textContent = col.name; return td; }
        const s = shown(values[r - 2][c], col.type || 'auto');
        td.textContent = s.text;
        if (s.cls) td.className = s.cls;
        if (s.title) td.title = s.title;
        return td;
      });
    }
    scroller.replaceChildren(table);
    select(Math.min(sel.row, lastRow()), Math.min(sel.col, data.columns.length - 1));
  }

  function select(row, col) {
    tds[sel.row]?.[sel.col]?.classList.remove('selected');
    sel = { row: Math.max(1, Math.min(row, lastRow())), col: Math.max(0, Math.min(col, data.columns.length - 1)) };
    const td = tds[sel.row]?.[sel.col];
    td?.classList.add('selected');
    td?.scrollIntoView({ block: 'nearest', inline: 'nearest' });
    name.textContent = `${columnLetters(sel.col)}${sel.row}`;
    input.value = raw(sel.row, sel.col);
  }

  function cellOf(ev) {
    const td = ev.target.closest('td');
    return td && { row: Number(td.dataset.row), col: Number(td.dataset.col), td };
  }
  scroller.addEventListener('click', (ev) => { const c = cellOf(ev); if (c) select(c.row, c.col); });
  scroller.addEventListener('dblclick', (ev) => { const c = cellOf(ev); if (c && onActivate) onActivate(c.row, c.col); });

  function key(ev) {
    if (ev.metaKey || ev.ctrlKey || ev.altKey) return;
    if (ev.target !== document.body && ev.target.closest?.('input, textarea, select, button')) return;
    if (onKey?.(ev)) { ev.preventDefault(); return; }
    const moves = { ArrowUp: [-1, 0], ArrowDown: [1, 0], ArrowLeft: [0, -1], ArrowRight: [0, 1], Tab: [0, ev.shiftKey ? -1 : 1] };
    if (moves[ev.key]) select(sel.row + moves[ev.key][0], sel.col + moves[ev.key][1]);
    else if (ev.key === 'Enter' && onActivate) onActivate(sel.row, sel.col);
    else return;
    ev.preventDefault();
  }
  document.addEventListener('keydown', key);
  draw();

  return {
    root,
    input,
    get selection() { return sel; },
    cell: (row, col) => tds[row]?.[col],
    select,
    raw,
    /** Draws [next] (a new sheet) in place, keeping the selection. */
    redraw(next) { data = next; draw(); },
    destroy() { document.removeEventListener('keydown', key); },
  };
}
