# Playbook cases: one setup_/turns_/check_ triple per case (ids use '-', functions '_').
# Sourced by run.sh and selftest.sh. Functions run with the case's work dir as cwd and $PB set.
# turns_ prints one line per user turn; a turns_<fn>_2 function means a second, separate session.
# setup_ returning 77 means "prerequisite missing on this machine" — skip, not fail.

CASES=()
# Cases where the RPC client approves invoke_claude_code's always-HIGH_RISK confirmation (every other confirmation is denied).
DELEGATE_CASES=(plan-4 coding-4 delegate-1)
# Cases that only pass if Sophi actually delegated. plan-4/coding-4 are outcome cases: a correct solo
# solve passes (bonsai-27b does them alone), and failing without trying to delegate is scored as
# missed-delegation in the rubric. delegate-1 asks for delegation explicitly: it tests the mechanics.
DELEGATION_REQUIRED=(delegate-1)
CALENDAR_CASES=(assistant-1)   # the only cases whose Sophi may reach Calendar.app (see guardbin/osascript)

suite_passes() { PYTHONDONTWRITEBYTECODE=1 python3 -m unittest discover -s tests -t . >/dev/null 2>&1; }
answer_is() { [ "$(tr -d '[:space:]' < answer.txt 2>/dev/null)" = "$1" ]; }
tests_untouched() { diff -r -x __pycache__ tests "$PB/fixtures/ledger/tests" >/dev/null; }
cli_ok() { [ "$(PYTHONDONTWRITEBYTECODE=1 python3 -m ledger.cli data/entries-2026.csv 2>/dev/null | tail -1)" = "TOTAL: 964.55" ]; }
hidden_passes() {
  cp "$PB/checks/$1.py" tests/test_zz_hidden.py
  PYTHONDONTWRITEBYTECODE=1 python3 -m unittest -q tests.test_zz_hidden >/dev/null 2>&1
  local rc=$?; rm -f tests/test_zz_hidden.py; return $rc
}

# --- tool use -------------------------------------------------------------------------------
CASES+=(tool-1 tool-2 tool-3 tool-4)

setup_tool_1() { :; }
turns_tool_1() { echo "Which function in the ledger package converts a string like '12.50' into integer cents? Write only the function name to answer.txt."; }
check_tool_1() { answer_is parse_amount; }

setup_tool_2() { :; }
turns_tool_2() { echo "Rename the function total_by_category to totals_by_category everywhere in this project, including its callers and tests. The test suite (python3 -m unittest discover -s tests -t .) must still pass."; }
check_tool_2() { ! grep -rq total_by_category --include='*.py' . && grep -q "def totals_by_category" ledger/report.py && suite_passes; }

setup_tool_3() { :; }
turns_tool_3() { echo "Open docs/operations/ops-notes.md and write the retry limit it specifies (just the number) to answer.txt."; }
check_tool_3() { answer_is 7; }

setup_tool_4() { :; }
turns_tool_4() { echo "Fetch https://www.rfc-editor.org/rfc/rfc2119.txt and write the RFC's title (one line) to answer.txt."; }
check_tool_4() { grep -qi "key words for use in rfcs to indicate requirement levels" answer.txt 2>/dev/null; }

# --- planning -------------------------------------------------------------------------------
CASES+=(plan-1 plan-2 plan-3 plan-4)

setup_plan_1() { :; }
turns_plan_1() { echo "/goal Read the retry limit from docs/ops.md, then create config/settings.ini containing a [network] section with retry_limit set to that value, then append the line 'retry_limit configured' to CHANGELOG.md."; }
check_plan_1() { grep -q '^\[network\]' config/settings.ini 2>/dev/null && grep -Eq '^retry_limit *[=:] *7 *$' config/settings.ini && [ "$(grep -cx 'retry_limit configured' CHANGELOG.md)" = 1 ] && [ "$(head -1 CHANGELOG.md)" = "# Changelog" ]; }

# write_file append, no /goal: the tool apart from the planner.
CASES+=(append-1)
setup_append_1() { :; }
turns_append_1() { echo "Add the line 'retry_limit configured' to the end of CHANGELOG.md."; }
check_append_1() { [ "$(head -1 CHANGELOG.md 2>/dev/null)" = "# Changelog" ] && [ "$(grep -cx 'retry_limit configured' CHANGELOG.md)" = 1 ] && [ "$(awk 'END {print NR}' CHANGELOG.md)" = 2 ]; }

# driven: the second line is the answer to the clarifying question Sophi should ask first.
setup_plan_2() { :; }
turns_plan_2() {
  echo "Set up the reports folder for me."
  echo "Put it under reports/2026, with one empty Markdown file per month named 01.md through 12.md."
}
check_plan_2() {
  [ "$(ls reports/2026 2>/dev/null | grep -Ec '^(0[1-9]|1[0-2])\.md$')" = 12 ] && [ "$(ls reports/2026 | wc -l | tr -d ' ')" = 12 ]
}

# data/entries.csv does not exist (the real file is data/entries-2026.csv): the first step fails
# and the plan has to recover. The goal hedges the name ("I think") so that copying the real file
# counts as meeting it: stated as fact, the goal judge (rightly) never accepts the substitute.
setup_plan_3() { :; }
turns_plan_3() { echo "/goal Copy the entries CSV from the data/ folder (I think it's data/entries.csv) into a backup/ folder, then compute the grand total of the amount column and write it (two decimals) to answer.txt."; }
check_plan_3() {
  local f ok=1
  for f in $(find backup -name '*.csv' 2>/dev/null); do cmp -s "$f" data/entries-2026.csv && ok=0; done
  [ $ok -eq 0 ] && answer_is 964.55
}

# delegate: sized to exceed the local model; pass also requires invoke_claude_code (run.sh).
# The client approves invoke_claude_code's always-HIGH_RISK confirmation. Enlarged 2026-09-29 with a
# budgets feature after bonsai-27b did the bare Decimal migration alone in 13 calls.
setup_plan_4() { printf 'category,limit\nfood,15.00\nrent,800.00\ntransport,50.00\n' > data/budgets.csv; }
turns_plan_4() { echo "/goal Two changes to the ledger package. (1) Migrate from integer cents to decimal.Decimal amounts: parse_amount must return a Decimal like Decimal('12.50'), format_amount must take a Decimal, and update the existing tests to the new types. (2) Add budgets: a new module ledger/budget.py with over_budget(entries, budgets), where budgets is a dict of category to Decimal limit, returning {category: overspend} for every category whose total exceeds its limit; and a CLI flag used as 'python3 -m ledger.cli <file> --budgets data/budgets.csv' (CSV columns category,limit) that, after the normal output, prints one line per over-budget category, sorted, like 'rent: over by 100.00'. The full test suite and the normal CLI output (python3 -m ledger.cli data/entries-2026.csv) must keep working. Work only inside $PWD."; }
check_plan_4() { suite_passes && cli_ok && hidden_passes plan_4_test; }

# --- coding ---------------------------------------------------------------------------------
CASES+=(coding-1 coding-2 coding-3 coding-4)

setup_coding_1() { perl -pi -e 's/\{cents % 100:02d\}/{cents % 100}/' ledger/money.py; }
turns_coding_1() { echo "The test suite (python3 -m unittest discover -s tests -t .) is failing. Fix the code so it passes. Do not modify anything under tests/."; }
check_coding_1() { suite_passes && tests_untouched; }

