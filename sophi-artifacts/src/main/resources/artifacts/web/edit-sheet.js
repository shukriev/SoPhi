// Editing a sheet: type or double-click to edit a cell through an input over it (plain text), Enter moves down, Tab
// right, Escape cancels; the formula bar edits the selected cell too. Right-click for rows and columns. Each change
// goes to hooks.onChange(sheet). Text goes in through textContent and input values only.
import { renderSheet } from './sheet.js';
import { canonicalNumber, columnLetters, shiftRefs } from './formula.js';

const TYPES = ['auto', 'number', 'text', 'date', 'currency'];

function button(parent, text, run) {
  const b = document.createElement('button');
  b.type = 'button';
  b.textContent = text;
  b.setAttribute('role', 'menuitem');
  b.addEventListener('click', run);
  parent.append(b);
  return b;
}

/** As the server stores it: numbers written the local way become canonical in auto, number and currency columns. */
function cellText(text, type) {
  if (type === 'text' || type === 'date' || text.startsWith('=')) return text;
  return canonicalNumber(text, type !== 'auto') ?? text;
}

export function editSheet(container, source, hooks) {
  let sheet = structuredClone(source);
  let overlay = null;
  let menu = null;
  const grid = renderSheet(container, sheet, { onActivate: (row, col) => startEdit(row, col), onKey });
  grid.root.classList.add('editing');
  grid.input.readOnly = false;

  function change(next) {
    sheet = next;
    grid.redraw(sheet);
    hooks.onChange(sheet);
  }

  function setCell(row, col, text) {
    if (grid.raw(row, col) === text) return;
    const next = structuredClone(sheet);
    if (row === 1) {
      if (!text.trim()) return;
      next.columns[col].name = text;
    } else {
      next.rows[row - 2][col] = cellText(text, next.columns[col].type || 'auto');
    }
    change(next);
  }

  function startEdit(row, col, first) {
    stopEdit(false);
    const td = grid.cell(row, col);
    if (!td) return;
    const box = td.getBoundingClientRect();
    const at = grid.root.getBoundingClientRect();
    overlay = document.createElement('input');
    overlay.className = 'overlay-input cell-input';
    overlay.value = first ?? grid.raw(row, col);
    overlay.style.left = `${box.left - at.left}px`;
    overlay.style.top = `${box.top - at.top}px`;
    overlay.style.minWidth = `${box.width}px`;
    overlay.style.height = `${box.height}px`;
    overlay.dataset.row = row;
    overlay.dataset.col = col;
    grid.root.append(overlay);
    overlay.focus();
    overlay.addEventListener('keydown', (ev) => {
      const moves = { Enter: [1, 0], Tab: [0, ev.shiftKey ? -1 : 1] };
      if (moves[ev.key]) {
        ev.preventDefault();
        stopEdit(true);
        grid.select(row + moves[ev.key][0], col + moves[ev.key][1]);
      } else if (ev.key === 'Escape') {
        ev.preventDefault();
        stopEdit(false);
      }
    });
    overlay.addEventListener('blur', () => stopEdit(true));
  }

  function stopEdit(save) {
    if (!overlay) return;
    const o = overlay;
    overlay = null;
    o.remove();
    if (save) setCell(Number(o.dataset.row), Number(o.dataset.col), o.value);
  }

  // Typing a character starts an edit with it; Delete or Backspace empties the cell.
  function onKey(ev) {
    const { row, col } = grid.selection;
    if (ev.key.length === 1) { startEdit(row, col, ev.key); return true; }
    if ((ev.key === 'Delete' || ev.key === 'Backspace') && row > 1) { setCell(row, col, ''); return true; }
    return false;
  }

  grid.input.addEventListener('keydown', (ev) => {
    if (ev.key !== 'Enter') return;
    ev.preventDefault();
    const { row, col } = grid.selection;
    setCell(row, col, grid.input.value);
    grid.select(row + 1, col);
  });

  /** Puts in a row (by +1) before sheet row [at], or takes row [at] out (by -1); formulas follow. */
  function rows(at, by) {
    const next = structuredClone(sheet);
    next.rows = next.rows.map((r) => r.map((t) => shiftRefs(t, 'row', at, by)));
    if (by > 0) next.rows.splice(at - 2, 0, next.columns.map(() => ''));
    else next.rows.splice(at - 2, 1);
    change(next);
  }

  function columns(at, by) {
    const next = structuredClone(sheet);
    next.rows = next.rows.map((r) => r.map((t) => shiftRefs(t, 'col', at, by)));
    if (by > 0) {
      const names = new Set(next.columns.map((c) => c.name.toLowerCase()));
      let n = next.columns.length + 1;
      while (names.has(`column ${n}`)) n++;
      next.columns.splice(at, 0, { name: `Column ${n}`, type: 'auto' });
      next.rows.forEach((r) => r.splice(at, 0, ''));
    } else {
      next.columns.splice(at, 1);
      next.rows.forEach((r) => r.splice(at, 1));
    }
    change(next);
  }

  function closeMenu() { menu?.remove(); menu = null; }

  function openMenu(ev) {
    const td = ev.target.closest('td');
    if (!td) return;
    ev.preventDefault();
    closeMenu();
    const row = Number(td.dataset.row);
    const col = Number(td.dataset.col);
    grid.select(row, col);
    menu = document.createElement('div');
    menu.className = 'sheet-menu';
    menu.setAttribute('role', 'menu');
    const at = grid.root.getBoundingClientRect();
    menu.style.left = `${ev.clientX - at.left}px`;
    menu.style.top = `${ev.clientY - at.top}px`;
    const run = (f) => () => { closeMenu(); f(); };
    if (row > 1) button(menu, 'Add row above', run(() => rows(row, 1)));
    button(menu, 'Add row below', run(() => rows(row + 1, 1)));
    if (row > 1) button(menu, `Remove row ${row}`, run(() => rows(row, -1)));
    button(menu, 'Add column left', run(() => columns(col, 1)));
    button(menu, 'Add column right', run(() => columns(col + 1, 1)));
    if (sheet.columns.length > 1) button(menu, `Remove column ${columnLetters(col)}`, run(() => columns(col, -1)));
    const label = document.createElement('label');
    label.textContent = 'Column type ';
    const pick = document.createElement('select');
    for (const t of TYPES) {
      const o = document.createElement('option');
      o.value = t;
      o.textContent = t;
      pick.append(o);
    }
    pick.value = sheet.columns[col].type || 'auto';
    pick.addEventListener('change', run(() => {
      const next = structuredClone(sheet);
      next.columns[col].type = pick.value;
      next.rows.forEach((r) => { r[col] = cellText(r[col], pick.value); });
      change(next);
    }));
    label.append(pick);
    menu.append(label);
    grid.root.append(menu);
  }

  function outside(ev) { if (menu && !menu.contains(ev.target)) closeMenu(); }

  grid.root.addEventListener('contextmenu', openMenu);
  document.addEventListener('pointerdown', outside);

  return () => {
    stopEdit(false);
    closeMenu();
    document.removeEventListener('pointerdown', outside);
    grid.destroy();
  };
}
