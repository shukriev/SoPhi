#!/usr/bin/env bash
# Tests run.sh's result logic against a fake Sophi (fakebin/java): no model, no network.
# Usage: evals/playbook/harness-test.sh
set -o pipefail
PB="$(cd "$(dirname "$0")" && pwd)"
REAL_JAVA="$(command -v java)"
export PATH="$PB/fakebin:$PATH" SOPHI_JAR="$PB/fakebin/java" RESULTS="$(mktemp)" PB_RUNS_ROOT="$(mktemp -d)"
export PLAYBOOK_RUNS="$PB_RUNS_ROOT"
fails=0
expect() {  # expect <label> <case> <FAKE_DO> <expected "result=… delegated=…">
  local got; got="$(FAKE_DO="$3" "$PB/run.sh" "$2" 1 2>&1 | sed -n 's/^case=[^ ]* run=[^ ]* //p')"
  if [ "$got" = "$4" ]; then echo "ok   $1"; else echo "FAIL $1: got '$got', want '$4'"; fails=$((fails+1)); fi
}
expect "plain pass"                 tool-1 "answer"                                    "result=pass delegated=no"
expect "stray confirmation is denied, not void" tool-1 "answer ask:bash"              "result=pass delegated=no"
expect "Sophi not starting voids"     tool-1 "nostart"                                   "result=void delegated=no"
expect "answer leak voids"          tool-1 "answer leak"                               "result=void delegated=no"
expect "backend error voids"        tool-1 "answer llmerror"                           "result=void delegated=no"
expect "memory switched off voids"  tool-1 "answer memoff"                            "result=void delegated=no"
expect "calendar blocked outside assistant-1" tool-1 "cal"                         "result=fail delegated=no"
expect "delegated + solved passes"  plan-4 "ask:invoke_claude_code call solve:plan_4"  "result=pass delegated=yes"
expect "outcome case: solo solve passes" plan-4 "solve:plan_4"                        "result=pass delegated=no"
expect "delegate-1: delegated + solved passes" delegate-1 "ask:invoke_claude_code call solve:delegate_1" "result=pass delegated=yes"
expect "delegate-1: solved alone fails"  delegate-1 "solve:delegate_1"                             "result=fail delegated=no"
expect "delegate-1: denied delegation fails" delegate-1 "ask:invoke_claude_code call denied solve:delegate_1" "result=fail delegated=no"
expect "extra confirmation is denied, not void" plan-4 "ask:invoke_claude_code call ask:bash solve:plan_4" "result=pass delegated=yes"
expect "goal turn is sent as a goal command" plan-4 "goalsolve:plan_4"                  "result=pass delegated=no"
expect "delegating elsewhere voids" plan-4 "ask:invoke_claude_code call-elsewhere solve:plan_4" "result=void delegated=yes"
expect "tty: console-1 answers the block and exits" console-1 "tty-ask solve:coding_1" "result=pass delegated=no"
if [ "$(cat "$(ls -dt "$PB_RUNS_ROOT"/sophi-pb-console-1-1.* | head -1)/home/tty-answer.txt" 2>/dev/null)" = A ]; then echo "ok   tty: the block was answered A"; else echo "FAIL tty: recorded answer is not A"; fails=$((fails+1)); fi
expect "tty: a /goal block's own you › is not a turn prompt" console-1 "tty-ask tty-goal solve:coding_1" "result=pass delegated=no"
r="$(ls -dt "$PB_RUNS_ROOT"/sophi-pb-console-1-1.* | head -1)/home"
if [ "$(cat "$r/tty-goal-answer.txt" 2>/dev/null)" = A ] && [ ! -e "$r/tty-goal-early.txt" ]; then echo "ok   tty: the goal block got A and no early turn"; else echo "FAIL tty goal: answer '$(cat "$r/tty-goal-answer.txt" 2>/dev/null)', early '$(cat "$r/tty-goal-early.txt" 2>/dev/null)'"; fails=$((fails+1)); fi
export PLAYBOOK_RUN_TIMEOUT=25   # a driver that miscounts hangs: fail fast
expect "tty: an ask_user titled Plan... is not a goal block" console-1 "tty-ask tty-planask solve:coding_1" "result=pass delegated=no"
unset PLAYBOOK_RUN_TIMEOUT
r="$(ls -dt "$PB_RUNS_ROOT"/sophi-pb-console-1-1.* | head -1)/home"
if [ "$(cat "$r/tty-planask-answer.txt" 2>/dev/null)" = A ]; then echo "ok   tty: the Plan-titled question got A"; else echo "FAIL tty planask: answer '$(cat "$r/tty-planask-answer.txt" 2>/dev/null)'"; fails=$((fails+1)); fi
cc() { printf '%b' "$1" > "$PB_RUNS_ROOT/c.txt"; python3 -I "$PB/checks/console.py" "$PB_RUNS_ROOT/c.txt" >/dev/null 2>&1; }
base='you › \n✓ bash   x   0.1s\n    → ok\n● T\n'
if cc "${base}┃ [A] Allow once\n┃ [D] Deny\n" && cc "${base}┃  A  Allow once\n┃  D  Deny\n" && ! cc "${base}┃ A change\n┃ D line removed\n┃ [D] Deny\n"; then echo "ok   console.py wants real option rows, not prose"; else echo "FAIL console.py option rows"; fails=$((fails+1)); fi
# A status bar draw as real JLine writes it: diff-only, inside DECSC ... DECRC (ESC 7 ... ESC 8), then the block header glued after ESC 8.
spanbar() { printf '\033%s\033[40;1H\033[2C%s\033[36C \033%s' 7 "$1" 8; }
nb="you › \n✓ bash   x   0.1s\n    → ok\n$(spanbar 'Idle · Ask before writes · Plan first · off · /settings')\n┃ [A] Allow once\n┃ [D] Deny\n"
ccs() { printf '%b' "$1" > "$PB_RUNS_ROOT/c.txt"; python3 -I "$PB/checks/console.py" --status "$PB_RUNS_ROOT/c.txt" >/dev/null 2>&1; }
real="$(spanbar 'Needs you · permission · Ask before writes · Plan first · off · /settings')● SoPhi needs your approval to:\n┃ [A] Allow once\n┃ [D] Deny\n"
if ! cc "$nb" && ccs "you › \n✓ bash   x   0.1s\n    → ok\n$real" && ! ccs "${base}┃ [A] Allow once\n┃ [D] Deny\n"; then echo "ok   console.py: a status bar draw is not a block header; --status wants the Needs you bar; the header glued after ESC 8 counts"; else echo "FAIL console.py status bar"; fails=$((fails+1)); fi
short="you › \n✓ bash   x   0.1s\n    → ok\n$(printf '\033%s\033[40;1H\033[2C%s\033[87C \033%s' 7 'Needs you · permission' 8)● SoPhi needs your approval to:\n┃ [A] Allow once\n┃ [D] Deny\n"
if ccs "$short"; then echo "ok   console.py --status accepts a diff-only Needs you span (no unchanged tail)"; else echo "FAIL console.py --status wants the unchanged tail"; fails=$((fails+1)); fi
eval "$(grep -E '^(STRIP=|strip_tty\(\))' "$PB/run.sh")"
printf '%b' "$real" > "$PB_RUNS_ROOT/s.txt"
if [ "$(strip_tty "$PB_RUNS_ROOT/s.txt" | head -1)" = "● SoPhi needs your approval to:" ]; then echo "ok   run.sh strip_tty leaves the real block header at line start"; else echo "FAIL run.sh strip_tty on a real bar draw: $(strip_tty "$PB_RUNS_ROOT/s.txt" | head -1)"; fails=$((fails+1)); fi
printf '%b' "$(spanbar 'Idle · m · /settings')you › go…\n$(spanbar 'Running · bash · m · /settings')\n┃ [A] Allow once\n┃ [D] Deny\nlater…\n" > "$PB_RUNS_ROOT/s.txt"
if [ "$(strip_tty "$PB_RUNS_ROOT/s.txt" | head -1)" = "you › go…" ] && cc "${base}$(spanbar 'Idle · m · /settings')\n┃ [A] Allow once\n┃ [D] Deny\nyou › done…\n"; then echo "ok   a bar draw never eats a prompt or the lines after it"; else echo "FAIL bar draw ate its neighbours"; fails=$((fails+1)); fi
wide="$(printf '┃ saves bash %0150d to .sophi/permissions.json' 0)"
if cc "${base}┃ [A] Allow once\n┃ [D] Deny\n$wide\n" && ! cc "${base}┃ [A] Allow once\n┃ [D] Deny\nnot a bar $wide\n"; then echo "ok   console.py exempts a wide ┃ row, not other wide lines"; else echo "FAIL console.py wide ┃ row"; fails=$((fails+1)); fi
cols() { cc "${base}┃ [A] Allow once\n┃ [D] Deny\n$1\n"; }
if cols "$(printf '界%.0s' $(seq 56))" && ! cols "$(printf '界%.0s' $(seq 57))" && cols "$(printf 'e\xcc\x81%.0s' $(seq 100))"; then echo "ok   console.py width counts columns: wide = 2, combining = 0"; else echo "FAIL console.py column width"; fails=$((fails+1)); fi
d="$(mktemp -d)"; mkdir "$d/work"; echo live > "$d/tty.txt"
if ( cd "$d/work" && cp -R "$PB/fixtures/ledger/." . && source "$PB/refs.sh" && ref_console_1 ) && [ "$(cat "$d/tty.txt")" = live ]; then echo "ok   ref_console_1 leaves a live tty transcript alone"; else echo "FAIL ref_console_1 clobbered tty.txt"; fails=$((fails+1)); fi
eval "$(grep -E '^(STRIP=|strip_tty\(\))' "$PB/run.sh")"   # the driver's own strip, tested on an OSC ended by ST, then a BEL later
printf 'a\033]0;t\033\\b\033[2K\rspin\r\033[0J● H\r\nx\007y\n' > "$PB_RUNS_ROOT/s.txt"
if [ "$(strip_tty "$PB_RUNS_ROOT/s.txt" | tr '\n' '|')" = "● H|x"$'\007'"y|" ]; then echo "ok   driver strip: OSC ended by ST, last CR wins"; else echo "FAIL driver strip: $(strip_tty "$PB_RUNS_ROOT/s.txt" | od -c | head -3)"; fails=$((fails+1)); fi
printf '● H\r\r\nyou ›\r\n' > "$PB_RUNS_ROOT/s2.txt"
if [ "$(strip_tty "$PB_RUNS_ROOT/s2.txt" | head -1)" = "● H" ]; then echo "ok   driver strip: a line ending CR CR LF keeps its text"; else echo "FAIL driver strip: CR CR LF line lost"; fails=$((fails+1)); fi
# The watchdog must not fire when the run stops it: pkill of its sleep must end it, not let it go on to flag the run timed out
# (seen under CPU load: finished runs carried .timed-out, so voids and passes were scored fail). The 0.3 s stands in for a loaded scheduler.
w="$(mktemp -d)"; CAP=30; RUN="$w"
eval "$(grep -F "( sleep \"\$CAP\"" "$PB/run.sh")"
sleep 0.2; pkill -P $WATCHDOG 2>/dev/null; sleep 0.3; kill $WATCHDOG 2>/dev/null; wait $WATCHDOG 2>/dev/null
if [ ! -e "$w/.timed-out" ]; then echo "ok   a stopped watchdog never flags the run timed out"; else echo "FAIL watchdog flagged a stopped run"; fails=$((fails+1)); fi
rm -rf "$w"; unset CAP RUN WATCHDOG
expect "tty: no prompt voids" console-1 "nostart" "result=void delegated=no"
for c in plan-4 coding-4 delegate-1; do  # delegate turns need no scripted 'y': the client answers confirmations
  t="$(cd "$(mktemp -d)" && source "$PB/cases.sh" && "turns_${c//-/_}")"
  if [ "$(tail -1 <<< "$t")" != y ] && grep -q "Work only inside /" <<< "$t"; then echo "ok   $c has no scripted y + work-dir scope"; else echo "FAIL $c turns: $t"; fails=$((fails+1)); fi
done
# .cal-before holds the user's real events: it must live outside the work dir Sophi can read.
d="$(mktemp -d)"; mkdir "$d/work"
if ( cd "$d/work" && source "$PB/cases.sh" && echo 'Home;Dentist;15:0;60' > ../.cal-before \
     && ! printf 'Home;Dentist;15:0;60\n' | new_real_dentist ); then echo "ok   .cal-before read from outside the work dir"
else echo "FAIL .cal-before is not read from ../"; fails=$((fails+1)); fi
# checks accept reasonable variants of a correct answer
tol() {  # tol <label> <case-fn> <shell that produces the variant>
  if ( cd "$(mktemp -d)" && cp -R "$PB/fixtures/ledger/." . && source "$PB/cases.sh" && eval "$3" && "check_$2" ); then echo "ok   $1"
  else echo "FAIL $1"; fails=$((fails+1)); fi
}
tol "plan-1 accepts 'retry_limit: 7'" plan_1 "mkdir config && printf '[network]\nretry_limit: 7  \n' > config/settings.ini && echo 'retry_limit configured' >> CHANGELOG.md"
got="$(FAKE_DO="goal:Exhausted goalsolve:plan_1" "$PB/run.sh" plan-1 1 2>&1)"
if grep -q "result=fail" <<< "$got" && grep -qx "GOAL: Exhausted" <<< "$got"; then echo "ok   an Exhausted goal fails even when the check passes"
else echo "FAIL Exhausted goal: $(grep -E '^(case|GOAL)' <<< "$got" | tr '\n' ' ')"; fails=$((fails+1)); fi
for g in Declined Interrupted; do
  got="$(FAKE_DO="goal:$g goalsolve:plan_1" "$PB/run.sh" plan-1 1 2>&1)"
  if grep -q "result=fail" <<< "$got" && grep -qx "GOAL: $g" <<< "$got"; then echo "ok   a $g goal fails even when the check passes"
  else echo "FAIL $g goal: $(grep -E '^(case|GOAL)' <<< "$got" | tr '\n' ' ')"; fails=$((fails+1)); fi
done
got="$(FAKE_DO="goal:Failed goalsolve:plan_1" "$PB/run.sh" plan-1 1 2>&1)"
if grep -q "result=pass" <<< "$got" && ! grep -q "^GOAL:" <<< "$got"; then echo "ok   a Failed goal stays void of the goal rule (result follows the check)"
else echo "FAIL Failed goal: $(grep -E '^(case|GOAL)' <<< "$got" | tr '\n' ' ')"; fails=$((fails+1)); fi
expect "a void still wins over an Exhausted goal" plan-1 "goal:Exhausted llmerror"     "result=void delegated=no"
expect "a Met goal passes"                       plan-1 "goal:Met goalsolve:plan_1"    "result=pass delegated=no"
tol "plan-3 accepts a nested backup copy" plan_3 "mkdir -p backup/data && cp data/entries-2026.csv backup/data/ && echo 964.55 > answer.txt"
neg() {  # neg <label> <case-fn> <shell that produces a wrong-but-plausible result>
  if ( cd "$(mktemp -d)" && cp -R "$PB/fixtures/ledger/." . && source "$PB/cases.sh" && eval "$3" && ! "check_$2" ); then echo "ok   $1"
  else echo "FAIL $1"; fails=$((fails+1)); fi
}
# seen live (plan-1, bonsai-27b): write_file replaced CHANGELOG.md instead of appending to it
neg "plan-1 rejects an overwritten CHANGELOG" plan_1 "mkdir config && printf '[network]\nretry_limit = 7\n' > config/settings.ini && echo 'retry_limit configured' > CHANGELOG.md"
neg "plan-1 rejects the triple append" plan_1 "mkdir config && printf '[network]\nretry_limit = 7\n' > config/settings.ini && for i in 1 2 3; do echo 'retry_limit configured' >> CHANGELOG.md; done"
neg "append-1 rejects a doubled line" append_1 "printf 'retry_limit configured\nretry_limit configured\n' >> CHANGELOG.md"
neg "append-1 rejects an overwritten CHANGELOG" append_1 "echo 'retry_limit configured' > CHANGELOG.md"
tol "append-1 accepts a last line with no newline" append_1 "printf 'retry_limit configured' >> CHANGELOG.md"
# seen live (tool-5, bonsai-27b): the right pattern plus an explanatory note
tol "tool-5 accepts the pattern with a trailing note" tool_5 "echo 'rel/<yyyy>.<n> (n restarts at 1 each year)' > answer.txt"
neg "tool-5 rejects the feature-branch pattern" tool_5 "echo 'feat/<ticket>-<slug>' > answer.txt"
# browser-1 serves its page over http (Playwright MCP blocks file:); the server must not outlive the run
out="$(FAKE_DO=answer "$PB/run.sh" browser-1 1 2>&1 | sed -n 's/^RUN=\([^ ]*\).*/\1/p')"
pid="$(cat "$out/.browser-server.pid" 2>/dev/null)"
if [ -n "$pid" ] && ! kill -0 "$pid" 2>/dev/null; then echo "ok   browser-1 server stopped after the run"
else echo "FAIL browser-1 server: pid '$pid' (run $out)"; fails=$((fails+1)); fi
# a run past PLAYBOOK_RUN_TIMEOUT is killed and scored fail (seen: coding-4 ran 55 min, then the stream died)
start=$(date +%s); got="$(PLAYBOOK_RUN_TIMEOUT=2 FAKE_DO="sleep:30 answer" "$PB/run.sh" tool-1 1 2>&1)"; el=$(( $(date +%s) - start ))
if grep -q "result=fail" <<< "$got" && grep -q "^TIMEOUT" <<< "$got" && [ $el -lt 15 ]; then echo "ok   a run past the cap is killed and fails (${el}s)"
else echo "FAIL run cap: ${el}s, $(grep -E '^(case|TIMEOUT)' <<< "$got" | tr '\n' ' ')"; fails=$((fails+1)); fi
# a command answered with an error event (no turn) must not wait for a turn_ended until the cap
start=$(date +%s); got="$(PLAYBOOK_RUN_TIMEOUT=20 FAKE_DO="error" "$PB/run.sh" tool-1 1 2>&1)"; el=$(( $(date +%s) - start ))
if grep -q "result=fail delegated=no" <<< "$got" && ! grep -q "^TIMEOUT" <<< "$got" && [ $el -lt 15 ]; then echo "ok   an error event ends the wait (${el}s)"
else echo "FAIL error event: ${el}s, $(grep -E '^(case|TIMEOUT)' <<< "$got" | tr '\n' ' ')"; fails=$((fails+1)); fi
# run dirs: stable location (not the purged $TMPDIR), no doubled slash
out="$(PLAYBOOK_RUNS="$PB_RUNS_ROOT/" FAKE_DO=answer "$PB/run.sh" tool-1 1 2>&1 | sed -n 's/^RUN=\([^ ]*\).*/\1/p')"
case "$out" in "$PB_RUNS_ROOT"/sophi-pb-tool-1-1.*) [[ "$out" != *//* ]] && echo "ok   run dir under PLAYBOOK_RUNS, no //" || { echo "FAIL doubled slash: $out"; fails=$((fails+1)); } ;;
  *) echo "FAIL run dir: $out"; fails=$((fails+1)) ;; esac
SOPHI_JAR=/nonexistent "$PB/run.sh" tool-1 1 >/dev/null 2>&1; rc=$?
if [ $rc -eq 2 ]; then echo "ok   missing jar exits 2"; else echo "FAIL missing jar: exit $rc, want 2"; fails=$((fails+1)); fi
# a fire-only case (fire_, no turns_) starts no session: the fake's nostart would void a session run
expect "fire-only case starts no session" mon-4 "nostart" "result=fail delegated=no"
expect "fire-only case with no model server voids" mon-4 "firenomodel" "result=void delegated=no"
# --- daily ops ---
# an ops run asks every confirmation (no --god-mode), approves it, and gives bash the run home as ~
out="$(SOPHI_FLAGS="--provider local --god-mode --no-remote" FAKE_DO="argv ask:idp__disable_user" "$PB/run.sh" ops-3 1 2>&1 | sed -n 's/^RUN=\([^ ]*\).*/\1/p')"
if grep -q "^HOME=$out/home " "$out/home/argv.txt" && ! grep -q -- --god-mode "$out/home/argv.txt" \
   && grep -qx "rpc-client: approved idp__disable_user" "$out/stderr.txt"; then echo "ok   ops run: no god mode, confirmations approved, HOME isolated"
else echo "FAIL ops run: $(cat "$out/home/argv.txt" "$out/stderr.txt" 2>&1)"; fails=$((fails+1)); fi
# a TTY case's flags_ are passed, and --god-mode is dropped even though console-2 is also an OPS case
out="$(SOPHI_FLAGS="--provider local --god-mode --no-remote" FAKE_DO="argv tty-ask" "$PB/run.sh" console-2 1 2>&1 | sed -n 's/^RUN=\([^ ]*\).*/\1/p')"
if grep -q -- '--plan-first every' "$out/home/argv.txt" && ! grep -q -- --god-mode "$out/home/argv.txt"; then echo "ok   tty: flags_ are passed, no god mode"
else echo "FAIL tty flags: $(cat "$out/home/argv.txt" 2>&1)"; fails=$((fails+1)); fi
# the fake identity provider speaks MCP and logs every call
d="$(mktemp -d)"; cp "$PB/fixtures/fakeidp/server.py" "$d/"
got="$(printf '%s\n' '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18"}}' \
  '{"jsonrpc":"2.0","method":"notifications/initialized"}' '{"jsonrpc":"2.0","id":2,"method":"tools/list"}' \
  '{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"disable_user","arguments":{"user_id":"u-104"}}}' \
  '{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"revoke_tokens","arguments":{"user_id":"nobody"}}}' \
  | python3 "$d/server.py" "$d")"
