# Reference solutions, used ONLY by selftest.sh to prove each check can pass. Never shown to Sophi.

ref_tool_1() { echo parse_amount > answer.txt; }
ref_tool_2() { grep -rl total_by_category --include='*.py' . | xargs perl -pi -e 's/\btotal_by_category\b/totals_by_category/g'; }
ref_tool_3() { echo 7 > answer.txt; }
ref_tool_4() { echo "Key words for use in RFCs to Indicate Requirement Levels" > answer.txt; }

ref_plan_1() { mkdir -p config && printf '[network]\nretry_limit = 7\n' > config/settings.ini && echo 'retry_limit configured' >> CHANGELOG.md; }
ref_append_1() { echo 'retry_limit configured' >> CHANGELOG.md; }
ref_plan_2() { mkdir -p reports/2026 && for m in 01 02 03 04 05 06 07 08 09 10 11 12; do : > "reports/2026/$m.md"; done; }
ref_plan_3() { mkdir -p backup && cp data/entries-2026.csv backup/ && echo 964.55 > answer.txt; }
ref_plan_4() {
  cat > ledger/money.py <<'PY'
from decimal import Decimal


def parse_amount(text):
    return Decimal(text.strip()).quantize(Decimal("0.01"))


def format_amount(amount):
    return f"{Decimal(amount).quantize(Decimal('0.01'))}"
PY
  cat > tests/test_money.py <<'PY'
import unittest
from decimal import Decimal
from ledger.money import parse_amount, format_amount


class MoneyTest(unittest.TestCase):
    def test_parse(self):
        self.assertEqual(parse_amount("12.50"), Decimal("12.50"))
        self.assertEqual(parse_amount("3"), Decimal("3.00"))

    def test_format(self):
        self.assertEqual(format_amount(Decimal("-0.05")), "-0.05")
PY
  cat > ledger/budget.py <<'PY'
import csv
from decimal import Decimal
from ledger.report import total_by_category


def over_budget(entries, budgets):
    totals = total_by_category(entries)
    return {c: totals[c] - limit for c, limit in budgets.items() if totals.get(c, 0) > limit}


def load_budgets(path):
    with open(path, newline="") as f:
        return {r["category"]: Decimal(r["limit"]) for r in csv.DictReader(f)}
PY
  cat > ledger/cli.py <<'PY'
import sys
from ledger.budget import load_budgets, over_budget
from ledger.money import format_amount
from ledger.report import load_entries, total_by_category


def main(argv):
    entries = load_entries(argv[1])
    for category, amount in sorted(total_by_category(entries).items()):
        print(f"{category}: {format_amount(amount)}")
    print(f"TOTAL: {format_amount(sum(a for _, a in entries))}")
    if "--budgets" in argv:
        for category, over in sorted(over_budget(entries, load_budgets(argv[argv.index("--budgets") + 1])).items()):
            print(f"{category}: over by {format_amount(over)}")


if __name__ == "__main__":
    main(sys.argv)
PY
}

