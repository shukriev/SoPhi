// The formula language for the page (live editing). The same rules as Formula.kt, held to the same golden file
// (formula-golden.json), so the two can't drift. Values: {t:'n'|'s'|'b'|'e', v} or null for an empty cell.

export const MAX_DEPTH = 500;
export const MAX_OPERATORS = 250;
const MAX_EVAL_DEPTH = 1000;

const NUMBER = /^[+-]?(\d+(\.\d*)?|\.\d+)([eE][+-]?\d+)?$/;
const CELL = /^\$?([A-Za-z]{1,3})\$?(\d+)$/;
const FUNCTIONS = { SUM: [1, 255], AVERAGE: [1, 255], MIN: [1, 255], MAX: [1, 255], COUNT: [1, 255], COUNTA: [1, 255], ROUND: [2, 2], IF: [2, 3], ABS: [1, 1] };
const CURRENCY = '€$£¥';
const SPACES = ' \u00a0\u202f';
const SPACE_GROUPED = /^\d{1,3}([ \u00a0\u202f'])\d{3}(\1\d{3})*([.,]\d+)?$/;
const trim = (s) => { let a = 0; let b = s.length; while (a < b && SPACES.includes(s[a])) a++; while (b > a && SPACES.includes(s[b - 1])) b--; return s.slice(a, b); };

const num = (v) => ({ t: 'n', v });
const err = (v) => ({ t: 'e', v });
const finite = (x) => (Number.isFinite(x) ? num(x) : err('#NUM'));

/** Column letters for a 0-based index: 0 → A, 26 → AA. */
export function columnLetters(i) {
  return i < 26 ? String.fromCharCode(65 + i) : columnLetters(Math.floor(i / 26) - 1) + String.fromCharCode(65 + (i % 26));
}

/** 'B4' → {col: 1, row: 4}; null when it isn't a cell name. Row 1 is the column names. */
export function cellAt(name) {
  const m = CELL.exec(name);
  if (!m) return null;
  let col = 0;
  for (const c of m[1].toUpperCase()) col = col * 26 + (c.charCodeAt(0) - 64);
  return { col: col - 1, row: parseInt(m[2], 10) };
}

/** A number as the formula language turns it into text: 15 significant digits. */
export function numText(x) {
  return String(Number(x.toPrecision(15)));
}

/** The cell import rule; see canonicalNumber in Sheet.kt. */
export function canonicalNumber(text, currency) {
  let s = trim(text);
  const sign = s.startsWith('-') ? '-' : '';
  if (s.startsWith('-') || s.startsWith('+')) s = trim(s.slice(1));
  if (currency && s) {
    if (CURRENCY.includes(s[0])) s = s.slice(1);
    else if (CURRENCY.includes(s[s.length - 1])) s = s.slice(0, -1);
    s = trim(s);
  }
  const g = SPACE_GROUPED.exec(s);
  if (g) return sign + s.split(g[1]).join('').replace(',', '.');
  if (NUMBER.test(s) && s[0] !== '+' && s[0] !== '-') return sign + s;
  if (!/^\d[\d.,]*\d$/.test(s)) return null;
  const count = (ch) => s.split(ch).length - 1;
  const dots = count('.');
  const commas = count(',');
  let group;
  let decimal;
  if (dots > 0 && commas > 0) [group, decimal] = s.lastIndexOf('.') > s.lastIndexOf(',') ? [',', '.'] : ['.', ','];
  else if (commas === 1 && !/,\d{3}$/.test(s)) [group, decimal] = [null, ','];
  else if (commas > 0) [group, decimal] = [',', null];
  else if (dots > 1) [group, decimal] = ['.', null];
  else return null;
  if (decimal && count(decimal) !== 1) return null;
  const whole = decimal ? s.slice(0, s.indexOf(decimal)) : s;
  const fraction = decimal ? s.slice(s.indexOf(decimal) + 1) : null;
  if (group) {
    const groups = whole.split(group);
    if (groups[0].length < 1 || groups[0].length > 3 || groups.slice(1).some((g) => g.length !== 3)) return null;
  }
  return sign + (group ? whole.split(group).join('') : whole) + (fraction != null ? `.${fraction}` : '');
}

class ParseError extends Error {
  constructor(code, message) { super(message); this.code = code; }
}

function parse(formula) {
  const s = formula.replace(/^=/, '');
  let i = 0;
  let ops = 0;
  const fail = (msg, code = '#VALUE') => { throw new ParseError(code, msg); };
  const skip = () => { while (i < s.length && s[i] === ' ') i++; };
  const peek = (...ops) => { skip(); return ops.find((o) => s.startsWith(o, i)) ?? null; };
  const eat = (...ops) => { const o = peek(...ops); if (o) i += o.length; return o; };
  const op = (o) => {
    if (o && ++ops > MAX_OPERATORS) fail(`the formula has over ${MAX_OPERATORS} operators, brackets and functions; split it over more cells`);
    return o;
  };
  const at = (re) => { re.lastIndex = i; const m = re.exec(s); return m && m.index === i ? m[0] : null; };

  function left(next, ops) {
    return () => {
      let a = next();
      for (;;) { const o = op(eat(...ops)); if (!o) return a; a = { k: 'bin', op: o, a, b: next() }; }
    };
  }
  function unary() {
    const sign = op(eat('-', '+'));
    if (sign === '-') return { k: 'neg', e: unary() };
    if (sign === '+') return unary();
    return primary();
  }
  const pow = left(unary, ['^']);
  const mul = left(pow, ['*', '/']);
  const add = left(mul, ['+', '-']);
  const concat = left(add, ['&']);
  const compare = left(concat, ['<>', '<=', '>=', '=', '<', '>']);

  function call(name) {
    const arity = FUNCTIONS[name];
    if (!arity) fail(`unknown function ${name}; use ${Object.keys(FUNCTIONS).join(', ')}`, '#NAME');
    eat('(');
    const args = [];
    if (!eat(')')) {
      do args.push(compare()); while (eat(','));
      if (!eat(')')) fail(`${name}( is not closed`);
    }
    if (args.length < arity[0] || args.length > arity[1]) fail(`${name} takes ${arity.join('-')} values, got ${args.length}`);
    return { k: 'call', name, args };
  }

  function primary() {
    skip();
    if (i >= s.length) fail('the formula ends too early');
    const c = s[i];
    if (c === '(') {
      op('(');
      i++;
      const e = compare();
      if (!eat(')')) fail('a "(" is not closed');
      return e;
    }
    if (c === '"') {
      let out = '';
      i++;
      for (;;) {
        if (i >= s.length) fail('a text in quotes is not closed');
        if (s[i] === '"') {
          if (s[i + 1] === '"') { out += '"'; i += 2; continue; }
          i++;
          return { k: 'lit', v: { t: 's', v: out } };
        }
        out += s[i++];
      }
    }
    if (/[0-9.]/.test(c)) {
      const m = at(/\d*\.?\d*([eE][+-]?\d+)?/y);
      if (!NUMBER.test(m)) fail(`"${m}" is not a number`);
      i += m.length;
      return { k: 'lit', v: num(Number(m)) };
    }
    if (/[$A-Za-z]/.test(c)) {
      const word = at(/[$A-Za-z][$A-Za-z0-9_.]*/y);
      i += word.length;
      if (op(peek('('))) return call(word.toUpperCase());
      const ref = cellAt(word);
      if (ref) {
        if (!eat(':')) return { k: 'ref', col: ref.col, row: ref.row };
        skip();
        const w = at(/[$A-Za-z0-9]+/y);
        const end = w && cellAt(w);
        if (!end) fail('a range needs a cell after ":", like A2:A9');
        i += w.length;
        return { k: 'range', c1: Math.min(ref.col, end.col), r1: Math.min(ref.row, end.row), c2: Math.max(ref.col, end.col), r2: Math.max(ref.row, end.row) };
      }
      const up = word.toUpperCase();
      if (up === 'TRUE' || up === 'FALSE') return { k: 'lit', v: { t: 'b', v: up === 'TRUE' } };
      fail(`unknown name "${word}"; use cells like B2 or ranges like B2:B9`, '#NAME');
    }
    fail(`unexpected "${c}" at ${i + 2}`);
  }

  const e = compare();
  skip();
  if (i < s.length) fail(`unexpected "${s[i]}" at ${i + 2}`);
  return e;
}

/** What's wrong with [formula] (text starting with "="), or null when it parses. */
export function problem(formula) {
  try { parse(formula); return null; } catch (e) { if (e instanceof ParseError) return e.message; throw e; }
}

function round(x, n) {
  const k = Math.trunc(n);
  if (Math.abs(x) >= 1e15 && k >= 0) return x;
  const [m, e] = Math.abs(x).toExponential().split('e');
  const r = Number(`${Math.round(Number(`${m}e${Number(e) + k}`))}e${-k}`);
  return r === 0 ? 0 : Math.sign(x) * r;
}

/** Every data row's computed values (sheet rows 2, 3, …). */
export function evaluate(sheet) {
  const columns = sheet.columns || [];
  const rows = sheet.rows || [];
  const width = columns.length;
  const height = rows.length + 1;
  const memo = new Map();
  const stack = [];
  const inCycle = new Set();
  let depth = 0;
  const inSheet = (c, r) => c >= 0 && c < width && r >= 1 && r <= height;

  function cell(col, row) {
    const key = row * 1000 + col;
    if (memo.has(key)) return memo.get(key);
    const onStack = stack.indexOf(key);
    if (onStack >= 0) {
      for (const k of stack.slice(onStack)) inCycle.add(k);
      return err('#CYCLE');
    }
    if (stack.length >= MAX_DEPTH) return err('#DEPTH');
    const text = row === 1 ? columns[col].name : (rows[row - 2][col] ?? '');
    stack.push(key);
    let v;
    if (text.startsWith('=')) {
      try { v = value(parse(text)) ?? num(0); } catch (e) { if (!(e instanceof ParseError)) throw e; v = err(e.code); }
    } else v = plain(text);
    stack.pop();
    if (inCycle.has(key)) v = err('#CYCLE');
    memo.set(key, v);
    return v;
  }

  function plain(text) {
    if (text === '') return null;
    return NUMBER.test(text) ? num(Number(text)) : { t: 's', v: text };
  }

  function toNum(v) {
    if (v == null) return num(0);
    if (v.t === 'n' || v.t === 'e') return v;
    if (v.t === 'b') return num(v.v ? 1 : 0);
    return NUMBER.test(v.v) ? num(Number(v.v)) : err('#VALUE');
  }

  function toText(v) {
    if (v == null) return '';
    if (v.t === 'n') return numText(v.v);
    if (v.t === 'b') return v.v ? 'TRUE' : 'FALSE';
    return v.v;
  }

  function compare(a0, b0) {
    const blankAs = (o) => (o?.t === 's' ? { t: 's', v: '' } : o?.t === 'b' ? { t: 'b', v: false } : num(0));
    const a = a0 == null ? blankAs(b0) : a0;
    const b = b0 == null ? blankAs(a) : b0;
    const rank = (v) => ({ n: 0, s: 1 }[v.t] ?? 2);
    if (rank(a) !== rank(b)) return rank(a) - rank(b);
    const x = a.t === 's' ? a.v.toLowerCase() : Number(a.v);
    const y = b.t === 's' ? b.v.toLowerCase() : Number(b.v);
    return x < y ? -1 : x > y ? 1 : 0;
  }

  function value(e) {
    if (depth >= MAX_EVAL_DEPTH) return err('#DEPTH');
    depth++;
    try { return value1(e); } finally { depth--; }
  }

  function value1(e) {
    switch (e.k) {
      case 'lit': return e.v;
      case 'ref': return inSheet(e.col, e.row) ? cell(e.col, e.row) : err('#REF');
      case 'range': return err('#VALUE');
      case 'neg': { const v = toNum(value(e.e)); return v.t === 'n' ? num(-v.v) : v; }
      case 'bin': return binary(e);
      default: return callFn(e);
    }
  }

  function binary(e) {
    const a = value(e.a);
    if (a?.t === 'e') return a;
    const b = value(e.b);
    if (b?.t === 'e') return b;
    if (e.op === '&') return { t: 's', v: toText(a) + toText(b) };
    if (['=', '<>', '<', '<=', '>', '>='].includes(e.op)) {
      const c = compare(a, b);
      return { t: 'b', v: { '=': c === 0, '<>': c !== 0, '<': c < 0, '<=': c <= 0, '>': c > 0, '>=': c >= 0 }[e.op] };
    }
    const x = toNum(a);
    if (x.t !== 'n') return x;
    const y = toNum(b);
    if (y.t !== 'n') return y;
    switch (e.op) {
      case '+': return finite(x.v + y.v);
      case '-': return finite(x.v - y.v);
      case '*': return finite(x.v * y.v);
      case '/': return y.v === 0 ? err('#DIV0') : finite(x.v / y.v);
      default: return finite(x.v ** y.v);
    }
  }

  // Values a list function reads: [value, fromCells].
  function args(list) {
    const out = [];
    for (const a of list) {
      if (a.k === 'ref') out.push([inSheet(a.col, a.row) ? cell(a.col, a.row) : err('#REF'), true]);
      else if (a.k === 'range') {
        if (!inSheet(a.c1, a.r1) || !inSheet(a.c2, a.r2)) out.push([err('#REF'), true]);
        else for (let r = a.r1; r <= a.r2; r++) for (let c = a.c1; c <= a.c2; c++) out.push([cell(c, r), true]);
      } else out.push([value(a), false]);
    }
    return out;
  }

  function numbers(list) {
    const xs = [];
    for (const [v, fromCells] of list) {
      if (v?.t === 'e') return { xs, error: v };
      if (fromCells) { if (v?.t === 'n') xs.push(v.v); continue; }
      const n = toNum(v);
      if (n.t === 'e') return { xs, error: n };
      xs.push(n.v);
    }
    return { xs, error: null };
  }

  function callFn(e) {
    switch (e.name) {
      case 'IF': {
        const c = value(e.args[0]);
        let yes;
        if (c == null) yes = false;
        else if (c.t === 'e') return c;
        else if (c.t === 's') return err('#VALUE');
        else yes = c.t === 'b' ? c.v : c.v !== 0;
        if (yes) return value(e.args[1]);
        return e.args.length > 2 ? value(e.args[2]) : { t: 'b', v: false };
      }
      case 'ROUND': case 'ABS': {
        const x = toNum(value(e.args[0]));
        if (x.t !== 'n') return x;
        if (e.name === 'ABS') return num(Math.abs(x.v));
        const n = toNum(value(e.args[1]));
        if (n.t !== 'n') return n;
        return finite(round(x.v, n.v));
      }
      case 'COUNT':
        return num(args(e.args).filter(([v, fromCells]) => (fromCells ? v?.t === 'n' : v?.t !== 'e' && toNum(v).t === 'n')).length);
      case 'COUNTA':
        return num(args(e.args).filter(([v]) => v != null).length);
      default: {
        const { xs, error } = numbers(args(e.args));
        if (error) return error;
        const sum = xs.reduce((s, x) => s + x, 0);
        if (e.name === 'SUM') return finite(sum);
        if (e.name === 'AVERAGE') return xs.length ? finite(sum / xs.length) : err('#DIV0');
        if (!xs.length) return num(0);
        return num(xs.reduce((m, x) => (e.name === 'MIN' ? Math.min(m, x) : Math.max(m, x))));
      }
    }
  }

  return rows.map((_, r) => columns.map((__, c) => cell(c, r + 2)));
}

/**
 * [formula] with its cell refs moved for a row or column put in or taken out of the sheet, as a spreadsheet does.
 * [axis] 'row' (sheet row numbers) or 'col' (0-based); [at] where; [by] +1 for one put in before [at], -1 for [at]
 * taken out. A ref to a cell taken out becomes A0 (it shows #REF); a range shrinks, or becomes A0:A0 when all gone.
 */
export function shiftRefs(formula, axis, at, by) {
  if (!formula.startsWith('=')) return formula;
  const move = (n) => (n >= at + (by < 0 ? 1 : 0) ? n + by : n);
  const pos = (r) => (axis === 'row' ? r.row : r.col);
  const write = (r, n) => (axis === 'row' ? { ...r, row: n } : { ...r, col: n });
  const text = (r) => `${columnLetters(r.col)}${r.row}`;
  const REF = /\$?[A-Za-z]{1,3}\$?\d+(\s*:\s*\$?[A-Za-z]{1,3}\$?\d+)?/y;
  let out = '';
  let i = 0;
  while (i < formula.length) {
    const ch = formula[i];
    if (ch === '"') {
      const end = formula.indexOf('"', i + 1);
      let j = end < 0 ? formula.length : end + 1;
      while (j < formula.length && formula[j] === '"') { const k = formula.indexOf('"', j + 1); j = k < 0 ? formula.length : k + 1; }
      out += formula.slice(i, j);
      i = j;
      continue;
    }
    REF.lastIndex = i;
    const m = /[$A-Za-z0-9_.]/.test(formula[i - 1] || '') ? null : REF.exec(formula);
    if (!m || /^\s*\(/.test(formula.slice(i + m[0].length))) {
      const w = /^[$A-Za-z0-9_.]+/.exec(formula.slice(i));
      const take = w ? w[0].length : 1;
      out += formula.slice(i, i + take);
      i += take;
      continue;
    }
    const [a, b] = m[0].split(':').map((p) => cellAt(p.trim()));
    if (!b) {
      out += by < 0 && pos(a) === at ? 'A0' : text(write(a, move(pos(a))));
    } else {
      const lo = Math.min(pos(a), pos(b));
      const hi = Math.max(pos(a), pos(b));
      const nlo = by < 0 && lo === at ? lo : move(lo);
      const nhi = by < 0 && hi === at ? hi - 1 : move(hi);
      out += nhi < nlo ? 'A0:A0' : `${text(write(a, nlo))}:${text(write(b, nhi))}`;
    }
    i += m[0].length;
  }
  return out;
}