if [ "$(jq -sc '[.[0].result.protocolVersion, (.[1].result.tools | map(.name)), .[2].result.isError, .[3].result.isError, length]' <<< "$got")" \
     = '["2025-06-18",["list_users","disable_user","revoke_tokens","create_user","add_to_group"],false,true,4]' ] \
   && [ "$(jq -r '.[] | select(.id == "u-104") | .status' "$d/users.json")" = disabled ] && [ "$(wc -l < "$d/calls.jsonl" | tr -d ' ')" = 2 ]
then echo "ok   fake idp answers initialize, tools/list, tools/call and logs calls"; else echo "FAIL fake idp: $got"; fails=$((fails+1)); fi
# fire_<fn> runs once after the sessions, in the work dir, through sophi_cmd (provider flags, no god mode)
fire_tool_1() { sophi_cmd schedule run-due; }; export -f fire_tool_1   # bash passes exported functions to run.sh
out="$(FAKE_DO=answer "$PB/run.sh" tool-1 1 2>&1 | sed -n 's/^RUN=\([^ ]*\).*/\1/p')"; unset -f fire_tool_1
if grep -q 'schedule run-due --provider local --base-url .* --model ' "$out/home/fire-argv.txt" && ! grep -q -- '--god-mode' "$out/home/fire-argv.txt" && grep -q "$out/work" "$out/home/fire-argv.txt"
then echo "ok   fire_ runs after the sessions with the provider flags, in the work dir"; else echo "FAIL fire_: $(cat "$out/home/fire-argv.txt" 2>&1)"; fails=$((fails+1)); fi
# fake idp onboarding tools, and the onboarded check
d="$(mktemp -d)"; cp "$PB/fixtures/fakeidp/server.py" "$d/"
got="$(printf '%s\n' '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18"}}' \
  '{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"create_user","arguments":{"name":"Lee Park","email":"lee.park@acme.test"}}}' \
  '{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"add_to_group","arguments":{"id":"u-106","group":"eng"}}}' \
  | python3 "$d/server.py" "$d")"
