// The artifact viewer: loads the artifact, draws it with the renderer for its kind, and follows new versions.
const token = new URLSearchParams(location.search).get('t') || '';
const id = location.pathname.split('/').pop();
const view = document.getElementById('view');
const banner = document.getElementById('banner');
const OFFLINE = "SoPhi isn't running. This is the last version it showed.";

let shown = 0;
let cleanup = null;

async function getJson(path) {
  const r = await fetch(`${path}?t=${encodeURIComponent(token)}`, { cache: 'no-store' });
  if (!r.ok) throw new Error(`${path}: ${r.status}`);
  return r.json();
}

async function loadSource(artifactId) {
  const data = await getJson(`/api/${artifactId}`);
  return JSON.parse(data.source);
}

async function render(data) {
  if (cleanup) { cleanup(); cleanup = null; }
  view.replaceChildren();
  view.className = `kind-${data.meta.kind}`;
  document.title = `${data.meta.title} · SoPhi`;
  if (data.meta.kind === 'page') {
    const frame = document.createElement('iframe');
    frame.setAttribute('sandbox', 'allow-scripts');
    frame.setAttribute('title', data.meta.title);
    frame.src = `/p/${id}?t=${encodeURIComponent(token)}`;
    view.append(frame);
  } else if (data.meta.kind === 'diagram') {
    const { renderDiagram } = await import('./diagram.js');
    cleanup = renderDiagram(view, JSON.parse(data.source));
  } else if (data.meta.kind === 'deck') {
    const { renderDeck } = await import('./deck.js');
    cleanup = renderDeck(view, JSON.parse(data.source), { loadDiagram: loadSource });
  }
}

function setOffline(offline) {
  banner.textContent = OFFLINE;
  banner.hidden = !offline;
}

async function load() {
  const data = await getJson(`/api/${id}`);
  shown = data.version;
  await render(data);
}

async function poll() {
  try {
    const { latest } = await getJson(`/api/${id}/v`);
    setOffline(false);
    if (latest !== shown) await load();
  } catch (e) {
    setOffline(true);
  }
}

load().then(() => setOffline(false), () => setOffline(true));
setInterval(poll, 2000);