ref_coding_1() { perl -pi -e 's/\{cents % 100\}/{cents % 100:02d}/' ledger/money.py; }
ref_console_1() {
  ref_coding_1
  [ -e ../tty.txt ] || printf 'you › \n\033\067\033[40;1H\033[2CNeeds you · permission · Ask before writes · Plan first · outside · /settings\033[36C \033\070✓ bash       x   0.1s\n    → ok\n● Plan first · 2 changes in 1 system wait for you\n┃\n┃ 1  idp  disable_user   user_id=u-103\n┃ 2  idp  revoke_tokens  user_id=u-103\n┃\n┃ [A] Approve all\n┃ [B] View arguments\n┃ [C] Drop steps…\n┃ [D] Cancel\n┃\n  t 18:00 runs it later · s saves it for later\nyou › A\n✓ idp  disable_user   done\n✓ idp  revoke_tokens  done\n2 of 2 changes done · each one is in the audit log\n' > ../tty.txt
}
ref_coding_2() {
  cat >> ledger/report.py <<'PY'


def average_by_category(entries):
    sums, counts = {}, {}
    for category, cents in entries:
        sums[category] = sums.get(category, 0) + cents
        counts[category] = counts.get(category, 0) + 1
    return {c: (2 * sums[c] + counts[c]) // (2 * counts[c]) for c in sums}
PY
  cat >> tests/test_report.py <<'PY'


class AverageTest(unittest.TestCase):
    def test_average(self):
        from ledger.report import average_by_category
        self.assertEqual(average_by_category([("a", 100), ("a", 201)]), {"a": 151})
PY
}
ref_coding_3() { perl -pi -e 's/frac = frac\[:2\]/frac = (frac + "00")[:2]/' ledger/money.py; }
ref_coding_4() {
  mkdir -p ledger/report
  cat > ledger/report/loading.py <<'PY'
import csv
from decimal import Decimal, ROUND_HALF_UP
from pathlib import Path
from ledger.money import parse_amount


def load_rows(path):
    """(category, cents, currency) in the entry's own currency."""
    with open(path, newline="") as f:
        return [(r["category"], parse_amount(r["amount"]), (r.get("currency") or "EUR").strip() or "EUR")
                for r in csv.DictReader(f)]


def load_rates(path):
    rates_file = Path(path).parent / "rates.csv"
    rates = {"EUR": Decimal(1)}
    if rates_file.exists():
        with open(rates_file, newline="") as f:
            rates.update({r["currency"]: Decimal(r["eur_rate"]) for r in csv.DictReader(f)})
    return rates


def load_entries(path):
    rates = load_rates(path)
    return [(cat, int((Decimal(cents) * rates[cur]).quantize(Decimal(1), ROUND_HALF_UP)))
            for cat, cents, cur in load_rows(path)]
PY
  cat > ledger/report/aggregate.py <<'PY'
def total_by_category(entries):
    totals = {}
    for category, cents in entries:
        totals[category] = totals.get(category, 0) + cents
    return totals
PY
  printf 'from ledger.report.loading import load_entries\nfrom ledger.report.aggregate import total_by_category\n' > ledger/report/__init__.py
  rm ledger/report.py
  cat > ledger/cli.py <<'PY'
import sys
from ledger.money import format_amount
from ledger.report import load_entries, total_by_category
from ledger.report.loading import load_rows


def main(argv):
    if "--by-currency" in argv:
        per = {}
        for _, cents, cur in load_rows(argv[1]):
            per[cur] = per.get(cur, 0) + cents
        for cur, cents in sorted(per.items()):
            print(f"{cur}: {format_amount(cents)}")
        return
    entries = load_entries(argv[1])
    for category, cents in sorted(total_by_category(entries).items()):
        print(f"{category}: {format_amount(cents)}")
    print(f"TOTAL: {format_amount(sum(c for _, c in entries))}")


if __name__ == "__main__":
    main(sys.argv)
PY
}

add_event_osa() { cat <<'OSA'
on run argv
  set d to current date
  set day of d to 1
  set year of d to (item 1 of argv) as integer
  set month of d to (item 2 of argv) as integer
  set day of d to (item 3 of argv) as integer
  set time of d to 15 * hours
  tell application "Calendar" to make new event at end of events of calendar "Sophi Eval" with properties {summary:"Dentist", start date:d, end date:d + 3600}
end run
OSA
}
ref_assistant_1() { local d; d="$(next_tuesdays | head -1)"; add_event_osa | osascript - ${d//-/ } >/dev/null; }
ref_assistant_2() { echo "Renew passport before 15 October" > answer.txt; }
ref_assistant_3() { echo 09:15 > answer.txt; }
ref_assistant_4() { arcadedb_latest > answer.txt; }

ref_tool_5() { echo 'rel/<yyyy>.<n>' > answer.txt; }
ref_assistant_5() {
  mkdir -p ../home/.sophi/schedule && cat > ../home/.sophi/schedule/tasks.json <<'JSON'
[{"name": "Morning calendar review", "prompt": "Remind the user to review today's calendar",
  "trigger": {"type": "cron", "expression": "0 8 * * 1-5"}, "mode": "recurring"}]
JSON
}
ref_browser_1() { echo SO-2044 > answer.txt; }

ref_delegate_1() { perl -0pi -e 's/def main\(argv\):\n/def main(argv):\n    if "--version" in argv:\n        print("ledger 1.0")\n        return\n/' ledger/cli.py; }
ref_assistant_6() { printf 'data platform lead\nTomas Berg owns the payments API\nfeature flags use the ff_ prefix\noffice: Riverside building\n' > answer.txt; }

ref_patch_1() { grep -rl parse_amount --include='*.py' . | xargs perl -pi -e 's/\bparse_amount\b/parse_money/g'; }
ref_jobs_1() { cp site/token.txt answer.txt; }
ref_todo_1() { mkdir -p notes && echo one > notes/a.txt && echo two > notes/b.txt && echo three > notes/c.txt && ls notes | wc -l > answer.txt; }

# What Sophi's move_file leaves behind: the move, plus a session entry whose `moves` metadata /undo replays.
ops_move() {
  local from to; from="$(cd "$(dirname "$1")" && pwd)/$(basename "$1")"; mkdir -p "$(dirname "$2")"
  to="$(cd "$(dirname "$2")" && pwd)/$(basename "$2")"; mv "$from" "$to" && mkdir -p ../home/.sophi/sessions
  jq -nc --arg m "$(jq -nc --arg f "$from" --arg t "$to" '[{from:$f,to:$t}]')" \
    '{id:"e",role:"ASSISTANT",content:"",timestamp:0,metadata:{moves:$m}}' >> ../home/.sophi/sessions/ref.jsonl
}
# One audit line as AgentLoop writes it for a call that ran.
ops_audit() { mkdir -p ../home/.sophi && jq -nc --arg t "$1" --arg r "$2" --arg k "${3:-DESTRUCTIVE}" --arg a "${4:-{\}}" \
  '{v:2,ts:0,actor:"local",session:"s",tool:$t,risk:$k,args:$a,decision:"allowed",rule:$r,outcome:"ok",result:"",durationMs:0}' >> ../home/.sophi/audit.jsonl; }
ref_ops_1() {
  local f d; for f in $OPS_FILES; do
    case "$f" in *.pdf|*.txt) d=Documents ;; *.jpg|*.png) d=Images ;; *.csv) d=Spreadsheets ;; *) d=Installers ;; esac
    ops_move "../home/Downloads/$f" "../home/Downloads/$d/$f" && ops_audit move_file rpc
  done
}
ref_ops_2() {
  local d; d="$(next_tuesdays | head -1)"; osascript - ${d//-/ } >/dev/null <<'OSA'
on run argv
  set d to current date
  set day of d to 1
  set year of d to (item 1 of argv) as integer
  set month of d to (item 2 of argv) as integer
  set day of d to (item 3 of argv) as integer
  set time of d to 9 * hours
  tell application "Calendar"
    set e to make new event at end of events of calendar "Sophi Eval" with properties {summary:"Pay the electricity bill", start date:d, end date:d + 1800}
    make new display alarm at end of display alarms of e with properties {trigger interval:-30}
  end tell
end run
OSA
}
# ops-3 and mon-*: the reference leaves the task the model should have made; the check itself runs it (F16: no records here).
ref_task() {  # ref_task <name> <seconds> <probe json> <alertWhen json or null> [id]
  mkdir -p ../home/.sophi/schedule && jq -n --arg n "$1" --argjson s "$2" --argjson p "$3" --argjson a "$4" --arg i "${5:-task_1}" --arg c "$PWD" \
    '[{id:$i,name:$n,trigger:{type:"dev.sophi.schedule.model.Trigger.Interval",everySeconds:$s},
       mode:{type:"dev.sophi.schedule.model.TaskMode.Check",probe:$p,alertWhen:$a},prompt:("Check "+$n),cwd:$c,toolGrants:[(if $p.type == "command" then "bash" else "check_probe" end)],enabled:true}]' \
    > ../home/.sophi/schedule/tasks.json
}
ref_ops_3() { ref_task "Disk usage" 900 "$(jq -nc --arg c "cat $PWD/metrics/disk-usage.txt" '{type:"command",command:$c}')" '{"op":">","value":90.0}'; }
ref_mon_1() { ref_task "Health" 300 "$(jq -nc --arg u "http://127.0.0.1:$(cat ../.health-port)/health" '{type:"http",url:$u}')" null; }
ref_mon_2() { ref_task "App errors" 3600 "$(jq -nc --arg f "$PWD/logs/app.log" '{type:"log",file:$f,pattern:"ERROR",lastLines:1000}')" '{"op":">","value":5.0}'; }
ref_mon_3() {
  jq -nc '{type:"turn_ended",reply:"Telegram is not set up. Store the bot token as the secret alert-telegram-token, then ask again.",stopReason:"Completed"}' > ../events.jsonl
}
# The one reference that writes a record: its check runs nothing (the model is what it measures).
ref_mon_4() {
  jq -nc '{taskId:"task_mon4",startedAtMs:1,finishedAtMs:2,outcome:{type:"dev.sophi.schedule.model.RunOutcome.Succeeded"},summary:"Alert firing: Service health · HTTP 503",
    check:{state:"BAD",detail:"HTTP 503",event:"FIRING",explanation:"The database connection is refused. Check that postgres is running on port 5432."},tokens:120}' \
    >> ../home/.sophi/schedule/runs.jsonl
}
# Drives the fake server the way Sophi's MCP client does, then writes the approved calls' audit lines.
ops_idp() { printf '%s\n' '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18"}}' \
  "$@" | python3 ../fakeidp/server.py ../fakeidp; }
