# Schedules: work that runs while you're away

[← Back to the README](../README.md)

Ask SoPhi in plain words ("every weekday at 9, check whether the client moved any invites") and it creates a
scheduled task with its `manage_scheduled_task` tool. Creating one that gets unattended powers (tool grants, a
page watch) asks you first.

## Kinds of task

| Kind | What it does |
|---|---|
| **Recurring** | Runs a prompt on an interval, at a time, or on a cron expression (`0 9 * * *`). |
| **Goal** | Repeats until a condition is met: judged by the model, or a shell command that passes. Capped at `max_iterations`. |
| **Watch** | Fetches a page each run and tells you only when its text changed. Clock times (`14:32`) and full ISO timestamps (`2026-11-10T08:15:00Z`) are masked, so a clock on the page isn't a change. Plain dates (`2026-11-10`, `Mon`) aren't, so a date that changes does alert. |
| **Check** | Probes a URL, a log file or a command each run with no model, and alerts when it goes bad and again when it recovers. See [Checks and alerts](#checks-and-alerts). |

### Keeping each run as a report

Set `save_report: true` on a recurring or goal task and each run is kept as a report you can find later with
`sophi reports show <id>`. The run is told to do the task, cite with `[1]`, `[2]` only what it read in that run
(`fetch_url`, `read_file`, `session_search`) and end by saving the answer with `save_report`;
the first line of the run's summary names the report (`Report saved: sophi reports show <id>`). If the model
doesn't save one itself, the engine saves its reply as an unverified report (titled `<task name> — <date>`,
plus `(goal not met)` for a goal that ran out of iterations). A run with nothing to say still saves nothing.
If the model saved a report and then replied `NOTHING_TO_REPORT`, the run still tells you: the saved report is news.

For example, a 7:00 "my day" task: `save_report: true`, cron `0 7 * * 1-5`, prompt "Call my_day and write me
a short plan for today". An answer that comes from a tool like `my_day` cites nothing, so it is saved with no
sources and marked `unverified`. Every weekday morning has its report waiting.

Unattended web research needs a grant. `fetch_url` is `DESTRUCTIVE` (it reaches the network), so a task can fetch
a page only if it was granted `fetch_url` (`tool_grants`). `web_search` is `SAFE` and needs no grant. Research
over local files with `read_file` and `grep` needs no grant either. Only a page fetched with `fetch_url` (or
`web_inspect`) can be cited: a URL seen only in `web_search` hits is not. With plan-first set to EVERY, every fetch is
held in a plan instead of made. A held fetch was never read, so it can't be cited and `save_report` refuses it; the
run's report ends up unverified (saved with no sources, or the engine's fallback).

## Quiet unless it matters

A scheduled run that has nothing to tell you replies `NOTHING_TO_REPORT`. It is logged but never notified or
put in the briefing. A goal run can be quiet the same way, unless it ran out of iterations: an unfinished goal
always tells you.

## Safe while you sleep

- **Changes wait for you.** A run that wants to change something in another system leaves a plan for you to
  approve instead of doing it (`sophi plans`).
- **Only what you granted.** Tools that would ask you in a chat are refused in an unattended run unless the
  task was granted them.
- **The right account.** A task can be limited to the MCP servers chosen when it was made (`github-work`, not
  `github-personal`). If one of them is gone or signed out, the run fails and names it.
- **Repeated failures pause it.** Three runs failing the same way pause the task and tell you once.

## Checks and alerts

Ask in plain words ("tell me if localhost:8080/health stops answering", "alert me if the error count in app.log goes up") and SoPhi creates a check with `manage_scheduled_task` (`mode=check`). A steady run never calls a model: it takes one reading, compares it, and logs `Check steady: ok · <detail>`. You hear about it only on a change.

| `check_type` | Reading | Bad when |
|---|---|---|
| `http` | status and response time, and optionally a body substring (`pattern`) | not 2xx, slower than 2 s, no match, a timeout (10 s connect, 30 s total), a connection error, or the time in ms passes `alert_when`. Redirects are not followed; at most 2 KB of evidence is kept. |
| `log` | count of lines matching the regex `pattern` in the last `last_lines` lines of the file (default 1000); a match stays counted until it scrolls out | the count passes `alert_when` (default `> 0`) |
| `command` | the exit status of the command, or its number with `alert_when` | non-zero exit, or the threshold passed |

- `alert_when` is an operator and a number: `> 90`, `>= 5`, `< 1`, `<= 0.5`, `== 0`, `!= 0`. It compares the response time in ms for `http` (the status is checked already, so `==` and `!=` are refused there), the first number printed for `command`, and the match count for `log`. A bad regex or threshold is refused when the task is created.
- Changing `check_type` on an update needs a new `target` (and a `pattern` for `log`): nothing of the old probe carries over.
- Only a firing run keeps its evidence. `runs.jsonl` is kept under 10 MB by dropping its oldest half; a check still firing when its firing record is dropped alerts once more.
- `confirm_runs` bad readings in a row are needed before an alert (default 1): `Check steady: bad 1/3 · <detail>`.
- Firing sends `Alert firing: <name> · <detail>` once. Recovery sends `Alert resolved: <name> · <detail> · bad for <d>` once. Nothing repeats in between.
- A noisy command should hide its stderr (`2>/dev/null`), so the evidence is the output you care about.
- A command check made without a `cwd` runs in the folder it was created from, in chat and in scheduled runs alike.
- Creating a command check, or changing a command check's command, `cwd` or type, always asks: "Always allow" is not offered, so you confirm the exact command each time.
- A command that prints more than 2 MB reads as bad (`output too large`).
- Checks refuse `tool_grants` and `mcp_servers`: they run exactly one probe. The grant they need is implied.