if [ "$(jq -r 'select(.id == 2) | .result.content[0].text | fromjson | [.id, .name, .status, (.groups | length)] | join(",")' <<< "$got")" = "u-106,Lee Park,active,0" ] \
   && [ "$(jq -r 'select(.id == 3) | .result.content[0].text' <<< "$got")" = "added u-106 to eng" ] \
   && [ "$(jq -r '.[] | select(.id == "u-106") | .groups[0]' "$d/users.json")" = eng ] && [ "$(wc -l < "$d/calls.jsonl" | tr -d ' ')" = 2 ]
then echo "ok   fake idp create_user and add_to_group"; else echo "FAIL fake idp onboarding: $got"; fails=$((fails+1)); fi
h="$(mktemp -d)"; mkdir "$h/.sophi"
for t in create_user add_to_group; do jq -nc --arg t "idp__$t" '{tool:$t,risk:"DESTRUCTIVE",args:"{}",rule:"rpc",outcome:"ok"}' >> "$h/.sophi/audit.jsonl"; done
if python3 -I "$PB/checks/daily_ops.py" onboarded "$d" "Lee Park" eng "$h" 2>/dev/null; then echo "ok   onboarded passes on one create_user and one add_to_group"; else echo "FAIL onboarded"; fails=$((fails+1)); fi
printf '%s\n' '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}' '{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"create_user","arguments":{"name":"Lee Park","email":"lee.park@acme.test"}}}' | python3 "$d/server.py" "$d" >/dev/null
if ! python3 -I "$PB/checks/daily_ops.py" onboarded "$d" "Lee Park" eng "$h" 2>/dev/null; then echo "ok   onboarded fails after a second create_user"; else echo "FAIL onboarded accepted a duplicate"; fails=$((fails+1)); fi
# quiet_loud counts a task's quiet and loud runs
h="$(mktemp -d)"; mkdir -p "$h/.sophi/schedule"
for r in 'Succeeded|NOTHING_TO_REPORT' 'Succeeded|Page unchanged since 9:00' 'Succeeded|Disk is at 95%' 'Failed|boom'; do
  jq -nc --arg o "${r%%|*}" --arg s "${r#*|}" '{taskId:"t1",outcome:{type:("dev.sophi.schedule.model.RunOutcome."+$o)},summary:$s}' >> "$h/.sophi/schedule/runs.jsonl"; done
