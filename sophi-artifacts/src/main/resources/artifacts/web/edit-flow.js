// Edits a flow: click a step to select it; the panel edits the flow (nothing selected) or the step and its links, all
// as plain text inputs. Add a step after the selected one, delete it, add or remove links. Every change redraws and
// calls onChange(source); the server checks it on save. Text goes in through textContent and input values only.
import { renderFlow } from './flow.js';

const TYPES = ['agent', 'tool', 'user', 'exclusive', 'parallel', 'wait', 'end'];
const FIELDS = {
  agent: [['goal', 'Goal', 'area']],
  tool: [['tool', 'Tool'], ['args', 'Arguments (JSON)', 'json']],
  user: [['question', 'Question', 'area'], ['choices', 'Choices (comma separated)', 'list']],
  wait: [['waitMinutes', 'Wait minutes', 'int'], ['until', 'Or until (HH:mm)']],
};

function h(tag, attrs = {}, parent = null, text = null) {
  const e = document.createElement(tag);
  for (const [k, v] of Object.entries(attrs)) e.setAttribute(k, String(v));
  if (text != null) e.textContent = text;
  if (parent) parent.append(e);
  return e;
}

function field(parent, label, value, onSet, kind = 'text') {
  const row = h('label', { class: 'field' }, parent);
  h('span', {}, row, label);
  const input = h(kind === 'area' || kind === 'json' ? 'textarea' : 'input', kind === 'int' ? { type: 'number', min: 0 } : {}, row);
  input.value = value ?? '';
  input.addEventListener('change', () => onSet(input.value));
  return input;
}

function dropdown(parent, label, options, value, onSet) {
  const row = h('label', { class: 'field' }, parent);
  if (label) h('span', {}, row, label);
  const s = h('select', {}, row);
  for (const [v, text] of options) {
    const o = h('option', { value: v }, s, text);
    if (v === (value ?? '')) o.selected = true;
  }
  s.addEventListener('change', () => onSet(s.value));
  return s;
}

function newId(taken) {
  let id;
  do id = 'step' + Math.random().toString(36).slice(2, 6); while (taken.has(id));
  return id;
}