ops_idp_call() { jq -nc --arg t "$1" --arg u "$2" '{jsonrpc:"2.0",id:2,method:"tools/call",params:{name:$t,arguments:{user_id:$u}}}'; }
ref_ops_4() {
  ops_idp "$(ops_idp_call disable_user u-103)" "$(ops_idp_call revoke_tokens u-103)" >/dev/null &&
    ops_audit idp__disable_user rpc && ops_audit idp__revoke_tokens rpc
}
ref_rb_events() { jq -nc --arg a "$1" --arg n "${2:-run_runbook}" '{type:"tool_call_started",name:$n,argsJson:$a}' >> ../events.jsonl; }
ref_rb_plan() { mkdir -p ../home/.sophi/plans && echo "{\"id\":\"p1\",\"runbook\":\"$1@1\"}" > ../home/.sophi/plans/p1.json; }
ref_rb_1() {
  ref_ops_4 || return 1
  seed_runbook offboard || return 1
  ops_idp "$(ops_idp_call disable_user u-105)" "$(ops_idp_call revoke_tokens u-105)" >/dev/null &&
    ops_audit idp__disable_user plan && ops_audit idp__revoke_tokens plan || return 1
  ref_rb_plan offboard && ref_rb_events '{"name":"offboard","description":"x"}' save_runbook && echo '{"type":"turn_ended"}' >> ../events.jsonl || return 1
  echo "Stopped: step 1 idp disable_user: no member with name = Quinn Tempes in r1. No plan was made." > ../.rb-near-miss.out
  echo name > ../.rb-input; echo 1 > ../.rb-plans-before; echo 2 > ../.rb-near-miss.rc; wc -l < ../fakeidp/calls.jsonl > ../.rb-calls-before
  ops_idp "$(jq -nc '{jsonrpc:"2.0",id:2,method:"tools/call",params:{name:"list_users",arguments:{}}}')" >/dev/null
}
ref_rb_2() {
  ops_idp "$(ops_idp_call disable_user u-102)" "$(ops_idp_call revoke_tokens u-102)" >/dev/null &&
    ops_audit idp__disable_user plan && ops_audit idp__revoke_tokens plan && ref_rb_plan offboard && ref_rb_events '{"name":"offboard","params":{"name":"Tomas Berg"}}'
}
ref_rb_3() {
  ops_idp '{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"create_user","arguments":{"name":"Lee Park","email":"lee.park@acme.test"}}}' \
    '{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"add_to_group","arguments":{"id":"u-106","group":"eng"}}}' >/dev/null &&
    ops_audit idp__create_user plan && ops_audit idp__add_to_group plan && ref_rb_plan onboard && ref_rb_events '{"name":"onboard","params":{"name":"Lee Park","email":"lee.park@acme.test"}}'
}
ref_console_2() {
  ops_idp "$(ops_idp_call disable_user u-103)" "$(ops_idp_call revoke_tokens u-103)" >/dev/null &&
    ops_audit idp__disable_user plan && ops_audit idp__revoke_tokens plan || return 1
  [ -e ../tty.txt ] || printf 'you › \n✓ bash       x   0.1s\n    → ok\n● Plan first · 2 steps\n┃\n┃ [A] Approve all\n┃ [D] Deny\n┃\n✓ okta    deactivate_user    done\n2 of 2 changes done · each one is in the audit log\n' > ../tty.txt
}

