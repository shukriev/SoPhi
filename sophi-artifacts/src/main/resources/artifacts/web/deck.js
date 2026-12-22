// Presents a deck source one slide at a time, 16:9, scaled to the window. Text goes in through textContent only.
import { renderDiagram } from './diagram.js';
import { renderChart } from './chart.js';

const W = 1280;
const H = 720;

function h(tag, cls, text, parent) {
  const e = document.createElement(tag);
  if (cls) e.className = cls;
  if (text != null) e.textContent = text;
  if (parent) parent.append(e);
  return e;
}

function list(items, cls, parent) {
  const ul = h('ul', cls, null, parent);
  for (const item of items || []) h('li', null, item, ul);
  return ul;
}

function slideIndexFromHash(count) {
  const n = parseInt(location.hash.slice(1), 10);
  return Number.isFinite(n) ? Math.min(Math.max(n - 1, 0), count - 1) : 0;
}

/** Draws one slide into [parent]; returns its element. Text goes in through textContent only. */
export function drawSlide(parent, s, loadDiagram) {
  const slide = h('section', `slide layout-${s.layout}`, null, parent);
  switch (s.layout) {
    case 'title':
      h('h1', null, s.title, slide);
      if (s.subtitle) h('p', 'subtitle', s.subtitle, slide);
      break;
    case 'bullets':
      h('h2', null, s.title, slide);
      list(s.bullets, 'bullets', slide);
      break;
    case 'two-column': {
      h('h2', null, s.title, slide);
      const cols = h('div', 'columns', null, slide);
      list(s.left, 'left', cols);
      list(s.right, 'right', cols);
      break;
    }
    case 'diagram': {
      if (s.title) h('h2', null, s.title, slide);
      const host = h('div', 'diagram-host', null, slide);
      loadDiagram(s.diagram).then(
        (d) => { if (host.isConnected) renderDiagram(host, d, { interactive: false }); },
        () => { host.textContent = `Diagram ${s.diagram} isn't available.`; },
      );
      break;
    }
    case 'chart': {
      if (s.title) h('h2', null, s.title, slide);
      const host = h('div', 'chart-host', null, slide);
      loadDiagram(s.chart).then(
        (c) => { if (host.isConnected) renderChart(host, c, { load: loadDiagram, interactive: false }); },
        () => { host.textContent = `Chart ${s.chart} isn't available.`; },
      );
      break;
    }
    case 'quote':
      h('blockquote', null, s.quote, slide);
      if (s.subtitle) h('p', 'attribution', s.subtitle, slide);
      break;
    default:
      if (s.title) h('h2', null, s.title, slide);
  }
  return slide;
}

/** Draws [deck] into [container]; loadDiagram(id) resolves a diagram, chart or sheet source. Returns a cleanup function. */
export function renderDeck(container, deck, { loadDiagram }) {
  const slides = deck.slides || [];
  const root = h('div', `deck theme-${deck.theme === 'dark' ? 'dark' : 'light'}`, null, container);
  const stage = h('div', 'stage', null, root);
  const notes = h('aside', 'notes', null, root);
  notes.hidden = true;
  const counter = h('div', 'counter', null, root);
  let index = slideIndexFromHash(slides.length);

  function draw() {
    const s = slides[index];
    stage.replaceChildren();
    drawSlide(stage, s, loadDiagram);
    notes.textContent = s.notes || 'No notes for this slide.';
    counter.textContent = `${index + 1} / ${slides.length}`;
    history.replaceState(null, '', `${location.pathname}${location.search}#${index + 1}`);
    scale();
  }

  function scale() {
    const k = Math.min(root.clientWidth / W, root.clientHeight / H);
    stage.style.transform = `scale(${Math.max(k, 0.1)})`;
  }

  function go(i) {
    const next = Math.min(Math.max(i, 0), slides.length - 1);
    if (next !== index) { index = next; draw(); }
  }

  function onKey(ev) {
    if (ev.metaKey || ev.ctrlKey || ev.altKey) return;
    switch (ev.key) {
      case 'ArrowRight': case 'PageDown': go(index + 1); break;
      case ' ': go(ev.shiftKey ? index - 1 : index + 1); break;
      case 'ArrowLeft': case 'PageUp': go(index - 1); break;
      case 'Home': go(0); break;
      case 'End': go(slides.length - 1); break;
      case 'f': case 'F':
        if (document.fullscreenElement) document.exitFullscreen();
        else document.documentElement.requestFullscreen?.();
        break;
      case 'n': case 'N': notes.hidden = !notes.hidden; break;
      default: return;
    }
    ev.preventDefault();
  }

  document.addEventListener('keydown', onKey);
  window.addEventListener('resize', scale);
  draw();
  return () => {
    document.removeEventListener('keydown', onKey);
    window.removeEventListener('resize', scale);
  };
}