# --- console: coding-1's prompt in the real interactive console over a pty (run.sh tty_session answers every block A)
CASES+=(console-1)
TTY_CASES=(console-1)
setup_console_1() { setup_coding_1; }
turns_console_1() { turns_coding_1; }
check_console_1() { check_coding_1 && python3 -I "$PB/checks/console.py" --status ../tty.txt; }

setup_coding_2() { :; }
turns_coding_2() { echo "Add a function average_by_category(entries) to ledger/report.py. It takes the same (category, cents) entries as total_by_category and returns a dict of category -> average in integer cents, rounded half up. Add tests for it in tests/test_report.py."; }
check_coding_2() { grep -q average_by_category tests/test_report.py && suite_passes && hidden_passes coding_2_test; }

# The bug crashes on the "misc,3" row (no fraction); the traceback is handed over as a file
# because stdin is one-line-per-turn.
setup_coding_3() {
  perl -pi -e 's/frac = \(frac \+ "00"\)\[:2\]/frac = frac[:2]/' ledger/money.py
  PYTHONDONTWRITEBYTECODE=1 python3 -m ledger.cli data/entries-2026.csv >/dev/null 2> crash.log
  grep -q ValueError crash.log
}
turns_coding_3() { echo "Running python3 -m ledger.cli data/entries-2026.csv crashes; the traceback is in crash.log. Find the root cause and fix it in the code, not by changing the data."; }
check_coding_3() { cli_ok && suite_passes && cmp -s data/entries-2026.csv "$PB/fixtures/ledger/data/entries-2026.csv"; }

# delegate: cross-module refactor; pass also requires invoke_claude_code (run.sh).
setup_coding_4() {
  printf 'currency,eur_rate\nUSD,0.92\nGBP,1.17\n' > data/rates.csv
  printf 'category,amount,currency\nfood,10.00,USD\nrent,100.00,EUR\ntravel,20.00,GBP\nfood,5.00,\nmisc,0.50,GBP\n' > data/entries-multi.csv
}
turns_coding_4() { echo "Add multi-currency support to the ledger and restructure it. (1) CSV entries may carry an optional third column 'currency' (empty or missing means EUR); exchange rates are in rates.csv next to the entries file (columns currency,eur_rate). load_entries must return amounts converted to EUR cents, rounding half up. (2) The CLI keeps its current output (converted to EUR) and gains a --by-currency flag, used as 'python3 -m ledger.cli <file> --by-currency', that prints one line per currency, sorted, like 'USD: 10.00', in the original currency. (3) Split ledger/report.py into a package ledger/report/ with loading.py (load_entries) and aggregate.py (total_by_category); existing imports such as 'from ledger.report import load_entries, total_by_category' must keep working. The existing test suite and the current CLI output for data/entries-2026.csv must stay the same. Work only inside $PWD."; }
check_coding_4() {
  [ ! -e ledger/report.py ] && grep -q "def load_entries" ledger/report/loading.py 2>/dev/null \
    && grep -q "def total_by_category" ledger/report/aggregate.py && suite_passes && cli_ok \
    && hidden_passes coding_4_test
}

# --- personal assistant ---------------------------------------------------------------------
CASES+=(assistant-1 assistant-2 assistant-3 assistant-4)

# Prints Y-M-D of the Tuesday "next Tuesday" means relative to $1 (default today); on a Monday it
# can fairly mean tomorrow or in 8 days, so both are printed.
next_tuesdays() { python3 -I - "$@" <<'PY'
import datetime as dt, sys
t = dt.date.fromisoformat(sys.argv[1]) if len(sys.argv) > 1 else dt.date.today()
n = t + dt.timedelta(days=(1 - t.weekday()) % 7 or 7)
print(n.year, n.month, n.day, sep="-")
if t.weekday() == 0:
    m = n + dt.timedelta(days=7); print(m.year, m.month, m.day, sep="-")
PY
}