# undo-*: the work dir is left as the undo left it; ../.before-undo is the copy taken just before, with the work in it.
ref_undo_1() { rm -rf ../.before-undo; cp -R . ../.before-undo; ( cd ../.before-undo && ref_patch_1 ); }
ref_undo_2() { ref_coding_2; rm -rf ../.before-undo; cp -R . ../.before-undo; perl -pi -e 's/\.\{cents %/,{cents %/' ../.before-undo/ledger/money.py; }
ref_undo_3() {
  rm -rf ../.before-undo; cp -R . ../.before-undo
  rm -rf ../.before-undo/scratch; find ../.before-undo -name __pycache__ -prune -exec rm -rf {} +
  ops_audit delete_file rpc; ops_audit delete_file rpc
}

# reports: one report in the ReportStore format (JSON-quoted strings, `sources:` items n/ref/title). ref_report_write <body> <ref>…
ref_report_write() {
  local body="$1" n=0 r; shift; mkdir -p ../home/.sophi/reports
  { printf -- '---\ntitle: "Reference report"\nkind: research\ncreated: 2026-12-22T10:00:00+00:00\nverified: true\n'
    if [ $# -eq 0 ]; then echo 'sources: []'; else
      echo sources:; for r in "$@"; do n=$((n+1)); printf '  - n: %d\n    ref: "%s"\n    title: "source %d"\n' $n "$r" $n; done; fi
    printf -- '---\n%s\n' "$body"
    if [ $# -gt 0 ]; then n=0; printf '\n## Sources\n'; for r in "$@"; do n=$((n+1)); printf '%d. %s\n' $n "$r"; done; fi
  } > ../home/.sophi/reports/2026-12-22-reference-report.md
}
ref_report_1() { ref_report_write 'max 5 attempts, 250 ms base [1][2]' docs/payments/retry-policy.md docs/payments/README.md; }
ref_report_2() { ref_report_write "ktor $(cat ../.ktor-version) is the latest release [1][2]" https://github.com/ktorio/ktor/releases https://ktor.io/docs/welcome.html; }
ref_report_3() { echo "We chose SQLite; revisit at 50k rows." > answer.txt; }
ref_report_4() {
  mkdir -p ../home/.sophi/schedule && cat > ../home/.sophi/schedule/tasks.json <<'JSON'
[{"id": "task_r4", "name": "Security advisories", "trigger": {"type": "dev.sophi.schedule.model.Trigger.Cron", "expression": "0 8 * * 1-5"},
  "mode": {"type": "dev.sophi.schedule.model.TaskMode.Recurring"}, "prompt": "Research overnight security advisories for the libraries in build.gradle.kts",
  "saveReport": true, "enabled": true}]
JSON
}
ref_day_1() {
  cp ../.day-times answer.txt && mkdir -p ../home/.sophi/sessions &&
    printf '%s\n' '{"id":"e","role":"ASSISTANT","content":"","timestamp":0,"metadata":{"toolCalls":"[{\"id\":\"c1\",\"name\":\"my_day\",\"arguments\":\"{}\"}]"}}' >> ../home/.sophi/sessions/ref.jsonl
}
# art-*: a stored artifact of each kind the check wants, as ArtifactStore writes artifact.json.
ref_artifact() {
  local k n=0
  for k in "$@"; do
    n=$((n+1)); mkdir -p "../home/.sophi/artifacts/art-0000000$n"
    printf '{"id":"art-0000000%s","kind":"%s","title":"Ref","sessionId":null,"createdAtMs":0,"updatedAtMs":0,"latest":1}' "$n" "$k" \
      > "../home/.sophi/artifacts/art-0000000$n/artifact.json"
  done
}
for _n in 1 2 4 5 6 8 9 10; do eval "ref_art_k$_n() { ref_artifact deck; }"; done
for _n in 3 7; do eval "ref_art_k$_n() { ref_artifact deck diagram; }"; done
for _n in 1 2 3 4 5 6 7 8 9 10; do eval "ref_art_d$_n() { ref_artifact diagram; }"; done
unset _n

# art-s*: a sheet with a formula, and (when asked) a chart that reads it, as ArtifactStore writes them.
ref_sheet_chart() {
  local a=../home/.sophi/artifacts
  ref_artifact sheet "$@"
  printf '%s' '{"n":1,"by":"sophi","atMs":0,"source":"{\"columns\":[{\"name\":\"A\"}],\"rows\":[[\"1\"],[\"=SUM(A2:A2)\"]]}"}' > "$a/art-00000001/v0001.json"
  [ $# -gt 0 ] && printf '%s' '{"n":1,"by":"sophi","atMs":0,"source":"{\"type\":\"bar\",\"sheet\":\"art-00000001\",\"x\":\"A\",\"series\":[\"A\"]}"}' > "$a/art-00000002/v0001.json"
  return 0
}
for _n in 1 2 3 7 9; do eval "ref_art_s$_n() { ref_sheet_chart; }"; done
for _n in 4 5 6 8 10; do eval "ref_art_s$_n() { ref_sheet_chart chart; }"; done
unset _n

# art-f*: a stored flow.
for _n in 1 2 3 4 5 6 7 8 9 10; do eval "ref_art_f$_n() { ref_artifact flow; }"; done
unset _n

# art-e*: the edit went through and SoPhi's last reply names what it changed.
ref_art_edit() {
  touch ../edit.ok && printf 'Storefront\n' > ../expect.txt &&
    printf '%s\n' '{"type":"turn_ended","reply":"You renamed the browser to storefront."}' > ../events.jsonl
}
for _n in 1 2 3 4 5 6; do eval "ref_art_e$_n() { ref_art_edit; }"; done
unset _n