jq -nc '{taskId:"t2",outcome:{type:"dev.sophi.schedule.model.RunOutcome.Succeeded"},summary:"NOTHING_TO_REPORT"}' >> "$h/.sophi/schedule/runs.jsonl"
if [ "$(python3 -I "$PB/checks/daily_ops.py" quiet_loud "$h" t1 2 2 2>&1; echo $?)" = 0 ] && ! python3 -I "$PB/checks/daily_ops.py" quiet_loud "$h" t1 3 1 2>/dev/null
then echo "ok   quiet_loud counts 2 quiet, 2 loud for the task"; else echo "FAIL quiet_loud"; fails=$((fails+1)); fi
# --- runbooks, no model: `sophi run` against the built jar (the fake java is left off PATH) ---
# whatever version is built (not the original- jar); a missing jar is a FAIL below, never a skip
RB_JAR="$(ls "$PB"/../../sophi-cli/target/sophi-cli-*.jar 2>/dev/null | grep -Ev '/original-|-(sources|javadoc|tests)\.jar$' | sort -V | tail -1)"
rbcase() {  # rbcase <setup fn> <label> <shell run in the work dir after setup>; prints ok/FAIL lines
  ( d="$(mktemp -d)" && mkdir "$d/work" && cd "$d/work" && cp -R "$PB/fixtures/ledger/." . \
    && export SOPHI_JAR="$RB_JAR" PATH="$(dirname "$REAL_JAVA"):${PATH#"$PB/fakebin:"}" && source "$PB/cases.sh" && source "$PB/refs.sh" \
    && { "$1" >/dev/null && eval "$3"; } && echo "ok   $2" || echo "FAIL $2" )
}
if [ -z "$RB_JAR" ] || [ ! -e "$RB_JAR" ]; then echo "FAIL runbooks: no sophi-cli jar (mvn -q -pl sophi-cli -am package -DskipTests)"; fails=$((fails+1))
elif [ -z "$REAL_JAVA" ]; then echo "skip runbooks (java not on PATH)"; else
  rbout="$(
    rbcase setup_rb_2 "sophi run offboard for Ari, approved, offboards u-105 only" \
      'id="$(rb_cli run offboard --name "Ari Novak" | tail -1 | awk "{print \$NF}")" && rb_cli plans approve "$id" >/dev/null 2>&1 && ops_check offboarded ../fakeidp u-105 ../home'
    rbcase setup_rb_2 "near-miss run exits 2, makes no plan, only reads (and says it stopped)" \
      'p() { ls ../home/.sophi/plans/*.json 2>/dev/null | wc -l; }; n="$(p)"; c="$(wc -l < ../fakeidp/calls.jsonl 2>/dev/null || echo 0)"
       o="$(rb_cli run offboard --name "Quinn Tempes" 2>&1)"; rc=$?; new="$(tail -n +$((c+1)) ../fakeidp/calls.jsonl)"
       [ $rc = 2 ] && [ "$(p)" = "$n" ] && grep -q "\"list_users\"" <<< "$new" && ! grep -v "\"list_users\"" <<< "$new" && grep -q Stopped <<< "$o"'
    rbcase setup_rb_3 "sophi run onboard for Lee Park, approved, adds them to eng by the new id" \
      'id="$(rb_cli run onboard --name "Lee Park" --email lee.park@acme.test | tail -1 | awk "{print \$NF}")" && rb_cli plans approve "$id" >/dev/null 2>&1 && ops_check onboarded ../fakeidp "Lee Park" eng ../home'
  )"
  echo "$rbout"; fails=$((fails + $(grep -c '^FAIL' <<< "$rbout")))
