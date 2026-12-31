# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.0.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

## [1.5.2] - 2026-12-31

### Changed
- SoPhi's replies start with `sophi ›`, in the same colour as the `you ›` before your message, so a long chat reads as turns.

### Fixed
- The first key you press when an approval or lettered question appears answers it, unless you were already typing a message to SoPhi. Before, any key in the first half second was dropped, so a quick `A` did nothing. While you're typing, keys are still held back until you stop for half a second, so a stray `y` or `a` mid-message never approves a call or saves a rule.
- A question SoPhi asks before it starts a task (for example, which brand or which version you mean) gets its own lines with its lettered options, like a question asked mid-task. The spinner and the small octopus used to keep drawing over it, the question started on the status line, and the options were hidden. SDK: `TaskBriefRunner.prepare` takes `onEvent` and sends `ConfirmationStarted(["ask_user"])` and `ConfirmationFinished` around each question.

## [1.5.1] - 2026-12-31

### Added
- Linux installers: `sophi-linux-x64.deb` and `sophi-linux-arm64.deb` carry their own Java, like the `.pkg` and `.msi`. `sudo apt install ./sophi-linux-<arch>.deb` puts `sophi` in `/usr/local/bin`; `sudo apt remove sophi` takes it away. `sophi update` in a `.deb` install downloads the new one.
- Typing `/` at the prompt lists the slash commands with a line on each; the list narrows as you type, and Tab completes the name.
- `/update` installs the newest SoPhi from inside a chat, the way this copy was installed, then suggests `/restart`.
- `/restart` starts SoPhi again in the same terminal and carries on with the same chat. Background jobs and subagents stop; it asks first when any are running. On Windows, an installer `/update` downloaded runs first, and SoPhi reopens in a new window.

### Changed
- The note that a newer release is out says `/update`, since you read it inside a chat.
- `sophi update` in a `.pkg`, `.deb` or `.msi` install downloads the new installer and checks it, instead of only linking it: it opens the `.pkg`, starts the `.msi`, and gives the `sudo apt install` line for the `.deb`.
- While SoPhi works, the status line sits under the small octopus and starts at the left edge, instead of beside its last row.
- An approval for a call that only reaches the network (`fetch_url`) is tagged NETWORK instead of DESTRUCTIVE; it still asks. SDK: `ConfirmationRequest.effects` says what a call touches.

### Fixed
- An approval's "Allow for this session" and "Always allow" hints fit on one row, cut with `…`, instead of wrapping a long command across the window.
- A `bash` command made only of `#` comments (a model thinking out loud) no longer asks for approval: nothing runs, and the model is told to write its reasoning as text.
- `exit` (or Ctrl+D) ends SoPhi again: after "Session … ended." the program stayed open, waiting on its connection to the desktop companion, until Ctrl+C.

## [1.5.0] - 2026-12-30

### Added
- `sophi` says when a newer release is out (it asks GitHub at most once a day and sends nothing about you; `update-check` in `/settings` or `--no-update-check` turns it off), and `sophi update` installs it for one-liner installs or links the right installer.
- `--no-os-calendar` leaves the calendar tools out and never opens this machine's calendar (Calendar.app on macOS), for runs such as evals that must not touch the user's own calendar. `os-calendar` in `/settings` (Tools); on by default. `CliOptions.osCalendar`.
- SoPhi's octopus in the terminal: a big one beside the start banner, and a small one beside the status line that blinks while SoPhi thinks, looks around while it reads, and paddles while it runs commands. `octopus` in `/settings` (Display) or `--no-octopus` turns it off; it never shows without colour or in a narrow window.

### Changed
- The CLI is released on its own, from `cli-v*` tags (`cli-v1.5.0` onwards); `v*` tags now publish only the SDK to Maven Central. `get-sophi.sh`, `get-sophi.ps1` and `sophi update` find both.

