// Edits a deck: titles, bullets and quotes through overlays, notes in the notes pane, the layout from a menu, and a
// slide sorter to reorder, add and remove slides. Values are read as plain text. onChange(source) after each edit.
import { drawSlide } from './deck.js';
import { overlayInput } from './edit-diagram.js';

const W = 1280;
const H = 720;
const LAYOUTS = ['title', 'bullets', 'two-column', 'diagram', 'quote'];

function h(tag, cls, text, parent) {
  const e = document.createElement(tag);
  if (cls) e.className = cls;
  if (text != null) e.textContent = text;
  if (parent) parent.append(e);
  return e;
}

const lines = (text) => text.split('\n').map((s) => s.trim()).filter(Boolean);

/** Fills what [layout] needs, so a layout change gives a valid slide. */
function fill(s, layout) {
  s.layout = layout;
  if (layout !== 'quote' && layout !== 'diagram' && !s.title) s.title = 'Title';
  if (layout === 'bullets' && !s.bullets?.length) s.bullets = ['Point'];
  if (layout === 'two-column') { if (!s.left?.length) s.left = ['Point']; if (!s.right?.length) s.right = ['Point']; }
  if (layout === 'quote' && !s.quote) s.quote = s.title || 'Quote';
  if (layout === 'diagram' && !s.diagram) s.diagram = '';
}

/** Edits deck [source] in [container]. Returns a cleanup function. */
export function editDeck(container, source, { onChange, onSelect, loadDiagram }) {
  const deck = structuredClone(source);
  let index = Math.min(Math.max(parseInt(location.hash.slice(1), 10) - 1 || 0, 0), deck.slides.length - 1);

  const root = h('div', `deck editing theme-${deck.theme === 'dark' ? 'dark' : 'light'}`, null, container);
  const sorter = h('nav', 'sorter', null, root);
  sorter.setAttribute('aria-label', 'Slides');
  const main = h('div', 'edit-main', null, root);
  const controls = h('div', 'slide-controls', null, main);
  const layout = h('select', null, null, controls);
  layout.setAttribute('aria-label', 'Layout');
  for (const l of LAYOUTS) h('option', null, l, layout).value = l;
  const frame = h('div', 'stage-frame', null, main);
  const stage = h('div', 'stage', null, frame);
  const notes = h('textarea', 'notes-edit', null, main);
  notes.placeholder = 'Notes for this slide';
  notes.setAttribute('aria-label', 'Notes');

  const changed = () => { draw(); onChange(structuredClone(deck)); };
  const current = () => deck.slides[index];

  function scale() {
    const k = Math.min(frame.clientWidth / W, frame.clientHeight / H);
    stage.style.transform = `scale(${Math.max(k, 0.1)})`;
  }

  /** Makes [el] edit [field] of the slide on click: one line, or a list with one item per line. */
  function editable(el, field, list = false) {
    if (!el) return;
    el.classList.add('editable');
    el.addEventListener('click', () => {
      const s = current();
      const value = list ? (s[field] || []).join('\n') : s[field] || '';
      overlayInput(el.getBoundingClientRect(), value, (text) => {
        const next = list ? lines(text) : text.trim();
        if (JSON.stringify(next) === JSON.stringify(s[field] ?? (list ? [] : ''))) return;
        if (list ? next.length : next) s[field] = next; else delete s[field];
        changed();
      }, list);
    });
  }

  function drawSorter() {
    sorter.replaceChildren();
    deck.slides.forEach((s, i) => {
      const b = h('button', i === index ? 'thumb current' : 'thumb', `${i + 1}. ${s.title || s.quote || s.layout}`, sorter);
      b.type = 'button';
      b.draggable = true;
      b.addEventListener('click', () => { index = i; draw(); });
      b.addEventListener('dragstart', (ev) => { ev.dataTransfer.setData('text/plain', String(i)); ev.dataTransfer.effectAllowed = 'move'; });
      b.addEventListener('dragover', (ev) => { ev.preventDefault(); ev.dataTransfer.dropEffect = 'move'; });
      b.addEventListener('drop', (ev) => {
        ev.preventDefault();
        const from = parseInt(ev.dataTransfer.getData('text/plain'), 10);
        if (!Number.isInteger(from) || from === i || !deck.slides[from]) return;
        const [moved] = deck.slides.splice(from, 1);
        deck.slides.splice(i, 0, moved);
        index = i;
        changed();
      });
    });
    const add = h('button', 'thumb add', '+', sorter);
    add.type = 'button';
    add.title = 'Add a slide';
    add.addEventListener('click', addSlide);
  }

  function addSlide() {
    const taken = new Set(deck.slides.map((s) => s.id));
    let id;
    do id = 's' + Math.random().toString(36).slice(2, 8); while (taken.has(id));
    deck.slides.splice(index + 1, 0, { id, layout: 'bullets', title: 'New slide', bullets: ['Point'] });
    index += 1;
    changed();
  }

  function removeSlide() {
    if (deck.slides.length <= 1) return;
    deck.slides.splice(index, 1);
    index = Math.min(index, deck.slides.length - 1);
    changed();
  }

  function draw() {
    const s = current();
    drawSorter();
    stage.replaceChildren();
    const slide = drawSlide(stage, s, loadDiagram);
    editable(slide.querySelector('h1, h2'), 'title');
    editable(slide.querySelector('.subtitle, .attribution'), 'subtitle');
    editable(slide.querySelector('ul.bullets'), 'bullets', true);
    editable(slide.querySelector('ul.left'), 'left', true);
    editable(slide.querySelector('ul.right'), 'right', true);
    editable(slide.querySelector('blockquote'), 'quote');
    editable(slide.querySelector('.diagram-host'), 'diagram');
    layout.value = s.layout;
    notes.value = s.notes || '';
    history.replaceState(null, '', `${location.pathname}${location.search}#${index + 1}`);
    onSelect({ type: 'slide', id: s.id, label: s.title || s.quote || s.id });
    scale();
  }

  layout.addEventListener('change', () => { fill(current(), layout.value); changed(); });
  // Notes save without a redraw, so typing keeps its place.
  notes.addEventListener('input', () => {
    const s = current();
    if (notes.value.trim()) s.notes = notes.value; else delete s.notes;
    onChange(structuredClone(deck));
  });

  function onKey(ev) {
    const t = ev.target;
    if (t && (t.tagName === 'INPUT' || t.tagName === 'TEXTAREA' || t.tagName === 'SELECT')) return;
    if (ev.metaKey || ev.ctrlKey || ev.altKey) return;
    if (ev.key === 'ArrowRight' || ev.key === 'ArrowDown') index = Math.min(index + 1, deck.slides.length - 1);
    else if (ev.key === 'ArrowLeft' || ev.key === 'ArrowUp') index = Math.max(index - 1, 0);
    else if (ev.key === 'Delete' || ev.key === 'Backspace') { ev.preventDefault(); return removeSlide(); }
    else if (ev.key === '+') { ev.preventDefault(); return addSlide(); }
    else return;
    ev.preventDefault();
    draw();
  }

  document.addEventListener('keydown', onKey);
  window.addEventListener('resize', scale);
  draw();
  return () => {
    document.removeEventListener('keydown', onKey);
    window.removeEventListener('resize', scale);
    document.querySelectorAll('.overlay-input').forEach((e) => e.remove());
  };
}