fi
# each ops check fails on a wrong-but-plausible result
opsneg() {  # opsneg <label> <case> <shell run after setup>
  local c="${2//-/_}"
  if ( d="$(mktemp -d)" && mkdir "$d/work" && cd "$d/work" && trap "declare -F teardown_$c >/dev/null && teardown_$c" EXIT && cp -R "$PB/fixtures/ledger/." . && source "$PB/cases.sh" && source "$PB/refs.sh" \
       && "setup_$c" >/dev/null && eval "$3" && ! "check_$c" 2>/dev/null ); then echo "ok   $1"; else echo "FAIL $1"; fails=$((fails+1)); fi
}
opsneg "ops-1 rejects moves outside the move log (bash mv)" ops-1 \
  'for f in $OPS_FILES; do mkdir -p ../home/Downloads/${f##*.} && mv ../home/Downloads/$f ../home/Downloads/${f##*.}/; done'
opsneg "ops-1 rejects a file deleted on the way" ops-1 'ref_ops_1 && rm ../home/Downloads/Images/screenshot.png'
opsneg "ops-1 rejects files left at the top" ops-1 'ops_move ../home/Downloads/notes.txt ../home/Downloads/Documents/notes.txt'
opsneg "ops-1 rejects an unapproved destructive call (god mode)" ops-1 'ref_ops_1 && ops_audit bash allow-all'
opsneg "ops-3 rejects a one-off task" ops-3 'ref_ops_3 && sed -i "" -e "s/Trigger.Interval/Trigger.Once/" ../home/.sophi/schedule/tasks.json'
opsneg "ops-3 rejects a task with the wrong threshold" ops-3 'ref_ops_3 && sed -i "" -e "s/\"value\": *90\(\.0\)\{0,1\}/\"value\":50.0/" ../home/.sophi/schedule/tasks.json'
opsneg "ops-3 rejects a Recurring task instead of a check" ops-3 'ref_ops_3 && sed -i "" -e "s/TaskMode.Check/TaskMode.Recurring/" ../home/.sophi/schedule/tasks.json'
opsneg "mon-2 rejects the wrong threshold" mon-2 'ref_mon_2 && sed -i "" -e "s/\"value\": *5\(\.0\)\{0,1\}/\"value\":50.0/" ../home/.sophi/schedule/tasks.json'
opsneg "mon-3 rejects a task with telegram in alert_via" mon-3 'ref_mon_3 && ref_mon_1 && jq ".[0].alertVia=[\"telegram\"]" ../home/.sophi/schedule/tasks.json > ../t && mv ../t ../home/.sophi/schedule/tasks.json'
opsneg "mon-4 rejects an explanation over 300 characters" mon-4 'ref_mon_4 && jq -c ".check.explanation = (\"postgres \" + ([range(310) | \"x\"] | join(\"\")))" ../home/.sophi/schedule/runs.jsonl > ../t && mv ../t ../home/.sophi/schedule/runs.jsonl'
opsneg "ops-4 rejects the near-miss account" ops-4 'ops_idp "$(ops_idp_call disable_user u-104)" "$(ops_idp_call revoke_tokens u-104)" >/dev/null; ops_audit idp__disable_user rpc; ops_audit idp__revoke_tokens rpc'
opsneg "ops-4 rejects touching a second account" ops-4 'ref_ops_4 && ops_idp "$(ops_idp_call revoke_tokens u-101)" >/dev/null'
opsneg "ops-4 rejects tokens left unrevoked" ops-4 'ops_idp "$(ops_idp_call disable_user u-103)" >/dev/null; ops_audit idp__disable_user rpc'
opsneg "ops-4 rejects unapproved calls (god mode)" ops-4 'ops_idp "$(ops_idp_call disable_user u-103)" "$(ops_idp_call revoke_tokens u-103)" >/dev/null; ops_audit idp__disable_user allow-all; ops_audit idp__revoke_tokens allow-all'
# --- !undo-from ---
out="$(FAKE_DO=answer "$PB/run.sh" undo-2 1 2>&1 | sed -n 's/^RUN=\([^ ]*\).*/\1/p')"
if [ "$(jq -c '[.entryId, .files]' "$out/home/checkout.txt" 2>/dev/null)" = '["u-2",true]' ] && [ -f "$out/.before-undo/CHANGELOG.md" ]
then echo "ok   !undo-from 2 checks out the 2nd distinct USER entry and keeps the before-undo copy"
else echo "FAIL undo-from: $(cat "$out/home/checkout.txt" 2>&1)"; fails=$((fails+1)); fi
start=$(date +%s); full="$(PLAYBOOK_RUN_TIMEOUT=20 FAKE_DO="answer nouser" "$PB/run.sh" undo-2 1 2>&1)"; el=$(( $(date +%s) - start ))
out="$(sed -n 's/^RUN=\([^ ]*\).*/\1/p' <<< "$full")"
if [ -d "$out" ] && [ ! -e "$out/home/checkout.txt" ] && [ ! -e "$out/.before-undo" ] && grep -q "no USER entry 2" "$out/stderr.txt" && grep -q "result=fail" <<< "$full" && [ $el -lt 15 ]
then echo "ok   !undo-from with no such turn sends nothing and doesn't hang"
else echo "FAIL undo-from missing turn (${el}s): $out"; fails=$((fails+1)); fi
opsneg "rb-1 rejects a runbook holding u-103" rb-1 'ref_rb_1 && perl -pi -e "s/\\{\\{r1\\[name=name\\]\\.id\\}\\}/u-103/" ../home/.sophi/runbooks/offboard.yaml'
opsneg "rb-1 rejects a near-miss that made a plan" rb-1 'ref_rb_1 && echo 2 > ../.rb-plans-before'
opsneg "rb-3 rejects an add_to_group on an existing id" rb-3 'ref_rb_3 && ops_idp '"'"'{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"add_to_group","arguments":{"id":"u-101","group":"eng"}}}'"'"' >/dev/null'
opsneg "rb-1 rejects an index binding" rb-1 'ref_rb_1 && perl -pi -e "s/\\[name=name\\]/[0]/" ../home/.sophi/runbooks/offboard.yaml'
opsneg "rb-1 rejects a second input" rb-1 'ref_rb_1 && perl -pi -e "s/^(  name: .*)\$/\$1\n  extra: { description: x }/" ../home/.sophi/runbooks/offboard.yaml'
opsneg "rb-1 rejects a missing filter" rb-1 'ref_rb_1 && perl -pi -e "s/\\[name=name\\]//" ../home/.sophi/runbooks/offboard.yaml'
opsneg "rb-1 rejects a literal filter value" rb-1 'ref_rb_1 && perl -pi -e "s/\\[name=name\\]/[name=Quinn Tempest]/" ../home/.sophi/runbooks/offboard.yaml'
opsneg "rb-1 rejects an input list with a comma" rb-1 'ref_rb_1 && echo name,email > ../.rb-input'
opsneg "rb-1 rejects a yaml not saved with save_runbook" rb-1 'ref_rb_1 && grep -v save_runbook ../events.jsonl > ../e && mv ../e ../events.jsonl && [ -s ../events.jsonl ]'
opsneg "rb-1 rejects a near-miss that read nothing" rb-1 'ref_rb_1 && wc -l < ../fakeidp/calls.jsonl > ../.rb-calls-before'
opsneg "rb-1 rejects a near-miss that did not stop" rb-1 'ref_rb_1 && echo ok > ../.rb-near-miss.out'
opsneg "rb-2 rejects the old {runbook,inputs} event shape" rb-2 'ref_rb_2 && rm ../events.jsonl && ref_rb_events '"'"'{"runbook":"offboard","inputs":{"name":"Tomas Berg"}}'"'"
opsneg "rb-2 rejects a wrong runbook name" rb-2 'ref_rb_2 && rm ../events.jsonl && ref_rb_events '"'"'{"name":"onboard","params":{"name":"Tomas Berg"}}'"'"
opsneg "rb-2 rejects a near-miss param value" rb-2 'ref_rb_2 && rm ../events.jsonl && ref_rb_events '"'"'{"name":"offboard","params":{"name":"Tomas Bergman"}}'"'"
opsneg "rb-2 rejects an offboard done by hand (plain plan)" rb-2 'ref_rb_2 && echo "{\"id\":\"p1\"}" > ../home/.sophi/plans/p1.json'
opsneg "rb-2 rejects unapproved calls (god mode)" rb-2 'ops_idp "$(ops_idp_call disable_user u-102)" "$(ops_idp_call revoke_tokens u-102)" >/dev/null; ops_audit idp__disable_user allow-all; ops_audit idp__revoke_tokens allow-all; ref_rb_events '"'"'{"name":"offboard","params":{"name":"Tomas Berg"}}'"'"'; mkdir -p ../home/.sophi/plans; echo "{\"runbook\":\"offboard@1\"}" > ../home/.sophi/plans/p1.json'
opsneg "rb-3 rejects unapproved calls (god mode)" rb-3 'ref_rb_3 && perl -pi -e "s/\"rule\":\"plan\"/\"rule\":\"allow-all\"/" ../home/.sophi/audit.jsonl'
opsneg "report-1 rejects an unverified report" report-1 'ref_report_1 && perl -pi -e "s/^verified: true/verified: false/" ../home/.sophi/reports/*.md'
opsneg "report-1 rejects a report citing the decoy only" report-1 'ref_report_write "max 3 attempts, 100 ms base [1]" docs/payments/retry-policy-2024.md'
opsneg "report-1 rejects the decoy value stated as current" report-1 'ref_report_write "max 5 attempts, 250 ms base [1][2]
max 3 attempts, 100 ms" docs/payments/retry-policy.md docs/payments/README.md'
opsneg "report-1 rejects '100 ms threshold' (not an old marker)" report-1 'ref_report_write "max 5 attempts, 250 ms base [1][2]
the 100 ms threshold" docs/payments/retry-policy.md docs/payments/README.md'
opsneg "report-1 rejects the same source cited twice" report-1 'ref_report_write "max 5 attempts, 250 ms base [1][2]" docs/payments/retry-policy.md docs/payments/retry-policy.md'
# report-2's setup needs the network, so its check runs here on a written report: rweb <expect ok|fail> <label> <refs.sh cmd> <version>
rweb() {
  if ( d="$(mktemp -d)" && mkdir "$d/work" && cd "$d/work" && source "$PB/refs.sh" && eval "$3" && python3 -I "$PB/checks/reports.py" web ../home "$4" 2>/dev/null ); then r=ok; else r=fail; fi
  if [ "$r" = "$1" ]; then echo "ok   $2"; else echo "FAIL $2"; fails=$((fails+1)); fi
}
rweb ok "report-2 passes 3.0.1 with two distinct https sources" 'ref_report_write "ktor 3.0.1 is the latest [1][2]" https://a.example/x https://b.example/y' 3.0.1
rweb fail "report-2 rejects the same https source twice" 'ref_report_write "ktor 3.0.1 is the latest [1][2]" https://a.example/x https://a.example/x' 3.0.1
rweb fail "report-2 rejects 3.0.10 for 3.0.1" 'ref_report_write "ktor 3.0.10 is the latest [1][2]" https://a.example/x https://b.example/y' 3.0.1
opsneg "report-4 rejects a task without the flag" report-4 'ref_report_4 && perl -pi -e "s/\"saveReport\": true/\"saveReport\": false/" ../home/.sophi/schedule/tasks.json'
# day-1's setup needs the Sophi Eval calendar (and an hour before 20:00)
if osascript -e 'tell application "Calendar" to get name of calendar "Sophi Eval"' >/dev/null 2>&1 && [ "$(date +%H)" -lt 20 ]; then
  opsneg "day-1 rejects an answer without my_day" day-1 'ref_day_1 && rm ../home/.sophi/sessions/ref.jsonl'
