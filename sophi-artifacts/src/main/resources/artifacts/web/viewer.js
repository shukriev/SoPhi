// The artifact viewer: loads the artifact, draws it with the renderer for its kind, and follows new versions.
// Diagrams, decks and sheets can be edited: each edit saves the whole source after a quiet moment, on the version shown.
import { createToolbar } from './toolbar.js';

const token = new URLSearchParams(location.search).get('t') || '';
const id = location.pathname.split('/').pop();
const view = document.getElementById('view');
const banner = document.getElementById('banner');
const OFFLINE = "SoPhi isn't running. This is the last version it showed.";
const SAVE_AFTER_MS = 600;

let shown = 0;
let cleanup = null;
let current = null; // the last loaded {meta, version, by, source}
let editing = false;
let pending = null; // the unsaved source, while an edit waits to save
let saveTimer = null;
let saving = false;
let toolbar = null;
let flowView = null; // a drawn flow: positions for a BPMN export, and the run overlay

const q = (path) => `${path}?t=${encodeURIComponent(token)}`;

async function getJson(path) {
  const r = await fetch(q(path), { cache: 'no-store' });
  if (!r.ok) throw new Error(`${path}: ${r.status}`);
  return r.json();
}

/** POSTs JSON; resolves {status, body} for any answer the server gives. */
async function postJson(path, body) {
  const r = await fetch(q(path), {
    method: 'POST', cache: 'no-store', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body),
  });
  let data = {};
  try { data = await r.json(); } catch (e) { /* not JSON */ }
  return { status: r.status, body: data };
}

async function loadSource(artifactId) {
  const data = await getJson(`/api/${artifactId}`);
  return JSON.parse(data.source);
}

async function render(data) {
  if (cleanup) { cleanup(); cleanup = null; }
  flowView = null;
  view.replaceChildren();
  view.className = `kind-${data.meta.kind}${editing ? ' editing' : ''}`;
  document.title = `${data.meta.title} · SoPhi`;
  if (data.meta.kind === 'page') {
    const frame = document.createElement('iframe');
    frame.setAttribute('sandbox', 'allow-scripts');
    frame.setAttribute('title', data.meta.title);
    frame.src = `/p/${id}?t=${encodeURIComponent(token)}`;
    view.append(frame);
    return;
  }
  const source = pending ?? JSON.parse(data.source);
  const hooks = { onChange, onSelect: (item) => toolbar?.setSelection(item), loadDiagram: loadSource };
  if (data.meta.kind === 'diagram') {
    if (editing) {
      const { editDiagram } = await import('./edit-diagram.js');
      cleanup = editDiagram(view, source, hooks);
    } else {
      const { renderDiagram } = await import('./diagram.js');
      cleanup = renderDiagram(view, source);
    }
  } else if (data.meta.kind === 'flow') {
    if (editing) {
      const { editFlow } = await import('./edit-flow.js');
      cleanup = editFlow(view, source, hooks);
    } else {
      const { renderFlow } = await import('./flow.js');
      flowView = renderFlow(view, source);
      cleanup = flowView.cleanup;
      pollRuns();
    }
  } else if (data.meta.kind === 'deck') {
    if (editing) {
      const { editDeck } = await import('./edit-deck.js');
      cleanup = editDeck(view, source, hooks);
    } else {
      const { renderDeck } = await import('./deck.js');
      cleanup = renderDeck(view, source, { loadDiagram: loadSource });
    }
  } else if (data.meta.kind === 'chart') {
    const { renderChart } = await import('./chart.js');
    cleanup = renderChart(view, source, { load: loadSource });
  } else if (data.meta.kind === 'sheet') {
    if (editing) {
      const { editSheet } = await import('./edit-sheet.js');
      cleanup = editSheet(view, source, hooks);
    } else {
      const { renderSheet } = await import('./sheet.js');
      cleanup = renderSheet(view, source).destroy;
    }
  }
}

function onChange(source) {
  pending = source;
  clearTimeout(saveTimer);
  saveTimer = setTimeout(save, SAVE_AFTER_MS);
}

async function save() {
  if (saving || pending == null) return;
  saving = true;
  const source = pending;
  try {
    const { status, body } = await postJson(`/api/${id}`, { base: shown, source });
    if (status === 200) {
      if (pending === source) pending = null;
      shown = body.latest;
      current = { ...current, version: body.latest, by: 'you', source: JSON.stringify(source) };
      toolbar.setVersion(shown, 'you');
    } else if (status === 409) {
      pending = null;
      await load();
      toolbar.note('SoPhi updated this');
    } else if (status === 422) {
      // Keep the edit on screen, unsaved; the next edit tries again.
      toolbar.note(`Not saved: ${(body.problems || [])[0] || 'the change is not valid'}`, 0);
    } else {
      toolbar.note(`Not saved (error ${status}).`, 0);
    }
  } catch (e) {
    setOffline(true);
  } finally {
    saving = false;
    if (pending != null && pending !== source) save();
  }
}

function setOffline(offline) {
  banner.textContent = OFFLINE;
  banner.hidden = !offline;
}

async function load() {
  const data = await getJson(`/api/${id}`);
  shown = data.version;
  current = data;
  if (!toolbar && data.meta.kind !== 'page') toolbar = createToolbar(document.body, { onMode, onUndo, onAsk, exports: exportsFor(data.meta.kind) });
  toolbar?.setVersion(data.version, data.by);
  await render(data);
}

