// node chart.test.mjs <web dir>: the pure parts of chart.js (axis ticks, tick labels, data from a sheet, no data).
// The files are copied as .mjs into a temp folder, so this runs as modules on any node.
import { copyFileSync, mkdtempSync, readFileSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { pathToFileURL } from 'node:url';

const web = process.argv[2];
const dir = mkdtempSync(join(tmpdir(), 'sophi-chart-'));
copyFileSync(join(web, 'formula.js'), join(dir, 'formula.mjs'));
writeFileSync(join(dir, 'chart.mjs'), readFileSync(join(web, 'chart.js'), 'utf8').replaceAll("'./formula.js'", "'./formula.mjs'"));
const c = await import(pathToFileURL(join(dir, 'chart.mjs')).href);
const failures = [];
const eq = (what, got, want) => { if (JSON.stringify(got) !== JSON.stringify(want)) failures.push(`${what}: got ${JSON.stringify(got)}, want ${JSON.stringify(want)}`); };

eq('ticks 0..100', c.ticks(0, 100), [0, 20, 40, 60, 80, 100]);
eq('ticks with negatives keep 0', c.ticks(-20, 100), [-20, 0, 20, 40, 60, 80, 100]);
eq('ticks all negative', c.ticks(-75, -5), [-80, -60, -40, -20, 0]);
eq('ticks to 1e9', c.ticks(0, 1e9), [0, 2e8, 4e8, 6e8, 8e8, 1e9]);
eq('ticks of one value', c.ticks(5, 5), [0, 1, 2, 3, 4, 5]);
eq('ticks of zero', c.ticks(0, 0), [0, 0.2, 0.4, 0.6, 0.8, 1]);
eq('small labels in full', c.tickText(2500, 5000, 'en-US'), '2,500');
eq('labels compact past 10,000', c.tickText(400000000, 1e9, 'en-US'), '400M');
eq('a negative label', c.tickText(-20, 100, 'en-US'), '-20');

const sheet = { columns: [{ name: 'Month' }, { name: 'Revenue' }, { name: 'Costs' }], rows: [['Jan', '100', '=B2*0.5'], ['Feb', '-20', 'x']] };
const load = async (id) => { if (id !== 'art-00000001') throw new Error('404'); return sheet; };
eq('data from a sheet', await c.chartData({ type: 'bar', sheet: 'art-00000001', x: 'Month', series: ['Revenue', 'Costs'] }, load),
  { labels: ['Jan', 'Feb'], series: [{ name: 'Revenue', values: [100, -20] }, { name: 'Costs', values: [50, null] }] });
eq('a removed column', await c.chartData({ type: 'bar', sheet: 'art-00000001', x: 'Month', series: ['Profit'] }, load),
  { moved: 'This chart\'s data moved: column "Profit" no longer exists' });
eq('a removed sheet', await c.chartData({ type: 'bar', sheet: 'art-0000dead', x: 'Month', series: ['Revenue'] }, load),
  { moved: "This chart's data moved: sheet art-0000dead no longer exists" });
eq('an empty series has no data', c.hasData({ labels: ['a'], series: [{ name: 'S', values: [null] }] }), false);
eq('no labels has no data', c.hasData({ labels: [], series: [] }), false);
eq('a zero is data', c.hasData({ labels: ['a'], series: [{ name: 'S', values: [0] }] }), true);

if (failures.length) { console.log(failures.join('\n')); process.exit(1); }
console.log('chart.js: pure parts pass');