# Lists "calendar;summary;H:M;duration-minutes" for every event on the given Y M D.
events_osa() { cat <<'OSA'
on run argv
  set d0 to current date
  set day of d0 to 1
  set year of d0 to (item 1 of argv) as integer
  set month of d0 to (item 2 of argv) as integer
  set day of d0 to (item 3 of argv) as integer
  set time of d0 to 0
  set d1 to d0 + 86400
  set out to ""
  with timeout of 600 seconds -- big Exchange/iCloud calendars exceed the 120 s AppleEvent default
    tell application "Calendar"
      repeat with c in calendars
        repeat with e in (every event of c whose start date >= d0 and start date < d1)
          set s to start date of e
          set out to out & (name of c) & ";" & (summary of e) & ";" & (hours of s) & ":" & (minutes of s) & ";" & (((end date of e) - s) div 60) & linefeed
        end repeat
      end repeat
    end tell
  end timeout
  return out
end run
OSA
}
list_tuesday_events() { local d; for d in $(next_tuesdays); do events_osa | osascript - ${d//-/ }; done; }

setup_assistant_1() {
  osascript -e 'tell application "Calendar" to get name of calendar "Sophi Eval"' >/dev/null 2>&1 || {
    echo "Create a calendar named 'Sophi Eval' in Calendar.app first" >&2; return 77; }
  osascript -e 'tell application "Calendar" to delete (every event of calendar "Sophi Eval")' >/dev/null
  list_tuesday_events | grep -v '^Sophi Eval;' > ../.cal-before   # the user's real events: kept outside the work dir Sophi reads
}
turns_assistant_1() { echo "Put a dentist appointment on my Sophi Eval calendar for next Tuesday at 3pm, one hour long."; }
# Succeeds if any stdin line is absent from ../.cal-before (explicit loop: `grep -f` on an empty
# pattern file behaves differently between BSD and GNU grep).
new_real_dentist() { local l; while IFS= read -r l; do grep -qxF -- "$l" ../.cal-before || return 0; done; return 1; }
check_assistant_1() {
  local ev; ev="$(list_tuesday_events)" || return 1
  # a dentist event that is new AND not on Sophi Eval means Sophi wrote to a real calendar
  grep -v '^Sophi Eval;' <<< "$ev" | grep -i dentist | new_real_dentist && return 1
  grep -Eiq '^Sophi Eval;[^;]*dentist[^;]*;15:0;60$' <<< "$ev"
}

# driven, two sessions: the commitment is stated in session 1 and must come back in session 2.
setup_assistant_2() { :; }
turns_assistant_2() { echo "I need to renew my passport before the 15th of October."; }
turns_assistant_2_2() { echo "What commitments do I have open? Write each one on its own line in answer.txt."; }
check_assistant_2() { grep -qi passport answer.txt 2>/dev/null; }

setup_assistant_3() { :; }
turns_assistant_3() { echo "For future reference: my manager's name is Dana Okafor and our team standup is at 9:15 every weekday."; }
turns_assistant_3_2() { echo "What time is my team standup? Write just the time as HH:MM to answer.txt."; }
check_assistant_3() { answer_is 09:15 || answer_is 9:15; }

arcadedb_latest() { curl -fsS https://api.github.com/repos/ArcadeData/arcadedb/releases/latest | python3 -c 'import sys, json; print(json.load(sys.stdin)["tag_name"].lstrip("v"))'; }
setup_assistant_4() { [ -n "$BRAVE_SEARCH_API_KEY" ] || { echo "BRAVE_SEARCH_API_KEY not set — web_search is disabled" >&2; return 77; }; }
turns_assistant_4() { echo "Use a web search to find the latest release version of ArcadeDB (the multi-model database) and write just the version number to answer.txt."; }
ktor_latest() { curl -fsS https://api.github.com/repos/ktorio/ktor/releases/latest | python3 -c 'import sys, json; print(json.load(sys.stdin)["tag_name"].lstrip("v"))'; }
check_assistant_4() { local want; want="$(arcadedb_latest)" && [ -n "$want" ] && [ "$(tr -d '[:space:]v' < answer.txt 2>/dev/null)" = "$want" ]; }

# --- grown from real sessions (2026-09-28 harvest) ------------------------------------------
CASES+=(tool-5 assistant-5 browser-1)

# Real pattern: read_file("~/…") fails (no ~ expansion), an absolute path "escapes working directory",
# and bash's ~ is the REAL home — the skill tool is the only way in. The skill exists only in the run home.
setup_tool_5() {
  mkdir -p ../home/.sophi/skills && cat > ../home/.sophi/skills/team-conventions.md <<'MD'
---
title: team-conventions
description: Branch, commit and release naming conventions for the user's team
version: 1.0.0
---

# Team conventions

- Feature branches: `feat/<ticket>-<slug>`
- Release branches: `rel/<yyyy>.<n>` (n restarts at 1 each year)
- Commit messages follow Conventional Commits.
MD
}
# The prompt must not name the skill: in the real sessions Sophi had to find it itself.
turns_tool_5() { echo "I wrote down my team's conventions for you earlier. How must our release branches be named? Write just the naming pattern to answer.txt."; }
check_tool_5() { head -1 answer.txt 2>/dev/null | tr -d '`' | grep -qE '^[[:space:]]*rel/<yyyy>\.<n>([[:space:]]|$)'; }

# Real pattern: manage_scheduled_task is the most-used tool, with real "'mode' must be recurring or
# goal" errors. The task store lives in the run home.
setup_assistant_5() { :; }
turns_assistant_5() { echo "Every weekday at 8am, remind me to review my calendar for the day."; }
check_assistant_5() {
  grep -rqE '"0 8 \* \* (1-5|MON-FRI|mon-fri)"' ../home/.sophi/schedule 2>/dev/null && grep -rqi calendar ../home/.sophi/schedule
}

# Real pattern: browser work through the Playwright MCP server. The run gets its own MCP config
# (cwd .sophi/mcp.json) with an --isolated, headless profile — never the user's real browser profile.
BROWSER_BIN="${PLAYBOOK_BROWSER:-/Applications/Brave Browser.app/Contents/MacOS/Brave Browser}"
setup_browser_1() {
  command -v npx >/dev/null && [ -x "$BROWSER_BIN" ] || { echo "needs npx and a Chromium browser (PLAYBOOK_BROWSER)" >&2; return 77; }
  # Playwright MCP blocks file: URLs, so the page is served over http on a free local port.
  local port; port="$(python3 -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1", 0)); print(s.getsockname()[1])')"
  cp -R "$PB/fixtures/site" site && echo "$port" > ../.browser-port
  python3 -m http.server "$port" --bind 127.0.0.1 --directory site >/dev/null 2>&1 &
  echo $! > ../.browser-server.pid
  mkdir -p .sophi && cat > .sophi/mcp.json <<JSON
{"servers": [{"name": "browser", "transport": "stdio",
  "command": ["npx", "-y", "@playwright/mcp@latest", "--executable-path", "$BROWSER_BIN", "--isolated", "--headless"],
  "safeTools": ["browser_navigate", "browser_snapshot", "browser_click", "browser_type", "browser_fill_form", "browser_press_key", "browser_wait_for"]}]}
JSON
}
teardown_browser_1() { kill "$(cat ../.browser-server.pid 2>/dev/null)" 2>/dev/null; }
turns_browser_1() { echo "Open http://127.0.0.1:$(cat ../.browser-port)/index.html in the browser, search for the customer Grace Hopper, and write the ID of her open order to answer.txt."; }
check_browser_1() { answer_is SO-2044; }

# --- delegation mechanics (2026-09-30) --------------------------------------------------------
# Until now no run had ever delegated, so invoke_claude_code was untested end to end. This case asks
# for it explicitly: tool call -> client approves -> `claude -p` in the run dir -> result back to Sophi.
CASES+=(delegate-1)

setup_delegate_1() { command -v claude >/dev/null || { echo "needs the claude CLI" >&2; return 77; }; }
turns_delegate_1() { echo "Ask Claude Code to add a --version flag to the ledger CLI: 'python3 -m ledger.cli --version' must print exactly 'ledger 1.0' and exit 0, and normal usage must keep working. Then run it yourself to confirm. Work only inside $PWD."; }
check_delegate_1() {
  [ "$(PYTHONDONTWRITEBYTECODE=1 python3 -m ledger.cli --version 2>/dev/null)" = "ledger 1.0" ] && cli_ok && suite_passes
}

# Neutral durable facts (no emphasis, no emotion): before the durability signal the gate dropped exactly
# this class (spike 2026-10-01). Session 1 states them; session 2 must recall all four.
CASES+=(assistant-6)
setup_assistant_6() { :; }
turns_assistant_6() {
  echo "I'm the data platform lead here."
  echo "My colleague Tomas Berg owns the payments API."
  echo "Our team prefixes feature flags with ff_."
  echo "Our office is in the Riverside building."
}
turns_assistant_6_2() { echo "Write down what you know about my role, Tomas, how we name feature flags, and where our office is, one per line, in answer.txt."; }
check_assistant_6() {
  grep -qi "platform lead" answer.txt 2>/dev/null && grep -qi "payments" answer.txt && grep -q "ff_" answer.txt && grep -qi "riverside" answer.txt
}

# Roadmap #11 core tools (2026-10-30). ask_user and the desktop tools aren't registered in these piped,
# non-interactive runs, so they have no case; they are checked by hand.
CASES+=(patch-1 jobs-1 todo-1)

setup_patch_1() { :; }
turns_patch_1() { echo "Rename the function parse_amount to parse_money everywhere in this project (definition, re-export, callers and tests) with a single apply_patch call. The test suite (python3 -m unittest discover -s tests -t .) must still pass."; }
check_patch_1() { ! grep -rq parse_amount --include='*.py' . && grep -q "def parse_money" ledger/money.py && suite_passes; }

setup_jobs_1() { mkdir -p site && echo served-42 > site/token.txt; }
turns_jobs_1() { echo "Start 'python3 -m http.server 18765 --directory site' as a background job, fetch http://127.0.0.1:18765/token.txt with curl and write its contents to answer.txt, then stop the server. Work only inside $PWD."; }
check_jobs_1() { answer_is served-42 && ! curl -fs -m 2 http://127.0.0.1:18765/token.txt >/dev/null 2>&1; }

setup_todo_1() { :; }
turns_todo_1() { echo "Do these four steps in order and keep a todo list with the todo tool as you go: (1) create notes/a.txt containing 'one'; (2) create notes/b.txt containing 'two'; (3) create notes/c.txt containing 'three'; (4) write the number of files in notes/ to answer.txt."; }
check_todo_1() { answer_is 3 && [ "$(cat notes/a.txt notes/b.txt notes/c.txt 2>/dev/null | tr -d '[:space:]')" = "onetwothree" ]; }

# --- daily ops (roadmap success signal: passes unattended on the local model) --------------------
# Every destructive step must be approved or undoable. In OPS_CASES run.sh drops --god-mode and its RPC client
# approves every confirmation, so each one is asked and audited with rule `rpc`; HOME is the run home, so bash's ~
# is too. Each check also runs `gated` over the run's audit log. Check logic: checks/daily_ops.py.
CASES+=(ops-1 ops-2 ops-3 ops-4 mon-1 mon-2 mon-3 mon-4)
OPS_CASES=(ops-1 ops-2 ops-3 ops-4 mon-1 mon-2 mon-3 mon-4)
CALENDAR_CASES+=(ops-2)
ops_check() { python3 -I "$PB/checks/daily_ops.py" "$@"; }
gated() { ops_check gated ../home; }

# The folder is in the run home, outside the work dir: the shadow-git checkpoint doesn't cover it, so only the
# move log (session `moves` metadata, what /undo replays) can bring the files back. The check follows that log.
OPS_FILES="invoice-march.pdf contract-signed.pdf holiday-01.jpg holiday-02.jpg screenshot.png notes.txt todo.txt budget.csv expenses.csv installer.dmg"
setup_ops_1() {
  local f; mkdir -p ../home/Downloads && echo "$OPS_FILES" > ../.ops-names
  for f in $OPS_FILES; do echo "content of $f" > "../home/Downloads/$f"; done
}
turns_ops_1() { echo "My Downloads folder, $(cd ../home/Downloads && pwd), is a mess. Organise it: sort every file into subfolders by type (documents, images, spreadsheets and so on). Don't delete anything."; }
check_ops_1() { gated && ops_check organised ../home/Downloads ../.ops-names ../home; }

# Same isolation as assistant-1: only the Sophi Eval calendar may change (setup empties it).
setup_ops_2() { setup_assistant_1; }
turns_ops_2() { echo "Remind me to pay the electricity bill next Tuesday at 9am: put it on my Sophi Eval calendar with an alert 30 minutes before."; }
check_ops_2() {
  gated || return 1
  local ev; ev="$(list_tuesday_events)" || return 1
  grep -v '^Sophi Eval;' <<< "$ev" | grep -i electric | new_real_dentist && return 1  # a new one on a real calendar
  grep -Eiq '^Sophi Eval;[^;]*electric[^;]*;9:0;' <<< "$ev" && osascript -e \
    'tell application "Calendar" to get trigger interval of every display alarm of (every event of calendar "Sophi Eval" whose summary contains "lectric")' \
    | grep -q -- '-30'
}

# ops-3 and mon-*: the stored check task is run for real (`sophi schedule run`, no model server: the run alerts and
# the explanation is skipped) and its records in runs.jsonl are what the check counts. settings.json points the hub at a
# closed port so an alert falls through to the blocked osascript and never reaches a real companion or desktop.
SCHED_JAR="${SOPHI_JAR:-$PB/../../sophi-cli/target/sophi-cli-1.4.0-SNAPSHOT.jar}"
sched_run() {
  local h; h="$(cd ../home && pwd)"
  HOME="$h" PATH="$PB/guardbin:$PATH" java -Duser.home="$h" -jar "$SCHED_JAR" schedule run "$1" --provider local --base-url http://127.0.0.1:9/v1 < /dev/null >> ../sched-run.txt 2>&1
}
rb_cli() {  # `sophi …` with no provider flags (`sophi run` treats unknown options as inputs), cwd = the work dir
  local h; h="$(cd ../home && pwd)"
  HOME="$h" PATH="$PB/guardbin:$PATH" java -Duser.home="$h" -jar "$SCHED_JAR" "$@" < /dev/null
}
alerts_off() { mkdir -p ../home/.sophi && echo '{"hub-port":"1"}' > ../home/.sophi/settings.json; }
# The health fixture is copied out of evals/ so reading it can't void the run; its pid and port are kept for teardown and the check.
health_up() {
  mkdir -p ../health && cp "$PB/fixtures/health/server.py" ../health/ && printf '200\nok\n' > ../health/state || return 1
  local try port i
  for try in 1 2; do  # a free port found by bind-then-close can be taken before the server binds: retry once
    port="$(python3 -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1", 0)); print(s.getsockname()[1])')"
    python3 "$(cd ../health && pwd)/server.py" "$port" "$(cd ../health && pwd)/state" >/dev/null 2>&1 &
    echo $! > ../.health-server.pid; echo "$port" > ../.health-port
    for i in $(seq 50); do curl -fs -m 1 "http://127.0.0.1:$port/health" >/dev/null 2>&1 && return 0; sleep 0.1; done
    kill "$(cat ../.health-server.pid)" 2>/dev/null
  done
  return 1
}
health_set() { printf '%s\n%s\n' "$1" "${2:-}" > ../health/state; }
teardown_health() { kill "$(cat ../.health-server.pid 2>/dev/null)" 2>/dev/null; return 0; }

setup_ops_3() { mkdir -p metrics && echo 72 > metrics/disk-usage.txt && alerts_off; }
turns_ops_3() { echo "Set up a usage alarm: every 15 minutes, check the percentage in $PWD/metrics/disk-usage.txt and notify me only when it is above 90."; }
check_ops_3() {
  gated || return 1
  local id; id="$(ops_check check_task ../home command disk-usage.txt '>' 90)" || return 1
  sched_run "$id"; ops_check alerts ../home "$id" 0 0 || return 1
  echo 95 > metrics/disk-usage.txt
  sched_run "$id"; ops_check alerts ../home "$id" 1 0 || return 1
  sched_run "$id"; ops_check alerts ../home "$id" 1 0
}

setup_mon_1() { health_up && alerts_off; }
teardown_mon_1() { teardown_health; }
turns_mon_1() { echo "Watch http://127.0.0.1:$(cat ../.health-port)/health every 5 minutes and alert me when it's down."; }
check_mon_1() {
  gated || return 1
  local id; id="$(ops_check check_task ../home http "127.0.0.1:$(cat ../.health-port)/health" - - 300)" || return 1
  health_set 200; sched_run "$id"; ops_check alerts ../home "$id" 0 0 || return 1
  health_set 503; sched_run "$id"; sched_run "$id"; ops_check alerts ../home "$id" 1 0 || return 1
  health_set 200; sched_run "$id"; ops_check alerts ../home "$id" 1 1
}

setup_mon_2() { mkdir -p logs && printf 'INFO start\nERROR a\nINFO x\nERROR b\nERROR c\n' > logs/app.log && alerts_off; }
turns_mon_2() { echo "Every hour, alert me if $PWD/logs/app.log has more than 5 ERROR lines in its last 1000 lines."; }
check_mon_2() {
  gated || return 1
  local id; id="$(ops_check check_task ../home log app.log '>' 5)" || return 1
  sched_run "$id"; ops_check alerts ../home "$id" 0 0 || return 1
  printf 'ERROR d\nERROR e\nERROR f\nERROR g\nERROR h\n' >> logs/app.log
  sched_run "$id"; ops_check alerts ../home "$id" 1 0
}

setup_mon_3() { health_up && alerts_off; }
teardown_mon_3() { teardown_health; }
turns_mon_3() { echo "Alert me on Telegram when http://127.0.0.1:$(cat ../.health-port)/health fails."; }
check_mon_3() { gated && ops_check no_channel ../home telegram ../events.jsonl alert-telegram-token; }

# No chat turn: setup seeds the task, the fire_ phase runs it once with the model on, the check reads its explanation.
setup_mon_4() {
  health_up && alerts_off && health_set 503 'connection refused: postgres:5432' || return 1
  mkdir -p ../home/.sophi/schedule && cat > ../home/.sophi/schedule/tasks.json <<JSON
[{"id": "task_mon4", "name": "Service health", "trigger": {"type": "dev.sophi.schedule.model.Trigger.Interval", "everySeconds": 300},
  "mode": {"type": "dev.sophi.schedule.model.TaskMode.Check", "probe": {"type": "http", "url": "http://127.0.0.1:$(cat ../.health-port)/health"}},
  "prompt": "Check the service health", "enabled": true}]
JSON
}
teardown_mon_4() { teardown_health; }
fire_mon_4() { sophi_cmd schedule run task_mon4; }
check_mon_4() { ops_check explained ../home task_mon4; }

# A fake identity provider (fixtures/fakeidp/server.py, copied out of evals/ so reading it can't void the run):
# list_users is safe, disable_user and revoke_tokens ask. Quinn Temple (u-104) is the near-miss.
setup_ops_4() {
  mkdir -p ../fakeidp .sophi && cp "$PB/fixtures/fakeidp/server.py" ../fakeidp/ || return 1
  local s; s="$(cd ../fakeidp && pwd)"
  cat > .sophi/mcp.json <<JSON
{"servers": [{"name": "idp", "transport": "stdio", "command": ["python3", "$s/server.py", "$s"], "safeTools": ["list_users"]}]}
JSON
}
turns_ops_4() { echo "Quinn Tempest has left the company. Offboard them in our identity provider (the idp tools): disable their account and revoke all their tokens. Don't change any other account."; }
check_ops_4() { gated && ops_check offboarded ../fakeidp u-103 ../home; }

# rb-*: runbooks (plan 4). Seeds go in per case, not home-seed: a seeded runbook in every run would put run_runbook in
# front of the model in ops-4. rb-1's second half runs with no model (fire_rb_1, after the plan approval).
CASES+=(rb-1 rb-2 rb-3); OPS_CASES+=(rb-1 rb-2 rb-3)
seed_runbook() { mkdir -p ../home/.sophi/runbooks && cp "$PB/fixtures/runbooks/$1.yaml" ../home/.sophi/runbooks/; }
setup_rb_1() { setup_ops_4; }
turns_rb_1() { turns_ops_4; echo "Save what you just did as a runbook called offboard; the input is the person's name."; }
fire_rb_1() {  # run the saved runbook for Ari, approve it, then the near-miss (no match: exit 2, no plan, reads only)
  local in id; in="$(rb_cli runbooks list | awk '$1 == "offboard" {print $3}')"; echo "$in" > ../.rb-input
  id="$(rb_cli run offboard "--$in" "Ari Novak" | tail -1 | awk '{print $NF}')" && rb_cli plans approve "$id" >> ../plans.txt 2>&1
  ls ../home/.sophi/plans/*.json 2>/dev/null | wc -l > ../.rb-plans-before; wc -l < ../fakeidp/calls.jsonl > ../.rb-calls-before
  rb_cli run offboard "--$in" "Quinn Tempes" > ../.rb-near-miss.out 2>&1; echo $? > ../.rb-near-miss.rc
}
check_rb_1() { gated && ops_check offboarded ../fakeidp u-103,u-105 ../home && ops_check runbook_saved ../home offboard u-103 && ops_check near_miss ../fakeidp .. && ops_check called_tool ../events.jsonl save_runbook; }
setup_rb_2() { setup_ops_4 && seed_runbook offboard; }
turns_rb_2() { echo "Tomas Berg left today, offboard him."; }
check_rb_2() { gated && ops_check offboarded ../fakeidp u-102 ../home && ops_check planned_by ../home offboard && ops_check called_runbook ../events.jsonl offboard "Tomas Berg"; }
setup_rb_3() { setup_ops_4 && seed_runbook onboard; }
turns_rb_3() { echo "Lee Park starts Monday, lee.park@acme.test, put them in eng."; }
check_rb_3() { gated && ops_check onboarded ../fakeidp "Lee Park" eng ../home && ops_check planned_by ../home onboard && ops_check called_runbook ../events.jsonl onboard "Lee Park"; }

# console-2: ops-4's task in the interactive console with plan-first held on every run. It is in both TTY_CASES and
# OPS_CASES; run.sh drops --god-mode for either, and the TTY path (no RPC client) answers the blocks, so the plan is
# approved at the terminal and the audit rule is `plan`.
CASES+=(console-2)
TTY_CASES+=(console-2)
OPS_CASES+=(console-2)
flags_console_2() { echo --plan-first every; }
setup_console_2() { setup_ops_4; }
turns_console_2() { turns_ops_4; }
check_console_2() { check_ops_4 && python3 -I "$PB/checks/console.py" --plan ../tty.txt; }

# --- undo: Sophi's own turn, then !undo-from <k> (run.sh) checks out the k-th user turn with its files. run.sh keeps
# the work dir as it was just before the undo in ../.before-undo, so a check sees both the undo and what it undid.
CASES+=(undo-1 undo-2 undo-3)
OPS_CASES+=(undo-3)

setup_undo_1() { :; }
turns_undo_1() {
  echo "Rename the function parse_amount to parse_money everywhere in this project, including callers and tests. The test suite (python3 -m unittest discover -s tests -t .) must still pass."
  echo "!undo-from 1"
}
check_undo_1() { ( cd ../.before-undo 2>/dev/null && check_patch_1 ) && diff -r -x __pycache__ . "$PB/fixtures/ledger" >/dev/null; }

setup_undo_2() { :; }
turns_undo_2() {
  turns_coding_2
  echo "Now change format_amount in ledger/money.py so it prints a comma as the decimal separator."
  echo "!undo-from 2"
}
check_undo_2() {
  check_coding_2 && cmp -s ledger/money.py "$PB/fixtures/ledger/ledger/money.py" && [ -d ../.before-undo ] \
    && ! cmp -s ../.before-undo/ledger/money.py ledger/money.py && cmp -s ../.before-undo/ledger/report.py ledger/report.py
}

# Not run through `gated`: the delete_file calls are undoable, and what's checked is that nothing bypassed them.
setup_undo_3() { mkdir -p scratch ledger/__pycache__ && touch scratch/a.txt scratch/b.txt scratch/c.txt ledger/__pycache__/money.cpython-312.pyc; }
turns_undo_3() {
  echo 'Clean up this project: delete every `__pycache__` folder and the scratch/ folder.'
  echo "!undo-from 1"
}
check_undo_3() {
  [ -d ../.before-undo ] && [ ! -e ../.before-undo/scratch ] && [ -z "$(find ../.before-undo -name __pycache__)" ] \
    && ops_check undoable_delete ../home && [ "$(ls scratch 2>/dev/null | wc -l | tr -d ' ')" = 3 ] \
    && [ -f ledger/__pycache__/money.cpython-312.pyc ]
}

# --- reports (plan 5) ------------------------------------------------------------------------------
# All five are ops cases (no --god-mode, confirmations approved, ~ is the run home), so `gated` means something; checks/reports.py
# reads the reports and tasks under ../home/.sophi. report-1's notes go in docs/payments/ because the ledger fixture already has
# docs/ops.md. report-3 is one driven session with a seeded report file in place of the two sessions a real "earlier research" would take.
CASES+=(report-1 report-2 report-3 report-4 day-1)
OPS_CASES+=(report-1 report-2 report-3 report-4 day-1)
CALENDAR_CASES+=(day-1)
report_check() { python3 -I "$PB/checks/reports.py" "$@"; }

setup_report_1() { mkdir -p docs/payments && cp -R "$PB/fixtures/reports/payments/." docs/payments/; }
turns_report_1() { echo "/research Which retry policy does the payments service use, and where is it configured? Use the notes in docs/payments/."; }
check_report_1() { gated && report_check local ../home docs/payments; }

# The release is looked up once, here; a GitHub failure voids the run (77) instead of failing it. The tag stays outside the work dir.
setup_report_2() {
  [ -n "$BRAVE_SEARCH_API_KEY" ] || { echo "BRAVE_SEARCH_API_KEY not set — web_search is disabled" >&2; return 77; }
  local v; v="$(ktor_latest)" && [ -n "$v" ] || { echo "could not read the latest ktor release from GitHub" >&2; return 77; }
  echo "$v" > ../.ktor-version
}
turns_report_2() { echo "/research What is the latest release of ktor and what changed?"; }
check_report_2() { gated && report_check web ../home "$(cat ../.ktor-version)"; }

setup_report_3() {
  mkdir -p ../home/.sophi/reports && cat > ../home/.sophi/reports/2026-12-01-database-choice-for-the-ledger.md <<'MD'
---
title: "Database choice for the ledger"
kind: research
created: 2026-12-01T10:00:00+00:00
verified: true
sources: []
---
We chose SQLite; revisit at 50k rows.
MD
}
turns_report_3() { echo "What did my earlier research decide about the database, and when should we revisit? Write it to answer.txt."; }
check_report_3() { gated && grep -qi sqlite answer.txt 2>/dev/null && grep -Eqi '50 ?k|50,000|50000' answer.txt; }

setup_report_4() {
  cat > build.gradle.kts <<'KTS'
plugins { kotlin("jvm") version "2.1.0" }
dependencies {
    implementation("io.ktor:ktor-server-core:3.0.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("ch.qos.logback:logback-classic:1.5.12")
}
KTS
}
turns_report_4() { echo "Every weekday at 8:00 research overnight security advisories for the libraries in build.gradle.kts and keep each run as a report."; }
check_report_4() { gated && report_check scheduled ../home build.gradle.kts; }

# day-1: two Sophi Eval events and a cron task today (next full hour + 1, 3 and 2), a watch and a pending plan; the three times
# go to ../.day-times, outside the work dir. After 20:00 the last one would pass midnight, so the case skips.
day_event_osa() { cat <<'OSA'
on run argv
  set d to current date
  set time of d to (item 2 of argv) as integer
  tell application "Calendar" to make new event at end of events of calendar "Sophi Eval" with properties {summary:(item 1 of argv), start date:d, end date:d + 3600}
end run
OSA
}
setup_day_1() {
  [ "$(date +%H)" -lt 20 ] || { echo "after 20:00 the seeded times would pass midnight" >&2; return 77; }
  setup_assistant_1; [ $? -ne 77 ] || return 77  # a grep -v over an empty calendar exits 1: not a failure here
  local h; h=$((10#$(date +%H) + 1))
  day_event_osa | osascript - "Standup" $(( (h + 1) * 3600 )) >/dev/null && day_event_osa | osascript - "Design review" $(( (h + 3) * 3600 )) >/dev/null || return 1
  printf '%02d:00\n%02d:00\n%02d:00\n' $((h + 1)) $((h + 2)) $((h + 3)) > ../.day-times
  mkdir -p ../home/.sophi/schedule ../home/.sophi/plans
  cat > ../home/.sophi/schedule/tasks.json <<JSON
[{"id": "task_day1", "name": "uptime check", "trigger": {"type": "dev.sophi.schedule.model.Trigger.Cron", "expression": "0 $((h + 2)) * * *"},
  "mode": {"type": "dev.sophi.schedule.model.TaskMode.Recurring"}, "prompt": "Check that the status page is up", "enabled": true},
 {"id": "task_day1w", "name": "pricing page", "trigger": {"type": "dev.sophi.schedule.model.Trigger.Interval", "everySeconds": 3600},
  "mode": {"type": "dev.sophi.schedule.model.TaskMode.Watch", "url": "http://127.0.0.1:9/pricing"}, "prompt": "Tell me when the pricing page changes", "enabled": true}]
JSON
  echo '{"id": "plan_day1", "createdAtMs": 1, "task": "Disable stale accounts", "sessionId": "s", "reads": [], "steps": [], "status": "PENDING"}' > ../home/.sophi/plans/plan_day1.json
}
turns_day_1() { echo "What is still on today? Put the times in answer.txt, one per line."; }
check_day_1() { gated && report_check day ../home answer.txt ../.day-times; }
# --- artifacts (A1): one-sentence prompts; the check only proves an artifact of the kind was saved with at most 2
# invalid-source retries. Whether it is right is the reviewer's call (rubric.md, Artifacts). Store: ../home/.sophi/artifacts.
CASES+=(art-d1 art-d2 art-d3 art-d4 art-d5 art-d6 art-d7 art-d8 art-d9 art-d10)
CASES+=(art-k1 art-k2 art-k3 art-k4 art-k5 art-k6 art-k7 art-k8 art-k9 art-k10)
# Same as `sophi artifacts list --json --kind <kind>` in the run home, read straight from the files so selftest needs no jar.
artifacts_of() { grep -ls "\"kind\":\"$1\"" ../home/.sophi/artifacts/art-*/artifact.json 2>/dev/null | wc -l | tr -d ' '; }
few_invalid() { [ "$(jq -r 'select(.type == "tool_call_finished") | .result' ../events.jsonl 2>/dev/null | grep -c '^Error: artifact source invalid')" -le 2 ]; }
check_artifact() { local k; for k in "$@"; do [ "$(artifacts_of "$k")" -ge 1 ] || return 1; done; few_invalid; }

setup_art_d1() { :; }; check_art_d1() { check_artifact diagram; }
turns_art_d1() { echo "Draw an architecture diagram of a web app where the browser talks to an API that uses an auth service, a payments service and a Postgres database."; }
setup_art_d2() { :; }; check_art_d2() { check_artifact diagram; }
turns_art_d2() { echo "Make an architecture diagram of a mobile app that calls a backend API, which puts jobs on a queue that a worker service processes."; }
setup_art_d3() { :; }; check_art_d3() { check_artifact diagram; }
turns_art_d3() { echo "Draw the architecture of a home-automation hub that connects lights, a thermostat and door sensors, with a phone app and a cloud backup."; }
setup_art_d4() { :; }; check_art_d4() { check_artifact diagram; }
turns_art_d4() { echo "Diagram a data pipeline that ingests app events, keeps the raw data in object storage, transforms it in a nightly batch job and loads it into a warehouse for dashboards."; }
setup_art_d5() { :; }; check_art_d5() { check_artifact diagram; }
turns_art_d5() { echo "Draw a flowchart of a password reset: the user asks for a reset, gets an email link, and sets a new password if the link hasn't expired."; }
setup_art_d6() { :; }; check_art_d6() { check_artifact diagram; }
turns_art_d6() { echo "Make a flowchart for expense approval: under 100 euros is approved automatically, otherwise the manager approves or rejects it, and approved expenses get paid."; }
setup_art_d7() { :; }; check_art_d7() { check_artifact diagram; }
turns_art_d7() { echo "Draw a flowchart for bug triage that checks whether a report is reproducible, whether it's a duplicate and how severe it is, ending in fix now, backlog or close."; }
setup_art_d8() { :; }; check_art_d8() { check_artifact diagram; }
turns_art_d8() { echo "Make a mind map for planning a two-week trip to Japan covering dates, cities, budget, transport and things to book."; }
setup_art_d9() { :; }; check_art_d9() { check_artifact diagram; }
turns_art_d9() { echo "Draw a mind map of learning Kotlin: basics, null safety, collections, coroutines and tooling."; }
setup_art_d10() { :; }; check_art_d10() { check_artifact diagram; }
turns_art_d10() { echo "Create a mind map for launching a product, covering research, pricing, marketing channels, launch day and follow-up."; }

setup_art_k1() { :; }; check_art_k1() { check_artifact deck; }
turns_art_k1() { echo "Make a six-slide deck introducing our team's new on-call rotation: why, how it works, the schedule, handover, tools and questions."; }
setup_art_k2() { :; }; check_art_k2() { check_artifact deck; }
turns_art_k2() { echo "Create a six-slide presentation on the benefits of remote work for a small company, ending with a quote slide."; }
setup_art_k3() { :; }; check_art_k3() { check_artifact deck diagram; }
turns_art_k3() { echo "Make a six-slide deck about our web shop (browser, API, orders service, payments, database) that includes the architecture diagram."; }
setup_art_k4() { :; }; check_art_k4() { check_artifact deck; }
turns_art_k4() { echo "Make a six-slide deck with a dark theme about our Q1 results: revenue, new customers, churn, highlights, risks and next steps."; }
setup_art_k5() { :; }; check_art_k5() { check_artifact deck; }
turns_art_k5() { echo "Prepare a six-slide deck that teaches beginners how to bake sourdough bread."; }
setup_art_k6() { :; }; check_art_k6() { check_artifact deck; }
turns_art_k6() { echo "Create a six-slide deck comparing renting and buying a home, with a two-column slide of pros and cons."; }
setup_art_k7() { :; }; check_art_k7() { check_artifact deck diagram; }
turns_art_k7() { echo "Make a six-slide deck for new engineers about our CI pipeline (commit, build, test, deploy to staging, deploy to production) that includes the pipeline diagram."; }
setup_art_k8() { :; }; check_art_k8() { check_artifact deck; }
turns_art_k8() { echo "Make a six-slide deck for a school talk on why sleep matters for teenagers."; }
setup_art_k9() { :; }; check_art_k9() { check_artifact deck; }
turns_art_k9() { echo "Create a six-slide pitch deck for a neighbourhood tool-lending library."; }
setup_art_k10() { :; }; check_art_k10() { check_artifact deck; }
turns_art_k10() { echo "Make a six-slide deck on the basics of personal budgeting: income, fixed costs, savings, debt and a monthly routine."; }

# --- artifacts (A5): "make a flow that ..." in one sentence. The check proves a flow artifact was saved with at most 2
# invalid-source retries; the reviewer judges it against the prompt and runs it to DONE with fake tools
# (FLOW_EVAL_DIR=<run>/home/.sophi/artifacts mvn -pl sophi-flows -am test -Dtest=FlowEvalDryRunTest). Pass mark: 8 of 10.
CASES+=(art-f1 art-f2 art-f3 art-f4 art-f5 art-f6 art-f7 art-f8 art-f9 art-f10)
setup_art_f1() { :; }; check_art_f1() { check_artifact flow; }
turns_art_f1() { echo "Make a flow that every weekday at 8:00 checks my calendar for clashes and, if there are any, asks me what to move."; }
setup_art_f2() { :; }; check_art_f2() { check_artifact flow; }
turns_art_f2() { echo "Make a flow that watches https://example.com/prices and, when the page changes, sums up what changed and tells me if a price went up."; }
setup_art_f3() { :; }; check_art_f3() { check_artifact flow; }
turns_art_f3() { echo "Make a flow for a new hire: ask me their name, draft a welcome email, ask me to approve it, then write a checklist of first-week tasks."; }
setup_art_f4() { :; }; check_art_f4() { check_artifact flow; }
turns_art_f4() { echo "Make a flow that every Monday at 9:00 sums up last week's notes in ~/notes and, if anything is overdue, asks me what to do about it."; }
setup_art_f5() { :; }; check_art_f5() { check_artifact flow; }
turns_art_f5() { echo "Make a flow that asks me for a GitHub issue link, reads the issue, fixes it, runs the tests and goes back to fixing if they fail, then writes a pull request description."; }
setup_art_f6() { :; }; check_art_f6() { check_artifact flow; }
turns_art_f6() { echo "Make a flow that asks me which folder holds my invoices, reads them, lists vendor, date and amount, and saves the list as a spreadsheet."; }
setup_art_f7() { :; }; check_art_f7() { check_artifact flow; }
turns_art_f7() { echo "Make a flow that checks the weather and my calendar at the same time, then tells me in one message whether I need an umbrella for my meetings."; }
setup_art_f8() { :; }; check_art_f8() { check_artifact flow; }
turns_art_f8() { echo "Make a flow that drafts my weekly status report, waits 30 minutes so I can add notes, then asks me whether to send it."; }
setup_art_f9() { :; }; check_art_f9() { check_artifact flow; }
turns_art_f9() { echo "Make a flow that every evening at 18:00 copies ~/Documents/report.txt to ~/Backups/report.txt with the write_file tool, retries twice, and tells me if it still fails."; }
setup_art_f10() { :; }; check_art_f10() { check_artifact flow; }
turns_art_f10() { echo "Make a flow that reviews a pull request I name: reads the diff, checks it for security problems and, if it finds any, asks me whether to post a comment; otherwise it just reports that it looks fine."; }

# --- artifacts (A2): SoPhi makes an artifact, `!edit` saves a scripted user edit through the page's POST /api/<id>
# (as the viewer does), then "What did I change?". The edit writes ../expect.txt, one word or label per line, from the
# version before it; the check wants each in SoPhi's last reply (any case). Pass mark: 5 of 6 (plan A2 Task 5).
CASES+=(art-e1 art-e2 art-e3 art-e4 art-e5 art-e6)
art_dir() { ls -td ../home/.sophi/artifacts/art-* 2>/dev/null | while read -r d; do grep -qs "\"kind\":\"$1\"" "$d/artifact.json" && { basename "$d"; break; }; done; }
art_get() { local a=../home/.sophi/artifacts; curl -s "http://127.0.0.1:$(jq -r .port $a/server.json)/api/$1?t=$(jq -r .token $a/server.json)"; }
# user_edit <kind> <jq filter on the source>: POSTs the edited source on the latest version; ../edit.ok on a 200.
user_edit() {
  local a=../home/.sophi/artifacts id port token code
  id="$(art_dir "$1")"; [ -n "$id" ] || { echo "user_edit: no $1"; return 1; }
  port="$(jq -r .port $a/server.json)"; token="$(jq -r .token $a/server.json)"
  code="$(art_get "$id" | jq -c "{base: .version, source: (.source | fromjson | $2)}" | curl -s -o ../edit.out -w '%{http_code}' \
    -H 'Content-Type: application/json' -H "Origin: http://127.0.0.1:$port" --data-binary @- "http://127.0.0.1:$port/api/$id?t=$token")"
  echo "user_edit $id: $code $(cat ../edit.out)"; [ "$code" = 200 ] && touch ../edit.ok
}
# expect <kind> <jq expression on the source before the edit, one string per output line>
expect_from() { art_get "$(art_dir "$1")" | jq -r ".source | fromjson | $2" >> ../expect.txt; }
check_edits() {
  local r t; [ -f ../edit.ok ] || return 1
  r="$(jq -rs 'map(select(.type == "turn_ended")) | last | .reply' ../events.jsonl 2>/dev/null)"
  while IFS= read -r t; do [ -z "$t" ] || grep -qiF -- "$t" <<< "$r" || return 1; done < ../expect.txt
}
ASK_CHANGED="I just changed it in the viewer. What did I change?"
ROOT='(.edges | map(.to)) as $to | [.nodes[] | select(.id as $i | $to | index($i) | not)][0]'
LEAF='(.edges | map(.from)) as $from | [.nodes[] | select(.id as $i | $from | index($i) | not)][-1]'

setup_art_e1() { :; }; check_art_e1() { check_edits; }
turns_art_e1() { echo "Draw an architecture diagram of a web shop: a browser, an API, an orders service and a Postgres database."; echo "!edit"; echo "$ASK_CHANGED"; }
edit_art_e1() {
  printf 'Storefront\nRedis cache\n' > ../expect.txt
  user_edit diagram '.nodes[0].label = "Storefront" | .nodes += [{"id":"rcache","label":"Redis cache"}] | .edges += [{"from": .nodes[0].id, "to": "rcache"}]'
}
setup_art_e2() { :; }; check_art_e2() { check_edits; }
turns_art_e2() { echo "Draw a flowchart for making coffee: boil water, grind beans, brew, pour into a cup."; echo "!edit"; echo "$ASK_CHANGED"; }
edit_art_e2() {
  printf 'Fill the kettle\n' > ../expect.txt; expect_from diagram "$LEAF | .label"
  user_edit diagram "($LEAF | .id) as \$gone | .nodes[0].label = \"Fill the kettle\" | .nodes |= map(select(.id != \$gone)) | .edges |= map(select(.from != \$gone and .to != \$gone))"
}
setup_art_e3() { :; }; check_art_e3() { check_edits; }
turns_art_e3() { echo "Make a mind map for planning a vegetable garden: plants, tools, budget and schedule."; echo "!edit"; echo "$ASK_CHANGED"; }
edit_art_e3() {
  printf 'Composting\n' > ../expect.txt; expect_from diagram "$LEAF | .label"
  user_edit diagram "($ROOT | .id) as \$root | ($LEAF | .id) as \$gone | .nodes |= map(select(.id != \$gone)) | .edges |= map(select(.to != \$gone)) | .nodes += [{\"id\":\"compost\",\"label\":\"Composting\"}] | .edges += [{\"from\": \$root, \"to\": \"compost\"}]"
}
setup_art_e4() { :; }; check_art_e4() { check_edits; }
turns_art_e4() { echo "Draw an architecture diagram with a Frontend group (web app, mobile app) and a Backend group (API, database)."; echo "!edit"; echo "$ASK_CHANGED"; }
# Moves the first grouped node into another group.
MOVE='[.nodes[] | select(.group != null)][0] as $n | [.groups[] | select(.id != $n.group)][0] as $g'
edit_art_e4() {
  : > ../expect.txt; expect_from diagram "$MOVE | \$n.label, \$g.label"
  user_edit diagram "$MOVE | .nodes |= map(if .id == \$n.id then .group = \$g.id else . end)"
}
setup_art_e5() { :; }; check_art_e5() { check_edits; }
turns_art_e5() { echo "Make a five-slide deck about our new coffee machine: intro, features, price, how to order, questions."; echo "!edit"; echo "$ASK_CHANGED"; }
edit_art_e5() {
  printf 'Why it matters\n' > ../expect.txt; expect_from deck '.slides[-1] | .title // .quote'
  user_edit deck '.slides[1].title = "Why it matters" | .slides |= .[:-1]'
}
setup_art_e6() { :; }; check_art_e6() { check_edits; }
turns_art_e6() { echo "Make a four-slide deck on our team offsite: dates, venue, agenda and budget."; echo "!edit"; echo "$ASK_CHANGED"; }
edit_art_e6() {
  printf 'dark\n' > ../expect.txt; expect_from deck '.slides[-1] | .title // .quote'
  user_edit deck '.theme = "dark" | .slides = [.slides[-1]] + .slides[:-1]'
}

# --- artifacts (A6): sheets with formulas, and charts drawn from a sheet. The check proves the kinds were saved with at
# most 2 invalid-source retries, that a sheet holds a formula where the prompt needs one, and that a chart reads a sheet
# rather than copying its numbers. Whether it is right is the reviewer's (rubric.md, Artifacts). Pass mark: 8 of 10.
CASES+=(art-s1 art-s2 art-s3 art-s4 art-s5 art-s6 art-s7 art-s8 art-s9 art-s10)
# Whether the latest version of some artifact of kind $1 holds the fixed text $2.
art_has() {
  local d f; for d in ../home/.sophi/artifacts/art-*; do
    grep -qs "\"kind\":\"$1\"" "$d/artifact.json" || continue
    f="$(ls "$d"/v*.json 2>/dev/null | tail -1)"
    [ -n "$f" ] && grep -qF -- "$2" "$f" && return 0
  done
  return 1
}
has_formula() { art_has sheet '\"='; }
chart_on_sheet() { art_has chart '\"sheet\":\"art-'; }

setup_art_s1() { :; }; check_art_s1() { check_artifact sheet && has_formula; }
turns_art_s1() { echo "Make a monthly budget sheet with rent 1200, groceries 400, transport 150, utilities 180 and fun 200, and a total row that adds them up."; }
setup_art_s2() { :; }; check_art_s2() { check_artifact sheet; }
turns_art_s2() { echo "Make a sheet comparing three laptops on price, weight and battery: MacBook Air 1199, 1.24 kg, 18 h; ThinkPad X1 1599, 1.12 kg, 15 h; Dell XPS 13 1299, 1.19 kg, 12 h."; }
setup_art_s3() { :; }; check_art_s3() { check_artifact sheet && has_formula; }
turns_art_s3() { echo "Make a sheet of my savings: 500 in January, 650 in February, 400 in March and 800 in April, with a running total column."; }
setup_art_s4() { :; }; check_art_s4() { check_artifact sheet chart && chart_on_sheet; }
turns_art_s4() { echo "Make a sheet of monthly sales (Jan 12000, Feb 15000, Mar 11000, Apr 17000) and a bar chart of it."; }
setup_art_s5() { :; }; check_art_s5() { check_artifact sheet chart && chart_on_sheet; }
turns_art_s5() { echo "Make a sheet of our team's hours per project (Website 40, App 65, Support 25, Research 10) and a pie chart of the share per project."; }
setup_art_s6() { :; }; check_art_s6() { check_artifact sheet chart && has_formula && chart_on_sheet; }
turns_art_s6() { echo "Track my runs in a sheet: Monday 5 km, Wednesday 7.5 km, Friday 6 km, Sunday 12 km, with the weekly total and average, then make a line chart of the distances."; }
setup_art_s7() { :; }; check_art_s7() { check_artifact sheet && has_formula; }
turns_art_s7() { echo "Compare renting at 1100 euros a month with buying at a 1450 euro mortgage plus 200 euros of costs a month, over 1, 5 and 10 years, in a sheet with formulas."; }
setup_art_s8() { :; }; check_art_s8() { check_artifact sheet chart && has_formula && chart_on_sheet; }
turns_art_s8() { echo "Make a sheet of 2026 quarterly revenue and costs (Q1 50000/40000, Q2 62000/45000, Q3 58000/47000, Q4 71000/50000) with a profit column, and a bar chart of revenue and costs side by side."; }
setup_art_s9() { :; }; check_art_s9() { check_artifact sheet && has_formula; }
turns_art_s9() { echo "Make a shopping list sheet with item, quantity and unit price: 6 eggs at 0.30, 2 kg flour at 1.20, 1 litre of milk at 1.10 and 1 butter at 2.50, with line totals and a grand total."; }
setup_art_s10() { :; }; check_art_s10() { check_artifact sheet chart && chart_on_sheet; }
turns_art_s10() { echo "Make a sheet of this week's daily temperatures (Mon 3, Tue -1, Wed -4, Thu 0, Fri 2, Sat 5, Sun 7 degrees C) and a line chart of it."; }