function onMode(on) {
  editing = on;
  if (!on) toolbar.setSelection(null);
  if (current) render(current);
}

async function onUndo() {
  clearTimeout(saveTimer);
  pending = null;
  const { status } = await postJson(`/api/${id}/undo`, {});
  if (status === 409) toolbar.note('Nothing to undo.');
  await load();
}

// The server writes the question from the stored item; it waits in the chat's composer until you press Enter there.
async function onAsk(verb, item) {
  try {
    const { status, body } = await postJson(`/api/${id}/ask`, { verb, itemId: item.id });
    if (status !== 200) toolbar.note(`Couldn't ask: ${(body.problems || [])[0] || `error ${status}`}`);
    else if (body.open) toolbar.note('Ready in your SoPhi chat. Press Enter there to send it.', 6000);
    else if (body.resume) toolbar.note(`Resume it with: ${body.resume}`, 0);
    else toolbar.note('No SoPhi chat made this, so there is nowhere to ask.', 6000);
  } catch (e) {
    setOffline(true);
  }
}

const PDF_LABEL = 'PDF (Save as PDF in the print dialog)';

function exportsFor(kind) {
  const shown = () => pending ?? JSON.parse(current.source);
  const pdf = [PDF_LABEL, async () => {
    const ex = await import('./export.js');
    if (kind === 'deck') await ex.printDeck(shown(), loadSource); else ex.printDiagram();
  }];
  if (kind === 'deck') return [pdf, ['PowerPoint', () => saveDeckPptx(shown())]];
  if (kind === 'sheet') return [['CSV', () => saveExport('csv', 'application/json', '{}')], ['Excel', () => saveExport('xlsx', 'application/json', '{}')]];
  if (kind === 'chart') {
    // A chart whose data moved has nothing to draw: say so rather than save nothing.
    const drawn = (make) => async () => {
      try { await make(await import('./export.js')); } catch (e) { toolbar.note(`Not saved: ${e.message}`, 0); }
    };
    return [
      ['SVG', drawn(async (ex) => saveExport('svg', 'image/svg+xml', (await ex.chartSvg(shown(), loadSource)).text))],
      ['PNG', drawn(async (ex) => saveExport('png', 'image/png', await ex.chartPng(shown(), loadSource)))],
    ];
  }
  // Positions from the drawing on screen; while editing, the server lays it out.
  if (kind === 'flow') return [['BPMN (Camunda Modeler, bpmn.io)', () => saveExport('bpmn', 'application/json', JSON.stringify({ positions: flowView?.positions() }))], pdf];
  return [
    ['SVG', async () => { const ex = await import('./export.js'); await saveExport('svg', 'image/svg+xml', ex.diagramSvg(shown()).text); }],
    ['PNG', async () => { const ex = await import('./export.js'); await saveExport('png', 'image/png', await ex.diagramPng(shown())); }],
    pdf,
  ];
}

/** Draws each diagram and chart the deck shows as PNG here, then the server writes the PowerPoint file with them. */
async function saveDeckPptx(deck) {
  const ex = await import('./export.js');
  const pngs = {};
  for (const did of new Set((deck.slides || []).map((s) => s.diagram).filter(Boolean))) {
    try { pngs[did] = base64(await ex.diagramPng(await loadSource(did))); } catch (e) { /* that slide lists its boxes */ }
  }
  for (const cid of new Set((deck.slides || []).map((s) => s.chart).filter(Boolean))) {
    try { pngs[cid] = base64(await ex.chartPng(await loadSource(cid), loadSource)); } catch (e) { /* that slide says it isn't available */ }
  }
  await saveExport('pptx', 'application/json', JSON.stringify({ pngs }));
}

function base64(bytes) {
  let s = '';
  for (let i = 0; i < bytes.length; i += 0x8000) s += String.fromCharCode(...bytes.subarray(i, i + 0x8000));
  return btoa(s);
}

/** Sends a file the page made; the server saves it in the export folder and says where. */
async function saveExport(format, type, body) {
  try {
    const r = await fetch(`${q(`/api/${id}/export`)}&format=${format}`, { method: 'POST', cache: 'no-store', headers: { 'Content-Type': type }, body });
    let data = {};
    try { data = await r.json(); } catch (e) { /* not JSON */ }
    toolbar.note(r.ok ? `Saved ${data.saved}` : `Not saved (error ${r.status}).`, r.ok ? 8000 : 0);
  } catch (e) {
    setOffline(true);
  }
}

async function poll() {
  try {
    const { latest } = await getJson(`/api/${id}/v`);
    setOffline(false);
    // While an edit waits to save, its save answers 409 if SoPhi changed it meanwhile.
    if (latest !== shown && pending == null && !saving) await load();
  } catch (e) {
    setOffline(true);
  }
}

/** Colours a flow's steps by its latest run: running, done, failed, waiting for you. */
async function pollRuns() {
  if (!flowView) return;
  try {
    const run = await getJson(`/api/${id}/runs`);
    flowView?.setRunState(run.steps || {});
  } catch (e) { /* the version poll reports offline */ }
}

load().then(() => setOffline(false), () => setOffline(true));
setInterval(poll, 2000);
setInterval(pollRuns, 2000);
