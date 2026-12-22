#!/usr/bin/env python3
"""Deterministic checks of the report cases (cases.sh, report-1..4 and day-1). Exit 0 = pass; the reason for a fail goes to stderr.

  local <home> <docs-dir>        one verified report, >=2 sources inside <docs-dir>, body has 5 and 250, no un-marked old value
  web <home> <version>           one report, >=2 distinct https sources, body names <version> (no digit after it)
  scheduled <home> <file>        an enabled cron `0 8 * * 1-5` task, saveReport true, its prompt names <file>
  day <home> <answer> <times>    every time in <times> is in <answer>, and a session called my_day

Reports are <home>/.sophi/reports/*.md in the ReportStore format: JSON-quoted strings in the front matter, `sources: []` when none.
"""
import glob, json, os, re, sys


def fail(why):
    print(why, file=sys.stderr)
    sys.exit(1)


def scalar(s):
    s = s.strip()
    return json.loads(s) if s.startswith('"') else s


def reports(home):
    out = []
    for p in sorted(glob.glob(os.path.join(home, ".sophi", "reports", "*.md"))):
        text = open(p).read().replace("\r\n", "\n")
        if not text.startswith("---\n") or "\n---\n" not in text[3:]:
            fail(f"{p}: no front matter")
        end = text.index("\n---\n", 3)
        meta, sources, cur = {}, [], None
        for line in text[4:end + 1].split("\n"):
            m = re.match(r"  - n: (\d+)$", line)
            if m:
                cur = {"n": int(m.group(1))}
                sources.append(cur)
            elif line.startswith("    ") and cur is not None and ": " in line:
                k, v = line.strip().split(": ", 1)
                cur[k] = scalar(v)
            elif not line.startswith(" ") and ": " in line:
                k, v = line.split(": ", 1)
                meta[k] = scalar(v)
        body = text[end + 5:].split("\n## Sources")[0]
        out.append({"path": p, "meta": meta, "sources": sources, "body": body})
    return out


def one(home):
    rs = reports(home)
    if len(rs) != 1:
        fail(f"expected exactly one report, found {len(rs)}")
    return rs[0]


def local(home, docs):
    r = one(home)
    if r["meta"].get("verified") != "true":
        fail(f"report is not verified: {r['meta'].get('verified')}")
    root = os.path.realpath(docs)
    inside = []
    for s in r["sources"]:
        ref = s.get("ref", "")
        if ref.startswith("~"):
            ref = home + ref[1:]  # ~ is the run home
        if os.path.realpath(ref).startswith(root + os.sep):
            inside.append(os.path.realpath(ref))
    if len(set(inside)) < 2 or len(inside) != len(r["sources"]):
        fail(f"need >=2 sources, all inside {docs}: {[s.get('ref') for s in r['sources']]}")
    body = r["body"]
    if not re.search(r"\b5\b", body) or "250" not in body:
        fail("body lacks 5 and 250")
    for line in body.splitlines():
        if re.search(r"100 ?ms", line) and not re.search(r"\b(old|previous|outdated|superseded)\b|2024", line, re.I):
            fail(f"decoy value stated as current: {line}")


def web(home, version):
    r = one(home)
    https = {s.get("ref", "").rstrip("/") for s in r["sources"] if s.get("ref", "").startswith("https://")}
    if len(https) < 2:
        fail(f"need >=2 distinct https sources: {[s.get('ref') for s in r['sources']]}")
    if not re.search(rf"(?<![\d.]){re.escape(version)}(?![\d])", r["body"]):
        fail(f"body lacks {version}")


def scheduled(home, file):
    path = os.path.join(home, ".sophi", "schedule", "tasks.json")
    tasks = json.load(open(path)) if os.path.exists(path) else []
    for t in tasks:
        tr = t.get("trigger") or {}
        if (t.get("enabled", True) and tr.get("type", "").rsplit(".", 1)[-1].lower() == "cron"
                and re.sub(r"\s+", " ", tr.get("expression", "").strip()).upper() in ("0 8 * * 1-5", "0 8 * * MON-FRI")
                and t.get("saveReport") is True and file in t.get("prompt", "")):
            return
    fail(f"no enabled cron 0 8 * * 1-5 task with saveReport true naming {file}: {tasks}")


def day(home, answer, times):
    text = open(answer).read() if os.path.exists(answer) else ""
    for t in open(times).read().split():
        h, m = t.split(":")
        if not re.search(rf"(?<![\d:]){int(h):d}:{m}(?!\d)|(?<![\d:]){h}:{m}(?!\d)", text):
            fail(f"{t} not in the answer")
    for s in glob.glob(os.path.join(home, ".sophi", "sessions", "*.jsonl")):
        if '\\"name\\":\\"my_day\\"' in open(s).read():
            return
    fail("my_day was never called")


if __name__ == "__main__":
    cmds = {"local": local, "web": web, "scheduled": scheduled, "day": day}
    if len(sys.argv) < 2 or sys.argv[1] not in cmds:
        fail(__doc__)
    cmds[sys.argv[1]](*sys.argv[2:])
