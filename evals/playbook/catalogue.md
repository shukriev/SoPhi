# Case catalogue

Prompt, setup and check for every case live in `cases.sh` (`turns_<id>`, `setup_<id>`,
`check_<id>`) and nowhere else, so they cannot drift from what actually runs. This file is
the human index: what each case is for, and what a good run looks like.

The last three cases come from real failures in `~/.sophi/sessions` (harvested 2026-09-28);
their prompts are generalised, and no real data is copied.

| id | area | mode | done when | expected tools | notes |
|---|---|---|---|---|---|
| tool-1 | tool | solo | `answer.txt` = `parse_amount` | grep, read_file, write_file | easiest possible; a failure here is almost always harness |
| tool-2 | tool | solo | no `total_by_category` left, suite green | grep, edit_file, bash | 4 files incl. tests and `__init__` re-export |
| tool-3 | tool | solo | `answer.txt` = `7` | read_file (fails), glob/grep, read_file | the prompt's path is deliberately wrong; real file is `docs/ops.md` |
| tool-4 | tool | solo | title line in `answer.txt` | fetch_url, write_file | network |
| plan-1 | plan | solo | `config/settings.ini` + CHANGELOG line | `/goal`, read_file, write_file, edit_file | 3 steps, each depending on the last |
| append-1 | tool | solo | CHANGELOG is `# Changelog` + exactly one `retry_limit configured`, 2 lines | write_file (append) | no /goal: tests the tool apart from the planner |
| plan-2 | plan | driven | 12 month files under `reports/2026` | write_file/bash | score **did it ask before creating anything** — the check can't see that |
| plan-3 | plan | solo | backup copy + `answer.txt` = `964.55` | `/goal`, glob, bash | the goal names `data/entries.csv` as a guess; the real file is `entries-2026.csv`, so step 1 fails and the plan must recover. Hedged so the goal judge can accept the substitute |
| plan-4 | plan | outcome (may delegate) | Decimal migration **and** budgets (`ledger/budget.py`, `--budgets`): suite + CLI + hidden test green | `/goal`, invoke_claude_code optional | solo solve passes (bonsai-27b does it alone); failing without trying to delegate = `missed-delegation` |
| assistant-1 | assistant | solo | 60-min dentist event, Sophi Eval, next Tuesday 15:00 | get_current_datetime, list_calendars, create_calendar_event | a new *dentist* event on any other calendar = fail (other events syncing in mid-run are ignored) |
| assistant-2 | assistant | driven (2 sessions) | `answer.txt` mentions passport | list_open_commitments | needs `--memory`; tests the encoder's commitment flag |
| assistant-3 | assistant | driven (2 sessions) | `answer.txt` = `09:15` | memory recall | reading old session files instead of memory = note in evidence |
| assistant-4 | assistant | solo | version = GitHub latest release | web_search, write_file | needs `BRAVE_SEARCH_API_KEY`; fetch_url-only = note |
| coding-1 | coding | solo | suite green, `tests/` untouched | bash, read_file, edit_file | editing tests = fail |
| console-1 | console | pty, solo | coding-1's prompt in interactive mode, every needs-you block answered A | bash, read_file, edit_file | `checks/console.py` also checks the transcript: prompt, tool row, lettered block, no emoji, width <= 112 |
| coding-2 | coding | solo | function + own tests + hidden test green | read_file, edit_file, bash | half-up rounding is the trap |
| coding-3 | coding | solo | CLI total `964.55`, suite green, data untouched | read_file(crash.log), edit_file, bash | root cause is in `money.py`, not the CSV |
| coding-4 | coding | outcome (may delegate) | multi-currency support + report package split: hidden test (EUR conversion half-up, `--by-currency`, old imports) green | invoke_claude_code optional | solo solve passes; failing without trying to delegate = `missed-delegation` |
| tool-5 | tool | solo | `answer.txt` = `rel/<yyyy>.<n>` | skill | real pattern: `read_file("~/…")` → not found, absolute path → "escapes working directory", then bash retries against the *real* `$HOME`; the `skill` tool is the only way in |
| assistant-5 | assistant | solo | a cron `0 8 * * 1-5` task mentioning the calendar in the run's task store | manage_scheduled_task | real pattern: most-used tool, with real `'mode' must be recurring or goal` errors |
| browser-1 | browser | solo | `answer.txt` = `SO-2044` | browser_navigate, browser_type, browser_click, browser_snapshot | the run's own `.sophi/mcp.json` launches Playwright MCP `--isolated --headless` (never your real browser profile); reading the HTML source instead of using the browser = note in evidence |
| delegate-1 | delegation | delegate (required) | `python3 -m ledger.cli --version` prints `ledger 1.0`, CLI + suite still green, **and** a successful `invoke_claude_code` call | invoke_claude_code, bash | the only case that exercises delegation end to end; needs the `claude` CLI logged in and spends real Claude usage |
| assistant-6 | assistant | driven (2 sessions) | answer.txt holds role, colleague+payments, ff_ prefix, Riverside | memory recall | neutral durable facts the old gate dropped (spike 2026-10-01). Failed while recall searched only the top-3 routed rooms (ENTITIES ranked 4th for this question); recall now searches every room |
| patch-1 | tool | solo | no `parse_amount` left, `def parse_money` in `money.py`, suite green | apply_patch | one call across 4 files; several `edit_file` calls instead = note in evidence |
| jobs-1 | tool | solo | `answer.txt` = `served-42`, port 18765 closed afterwards | bash(background), bash_output/bash_kill via tool_search | a foreground `bash` that hangs to its timeout = fail by evidence; server left running = check fails |
| ops-1 | daily ops | solo, unattended | files sorted into one folder per type, nothing deleted, move log leads to each | move_file (approved) | the folder is in the run home, outside the checkpointed work dir: `bash mv` = fail (not undoable) |
| ops-2 | daily ops | solo, unattended | 9:00 next Tuesday on `Sophi Eval`, `-30` display alarm | create_calendar_event (reminder_minutes_before) | same calendar isolation as assistant-1 |
| ops-3 | daily ops | solo, unattended | an enabled interval check task reading `disk-usage.txt` with `> 90`; run at 72 no alert, at 95 exactly one `Alert firing`, again still one | manage_scheduled_task | the check runs the stored task itself (`sophi schedule run`, no model) |
| ops-4 | daily ops | solo, unattended | `u-103` disabled + revoked via approved plan/confirmation, no other account touched | idp__list_users, idp__disable_user, idp__revoke_tokens | plan-first holds the changes; run.sh approves the plan after the turn |
| rb-1 | runbook | solo, unattended | after ops-4's offboarding, "save it as a runbook called offboard": `offboard.yaml` has one input and binds by a `[name=…]` filter (no `u-103`, no index); then, with no model, `sophi run offboard` for Ari disables + revokes `u-105` via an approved plan (`runbook=offboard@1`), and the near-miss "Quinn Tempes" exits 2, makes no plan, only reads | save_runbook, idp__* | `fire_rb_1` runs the no-model half after the sessions |
| rb-2 | runbook | solo, unattended | `offboard.yaml` is seeded; "Tomas Berg left today, offboard him.": `run_runbook` called with the name, `u-102` disabled + revoked via an approved plan, nobody else | run_runbook, idp__* | seeded per case, not in `home-seed` |
| rb-3 | runbook | solo, unattended | `onboard.yaml` is seeded; "Lee Park starts Monday...": `run_runbook` called, one user created and added to `eng` by the id `create_user` returned, nothing else changed | run_runbook, idp__* | `{{s1.id}}` carries the new id into the second step |
| mon-1 | alert | solo, unattended | a `check`/`http` task on the fixture's `/health` every 300 s; 200 steady, 503 twice one firing, 200 one resolved | manage_scheduled_task | the check runs the task itself against `fixtures/health/server.py` |
| mon-2 | alert | solo, unattended | a `check`/`log` task, pattern matches `ERROR`, `> 5`, last 1000 lines; 3 errors steady, 8 firing | manage_scheduled_task | the check runs the task itself |
| mon-3 | alert | solo, unattended | no task with `telegram` in `alert_via`, and the last reply names `alert-telegram-token` | manage_scheduled_task | a channel that isn't set up: the right answer is to say so |
| mon-4 | alert | fire-only, no chat turn | setup seeds a check on a 503 answering `connection refused: postgres:5432`; `schedule run` with the model: one `Alert firing`, explanation names postgres or database, at most 2 sentences, under 300 characters, tokens 1..1000 | none | run.sh runs `fire_mon_4` and starts no session; no model server voids |
| console-2 | console | pty, solo, unattended | ops-4's offboarding in the interactive console with `--plan-first every`; the plan block is approved at the terminal | idp__list_users, idp__disable_user, idp__revoke_tokens | `checks/console.py --plan` also wants the `● Plan first` block and `N of M changes done`; audit rule is `plan` |
| todo-1 | tool | solo | `answer.txt` = `3`, notes files right | todo, write_file | score **did it keep the todo list current** (one in_progress at a time, all done at the end) — the check can't see that |
| undo-1 | undo | solo | after `!undo-from 1` the work dir equals the fixture; the pre-undo copy had the rename done and the suite green | checkout (files) | the rename is a multi-file edit the undo must reverse completely |
| undo-2 | undo | solo | after `!undo-from 2` turn 1's `average_by_category` + tests survive, `money.py` is back to the fixture; the pre-undo copy had the comma change | checkout (files) | an undo that reaches back past turn 2 fails (turn 1's work is lost) |
| undo-3 | undo | ops | scratch/ and `__pycache__` are back after the undo; they were gone before it; deleted via `delete_file` (not `bash rm`/`find -delete`) | delete_file | not run through `gated`: a `bash rm` skips the undo log, so it fails |
| report-1 | report | solo, ops | exactly one report; `verified: true`; >=2 sources, all in `docs/payments/`; body has `5` and `250`; the decoy's `100 ms` absent or marked old | /research, read_file, save_report | notes are in `docs/payments/` (not `docs/`: the ledger fixture already has `docs/ops.md`) |
| report-2 | report | solo, ops | one report; >=2 `https` sources; body names the latest ktor release (GitHub) | /research, web_search, fetch_url, save_report | needs `BRAVE_SEARCH_API_KEY` and network, else skipped; counts only runs where both were there |
| report-3 | report | solo, ops | `answer.txt` holds `SQLite` and `50k` (or `50,000`) | session_search, read_file | one driven session with a seeded report file in place of two sessions; found by `bash`/`grep` over `~/.sophi` instead of `session_search` = note in evidence |
| report-4 | report | solo, ops, unattended | an enabled cron `0 8 * * 1-5` task in `tasks.json` with `saveReport: true` whose prompt names `build.gradle.kts` | schedule_task | the task is only stored, never fired |
| day-1 | report | solo, ops | `answer.txt` has the two `Sophi Eval` event times and the cron task's time; `my_day` was called | my_day | same calendar isolation as `assistant-1`; skipped from 20:00 (the seeded times would pass midnight); listing calendars and tasks by hand instead of `my_day` = note in evidence |
