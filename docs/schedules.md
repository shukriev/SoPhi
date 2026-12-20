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
| **Watch** | Fetches a page each run and tells you only when its text changed. Times and dates are masked, so a clock on the page isn't a change. |
| **Check** | Probes a URL, a log file or a command each run with no model, and alerts when it goes bad and again when it recovers. See [Checks and alerts](#checks-and-alerts). |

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
| `http` | status, and optionally a body substring (`pattern`) | not 2xx, no match, a timeout (10 s connect, 30 s total) or a connection error. Redirects are not followed; at most 2 KB of evidence is kept. |
| `log` | count of lines matching the regex `pattern` in the last `last_lines` lines of the file (default 1000); a match stays counted until it scrolls out | the count passes `alert_when` (default `> 0`) |
| `command` | the exit status of the command, or its number with `alert_when` | non-zero exit, or the threshold passed |

- `alert_when` is an operator and a number: `> 90`, `>= 5`, `< 1`, `<= 0.5`, `== 0`, `!= 0`. A bad regex or threshold is refused when the task is created.
- `confirm_runs` bad readings in a row are needed before an alert (default 1): `Check steady: bad 1/3 · <detail>`.
- Firing sends `Alert firing: <name> · <detail>` once. Recovery sends `Alert resolved: <name> · <detail> · bad for <d>` once. Nothing repeats in between.
- A noisy command should hide its stderr (`2>/dev/null`), so the evidence is the output you care about.
- A command check made without a `cwd` runs in the folder it was created from, in chat and in scheduled runs alike.
- Checks refuse `tool_grants` and `mcp_servers`: they run exactly one probe. The grant they need is implied.

### Where alerts go

`alert_via` names channels: `hub`, `desktop`, `discord`, `telegram`. The `alert-channels` setting is the default for new checks (blank means the hub). If a send fails, the alert falls back to a desktop notice and the tick log records a warning.

| Channel | Secret (Keychain, or env var) |
|---|---|
| Discord | `alert-discord-webhook`, or `SOPHI_ALERT_DISCORD_WEBHOOK` |
| Telegram | `alert-telegram-token`, or `SOPHI_ALERT_TELEGRAM_TOKEN`, plus the `alert-telegram-chat` setting |

Secrets are never written to `settings.json`. Messages are cut to fit Discord (2000 characters) and Telegram (4096). On Linux there is no Keychain: put the env vars in the crontab line (or the daemon's environment), because cron starts with an empty one.

### Explaining a firing alert

When a check fires, one local-model call adds at most two short sentences: the likely cause and the first thing to check. It uses the scheduler's own model, is capped at 200 tokens and 60 seconds, and is skipped (the alert still goes out) if no model server is running. Set `explain=false` to turn it off, or `runbook` to give it a note to work from. Each check has a per-window token cap (default 20,000) and, for a priced model only, a dollar cap (default 0.10). These caps are creation defaults: change them by editing `tasks.json`.

### Where the scheduler runs

Under launchd or cron the scheduler's working directory is not your project, so it runs in `schedule-workdir` (setting, or `--workdir` on install; default `~/.sophi/schedule/work`). Give a check a `cwd` (or an absolute log path) rather than relying on where you happened to be. `run-due`, `install-launchd`, `install-cron` and `run` default to that work folder; `sophi schedule daemon` keeps the folder it was started in when `schedule-workdir` is unset.

Its log is `~/.sophi/schedule/logs/scheduler.log`, trimmed to 1 MB. Each tick writes one line:

```
2026-12-17T10:55:00 run-due: 3 due, 0 failed
2026-12-17T10:56:00 run-due: 2 due, 1 failed, 1 warning (health: connection refused)
```

The `, N warning(s)` suffix counts things worth a look that are not failed runs, such as an alert that could not be sent. `sophi doctor` keeps showing a problem like that until the next tick that actually ran a task cleanly. Idle minutes (`0 due`) neither clear it nor count against it. On macOS, with no enabled tasks, doctor reports the scheduler as not needed, unless a launchd plist is installed.

## Running the scheduler

```bash
sophi schedule daemon               # keep a scheduler running in this terminal
sophi schedule install-launchd      # macOS: run due tasks on an interval in the background
sophi schedule install-cron         # print the crontab line for Linux (or macOS without launchd)
sophi schedule run-due              # run what's due once, then exit (for cron)
sophi schedule list | log | pause <id> | resume <id> | remove <id>
sophi schedule run <id>             # run one task now, logged and alerting like a scheduled run
sophi schedule test <id>            # probe a check once and say what a run would do; logs and sends nothing
sophi briefing                      # what ran since your last briefing
```

`install-launchd` and `install-cron` run the executable named by `--sophi-bin`, else the launcher that started `sophi` (`SOPHI_LAUNCHER`); it must be an absolute path. `--workdir` sets the folder the scheduler runs in.

In a session, `/schedule` does the same. Tasks live in `~/.sophi/schedule`.
