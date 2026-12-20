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

if (failures.length) {
  console.log(failures.join('\n'));
  process.exit(1);
}
console.log(`formula.js: ${golden.cases.length} cases, ${golden.parse.length} parses, ${golden.numbers.length} numbers pass`);
