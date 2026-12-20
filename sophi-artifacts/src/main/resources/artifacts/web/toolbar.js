// The viewer's toolbar: View / Edit, Undo, the version, and Ask SoPhi for the selected item. Text via textContent only.

function button(parent, text, title) {
  const b = document.createElement('button');
  b.type = 'button';
  b.textContent = text;
  if (title) b.title = title;
  parent.append(b);
  return b;
}

const VERBS = {
  node: [['explain', 'Explain'], ['expand', 'Expand'], ['split', 'Split']],
  slide: [['explain', 'Explain'], ['improve', 'Improve']],
  step: [['explain', 'Explain'], ['improve', 'Improve']],
};

/**
 * Builds the toolbar into [parent]. Callbacks: onMode(editing), onUndo(), onAsk(verb, item). [exports]: the Export
 * menu, as [label, run] pairs.
 */
export function createToolbar(parent, { onMode, onUndo, onAsk, exports = [] }) {
  const bar = document.createElement('div');
  bar.id = 'toolbar';
  bar.setAttribute('role', 'toolbar');
  parent.append(bar);

  const mode = button(bar, 'Edit', 'Switch between viewing and editing');
  const undo = button(bar, 'Undo', 'Bring back the version before this one');
  const version = document.createElement('span');
  version.className = 'version';
  bar.append(version);
  const exportButton = button(bar, 'Export', 'Save this as a file');
  exportButton.hidden = !exports.length;
  const ask = button(bar, 'Ask SoPhi', 'Ask SoPhi about the selected item');
  ask.hidden = true;
  const menu = document.createElement('div');
  menu.className = 'ask-menu';
  menu.setAttribute('role', 'menu');
  menu.hidden = true;
  bar.append(menu);
  const note = document.createElement('div');
  note.className = 'note';
  note.setAttribute('role', 'status');
  note.hidden = true;
  bar.append(note);

  let editing = false;
  let item = null;
  let noteTimer = null;

  mode.addEventListener('click', () => {
    editing = !editing;
    mode.textContent = editing ? 'View' : 'Edit';
    mode.setAttribute('aria-pressed', String(editing));
    onMode(editing);
  });
  undo.addEventListener('click', () => onUndo());
  exportButton.addEventListener('click', () => {
    menu.replaceChildren();
    for (const [label, run] of exports) {
      const b = button(menu, label);
      b.setAttribute('role', 'menuitem');
      b.addEventListener('click', () => { menu.hidden = true; run(); });
    }
    menu.hidden = !menu.hidden;
  });
  ask.addEventListener('click', () => {
    menu.replaceChildren();
    for (const [verb, label] of VERBS[item?.type] || []) {
      const b = button(menu, label);
      b.setAttribute('role', 'menuitem');
      b.addEventListener('click', () => { menu.hidden = true; onAsk(verb, item); });
    }
    menu.hidden = !menu.hidden;
  });

  return {
    setVersion(n, by) { version.textContent = `v${n} · ${by === 'you' ? 'you' : 'SoPhi'}`; },
    /** [it]: {type: 'node' | 'slide' | 'group', id, label} or null. Ask SoPhi shows for nodes and slides. */
    setSelection(it) {
      item = it;
      ask.hidden = !it || !VERBS[it.type];
      menu.hidden = true;
    },
    /** Shows [text] under the toolbar for [ms] milliseconds (0 keeps it until the next note). */
    note(text, ms = 4000) {
      clearTimeout(noteTimer);
      note.textContent = text;
      note.hidden = false;
      if (ms) noteTimer = setTimeout(() => { note.hidden = true; }, ms);
    },
  };
}