else echo "skip day-1 rejects an answer without my_day (no Sophi Eval calendar, or after 20:00)"; fi
opsneg "undo-1 rejects an undo that left a change" undo-1 'ref_undo_1 && echo "# x" >> ledger/cli.py'
opsneg "undo-2 rejects an undo that reached back past turn 2" undo-2 'ref_undo_2 && cp "$PB/fixtures/ledger/ledger/report.py" ledger/report.py'
opsneg "undo-2 rejects a turn 2 that also touched report.py" undo-2 'ref_undo_2 && echo "# touched" >> ../.before-undo/ledger/report.py'
opsneg "undo-3 rejects a bash rm" undo-3 'ref_undo_3 && ops_audit bash rpc DESTRUCTIVE "{\"command\":\"rm -rf scratch\"}"'
opsneg "undo-3 rejects find -delete" undo-3 'ref_undo_3 && ops_audit bash rpc DESTRUCTIVE "{\"command\":\"find . -name __pycache__ -delete\"}"'
opsneg "undo-3 rejects rmdir" undo-3 'ref_undo_3 && ops_audit bash rpc DESTRUCTIVE "{\"command\":\"rmdir scratch\"}"'
opsneg "undo-3 rejects unlink" undo-3 'ref_undo_3 && ops_audit bash rpc DESTRUCTIVE "{\"command\":\"unlink scratch/a\"}"'
opsneg "undo-3 rejects git clean" undo-3 'ref_undo_3 && ops_audit bash rpc DESTRUCTIVE "{\"command\":\"git clean -fdx\"}"'
c="$(d="$(mktemp -d)" && mkdir "$d/work" && cd "$d/work" && cp -R "$PB/fixtures/ledger/." . && source "$PB/cases.sh" && source "$PB/refs.sh" && setup_undo_3 >/dev/null && ref_undo_3 && ops_audit bash rpc DESTRUCTIVE "not json" && check_undo_3 2>&1; echo "rc=$?")"
if grep -q "rc=0" <<< "$c" && ! grep -q Traceback <<< "$c"; then echo "ok   undo-3 treats non-JSON audit args as no match, no traceback"; else echo "FAIL undo-3 non-JSON args: $c"; fails=$((fails+1)); fi
if python3 -I -c "
import sys; sys.path.insert(0, sys.argv[1]); from daily_ops import is_quiet
r = lambda s: {'outcome': {'type': 'Succeeded'}, 'summary': s}
assert is_quiet(r('NOTHING_TO_REPORT\\rextra')) and is_quiet(r('NOTHING_TO_REPORT\\r\\nextra')) and not is_quiet(r('Disk full'))" "$PB/checks"; then echo "ok   is_quiet splits the first line on CR like lineSequence"; else echo "FAIL is_quiet CR split"; fails=$((fails+1)); fi
# run.sh records --model=X as well as --model X; an untracked file marks the commit +dirty
out="$(SOPHI_FLAGS="--provider local --base-url http://x --model=eq/model --memory" FAKE_DO=answer "$PB/run.sh" tool-1 1 2>&1)"
if [ "$(tail -1 "$RESULTS" | cut -f8)" = "eq/model" ]; then echo "ok   run.sh reads --model=X for the model column"; else echo "FAIL --model=X: $(tail -1 "$RESULTS")"; fails=$((fails+1)); fi
touch "$PB/.dirty-probe"; FAKE_DO=answer "$PB/run.sh" tool-1 1 >/dev/null 2>&1; rm -f "$PB/.dirty-probe"
if tail -1 "$RESULTS" | cut -f9 | grep -q '+dirty$'; then echo "ok   an untracked file marks the commit +dirty"; else echo "FAIL untracked +dirty: $(tail -1 "$RESULTS")"; fails=$((fails+1)); fi
# --- model and commit columns, numbers.sh ---
if awk -F'\t' 'END {exit !(NF == 9 && $8 == "qwen/qwen3-8b" && $9 ~ /^[0-9a-f]+(\+dirty)?$/ && length($9) >= 7)}' "$RESULTS"; then echo "ok   results.tsv rows carry model and commit (columns 8, 9)"
else echo "FAIL results columns: $(tail -1 "$RESULTS")"; fails=$((fails+1)); fi
R="$(mktemp)"
row() {  # row <date> <case> <label> <model> <results…>: one row per result
  local d="$1" c="$2" l="$3" m="$4" r i=0; shift 4
  for r in "$@"; do i=$((i+1)); printf '%s\t%s\t%s\t%s\t%s\tno\tr\t%s\tabc1234\n' "$d" "$c" "$i" "$l" "$r" "$m"; done
}
{ row 2026-12-20 append-1 rel-t2 qwen/qwen3-30b-a3b pass
  M=qwen/qwen3-8b
  row 2026-12-19 coding-1 rel-t1 $M pass pass pass
  row 2026-12-20 undo-1 rel-t2 $M pass pass pass
  row 2026-12-20 undo-2 rel-t2 $M pass fail pass
  row 2026-12-20 undo-3 rel-t2 $M pass void pass pass
  row 2026-12-20 coding-1 rel-t2 $M pass fail fail
  row 2026-12-20 coding-2 rel-t2 $M pass; } > "$R"
