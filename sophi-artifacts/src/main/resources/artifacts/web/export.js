// Exports made in the page: a diagram as SVG or PNG (the server saves the bytes), and PDF through the browser's own
// print dialog ("Save as PDF"). Nothing here writes markup from text.
import { renderDiagram } from './diagram.js';
import { drawSlide } from './deck.js';
import { renderChart } from './chart.js';

const SVG_NS = 'http://www.w3.org/2000/svg';
const STYLE = ['fill', 'fill-opacity', 'stroke', 'stroke-width', 'stroke-dasharray', 'stroke-linejoin', 'stroke-linecap', 'opacity',
  'font-family', 'font-size', 'font-weight', 'font-style'];
const MAX_CANVAS = 16000; // browsers refuse bigger canvases

/** Draws [source] off screen at its fitted size and calls [use] with the SVG while it's in the page. */
function offscreen(source, use) {
  const host = document.createElement('div');
  host.style.cssText = 'position:fixed;left:-20000px;top:0;width:1200px;height:800px;';
  document.body.append(host);
  try {
    renderDiagram(host, source, { interactive: false });
    return use(host.querySelector('svg'));
  } finally {
    host.remove();
  }
}

/** [svg] as a standalone SVG file: the page's styles are copied onto each element; hover layers are left out. */
function standalone(svg) {
  const copy = svg.cloneNode(true);
  const from = [svg, ...svg.querySelectorAll('*')];
  const to = [copy, ...copy.querySelectorAll('*')];
  from.forEach((e, i) => {
    const cs = getComputedStyle(e);
    to[i].setAttribute('style', STYLE.map((p) => `${p}:${cs.getPropertyValue(p)}`).join(';'));
  });
  const [, , w, h] = copy.getAttribute('viewBox').split(/\s+/).map(Number);
  copy.setAttribute('xmlns', SVG_NS);
  copy.setAttribute('width', String(Math.ceil(w)));
  copy.setAttribute('height', String(Math.ceil(h)));
  copy.style.backgroundColor = getComputedStyle(document.body).backgroundColor;
  copy.querySelectorAll('.hit, .crosshair').forEach((e) => e.remove());
  return { text: new XMLSerializer().serializeToString(copy), w, h };
}

/** The diagram as a standalone SVG file. */
export function diagramSvg(source) {
  return offscreen(source, standalone);
}

/** The chart as a standalone SVG file, once its sheet is loaded and it's drawn; "data moved" fails here. */
export async function chartSvg(source, load) {
  const host = document.createElement('div');
  host.style.cssText = 'position:fixed;left:-20000px;top:0;width:800px;height:450px;';
  document.body.append(host);
  try {
    await renderChart(host, source, { load, interactive: false }).ready;
    const svg = host.querySelector('svg');
    if (!svg) throw new Error(host.textContent || 'no chart');
    return standalone(svg);
  } finally {
    host.remove();
  }
}

/** The chart as PNG bytes, drawn at 2x. */
export async function chartPng(source, load) {
  return png(await chartSvg(source, load));
}

/** The diagram as PNG bytes, drawn at 2x (less for a very big diagram). */
export async function diagramPng(source) {
  return png(diagramSvg(source));
}

async function png({ text, w, h }) {
  const img = new Image();
  img.src = `data:image/svg+xml;charset=utf-8,${encodeURIComponent(text)}`;
  await img.decode();
  const k = Math.min(2, MAX_CANVAS / Math.max(w, h));
  const canvas = document.createElement('canvas');
  canvas.width = Math.ceil(w * k);
  canvas.height = Math.ceil(h * k);
  const ctx = canvas.getContext('2d');
  ctx.fillStyle = getComputedStyle(document.body).backgroundColor;
  ctx.fillRect(0, 0, canvas.width, canvas.height);
  ctx.drawImage(img, 0, 0, canvas.width, canvas.height);
  const blob = await new Promise((resolve) => canvas.toBlob(resolve, 'image/png'));
  return new Uint8Array(await blob.arrayBuffer());
}

/** Opens the print dialog for the diagram on screen: one page. */
export function printDiagram() {
  window.print();
}

/** Opens the print dialog with every slide of [deck], one per 16:9 page, once its diagrams are drawn. */
export async function printDeck(deck, loadDiagram) {
  const waits = [];
  const load = (id) => { const p = loadDiagram(id); waits.push(p.catch(() => null)); return p; };
  const pages = document.createElement('div');
  pages.className = `deck print-deck theme-${deck.theme === 'dark' ? 'dark' : 'light'}`;
  for (const s of deck.slides || []) {
    const stage = document.createElement('div');
    stage.className = 'stage';
    pages.append(stage);
    drawSlide(stage, s, load);
  }
  document.body.append(pages);
  document.body.classList.add('printing-deck');
  await Promise.all(waits);
  await new Promise((r) => requestAnimationFrame(() => requestAnimationFrame(r))); // diagrams draw after their load
  const done = () => { pages.remove(); document.body.classList.remove('printing-deck'); };
  window.addEventListener('afterprint', done, { once: true });
  window.print();
}