/** Edits flow [source] in [container]. onChange(source) after each edit; onSelect(item | null). Returns cleanup. */
export function editFlow(container, source, { onChange, onSelect }) {
  const f = structuredClone(source);
  f.links = f.links || [];
  let selected = null;
  let view = null;
  const host = h('div', { class: 'flow-edit' }, container);
  const canvas = h('div', { class: 'flow-canvas' }, host);
  const panel = h('aside', { class: 'flow-panel' }, host);
  const stepOf = (id) => f.steps.find((s) => s.id === id);

  function changed() {
    draw();
    onChange(structuredClone(f));
  }

  function select(id) {
    selected = id && stepOf(id) ? id : null;
    onSelect(selected ? { type: 'step', id: selected } : null);
    view?.svg.querySelectorAll('.selected').forEach((e) => e.classList.remove('selected'));
    if (selected) view?.svg.querySelector(`[data-step="${CSS.escape(selected)}"]`)?.classList.add('selected');
    fillPanel();
  }

  function draw() {
    canvas.replaceChildren();
    view = renderFlow(canvas, f, { editing: true });
    view.svg.addEventListener('click', (ev) => select(ev.target.closest?.('[data-step]')?.getAttribute('data-step') ?? null));
    select(selected);
  }

  function setStep(s, key, raw, kind, input = null) {
    let v = raw;
    if (kind === 'int') v = raw === '' ? undefined : Number.parseInt(raw, 10);
    else if (kind === 'list') v = raw.split(',').map((x) => x.trim()).filter(Boolean);
    else if (kind === 'json') {
      try { v = raw.trim() ? JSON.parse(raw) : undefined; } catch (e) {
        input?.classList.add('invalid');
        input?.setAttribute('title', 'Not saved: this must be JSON, like {"path": "notes.txt"}');
        return;
      }
    } else if (raw === '') v = undefined;
    if (v === undefined || (Array.isArray(v) && !v.length)) delete s[key]; else s[key] = v;
    changed();
  }

  function fillPanel() {
    panel.replaceChildren();
    const s = selected && stepOf(selected);
    if (!s) {
      h('h3', {}, panel, 'Flow');
      field(panel, 'Name', f.name, (v) => { f.name = v; changed(); });
      dropdown(panel, 'Starts', [['manual', 'By hand'], ['timer', 'On a timer'], ['watch', 'When a page changes']], f.start.type, (v) => {
        f.start = { type: v }; changed();
      });
      if (f.start.type === 'timer') field(panel, 'Cron (min hour day month weekday)', f.start.cron, (v) => { f.start.cron = v; changed(); });
      if (f.start.type === 'watch') field(panel, 'Page address', f.start.url, (v) => { f.start.url = v; changed(); });
      const add = h('button', { type: 'button' }, panel, 'Add a step');
      add.addEventListener('click', () => addAfter(null));
      return;
    }
    h('h3', {}, panel, 'Step');
    dropdown(panel, 'Type', TYPES.map((t) => [t, t]), s.type, (v) => {
      for (const k of ['goal', 'tool', 'args', 'question', 'choices', 'waitMinutes', 'until']) delete s[k];
      s.type = v; changed();
    });
    field(panel, 'Label', s.label, (v) => { s.label = v; changed(); });
    for (const [key, label, kind] of FIELDS[s.type] || []) {
      const value = kind === 'json' ? (s[key] ? JSON.stringify(s[key]) : '') : kind === 'list' ? (s[key] || []).join(', ') : s[key];
      const input = field(panel, label, value, (v) => setStep(s, key, v, kind, input), kind);
    }
    if (s.type === 'agent' || s.type === 'tool') {
      field(panel, 'Retries (0-3)', s.retries || 0, (v) => setStep(s, 'retries', v, 'int'), 'int');
      dropdown(panel, 'If it fails, go to', [['', '(stop the run)'], ...f.steps.filter((o) => o.id !== s.id).map((o) => [o.id, o.label])], s.onError,
        (v) => setStep(s, 'onError', v));
    }
    const targets = f.steps.filter((o) => o.id !== s.id).map((o) => [o.id, o.label]);
    if (s.type !== 'end') {
      h('h3', {}, panel, 'Goes on to');
      f.links.filter((l) => l.from === s.id).forEach((l) => {
        const row = h('div', { class: 'link' }, panel);
        dropdown(row, '', targets, l.to, (v) => { l.to = v; changed(); });
        if (s.type === 'exclusive') {
          field(row, 'When (e.g. ${check.result} contains "late")', l.condition, (v) => { if (v) l.condition = v; else delete l.condition; changed(); });
          field(row, 'Or ask SoPhi (yes/no)', l.ask, (v) => { if (v) l.ask = v; else delete l.ask; changed(); });
          const d = h('label', { class: 'field inline' }, row);
          const box = h('input', { type: 'checkbox' }, d);
          box.checked = !!l.default;
          h('span', {}, d, 'Otherwise (default)');
          box.addEventListener('change', () => { if (box.checked) l.default = true; else delete l.default; changed(); });
        }
        const rm = h('button', { type: 'button' }, row, 'Remove link');
        rm.addEventListener('click', () => { f.links.splice(f.links.indexOf(l), 1); changed(); });
      });
      if (targets.length) {
        const add = h('button', { type: 'button' }, panel, 'Add a link');
        add.addEventListener('click', () => { f.links.push({ from: s.id, to: targets[0][0] }); changed(); });
      }
    }
    const after = h('button', { type: 'button' }, panel, 'Add a step after this');
    after.addEventListener('click', () => addAfter(s));
    const del = h('button', { type: 'button', class: 'danger' }, panel, 'Delete this step');
    del.addEventListener('click', () => {
      f.steps = f.steps.filter((o) => o !== s);
      f.links = f.links.filter((l) => l.from !== s.id && l.to !== s.id);
      f.steps.forEach((o) => { if (o.onError === s.id) delete o.onError; });
      selected = null;
      changed();
    });
  }

  /** A new agent step after [s] (taking over its links out), or at the end when nothing is selected. */
  function addAfter(s) {
    const id = newId(new Set(f.steps.map((o) => o.id)));
    f.steps.push({ id, type: 'agent', label: 'New step', goal: 'Say what SoPhi should do' });
    if (s) {
      f.links.filter((l) => l.from === s.id).forEach((l) => { l.from = id; });
      f.links.push({ from: s.id, to: id });
    }
    selected = id;
    changed();
  }

  const onKey = (ev) => {
    if (ev.key === 'Escape' && !['INPUT', 'TEXTAREA', 'SELECT'].includes(ev.target?.tagName)) select(null);
  };
  document.addEventListener('keydown', onKey);
  draw();
  return () => document.removeEventListener('keydown', onKey);
}