### Where alerts go

`alert_via` names channels: `hub`, `desktop`, `discord`, `telegram`. The `alert-channels` setting is the default for new checks (blank means the hub). Each failed send is a warning in the tick log; if no channel took the alert, it goes to a desktop notice instead.

| Channel | Secret (Keychain, or env var) |
|---|---|
| Discord | `alert-discord-webhook`, or `SOPHI_ALERT_DISCORD_WEBHOOK` |
| Telegram | `alert-telegram-token`, or `SOPHI_ALERT_TELEGRAM_TOKEN`, plus the `alert-telegram-chat` setting (the saved one: the scheduler reads `settings.json`, so the `--alert-telegram-chat` flag alone doesn't count) |

Secrets are never written to `settings.json`. Messages are cut to fit Discord (2000 characters) and Telegram (4096). On macOS the background scheduler (launchd) reads secrets from the Keychain only: it doesn't see the env vars of your shell, so set them with `sophi secret set`. On Linux there is no Keychain: put the env vars in the crontab line (or the daemon's environment), because cron starts with an empty one.

### Explaining a firing alert

When a check fires, one local-model call adds at most two short sentences: the likely cause and the first thing to check. It uses the scheduler's own model, is capped at 200 tokens and 60 seconds, and is skipped (the alert still goes out) if no model server is running. Set `explain=false` to turn it off. `runbook` names a runbook to prepare when the alert fires: the alert gets `runbook <name>: Plan waiting: <id>` (or `stopped: <why>`), and the plan waits for you in `sophi plans`; nothing is ever approved or run for you. A task can also name a runbook of its own (`runbook` with its inputs); nothing sets that yet except editing `tasks.json` (a `schedule_task` argument and a CLI flag are still to come). Each run then leaves a pending plan, which the morning briefing lists under Needs you. If that plan is still pending at the next run, the task reports it instead of preparing another. A stopped runbook task fails and counts toward the pause after three; one with nothing to change is quiet. A check's runbook gets no inputs (one that needs an input always stops), and if it stops, fails or times out the check run still counts as succeeded, with the reason in the alert. Each check has a per-window token cap (default 20,000) and, for a priced model only, a dollar cap (default 0.10). These caps are creation defaults: change them by editing `tasks.json`.

### Where the scheduler runs

Under launchd or cron the scheduler's working directory is not your project, so it runs in `schedule-workdir` (setting, or `--workdir` on install; default `~/.sophi/schedule/work`). Give a check a `cwd` (or an absolute log path) rather than relying on where you happened to be. `run-due`, `install-launchd`, `install-cron` and `run` default to that work folder; `sophi schedule daemon` keeps the folder it was started in when `schedule-workdir` is unset.

Its log is `~/.sophi/schedule/logs/scheduler.log`, kept under 1 MB (cut to its newest half when it passes that). Each tick writes one line:

```
2026-12-17T10:55:00 run-due: 3 due, 0 failed
2026-12-17T10:56:00 run-due: 2 due, 1 failed, 1 warning (task_4f2a9c1e-7b3d-4e8a-9f10-2c5d6e7f8a9b: cannot read /var/log/app.log: /var/log/app.log (No such file or directory))
```

A failure is `<task id>: <error>`, a run that could not take a reading at all; a refused connection or a 503 is a reading, not a failure. The `, N warning(s)` suffix counts things worth a look that are not failed runs, such as an alert that could not be sent. `sophi doctor` keeps showing a problem like that until the next tick that actually ran a task cleanly. Idle minutes (`0 due`) neither clear it nor count against it. On macOS, with no enabled tasks, doctor reports the scheduler as not needed, unless a launchd plist is installed.

## Running the scheduler

```bash
sophi schedule daemon               # keep a scheduler running in this terminal
sophi schedule install-launchd      # macOS: run due tasks on an interval in the background
sophi schedule install-cron         # print the crontab line for Linux
sophi schedule run-due              # run what's due once, then exit (for cron)
sophi schedule list | log | pause <id> | resume <id> | remove <id>
sophi schedule run <id>             # run one task now, logged and alerting like a scheduled run
sophi schedule test <id>            # probe a check once and say what a run would do; logs and sends nothing
sophi briefing                      # what ran since your last briefing
```

`install-launchd` and `install-cron` run the executable named by `--sophi-bin`, else the launcher that started `sophi` (`SOPHI_LAUNCHER`); it must be an absolute path. `--workdir` sets the folder the scheduler runs in.

In a session, `/schedule` does the same, except that `/schedule run` and `/schedule test` use this session's model and permission rules in this session's folder, not the scheduler's work folder; `sophi schedule run` and `test` show exactly what the scheduler will do. Tasks live in `~/.sophi/schedule`.
