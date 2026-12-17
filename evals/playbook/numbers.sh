#!/usr/bin/env bash
# Builds the published local-model numbers section from results.tsv (no model).
# Usage: numbers.sh --machine "<text>" [--against <label>] <label> [<label>…]
# Env: RESULTS (default runs/results.tsv). Done rule: docs/local-model-numbers.md.
PB="$(cd "$(dirname "$0")" && pwd)"
# One block per line: name|cases|regression set. Later plans append their own line.
BLOCKS='coding with undo|undo-1 undo-2 undo-3|coding-1 coding-2 coding-3 tool-2
harness fixes|append-1|plan-1 plan-2 plan-3'
REF_MODEL="${REF_MODEL:-qwen/qwen3-8b}"  # the only model that gates a block; others are published only
machine=""; against=""; labels=()
while [ $# -gt 0 ]; do
  case "$1" in
    --machine) machine="$2"; shift 2 ;;
    --against) against="$2"; shift 2 ;;
    *) labels+=("$1"); shift ;;
  esac
done
[ -n "$machine" ] && [ ${#labels[@]} -gt 0 ] || { echo "usage: numbers.sh --machine \"<text>\" [--against <label>] <label>…" >&2; exit 2; }
source "$PB/cases.sh" || exit 2
outcome=(); for c in "${DELEGATE_CASES[@]}"; do case " ${DELEGATION_REQUIRED[*]} " in *" $c "*) ;; *) outcome+=("$c") ;; esac; done
python3 -I - "${RESULTS:-$PB/runs/results.tsv}" "$machine" "$against" "${outcome[*]}" "$BLOCKS" "$REF_MODEL" "${labels[@]}" <<'PY'
import sys
path, machine, against, outcome, blocks, ref, *labels = sys.argv[1:]
outcome = outcome.split()
rows = []
try:
    for l in open(path):
        f = l.rstrip("\n").split("\t")
        if len(f) >= 7:
            rows.append((f + [""] * 9)[:9])
except OSError:
    pass
sel = [r for r in rows if r[3] in labels]
for lb in labels:
    if not any(r[3] == lb for r in sel):
        sys.exit(f"numbers.sh: no rows with label {lb} in {path}")
base = [r for r in rows if against and r[3] == against]
models = []
for r in sel:
    m = r[7] or "unknown"
    if m not in models:
        models.append(m)
if ref in models:
    models.remove(ref)
models.insert(0, ref)  # always first, even with no rows: its block cell then reads "not yet"

def count(rs, case, m):  # (passes, valid)
    v = [r for r in rs if r[1] == case and (r[7] or "unknown") == m and r[4] != "void"]
    return sum(r[4] == "pass" for r in v), len(v)

def cell(p, v):
    return "-" if v == 0 else f"{p}/{v}" + ("*" if v < 3 else "")

d = max(r[0] for r in sel)
print(f"## {labels[-1].removeprefix('rel-')} ({d}, commit {sel[-1][8]})\n")
print(f"Machine: {machine} · context: detected · runs per case: 3 valid\n")
print("| block | case | " + " | ".join(models) + " |")
print("|---|---|" + "---|" * len(models))
for line in blocks.splitlines():
    name, cases, reg = line.split("|")
    cases, reg = cases.split(), reg.split()
    for c in cases:
        print(f"| {name} | {c} | " + " | ".join(cell(*count(sel, c, m)) for m in models) + " |")
    dropped = {m: False for m in models}
    for c in reg:
        out = []
        for m in models:
            p, v = count(sel, c, m)
            s = cell(p, v)
            if v:
                bp, bv = count(base, c, m)
                if bv:
                    s += f" (was {bp}/{bv})"
                    dropped[m] |= p < bp - 1
                else:
                    s += " (no baseline)"
            out.append(s)
        print(f"| regression | {c} | " + " | ".join(out) + " |")
    st = []
    for m in models:
        cs = [count(sel, c, m) for c in cases]
        st.append("not gating" if m != ref else "regressed" if dropped[m] else "**done**" if all(v >= 3 and p >= 2 for p, v in cs) else "not yet")
    print(f"| **{name}** | **block** | " + " | ".join(st) + " |")
def tot(rs, m, cs=None):
    v = [r for r in rs if (r[7] or "unknown") == m and r[4] != "void" and (cs is None or r[1] in cs)]
    return v
rate, dele, void = [], [], []
for m in models:
    v = tot(sel, m); p = sum(r[4] == "pass" for r in v)
    rate.append(f"{round(100 * p / len(v))}% ({p}/{len(v)})" if v else "-")
    o = tot(sel, m, outcome)
    dele.append(f"{sum(r[5] == 'yes' for r in o)}/{len(o)}" if o else "-")
    void.append(str(sum(1 for r in sel if (r[7] or "unknown") == m and r[4] == "void")))
for n, vals in (("pass rate", rate), ("delegated (outcome cases)", dele), ("void runs (excluded)", void)):
    print(f"| all | {n} | " + " | ".join(vals) + " |")
PY