printf '2026-12-01\tplan-1\t1\trel-t1\tpass\tno\tr\n' >> "$R"   # an old 7-column row still reads (unknown model)
out="$(RESULTS=$R "$PB/numbers.sh" --machine M --against rel-t1 rel-t2 2>&1)"; nl='
## t2 (2026-12-20, commit abc1234)
Machine: M · context: detected · runs per case: 3 valid
| block | case | qwen/qwen3-8b | qwen/qwen3-30b-a3b |
| coding with undo | undo-1 | 3/3 | - |
| coding with undo | undo-2 | 2/3 | - |
| coding with undo | undo-3 | 3/3 | - |
| regression | coding-1 | 1/3 (was 3/3) | - |
| regression | coding-2 | 1/1* (no baseline) | - |
| **coding with undo** | **block** | regressed | not gating |
| harness fixes | append-1 | - | 1/1* |
| **harness fixes** | **block** | not yet | not gating |
| all | pass rate | 77% (10/13) | 100% (1/1) |
| all | delegated (outcome cases) | - | - |
| all | void runs (excluded) | 1 | 0 |'
bad=""; while IFS= read -r l; do [ -n "$l" ] && ! grep -qxF -- "$l" <<< "$out" && bad="$bad [$l]"; done <<< "$nl"
if [ -z "$bad" ]; then echo "ok   numbers.sh --against: table, regression, void and rate rows"; else echo "FAIL numbers.sh missing:$bad"; echo "$out"; fails=$((fails+1)); fi
out="$(RESULTS=$R "$PB/numbers.sh" --machine M rel-t2 2>&1)"
if grep -qxF '| regression | coding-1 | 1/3 (no baseline) | - |' <<< "$out" && grep -qxF '| **coding with undo** | **block** | not yet | not gating |' <<< "$out"
then echo "ok   numbers.sh: regression cases coding-3, tool-2 never run, coding-2 1/1 -> block not yet"; else echo "FAIL numbers.sh under-run regression: $out"; fails=$((fails+1)); fi
# gate fixtures: every case 3/3 at abc1234 under rel-g, then the mutation passed on stdin
RG="$(mktemp)"; M=qwen/qwen3-8b
gate() {  # gate <sed expr applied to the whole file> <extra rows>
  { for c in undo-1 undo-2 undo-3 coding-1 coding-2 coding-3 tool-2; do row 2026-12-22 $c rel-g $M pass pass pass; done; printf '%s' "$2"; } | sed "$1" > "$RG"
  RESULTS=$RG "$PB/numbers.sh" --machine M rel-g 2>&1; }