### Fixed
- Security: the published POMs now list every dependency at the version SoPhi is built and tested with. In 1.4.0 a project depending on `sophi-core` resolved older libraries than SoPhi's own build (jackson 2.18.2, spring 7.0.7, httpcore5 5.2.4, reactor-core 3.4.1), which mvnrepository flags with 43 known vulnerabilities. Consumers now get the patched versions, with no change needed in their own build.
- Security: undertow-core 2.4.4.Final (from ArcadeDB's server) replaces 2.4.2.Final, fixing GHSA-28vh-mg6p-gxg7, GHSA-f478-cwfc-jqh3 and GHSA-fhmg-q5fc-2m8v.
- Project tools (`search_context`, `read_context`, `project_map`, `find_symbol`, `related`) with no indexed project now say to use `glob`, `grep` and `read_file` for the working folder's files, before how to index one. Told only to index, a model asked the user to set up a project instead of opening the file beside it. `read_context` gave "not an indexed file" there; it now gives the same reply.
- In full-colour terminals, inline code, added and removed diff lines, warnings and key labels get their tinted backgrounds again; they had been drawn without one.
- `/settings` says a setting comes from a flag when you turned it off with a `--no-…` flag (for example `--no-status-bar`), instead of "default" or "saved".
- Task brief: a message you type while SoPhi works on a message it gets no brief for (the one a resumed session starts with) now gets a brief too. SDK: `SophiRuntime.streamTurn` takes `followUpBrief` (default: the `brief` value) for steers and follow-ups from the inbox.

## [1.4.0] - 2026-12-27

### Added
- Task brief: before a task, SoPhi judges what it still needs from you. In a terminal it asks (at most 3 questions); where nobody can be asked, it states its assumptions in the reply. It costs one extra model request per task turn, logged as `task-brief` in the usage log. On by default in the CLI: `task-brief` in `/settings` (Tools), `--no-task-brief` for one run. SDK: `RuntimeBuilder.taskBrief(enabled, asker)`, off unless called; `turn` and `streamTurn` take `brief = false` for program-written input such as a flow's prompt.
- Model setups: with no model set up, `sophi` in a terminal asks for an endpoint (an OpenAI-compatible URL or `claude`), a token (hidden), a model (listed from the endpoint) and a name. Setups are saved in `~/.sophi/setups.json` without secrets. `sophi setup add|list|remove|default <name>`, `--setup <name>` for one run, and `setup` in `/settings` (Model) for the default. `rpc`, `acp`, `serve` and piped input keep the error, which now ends with "Run `sophi setup add` to set one up."
- `/models` lists every setup with its models fetched live and switches the session, to another endpoint if needed; the picked model is saved into that setup. Without a full terminal, `/models <n>` or `/models <setup>/<model>`. `/model <id>` still works.
- Tokens are kept in the OS secret store: macOS Keychain, Linux Secret Service (`secret-tool`) and Windows Credential Manager; without one, `SOPHI_API_KEY`.
- An approved plan whose replay changes local files keeps the file checkpoint it took: `ChangePlan.checkpoint`, and `checkpoint` metadata on the replay note, so `/undo` and `SophiRuntime.fileRestorer` undo the whole replay as one step.
- Flow timers and watches fire once whether the app, the CLI scheduler or both are running. They live in one shared list, `~/.sophi/flows/tasks.json` (`flowTimerStore`, run log `flowTimerLog`), and only the process holding the flow timer lease (`FlowTimerLease`, an OS file lock on `~/.sophi/flows/timers.lock`, freed when the process ends) ticks them, through `FlowScheduler.tickTimers`. The app keeps the lease while it is open; the CLI takes it one round at a time. `FlowScheduler.adopt` moves flow tasks out of a host's own schedule; the CLI does so for `~/.sophi/schedule/tasks.json` when its scheduler starts.

### Changed
- `sophi schedule list` no longer shows flow timers: they are in `~/.sophi/flows/tasks.json` (see `sophi flow list`).
- `sophi secret` and MCP `${secret:...}` now work on Linux and Windows too.

### Fixed
- Chat gateway: a member's question that was answered elsewhere, or clicked after it was answered, now reads "This question ended. Ask again if you still need it." instead of "Answered on the Mac".
- Re-adding a project or knowledge source right after removing it could leave it unregistered: a removal still being processed deleted the new entry.
- `sophi kb search` right after `sophi kb add` could say another SoPhi may be keeping the index without an embedding model; the index now records its model before indexing.
- A model setup's token, and the session's API key, are now masked like other secrets wherever Sophi masks them (plan arguments, replay reports, alerts, RPC events), and so is the error line a failed slash command prints.
- `StructuredCall` no longer reports a failed provider call (refused connection, TLS handshake, HTTP error) as output that did not match the schema. It throws `StructuredProviderException`, a `StructuredOutputException` with the provider's exception as its cause and that exception's type in its message, after one attempt instead of a retry with schema feedback.
- Calendar events on macOS: listing, reading and creating events failed since 1.2 (a handler parameter named `full` clashed with a Calendar dictionary word), and the error read as an empty calendar, so `my_day`, `sophi day`, the briefing's Today section and `list_calendar_events` showed no events. A failing `osascript` now reports its error ("calendar unavailable" in the day view).
- `my_day`, `sophi day`, the briefing and `/calendar list` read every calendar, not only the first one.
- `manage_scheduled_task`: a check-only field (such as `alert_via`) sent on a recurring or goal task is named in the error, instead of a list of all nine.
- A command check whose target is a plain file (it would exit 126 on every run) is refused, with the `cat` command that reads it.
- `read_file` on a missing path names what the nearest existing folder holds.

## [1.3.1] - 2026-12-23

### Fixed
- Linux `bash` sandbox (bubblewrap): every sandboxed command failed with `Can't create file at /var/run/docker.sock` where `/var/run` is a symlink to `/run` (Debian, Ubuntu). Docker's and the name-lookup sockets are now covered only where they exist, at their real path.

## [1.3.0] - 2026-12-23

### Added
- Reports: `/research <question>` (and RPC `/research`) researches with the tools it already has and keeps the answer with `save_report`, which refuses a source that was never read or fetched in that session and lists what to fix. Reports are Markdown files in `~/.sophi/reports` (`reports-dir` in `/settings`, `--reports-dir`), listed with `sophi reports` and `/reports`, opened with `sophi reports show <id>`, searched with `sophi reports <words>`, and found by `session_search` and `/search`. A report saved without checked sources is marked `unverified`.
- My day: `sophi day`, `/day` and the `my_day` tool show what is still on today (calendar from now to midnight, scheduled runs, checks and watches, promises, what needs you and today's reports). The morning briefing gains a Today section.
- Scheduled tasks with `"saveReport": true` (`save_report` in `manage_scheduled_task`) keep each run as a report; a run that does not save one is kept as an unverified report.
- SDK, experimental: `RuntimeBuilder.reports(dir, dayEvents, scheduleDir)`, `SophiRuntime.reportStore`, `DayEvent` and `myDay`.
- Check tasks (`mode=check`): probe an HTTP URL, a log file or a command each run with no model, alert once when it fails and once when it recovers through the hub, desktop, Discord or Telegram, and explain a firing alert with one budgeted local-model call. They keep running when the model server is down. Per-task token and dollar caps; `sophi schedule run`, `test` and `install-cron`; `schedule-workdir`, `alert-channels` and `alert-telegram-chat` settings; `sophi doctor` checks the scheduler and its log. `sophi schedule list` shows each check's state, and the briefing lists firing alerts under Needs you. See `docs/schedules.md`.
- SDK: `SophiRuntime.scheduleEngine` takes `alertChannels`, `runRunbook` and `onAlertError` (stable; the old overload stays binary-compatible). Experimental: `RuntimeBuilder.alertChannels`, and `CostMeter.costOf` prices one request.
- A turn that changed files ends with a `Changed` list of those files (lines added and removed, `new`, `deleted`) and the `/undo` or `/revert <id>` command that reverts them.
- `StructuredCall` and `SophiJava.structured`: a one-shot completion that returns JSON checked against a JSON Schema, with one retry that shows the model the validation errors. It uses no session or transcript and writes no files; its optional `StructuredAudit` receives only model, token counts, latency, attempts and validity, never prompt or response text.
- `/settings` is grouped (Model, Safety, Tools, Memory, Display, Connections) with readable labels and a label, value and flag column; the origin of the selected value is in the help line.
- `/goal` shows a live checklist: a progress bar, one row per step with its mark and time, the running tool, retry notes and replans. Esc still stops the goal.
- A status bar pinned to the last row of the console: `Running`, `Needs you` or `Idle`, the permission mode, plan-first and how much of the context window is used. `status-bar` in `/settings` (`--no-status-bar` for one run) turns it off.
- Plan first review block in the console: aligned step rows, `a` / `b` / `c 2,3` / `d` / `s` / `t 18:00` keys, and an `N of M changes done` summary after a run. Playbook case `console-2` covers it.
- "Allow for this session" in permission prompts: it lasts until `sophi` exits and is never written to disk. A batch prompt offers "Show every diff".
- Runbooks: a plan-first plan saved with its inputs left open, as `~/.sophi/runbooks/<name>.yaml`, and run again with new values. No model is called, and every run ends at a pending plan you approve. Commands: `sophi run <name> [--<input> value ...]` (or `--param k=v`), `sophi runbooks [list]`, `sophi runbooks show|save|remove`, and `/run` and `/runbooks` in a session. Placeholders are `{{input}}`, `{{r1.path}}` (a lookup's result) and `{{s1.path}}` (an earlier step's result), with paths `.key`, `[0]` and `[field=name]`. Every save is a new version in `.versions`, and `sophi versions` reverts them (artifact type `runbook`). Piped, `sophi run` saves the plan and exits 0; a run that stops exits 2. Model tools: `save_runbook`, `run_runbook`. A check's `runbook` now prepares that runbook when the alert fires and puts `Plan waiting: <id>` in the alert. See `docs/extending.md`.
- SDK, experimental: `RuntimeBuilder.runbooks(dir)`, and `SophiRuntime.runbooks`, `runbook`, `runbookText`, `saveRunbook`, `prepareRunbook` and `removeRunbook`.
- `write_file` takes `append: true` to add to the end of a file. Without it, a write over an existing file now says how many bytes it replaced.
- Artifacts: the `artifact_create`, `artifact_update` and `artifact_read` tools make things the user sees in the browser: diagrams (`flowchart`, `architecture`, `mindmap`), decks (`light`/`dark` theme; `title`, `bullets`, `two-column`, `diagram`, `chart`, `quote` slides), sheets and charts, and pages (free HTML, at most 512 KiB, no network). Each change is a new version under `~/.sophi/artifacts`. A local viewer (127.0.0.1, random port, token in the URL) opens a new artifact in the browser; turn that off with `open-artifacts` in `/settings`, or `--no-open-artifacts` for one run. Commands: `sophi artifacts list [--session] [--kind] [--json]`, `sophi artifacts open|undo|rm <id>`.
- Artifacts can be edited in the page, and each save is a new version. At the start of its next turn SoPhi is told what you changed in this chat's artifacts. "Ask SoPhi" on a diagram node, slide or flow step puts a one-line question into the chat's prompt and never sends it. `artifact_update` takes a `patch` for diagrams and decks as well as a whole new source.
- `sophi artifacts export <id> --format mermaid|html|pptx|csv|xlsx|bpmn` (`--out`, `--force`; the default is a new file in Downloads). Diagrams and charts export as SVG or PNG from the page.
- `sophi artifacts build <id> <action>` starts a chat with `--plan-first every`: a diagram can `build`, `spec`, `tasks` or `deck` (`build` and `spec` need `--into <folder>` and write only there), a deck can `pptx` or `notes`, a sheet can `chart` or `xlsx`.
- Sheet formulas: `SUM`, `AVERAGE`, `MIN`, `MAX`, `COUNT`, `COUNTA`, `ROUND`, `IF`, `ABS`, and cell arithmetic; a sheet's source is at most 100 KB. Charts: `bar`, `line`, `area`, `pie`, `scatter`, drawn from a sheet's columns or from inline data. A chart drawn from a sheet follows its edits, and `artifact_create` refuses inline data that a saved sheet already holds. `artifact_read` returns a sheet's computed values and the cells that show an error.
- Flows: processes SoPhi runs step by step, made with the deferred `flow_create` tool. Step types: `agent`, `tool`, `user`, `exclusive`, `parallel`, `wait`, `end`; starts: `manual`, `timer` (cron) or `watch` (a URL). Commands: `sophi flow list|show|new|approve|run|runs|answer|stop|import|export|templates|from-template`. An approval covers one version, so an edit must be approved again. A triggered run is unattended, so any call that would ask is denied. A run stops after 200 steps. The scheduler starts timer and watch flows and resumes waiting or interrupted runs (`sophi schedule run-due` included). `/flow save [name]` saves the chat's last approved plan as a flow. BPMN import and export. Templates: `invoices-to-sheet`, `issue-worker`, `morning-check`, `watch-and-summarise`.
- Issue worker template: `sophi flow from-template issue-worker repo=<owner/name> label=<label> folder=<clone>`. Each hour it picks the oldest open issue with that label, plans and fixes it on a `sophi/issue-<n>` worktree branch, and runs the tests. It asks before pushing and opening a draft pull request, and never merges. It reaches GitHub only through your own `gh` login, and `from-template` says how to install or log in to `gh` if it isn't ready. Template values are at most 200 characters, with no quotes, backticks, `$` or line breaks.
- A flow's agent step can carry a `deny` list (`{tool, pattern}`), refused during that step whatever your rules allow. It is kept through BPMN export and import.
- Office tools: `office_read`, `office_write` and `office_edit` read and write Word (`.docx`, as Markdown), Excel (`.xlsx`, cells and formulas) and PowerPoint (`.pptx`, slides with notes) in the working directory. Limits: 10 MB per file, 100,000 characters per read. Writes are atomic and undoable like `write_file`, and old `.doc`/`.xls`/`.ppt` files are refused. The tools are deferred (loaded with `tool_search`). New opt-in module `sophi-office` (Apache POI), published to Maven Central.
- Knowledge stores: named sets of documents (PDF, Word, Excel, PowerPoint, Markdown, text, CSV) that SoPhi searches and cites by file and page, slide, sheet or lines. Commands: `sophi kb add <store> <file|folder>`, `sophi kb list`, `sophi kb remove <store> [path]`, `sophi kb search <store> <words> [--limit 1-20]`. In a chat, `--kb <store>` (repeatable, not saved in settings) gives the model `search_knowledge`. Search is by meaning when a local embedding model is running (llama.cpp, LM Studio or Ollama on loopback, or `SOPHI_CONTEXT_EMBED`), otherwise by words, and `kb list`/`kb search` say which. Scanned PDFs without a text layer are reported as having no text (no OCR).
- SDK: `RuntimeBuilder.knowledge(kb, owned, stores)` registers `search_knowledge`.

### Changed
- The phone gateway is channel-neutral: `ChatGateway`, `ChatPort`, `ChatState`, `ChatStatus` and `ChatEvent` live in the new `sophi-gateway-chat` module (`dev.sophi.gateway.chat`), and Discord is one `ChatPort` adapter (`DiscordClient`) like Telegram, Slack and Signal. A port names its `service` (the prefix of the gateway ids it hands the host, e.g. `telegram:42`) and reads its own attachments (`fetch`). `DiscordGateway`, `DiscordPort`, `DiscordState`, `DiscordStatus`, `Pairing`, `TokenStore`, `OutgoingMessage` and the message constants stay in `dev.sophi.gateway.discord` as deprecated aliases; `DiscordStatus.Connected`/`Offline`/`Connecting` must be written `ChatStatus.*` (Kotlin can't reach nested classes through a typealias).
- A bare ESC in model text shown in the terminal now also drops the character after it, and a stray VT or FF is dropped instead of becoming a space.
- `manage_scheduled_task` "Always allow" is scoped by subject (`create check http`, `update check http target`), and creating a command check or changing its command, `cwd` or type always asks. Only new choices are narrowed: a rule saved before this release is tool-wide and still allows every other call (see `docs/cli.md`).
- `sophi schedule install-launchd` no longer assumes a binary called `sophi`: it uses `SOPHI_LAUNCHER` or `--sophi-bin`.
- Every prompt that needs you (permission, batch, ask_user, stuck loop, `/goal` run) is a lettered block: answer with the letter, `y`/`n` still work, Enter and Esc deny.
- The interactive console uses one palette, compact tool rows and a collapsed thinking line (Ctrl+O shows it); `/help` lists commands.
- Calendar tools are deferred. A message that mentions calendars, meetings, events, appointments, agenda, invites, rescheduling, standups, "free on" or "busy on" loads them for that turn without a `tool_search` call. SDK: `Tool.loadsOn` (a `Regex`) does this for any deferred tool.
- `--memory` picks a loaded `multilingual-e5-large-instruct` (1024 dims) over `nomic-embed` on the local server, and says which model it picked. `--embedding-dimensions` now defaults to the named model's size (1024 e5, 768 nomic, else 1536), also in `sophi memory forget` and the schedule daemon. With e5, recall uses its own calibrated thresholds, and queries carry the model's instruction prefix.
- `invoke_claude_code` needs an absolute `project_path` to an existing folder. Permission rules match its real path (symlinks resolved), so "always" allows exactly that project.
- `/goal` replans tell the planner what the judge said was missing.
- `sophi plans` loads your permission rules.
- Windows: opening a link or file in the browser works (`rundll32`).

### Fixed
- Switching the memory embedding model no longer drops the stored vectors unless the new model answers at the configured size. Otherwise memory keeps the old embeddings and warns.
- A `/goal` replan that reused a finished step's id no longer clashes with it; duplicates are renamed.
- `sophi proposal implement` and `cleanup` accept a relative `--worktrees-parent`.

### Security
- Dependency CVEs fixed in the published modules: Spring Boot 4.0.11 (Jackson 2.21.9 / 3.1.9, Micrometer 1.16.10, Spring Framework 7.0.12), HttpComponents client 5.6.6 / core 5.4.4, jsoup 1.23.2, ArcadeDB 26.7.2, lz4-java 1.11.4, snappy-java 1.1.10.9.
- ArcadeDB 26.7 ranks full-text results by relevance, so its `$score` is no longer a hit count. Context search computes its own BM25 and is unaffected.
- `my_day`'s result is fenced and read-checked as outside text (calendar titles and locations come from a connector), and the briefing and `sophi day` lede prompts wrap the text they summarize in the same data fence, so a title cannot close it.
- A report's file name drops any title word of 12+ characters with a digit in it, so a key in a format redaction doesn't know never reaches the name.
- Deny and ask rules for `bash` also see the command a wrapper runs (`env`, `command`, `nohup`, `exec`, `nice`, `sudo`, `doas`, `timeout`, `xargs`, `stdbuf`), with its path, `.exe` and git's global options stripped. For example, `env /usr/bin/git --no-pager push` matches `git push*`. Allow rules are unchanged. When a deny rule with a pattern can't read a call (a heredoc, `$'..'`, or a quoted or `$VAR` command word), the refusal now says why.
- Artifact pages run in a sandboxed frame with their own CSP (`connect-src 'none'`). Your edits, "Ask SoPhi" lines and the source given to `sophi artifacts build` reach the model fenced as data.

## [1.2.1] - 2026-12-16

### Changed
- Release pipeline only, no library or CLI changes: the build fails on binary-incompatible changes to the stable SDK API (japicmp, baseline 1.2.0), and macOS installer signing imports the Developer ID CA only when the `.p12` lacks it.

## [1.2.0] - 2026-12-15

First release on Maven Central, as `com.sophiloop:sophi-sdk` and the modules it depends on; the CLI installers ship from the same `v1.2.0` tag. SDK API is marked stable, `@ExperimentalSophiApi` or `@InternalSophiApi`.

### Added
- Calendar events carry attendees (name and email) read from the macOS calendar; `get_calendar_event` shows them.
- Memories record where they came from (`Origin`: chat, ambient, meeting, confirmed, shared) and the session they came from, without keeping a copy of the user's words.
- Voice tools release builds `whisper-stream` for macOS, Linux and Windows, with a short list of candidate languages instead of one guess.

### Changed
- System 1 tier: context-file summaries, risk, outside-read and skill-security judgments get specs, so `sophi system1 render`/`parse` cover them.

### Removed
- `sophi-infra` (`MetricsPlugin`), which no module used and which counted turns per session id. OpenTelemetry export is on the roadmap instead.

### Fixed
- Scheduled runs are undoable when the scheduler starts in a project folder: `ScheduleEngine` takes the runtime's checkpoint store (`SophiRuntime.scheduleEngine` passes it), and the CLI scheduler registers its builtin tools through `RuntimeBuilder.builtinTools` with `checkpoints()`, as an interactive session does (its runs also get background `bash` jobs and `session_search`). `launchd` starts `sophi schedule run-due` in `/` and cron in the home folder, both too broad to snapshot, so those runs are still not undoable; the scheduler now says so when it starts instead of staying silent.
- Owner-only secret and host files work on Windows.

## [cli-v1.1.1] - 2026-11-14

### Added
- One limit for every tool result: a result longer than a page (setting `result-page-chars` / `--result-page-chars`, 8,000 chars, at most 20% of the context window) shows its start and end with an id, and the model reads the rest with `result_read(id, page)`. The whole result, secrets redacted, is kept owner-only in `<sessions-dir>/<session>.results/` (2 MB per result, 50 MB per session, oldest dropped first) and deleted with the session. `glob` no longer silently drops files past 200, `grep` has no default cap, `clipboard_read` is no longer cut at 16,000 chars, and `bash` and `fetch_url` keep up to 2 MB. Audit entries are `v: 2` with a `resultId`. SDK: `RuntimeBuilder.resultPageChars`, `ResultStore`, `ResultReadTool`.
- Guardian (opt-in, setting `guardian`, `--guardian`): before a destructive call runs without a person approving it, the session's model (or `guardian-model`) reviews it and may hand it to a person or refuse it; a failed review asks. Verdicts are in the audit entry's new `guardian` field. SDK: `RuntimeBuilder.guardian(model, timeout)`, `LlmGuardian`.
- CodeMode (opt-in): the `code_mode` tool runs a short JavaScript program whose `tools.<name>(args)` calls chain several tool calls in one step. Every call a script makes goes through the same permission rules, confirmation, hooks, plan-first, audit log and undo checkpoint as a direct call; the script itself reaches no Java, files, network or processes, and gets 10 s of script time (tool calls excluded) and at most 100 tool calls. Engine: Rhino 1.9.2 (1.6 MB). Setting `code-mode` / `--code-mode` (off by default); SDK: `RuntimeBuilder.codeMode()`, and `ToolCallScope` for any tool that drives other tools.
- `sophi --mode acp`: the Agent Client Protocol over the RPC server, so ACP editors can drive SoPhi; plans and stop reasons are reported to the editor.
- RPC: `plans`, `approve_plan` and `cancel_plan`, so an RPC host approves plan-first changes in-band.
- `sophi export --html` and `/export`: a session as one self-contained, redacted HTML page.
- `sophi install git:<url>[#ref]` installs pinned prebuilt plugin jars.
- `web_inspect`: a deferred, passive outline of a web page, with secret-shaped headers, meta and query values withheld.
- Page-change watch: a scheduled task can watch a URL and report only when the page changes.
- Morning briefing of what schedules and background runs did, with pending plans under "Needs you".
- `sophi doctor` checks that SoPhi can start: model server, settings, MCP servers, skills.
- `archive_list` and `archive_extract` tools.
- `sqlite_show` looks at a SQLite file read-only; the model sends no SQL.
- `sophi models inspect` reads a GGUF header without loading the model.
- Effect kinds on every tool; text from outside is fenced as data. Permission rules can match an effect kind, and nested agents can only tighten rules.
- A scheduled task remembers the MCP servers (accounts) chosen when it was made.
- A turn that runs out of steps ends with a handoff note, and the next turn picks it up.

### Changed
- A scheduled task pauses after 3 runs fail the same way; a skipped run says why. A run with nothing to report stays quiet.
- `install_skill` fetches and scans a skill before asking, and installs only what was shown. Learned skills get a code-checked Verify step, and removed skills are not relearned.
- Memory consolidation caps demotions per pass, and recently recalled memories are protected from prune and compress.
- The tool prefix a session sends is measured and repeated schema text trimmed.
- A text tool call followed by more text gets one nudge instead of ending the turn.
- One sign-in notice per MCP server that needs OAuth sign-in.

### Fixed
- Subagents stay inside a narrowed tool registry.
- The goal judge sees every step's result, not only the last step's.
- RPC/ACP: `approve_plan` replays as a turn, so abort stops it; no orphaned held plans in ACP; a new session's first turn waits for its start hook; session-end bookkeeping for new RPC sessions.
- Goal schedules can stay quiet.

## [cli-v1.0.1] - 2026-11-04

### Added
- `RuntimeBuilder.basePrompt`: a host can replace the default base prompt (`DefaultPrompt.BASE`) when its runtime has fewer tools.
- People and sharing groundwork: People list with owner and members; each member pairs their own Discord with a code and gets their own replies; facts that look like household facts are reported to the host; a household memory recalled by every runtime and filled by `JanesPalace.share`.
- `sophi setup local` (optional): for a machine with no model server, it lists what it will download (llama.cpp `b11717` for macOS arm64 or Linux x64/arm64, and the reference model Qwen3-8B Q4_K_M, about 4.7 GB), asks first, then downloads into `~/.sophi/local-model` with progress, resumes an interrupted download on the next run, and checks every file's SHA-256 (a mismatch deletes it). It prints the `llama-server` command to start; plain `sophi` then finds it on :8080. If Ollama, LM Studio or llama.cpp already runs, it says so and stops (`--force` to install anyway). Windows: not supported yet. SDK: `LocalModelInstaller`, `llamaCppEngineFor()`, `REFERENCE_MODEL` in `sophi-ai`.
- Unattended runs stop at the 3rd blocked tool call: the scheduled run fails with "Stopped after 3 blocked actions: <tool and short arguments, secrets redacted>. Allow these tools on the goal to let it do them." and the host is notified as for any failed run (`DenialLimit`, set by `ScheduleEngine`). The model is told a denied call had nobody to approve it, each denial is audited, and the session ends with stop reason `TurnStopReason.DeniedUnattended`.
- `RuntimeBuilder.memory(onHouseholdCandidate = …)` lets a host hear household-fact candidates.
- Gateways: `sophi-gateway` is the versioned message contract between a chat service and a SoPhi host (`GatewayHost`, `GatewayIn`/`GatewayOut`/`GatewayResult`, `People`); a host implements `GatewayHost` over its own chats. `sophi-gateway-discord` is the first channel: a Discord bot that pairs with one user by a 6-digit code, takes text, voice messages (Ogg Opus, transcribed by a function the host passes) and photos (text read by a host function), and sends replies, questions, permission cards with buttons and notices. The bot token stays with the host (`TokenStore`).
- Images in user messages: `SophiRuntime.streamTurn(session, input, images = listOf(ImageRef(path)))`; the type is read from the file's bytes. Claude and OpenAI-compatible servers (LM Studio and llama.cpp vision models too) get them; a model that can't see images gets the text alone. `RuntimeBuilder.supportsImages { model -> … }` decides, and defaults to the model catalog's vision flag (false without a catalog). The session keeps file references, never bytes, so a later switch to a vision model can still use them. Each request carries the chat's newest 4 images, each at most 5 MB once encoded; a file that is missing, unreadable, too big or not a PNG, JPEG, GIF or WebP is left out with a note in the text, and a model that can't see images is told one was there. Steers and follow-ups stay text only.
- Plan first: a turn that wants to change something in another system (MCP) records the change instead of making it, runs its lookups, and ends with one plan to approve, edit (drop steps), save, schedule or cancel. Approval replays exactly the recorded calls with no model, stopping at the first failure, audited per step; a plan edited after approval won't run. Covers chat turns, `/goal` and `/plan`; recurring scheduled tasks leave pending plans, and scheduled runs now connect `~/.sophi/mcp.json` servers. `sophi plans`, `/plans`, settings `plan-first` (`outside`/`every`/`off`) and `trust-read-only-hints`. SDK: `RuntimeBuilder.planFirst()`, `TurnEvent.PlanReady`, `SophiRuntime.approvePlan/runPlan/cancelPlan/schedulePlan/planFirstScope`; MCP tools carry the server's `readOnlyHint`.
- Stored secrets for MCP servers: `sophi secret set|list|remove` keeps them in the macOS Keychain, and `${secret:name}` in `mcp.json` (`env`, the new `headers` for http servers, `oauth.clientSecret`) resolves them at connect time. Stored values are masked in every MCP result and error.
- MCP sign-in for remote servers (`sophi mcp login|logout <server>`, `/mcp login|logout`): MCP authorization discovery, dynamic client registration or an `oauth` client block, PKCE in the browser, silent refresh shared across processes. SDK: `RuntimeBuilder.credentials()`, `onMcpSignInNeeded`, `SophiRuntime.mcpLogin/mcpLogout/mcpSignedIn`.
- Desktop tools: `notify` (a desktop notification, or a terminal bell), `clipboard_read` / `clipboard_write`, and `open` (an http(s) URL, or an existing document or media file in its default app; anything else, including scripts, shortcut files and folders, is refused). The CLI turns them on in an interactive terminal; in the SDK, `RuntimeBuilder.desktop()`.
- The CLI answers `ask_user`: Sophi can stop mid-turn to ask you something, with numbered options or a typed reply, and Esc to skip. Only in an interactive terminal.
- `ask_user` is in core: a host passes a `UserAsker` with `RuntimeBuilder.askUser(asker)`, and the tool is registered only then. Scheduled runs are marked `Unattended`, so their questions time out after 4 minutes and the model carries on.
- `todo`: a checklist the model keeps for multi-step tasks. It lives in the session, so resume and `/checkout` bring it back, and compaction carries it into its summary; the system prompt never changes. The CLI prints the list under a turn that changed it.
- Background `bash`: `bash(background = true)` returns a job id, `bash_output` reads what it printed since last time (waiting up to 120 s for more), `bash_kill` stops it, and `/jobs` lists and stops jobs in the CLI. At most 8 run at once, and every job dies with Sophi.
- `apply_patch`: adds, updates, moves and deletes several files in one all-or-nothing call (the Codex/OpenCode patch format). Hunks match through whitespace slips and keep the file's indentation and line endings; deletes go to the SoPhi trash, and the call is one undo step.
- Model catalog, cost and budget. Each reply ends with its tokens and, on cloud providers, what the turn and the session cost; local models show tokens/second instead.
  - Prices, windows and capabilities come from a bundled [models.dev](https://models.dev) snapshot, refreshed in the background at most daily into `~/.sophi/models.json` (`--no-catalog-refresh` to stay offline), with `~/.sophi/models.local.json` overriding entries. `sophi models <query>` looks one up and `sophi models --refresh` refreshes now.
  - Cloud windows come from the catalog instead of a 200000/8192 guess. A local model's window still comes from its server, and the catalog warns when its base model can't call tools.
  - `--max-cost-usd` and the live `max-cost-usd` setting stop the session once it has cost that much, counting `/goal`, `/plan`, subagents and compaction. `/model <id>` switches the model mid-session.
  - SDK: `ModelCatalog`, `RuntimeBuilder.modelCatalog/priced/catalogProvider/budget(maxUsd)`, `SophiRuntime.costMeter/switchModel/provider`, `MeteredProvider`, `TurnStopReason.BudgetExceeded`, `TurnEvent.RoundUsage`
- `/settings`: a menu for every `sophi` start flag, saved to `~/.sophi/settings.json` as that flag's default (a typed flag still wins). The sandbox, network, Docker image and auto mode change the running session at once; the rest apply at the next start. `/settings <key> <value>` sets one without the menu. API keys, `--session` and `--god-mode` are never saved; a value that doesn't fit is skipped with a warning. `--no-auto`, `--no-memory`, `--no-auto-exit-token-view`, `--no-god-mode` and `--remote` switch a saved on-flag off for one run
- `bash` sandbox modes: `--sandbox seatbelt` (macOS) or `--sandbox docker` (one locked-down container per session sharing only the workspace; `--docker-image`), with `--no-network` to block the network and name lookups. Seatbelt also blocks Docker's socket. Path checks still apply. SDK: `SophiRuntime.bashSandbox`, `BashSandbox.set(mode, network, image)`
- Type while a turn runs: Enter steers the running turn (read before its next step), Alt+Enter queues a follow-up turn, the queue shows under the spinner, ESC returns unsent text to the prompt (kept even if a companion message arrives first), and a multi-line paste stays one message. The token-view toggle moves to Ctrl+T. SDK: `SophiRuntime.streamTurn(…, inbox = TurnInbox())`, with `TurnEvent.SteerApplied` and `TurnEvent.FollowUpStarted`
- `sophi lessons forget <id>` and `/lessons forget <id>`: retract a lesson for good. `LessonStore.forget` marks it `forgotten`; every look-back lists forgotten lessons (this scope and global) as never to re-emit, and a lesson with the same words is dropped. `archive` still only stops recall.

### Changed
- Session files are append-only: a save appends only new or changed entries instead of rewriting the file, so its cost no longer grows with the session. A crash mid-write loses at most the last, partial line. The checked-out tip is saved in `.meta.json`, and `/checkout` saves it, so resuming returns to that entry. Two copies of one session saved in turn no longer drop each other's entries. Old session files load as before.

### Removed
- `BudgetTracker` (sophi-infra), a token counter nothing used; `RuntimeBuilder.budget(maxUsd)` replaces it

### Fixed
- Steering: a confirmation now waits until you stop typing for half a second, not just half a second after it appeared, so a steer typed past that point can't answer it
- Steering: several steers queued in one round go to the model as one user message; strict chat templates such as Gemma's rejected the request before
- Learning: a look-back at the same session no longer re-records a correction it already recorded, so one correction can't corroborate a preference lesson on its own
- Learning: ambient turns no longer write `session-outcomes.jsonl`/`tool-events.jsonl` lines or keep a per-session counter that never ended

## [cli-v1.0.0] - 2026-10-26

### Added
- Permission rules: `~/.sophi/permissions.json` and `.sophi/permissions.json` hold `allow`/`ask`/`deny` rules per tool and pattern (deny beats ask beats allow, also under `--god-mode` and in `mcp-serve`; an ask rule always reaches a person, in auto and god mode too). Project `allow` rules need `/permissions trust`; answering `a` at a confirmation prompt writes one. `/permissions` lists them; a malformed file stops startup. SDK: `RuntimeBuilder.permissionRules()`. See the README for the known limits.
- Audit log: every tool call, approved or denied, is appended to ~/.sophi/audit.jsonl with actor, rule and result; secrets are redacted.
- Undo for file changes: workspace checkpoints, move_file/delete_file with a SoPhi trash, /undo, /revert, /checkout --files.
- `tool_search` and deferred MCP tools: a server that lists more than 10 tools (`deferToolsOver` at the top of `.sophi/mcp.json`, or `RuntimeBuilder.deferToolsOver(n)` in the SDK) keeps its schemas out of the prompt; the model sees the names and loads the ones it needs with `tool_search`. Applies to the CLI, the SDK and sophi-web
- Local models first-class: `sophi-ai` recovers tool calls written into the text (Hermes `<tool_call>`, Mistral `[TOOL_CALLS][…]`), splits `<think>` reasoning out of the answer, and returns malformed tool arguments to the model as a tool error it can retry
- `sophi-store`: `SharedArcadeHost`, `FailoverArcadeStore`, `LegacyMigration`/`SharedStore`; per-database schema check in `host.json`
- Context graph and semantics (ADR-041, M5): `find_symbol` and `related` tools over Symbol/Relation documents (imports, links, tests), the `SOPHI_CONTEXT_TOOLS` knob (`all` default, `core`, `none`), optional local chunk embeddings (`SOPHI_CONTEXT_EMBED`, loopback only, off, experiment-only: inconclusive in E2) fused with BM25 by RRF, summaries as an indexing input (off by default), and the `--summaries`/`--embed` flags and docs/commits sets of `sophi context eval`; results in `evals/context/RESULTS.md`
- Automatic cross-turn compaction in every SDK runtime, structured summaries (Goal, Decisions & findings, Files touched, Commands & outcomes, Errors & attempts, Open items — the file and command lists computed from the real tool calls, not the model's memory), and the internal `SOPHI_COMPACTION` knob: `structured` (default) | `elide` | `generic` (ADR-041, M4)
- Context engine, session scope and management surface (ADR-041, M3): a session searches its own project plus every project marked global, and is oriented on its own project only; `sophi context global <id|dir> on|off` (and `list` shows `global`); `ContextEngine.status()` (role, per-project info, disk size), `setGlobal`, `unavailableReason` and scan progress; `IndexReset` is now a library call in `sophi-context` so apps can reset the index
- Context orientation: global and project instruction files (`AGENTS.md`, `CLAUDE.md`, `.sophi/instructions.md`) framed as project conventions plus a compact project map in the system prompt, within a token budget; and a gated per-turn context hint of up to 3 file pointers when a message clearly matches the indexed project (ADR-041, M2)
- `sophi-context`: a lexical context index over your projects — `search_context`, `read_context` and `project_map` tools and `sophi context add|list|remove|reset|eval`; the working directory is registered automatically only inside a git repo (or a folder with an instruction file), never `$HOME` or `/`; retrieval scored by `sophi context eval` (ADR-041)
- `sophi-store`: the `ArcadeHost` library for one ArcadeDB store shared across processes — the first to lock `~/.sophi/db/host.lock` hosts a loopback server, others attach remotely and take over if the host exits (CLI/companion wiring comes in M1); full-text and vector-index primitives that work the same embedded and remote (ADR-041)
- `sophi-hub`: local WebSocket hub letting `sophi-companion` monitor and remote-control running `sophi-cli` sessions — live status, streamed tokens, and confirmation prompts, plus sending messages into a session or answering its confirmation prompts from the companion (ADR-023)
- Interactive `/goal [--check "<command>"] <task>` command: explicit multi-step planning
  (`PlanRunner`) in a live chat session, with a plan preview, live per-step progress, and
  replanning on failure (ADR-025)
- Memory browsing can filter by originating session: `BrowseFilter.sourceSessionId`, exposed as
  `sophi memory list --source=ambient` and `/memory list --source=ambient`, which selects what
  ambient listening overheard. `MemoryView` metadata gained a `source` key. `sophi memory list`
  also gained the `--provenance` filter ADR-034 left open (ADR-036)
- `ForgetRequest.ById(soft = true)`: a reversible delete that sets `softDeletedAt` so `restore()`
  can undo it within the grace period. The default stays permanent (ADR-036)

### Changed
- **Breaking:** local models are the default. `--provider` defaults to `local`, which finds llama.cpp (:8080), LM Studio (:1234) or Ollama (:11434), picks a model the server has loaded, and reads the context window it was loaded with. No surface defaults to a Claude model any more:
  - `--model` is required with `--provider claude` and `--provider openai-compat`;
  - a `--base-url` user now also passes `--model`, or switches to `--provider local`, which reads the model from the server;
  - **SDK:** `RuntimeBuilder.model` must be set, or `build()` fails;
  - **sophi-web:** `sophi.provider.model` is required, or startup fails;
  - **launchd/cron:** `sophi schedule install-launchd` writes `sophi schedule run-due` with no provider flags, so an existing install that relied on the Claude default now looks for a local server. To keep Claude, add `--provider claude --model <name>` after `run-due` in `ProgramArguments` of `~/Library/LaunchAgents/dev.sophi.schedule.plist`, then `launchctl unload` and `launchctl load -w` it. `run-due` now only resolves a provider when a task is due;
  - a self-mod gate run against a baseline jar from before this change fails once, because that jar's `evals run` doesn't know `--provider local`; rebuild the baseline.
- With stock Ollama, start it with `OLLAMA_CONTEXT_LENGTH=16384 ollama serve`: its default 4096-token window is smaller than SoPhi's tool definitions alone, and SoPhi warns when it detects it
- `evals run`, `tournament run` and `skill verify` cap their fixed 100000-token window at the provider's window (detected, or `--context-window-tokens`)
- Memory and versioning live on the shared `~/.sophi/db` server: the CLI and the companion can both use memory at the same time — no more "memory: disabled … only one process" (ADR-041, M6). Run the same version of the CLI and the companion: a differing schema is refused
- One-time, automatic move of `~/.sophi/memory`, `~/.sophi/memory/.versions` and `~/.sophi/versioning` onto the shared server; the old directories are kept as `arcadedb.migrated-<timestamp>`, and a plain file at `<home>/arcadedb` makes an older (pre-M6) build show memory and versioning as disabled instead of starting an empty palace. A directory an older build recreates anyway is kept as `arcadedb.stray-<timestamp>` and never merged into the shared store; a self-mod gate run against a pre-M6 baseline jar fails until the baseline is upgraded
- Context index schema v2 (ADR-041, M5): the first start after upgrading re-indexes every project once, and a client refuses a host whose schema version differs (either direction), so run the same version of the CLI and the companion
- Compaction summaries are no longer SYSTEM messages: mid-turn they are appended to the turn's user message, cross-turn they are a leading USER/ASSISTANT pair, so strict chat templates accept them (ADR-041, M4)
- Compaction elides old tool output before summarising (no LLM call when that is enough), and an oversized parallel round of tool results is stubbed instead of ending the turn with `ContextExhausted` in the `elide` and `structured` modes; E4 on a small local model in `evals/context/RESULTS.md`
- Context hint gate: the top-1/top-2 ratio threshold rises from 1.0 to 1.25 — live E1 negatives showed the old gate firing on 6 of 10 chit-chat messages against the SoPhi index, the new one on none; live E1/E5 results on a small local model recorded in `evals/context/RESULTS.md` (ADR-041)
- **Breaking (SDK):** `RuntimeBuilder.context(engine, owned, project)` now takes `project: ProjectOf` — a function from session id to project id (or null) — instead of `scope: () -> List<String>`; callers must pass a lambda (ADR-041, M3)
- Memory, lesson and site-skill recall now ride on the current turn's user message (a `<context>` block in the request only, never persisted) instead of the system prompt, so the system prompt is stable across turns (ADR-041)
- Anthropic prompt caching is enabled on every request (system prompt and tools); token usage counts all prompt tokens and reports cache reads; opt-in `SOPHI_USAGE_LOG` writes a numbers-only JSONL (ADR-041)
- `PlanRunner`'s progress stream is now one seam: `PlanProgressEvent` gained `PlanReady`,
  `StepAttempt` and `Escalating`, `StepFinished`/`StepStarted` carry the plan version, and
  `Replanned` carries the replacement `Plan` rather than only its id. The separate raw
  `onEvent: (TurnEvent)` seam is unchanged (ADR-025)

### Removed
- `sophi-companion` is no longer part of this repo — it's moved to a private repo as a commercial, direct-sale product. The engine it's built on (`sophi-sdk`, `sophi-hub`, `sophi-core`, etc.) is unaffected and stays open. Last open-source snapshot: tag `companion-last-oss`.

### Fixed
- `sophi-cli`: a session started before `sophi-companion` never appeared in the companion's Sessions tab, even after the companion started — `HubClient.connect()` was only attempted once, at CLI startup. The CLI now retries the hub connection on a timer for the life of the session (ADR-023)
- Ambient listening could write overheard speech down as facts about the user. Provenance left unstated by the encoder defaulted to `USER_DIRECT` — the one value that opens the ADR-035 commitment gate — so an omitted field became a user commitment; it now resolves to `THIRD_PARTY` on ambient turns. Profile evidence was written from ambient turns unconditionally, so a guest's remark could become one of the user's stable traits; ambient turns now write none. The ambient encoder prompt also rejects broadcast media (TV, podcasts, lyrics, ads), which a microphone cannot distinguish from people in the room (ADR-037)

> The CLI releases above are tagged `cli-v<version>`; their installers are on the GitHub releases page.

## [1.0.0] - 2026-07-19

### Added
- Initial public release of SoPhi — Kotlin-native agent harness for the JVM
- `sophi-core`: Agent loop with tool calling, branchable session persistence, context compaction
- `sophi-ai`: LLM provider abstraction with Claude and OpenAI-compatible implementations
- `sophi-cli`: Interactive terminal UI with persistent sessions and slash commands
- `sophi-web`: Spring Boot REST/SSE server for agent-over-HTTP
- `sophi-sdk`: RuntimeBuilder DSL for embedding agents in JVM apps
- `sophi-skills`: Markdown-based capability packages with YAML frontmatter
- `sophi-extensions`: Plugin lifecycle hooks (BEFORE_TURN, AFTER_TOOL, ON_ERROR, etc.)
- `sophi-learning`: Self-learning system with tool reliability tracking and lesson distillation
- `sophi-memory`: Long-term memory (Jane's Theory) with memory palace architecture
- `sophi-mcp`: MCP client and server integration
- `sophi-infra`: Ready-made plugins (PermissionGatePlugin, MetricsPlugin, BudgetTracker)
- Support for local models via Ollama and vLLM with `--provider openai-compat`
- Subagent delegation with Markdown-based agent definitions
- Session branching, checkout, and context compaction (`/compact` command)
- Architecture deep-dive in `doc/Architecture.md`
- README with three primary use cases (CLI, HTTP server, embedded SDK)
- Contributing guidelines and governance documentation
- Contributor Covenant Code of Conduct

[Unreleased]: https://github.com/shukriev/SoPhi/compare/cli-v1.5.2...HEAD
[1.5.2]: https://github.com/shukriev/SoPhi/compare/cli-v1.5.1...cli-v1.5.2
[1.5.1]: https://github.com/shukriev/SoPhi/compare/cli-v1.5.0...cli-v1.5.1
[1.5.0]: https://github.com/shukriev/SoPhi/compare/v1.4.0...cli-v1.5.0
[1.4.0]: https://github.com/shukriev/SoPhi/compare/v1.3.1...v1.4.0
[1.3.1]: https://github.com/shukriev/SoPhi/compare/v1.3.0...v1.3.1
[1.3.0]: https://github.com/shukriev/SoPhi/compare/v1.2.1...v1.3.0
[1.2.1]: https://github.com/shukriev/SoPhi/compare/v1.2.0...v1.2.1
[1.2.0]: https://github.com/shukriev/SoPhi/compare/cli-v1.1.1...v1.2.0
[cli-v1.1.1]: https://github.com/shukriev/SoPhi/compare/cli-v1.0.1...cli-v1.1.1
[cli-v1.0.1]: https://github.com/shukriev/SoPhi/compare/cli-v1.0.0...cli-v1.0.1
[cli-v1.0.0]: https://github.com/shukriev/SoPhi/releases/tag/cli-v1.0.0
[1.0.0]: https://github.com/shukriev/SoPhi/tree/655d5cd4
