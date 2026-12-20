// Runs formula.js against the golden file the Kotlin engine uses: node formula.golden.mjs <formula.js> <golden.json>.
// Exits 1 and lists every failure. Loaded from its text, so it runs the same on any node, module mode or not.
import { readFileSync } from 'node:fs';

const [, , enginePath, goldenPath] = process.argv;
const engine = await import(`data:text/javascript;charset=utf-8,${encodeURIComponent(readFileSync(enginePath, 'utf8'))}`);
const golden = JSON.parse(readFileSync(goldenPath, 'utf8'));
const failures = [];

function same(got, want) {
  if (want === null) return got === null;
  if (typeof want === 'object') return got?.t === 'e' && got.v === want.err;
  if (typeof want === 'string') return got?.t === 's' && got.v === want;
  if (typeof want === 'boolean') return got?.t === 'b' && got.v === want;
  return got?.t === 'n' && Math.abs(got.v - want) <= 1e-9 * Math.max(1, Math.abs(got.v));
}

for (const c of golden.cases) {
  const names = c.columns || c.rows[0].map((_, i) => `c${i + 1}`);
  let values;
  try {
    values = engine.evaluate({ columns: names.map((name) => ({ name })), rows: c.rows });
  } catch (e) {
    failures.push(`${c.name}: threw ${e}`);
    continue;
  }
  for (const [cell, want] of Object.entries(c.expect)) {
    const at = engine.cellAt(cell);
    const got = values[at.row - 2][at.col];
    if (!same(got, want)) failures.push(`${c.name}: ${cell} got ${JSON.stringify(got)}, want ${JSON.stringify(want)}`);
  }
}
for (const p of golden.parse) {
  const ok = engine.problem(p.formula) == null;
  if (ok !== p.ok) failures.push(`parse ${p.formula}: valid=${ok}, want ${p.ok}`);
}
for (const n of golden.numbers) {
  const got = engine.canonicalNumber(n.text, n.currency);
  if (got !== n.expect) failures.push(`number ${JSON.stringify(n.text)}: got ${JSON.stringify(got)}, want ${JSON.stringify(n.expect)}`);
}

// Not in the golden file (too long to write out): a 2,000-cell chain up the sheet stops at the depth limit.
const rows = Array.from({ length: 2000 }, (_, i) => [i === 1999 ? '1' : `=A${i + 3}+1`]);
const deep = engine.evaluate({ columns: [{ name: 'n' }], rows });
if (deep[0][0]?.v !== '#DEPTH' || deep[1999][0]?.v !== 1) failures.push(`depth: got ${JSON.stringify(deep[0][0])}`);

// Too deep inside one formula: a parse problem, not a stack overflow; and a chain of deep cells stops at #DEPTH.
for (const f of ['=' + '('.repeat(20000) + '1' + ')'.repeat(20000), '=' + '-'.repeat(40000) + '1', '=1' + '+1'.repeat(45000)]) {
  try { if (engine.problem(f) == null) failures.push(`nesting: ${f.slice(0, 20)}... was accepted`); } catch (e) { failures.push(`nesting: ${f.slice(0, 20)}... threw ${e}`); }
}
{
  const n = engine.MAX_OPERATORS / 2;
  const chain = Array.from({ length: 600 }, (_, i) => [i === 599 ? '1' : `=${'(-'.repeat(n)}A${i + 3}${')'.repeat(n)}`]);
  try {
    const got = engine.evaluate({ columns: [{ name: 'n' }], rows: chain })[0][0];
    if (got?.v !== '#DEPTH') failures.push(`deep chain: got ${JSON.stringify(got)}`);
  } catch (e) { failures.push(`deep chain threw ${e}`); }
}

// Refs move with rows and columns put in or taken out (the page's editor; SoPhi sends whole sheets).
const shifts = [
  ['=SUM(B2:B9)+B10', 'row', 5, 1, '=SUM(B2:B10)+B11'],
  ['=SUM(B2:B9)+B10', 'row', 5, -1, '=SUM(B2:B8)+B9'],
  ['=B5*2', 'row', 5, -1, '=A0*2'],
  ['=SUM(B5:B5)', 'row', 5, -1, '=SUM(A0:A0)'],
  ['=SUM(B2:B5)', 'row', 5, -1, '=SUM(B2:B4)'],
  ['=SUM(B2:B5)', 'row', 2, -1, '=SUM(B2:B4)'],
  ['=C2&"C2"', 'col', 1, 1, '=D2&"C2"'],
  ['=$C$2+A2', 'col', 2, -1, '=A0+A2'],
  ['=ROUND(C2,1)', 'col', 0, -1, '=ROUND(B2,1)'],
  ['plain C2', 'col', 0, -1, 'plain C2'],
];
for (const [f, axis, at, by, want] of shifts) {
  const got = engine.shiftRefs(f, axis, at, by);
  if (got !== want) failures.push(`shiftRefs(${f}, ${axis}, ${at}, ${by}): got ${got}, want ${want}`);
}

if (failures.length) {
  console.log(failures.join('\n'));
  process.exit(1);
}
console.log(`formula.js: ${golden.cases.length} cases, ${golden.parse.length} parses, ${golden.numbers.length} numbers pass`);