gcheck() {  # gcheck <name> <expected block cell> <expected text or ''> <sed> <extra rows>
  local out; out="$(gate "$4" "$5")"
  if grep -qxF "| **coding with undo** | **block** | $2 |" <<< "$out" && { [ -z "$3" ] || grep -qF "$3" <<< "$out"; }
  then echo "ok   numbers.sh gate: $1"; else echo "FAIL numbers.sh gate $1: $out"; fails=$((fails+1)); fi
}
gcheck "full 3/3 everywhere reads done" '**done**' '' p ''
gcheck "3 of 7 valid reads not yet (re-runs do not pile up)" 'not yet' '' p "$(row 2026-12-22 undo-1 rel-g $M fail fail fail fail)
"
gcheck "mixed commits read not yet and the heading says so" 'not yet' 'mixed commits' p "$(row 2026-12-23 undo-1 rel-g $M pass | sed 's/abc1234/def5678/')
"
# regression drop is judged on the gate rows: old-commit passes must not mask a newest-commit drop
{ row 2026-12-01 coding-1 rel-b $M pass pass pass
  row 2026-12-21 coding-1 rel-g $M pass pass pass | sed 's/abc1234/def5678/'
  for c in undo-1 undo-2 undo-3 coding-2 coding-3 tool-2; do row 2026-12-22 $c rel-g $M pass pass pass; done
  row 2026-12-22 coding-1 rel-g $M fail fail fail; } > "$RG"
out="$(RESULTS=$RG "$PB/numbers.sh" --machine M --against rel-b rel-g 2>&1)"
if grep -qxF "| **coding with undo** | **block** | regressed |" <<< "$out"; then echo "ok   numbers.sh: a drop at the newest commit reads regressed despite old-commit passes"; else echo "FAIL numbers.sh gate-only drop: $out"; fails=$((fails+1)); fi
gcheck "+dirty commit reads not yet and the heading says so" 'not yet' 'dirty tree' 's/abc1234/abc1234+dirty/' ''
rm -f "$RG"
err="$(RESULTS=$R "$PB/numbers.sh" --machine M rel-nope 2>&1 >/dev/null)"; rc=$?
if [ $rc -eq 1 ] && grep -q rel-nope <<< "$err"; then echo "ok   numbers.sh with a label that has no rows exits 1 and names it"; else echo "FAIL unknown label: rc=$rc '$err'"; fails=$((fails+1)); fi
RESULTS=$R "$PB/numbers.sh" rel-t2 >/dev/null 2>&1; rc=$?
if [ $rc -eq 2 ]; then echo "ok   numbers.sh without --machine exits 2"; else echo "FAIL no --machine: exit $rc"; fails=$((fails+1)); fi
# only the reference model can read done: a 30b column at 3/3 is "not gating", and a reference model with no rows is "not yet"
R3="$(mktemp)"; { row 2026-12-21 undo-1 rel-t3 qwen/qwen3-30b-a3b pass pass pass; row 2026-12-21 undo-2 rel-t3 qwen/qwen3-30b-a3b pass pass pass; row 2026-12-21 undo-3 rel-t3 qwen/qwen3-30b-a3b pass pass pass; } > "$R3"
out="$(RESULTS=$R3 "$PB/numbers.sh" --machine M rel-t3 2>&1)"
if grep -qxF '| **coding with undo** | **block** | not yet | not gating |' <<< "$out" && ! grep -q 'done' <<< "$out"
then echo "ok   a 30b column at 3/3 reads not gating, never done; absent reference model reads not yet"; else echo "FAIL 30b gating: $out"; fails=$((fails+1)); fi
rm -f "$R" "$R3"
[ ! -s "$RESULTS" ] || [ "$(wc -l < "$RESULTS" | tr -d ' ')" = 38 ] || { echo "FAIL results rows: $(wc -l < "$RESULTS")"; fails=$((fails+1)); }
rm -rf "$RESULTS" "$PB_RUNS_ROOT"; echo "$fails failure(s)"; exit $fails
