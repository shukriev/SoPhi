# The terminal agent (sophi-cli)

[← Back to the README](../README.md)


Run a chat session in your terminal, backed by a local model, with persistent
sessions you can branch and resume.

Quick start: start Ollama or LM Studio (with a model loaded), then run `sophi`.

```bash
OLLAMA_CONTEXT_LENGTH=16384 ollama serve & ollama pull qwen3:8b   # or load a model in LM Studio
mvn -pl sophi-cli -am package
java -jar sophi-cli/target/sophi-cli-1.0.0-SNAPSHOT.jar
```

SoPhi probes llama.cpp (:8080), LM Studio (:1234) and Ollama (:11434), uses a model the
server has in memory (else the first one it lists), and reads the context window the
server loaded it with. Ollama's own default window is 4096 tokens, smaller than SoPhi's
tool definitions alone, hence `OLLAMA_CONTEXT_LENGTH` above.

To use Claude instead:

```bash
export ANTHROPIC_API_KEY=sk-ant-...
sophi --provider claude --model <claude-model-id>
```

Options:

```bash
sophi --session <id>          # resume an existing session
sophi --model <name>          # model (local: defaults to a model the server has loaded; required otherwise)
sophi --sessions-dir <path>   # where session JSONL files live (default: ~/.sophi/sessions)
sophi --agents-dir <path>     # directory of subagent definitions (default: ~/.sophi/agents)
sophi --profile <name>        # start with an agent profile (see Profiles below)
sophi --system "<prompt>"     # system prompt for every turn
sophi --provider <name>       # 'local' (default: finds llama.cpp, LM Studio or Ollama), 'openai-compat', or 'claude'
sophi --base-url <url>        # local: skip discovery and use this server; required for openai-compat
sophi --context-window-tokens <n>  # override the window (local: read from the server; openai-compat 8192; claude 200000)
sophi --api-key <key>         # optional; falls back to SOPHI_API_KEY (keeps it out of `ps`), then ANTHROPIC_API_KEY for claude
sophi --memory                # enable long-term memory (see docs/learning-and-memory.md)
sophi --embedding-model <m>   # embedding model for --memory (local: a loaded multilingual-e5-large-instruct, else nomic-embed, is used if present)
sophi --embedding-base-url <url>   # embeddings endpoint (defaults to --base-url)
sophi --embedding-dimensions <n>   # vector size (1024 multilingual-e5-large-instruct, 768 nomic-embed-text, 1536 OpenAI; default 1536)
sophi --reports-dir <path>    # where reports are saved and searched (default: ~/.sophi/reports)
sophi --hub-port <port>       # port a running companion's hub listens on (default: 8765)
sophi --no-remote             # don't register with a running companion's hub for this session
```

Other servers and models:

```bash
# A specific model on the local server SoPhi finds
sophi --model qwen2.5:7b

# Any other OpenAI-compatible server, e.g. vLLM
sophi --provider openai-compat --base-url http://localhost:8000/v1 --model Qwen/Qwen2.5-7B-Instruct
```

In-session slash commands:

```
/help       list the commands
/list       list saved sessions
/branch     print the active branch (entry ids + roles)
/checkout <entry-id> [--files]   jump to a different point in the session tree; --files also restores the files
/undo       restore the files the last tool round changed (asks first)
/revert <entry-id>   restore the files changed from that entry on
/compact    summarize older turns to shrink context
/good       rate the last reply as good (feeds the learning system)
/bad [reason]   rate the last reply as bad, optionally saying why
/schedule [list|log|run <id>|test <id>|pause <id>|resume <id>|remove <id>]   manage scheduled/goal tasks
/goal [--check "<command>"] <task>   explicit multi-step planning, with a preview before running
/plan <goal>   break a goal into steps and run them one by one
/calendar [list [days]|get <id>|create <description>|delete <id>|calendars]   manage calendar events (macOS)
/skill [list|<id>]   list installed skills, or load one into the session
/auto       toggle auto mode: low-risk tool calls run without asking (not under --god-mode)
/permissions [trust]   list permission rules; trust activates the project's allow rules
/settings [key [value]] open the settings menu, or show or set one setting
/model [id]              show the model and its window, or switch to another one
/jobs [kill <id>]        list background bash jobs, or stop one
/search <words>          find past sessions, and saved reports, that mention every word (the model has the same search as `session_search`)
/research <question>    research it, cite sources and save a report (one turn)
/reports [words]        list your newest saved reports, or search them
/day                    what is still ahead today (same as `sophi day`)
/feedback [list|delete <id>]   inspect and manage explicit feedback records
/lessons [list|archive <id>|forget <id>]   inspect and manage learned lessons
/memory [list|show <id>|threads|profile|why]   browse Jane's Theory memory (needs --memory)
/update                 install the newest SoPhi, then /restart to run it
/restart                restart SoPhi in this terminal, continuing this chat
exit / quit  end the session
```

**Console.** Tool calls print as one compact row each, with the result on the line below. While the model thinks you see a spinner, then a `◇ Thought for 3.2s` line; Ctrl+O at the prompt shows the last turn's thought in full. Colours come from one palette; `NO_COLOR` turns them off. The screens are listed in [cli-console.md](cli-console.md).

**Goal checklist.** While a `/goal` runs, a live checklist shows `Plan · 2 of 6`, the elapsed time and model, a progress bar and one row per step (`✓` done with its time, `◉` running, `○` waiting, `✗` failed), with the current tool under the running step, a retry note when a step escalates and a `↻` row when the plan is replaced. Each finished step's output goes to the scrollback with a `✓` or `✗ ... failed: <message>` line, and each replan is printed once as a `↻ Replanned after step N: <reason>` line. The final checklist is printed once when the goal ends, also when the output is piped (plain, no hint, a step still running shown as stopped); a goal that fails ends with a `goal: failed` line. Esc stops the goal at once. With more steps than fit the terminal, finished steps fold into `N steps done`, steps outside the window become `… N more` above and below, and older replans fold into one `↻  N replans` row; the checklist is never taller than the terminal.

**Prompt keys.** A prompt that needs you is a lettered block: a `●` title, the options as `[A] Allow once`, `[B] ...` down to the last letter, which never grants (Deny for a permission, Stop for a stuck loop, Cancel for `/goal`; `ask_user` has no deny option), and one hint line. Answer with the letter (by position); `y` and `n` still work. Enter and Esc deny, never grant. "Allow for this session" names what it allows, lasts until `sophi` exits and is never written to disk; "Always allow" saves the rule to `.sophi/permissions.json`. For `manage_scheduled_task` the rule names the kind of call (`create check http`, `update check http target`); a command check's create or command change never offers it. An "Always allow" saved for `manage_scheduled_task` before this release is tool-wide and still applies to every other call; remove it from `.sophi/permissions.json` to be asked again. A batch prompt (several actions in one round) also offers "Show every diff". Colour levels paint the key instead of bracketing it. At the `you ›` prompt, typing `/` lists the slash commands that match under the line, narrowing as you type; Tab completes the command word. SoPhi's replies start with `sophi ›`.

**Audit log.** The CLI appends every tool call, approved or denied, to `~/.sophi/audit.jsonl`, one JSON line each: `ts`, `actor`, `tenant`, `session`, `tool`, `risk`, `args`, `decision`, `rule` (what decided: `user`, `grant`, `policy`...), `outcome` (`ok`, `error`, `denied` or `cancelled`), `result` and `durationMs`. Secrets in args and results are redacted. Scheduled tasks are audited too, and so are calls from external MCP clients to `sophi mcp-serve` (actor `mcp:<client name>`, or `mcp-client` when it gives none; `rule` `safe` or `deny-all`). In the SDK, `RuntimeBuilder.auditLog()` turns it on, or `audit(sink)` takes your own `AuditSink`.

Known limits of the audit log:

- Redaction is pattern-based and best effort.
- `args` and `result` keep a bounded sample (4,000 and 500 chars) and redaction work per entry is capped. Past the cap, the rest of each object or array, keys and values alike, is replaced by one `"…": "[…]"` (or `"[…]"`) marker.
- Arguments that aren't JSON get the weaker text redaction, so numeric secrets and secrets under unfamiliar key names can survive.
- A string value that starts with `{` or `[` (after whitespace, a BOM or a code fence) is redacted as JSON, up to 3 levels deep; if it doesn't parse (a cut JSON document) it is logged as `[unredactable]`. Other strings, such as code containing `{"a": 1}`, keep text redaction. A whole argument that isn't JSON but contains `{"` or `["`, such as a raw `curl -d '{...}'`, is logged as `[unredactable]`.
- A numeric secret under an ordinary key name (e.g. `{"pin":123456}`) is logged as-is; numbers over 64 digits show as `[…]`.
- Keys that redact to the same text (two GitHub tokens used as keys, say) are numbered `#2`, `#3`, so no value is lost.
- A value that can't be redacted safely is logged as `[unredactable]`.
- Secrets in shapes the patterns don't know (custom formats, encoded or split values) can still appear.
- Calls made through sophi-web are not audited yet.
- A call cancelled before it starts (e.g. during confirmation) has no entry.

**Guardian (opt-in).** With `guardian` on in `/settings` (or `--guardian` for one run), a destructive call about to run without your approval (an allow rule, a grant, auto mode or `--god-mode` let it through) is first shown to the model, which answers allow, ask or deny. Ask sends it to you as an ask rule would; deny refuses it and tells Sophi why. If the review fails or times out, you are asked. It never allows anything a rule or you refused, and never reviews a call you just approved. It uses the session's model unless `guardian-model` names another. Each verdict is in that call's audit entry as `guardian` (`deny: <reason>`, redacted). In the SDK, `RuntimeBuilder.guardian(model)`. Not yet applied to `sophi schedule` runs or `/plan`.

**Permission rules.** `~/.sophi/permissions.json` (global) and `.sophi/permissions.json` (project) hold a JSON list of `{"tool", "pattern", "effect"}`, where `effect` is `allow`, `ask` or `deny`. `tool` and `pattern` are globs: `*` matches anything, including `/`, and `\*` is a literal star. A rule without `pattern` covers every call of that tool.

```json
[
  {"tool": "bash", "pattern": "rm *", "effect": "deny"},
  {"tool": "bash", "pattern": "git status", "effect": "allow"},
  {"tool": "write_file", "pattern": "secrets/*", "effect": "deny"},
  {"tool": "read_file", "pattern": "/Users/you/.ssh/*", "effect": "deny"}
]
```

The order is deny, then ask, then allow, then the usual risk tiers and confirmation. A deny rule also blocks under `--god-mode` and in `mcp-serve`; an ask rule always sends the call to a person, also in auto mode and under `--god-mode`. What a pattern is matched against:

- `bash`: each part of the command, after splitting on `&&`, `||`, `;`, `|`, newlines, `$( )`, backticks and subshells. A call is allowed only if every part is.
- `read_file`, `write_file`, `edit_file`, `apply_patch`, `grep`, `glob`, `move_file`, `delete_file`: the path, relative to the project root when inside it (`./.env` and `src/../.env` both give `.env`), otherwise the absolute path.
- `fetch_url`: the URL.
- `invoke_claude_code`: the absolute real path of `project_path` (symlinks resolved), so "always" allows exactly that project.
- Other tools have no subject, so only a rule without `pattern` applies.

A project file can come from a cloned repo, so its `allow` rules do nothing until you trust them: `/permissions` lists them, `/permissions trust` activates the current ones (kept in `~/.sophi/permissions-trust.json`). Project `deny` and `ask` rules always apply. When a prompt can offer it, answering `a` (always) appends a project `allow` rule for exactly that command or path to `.sophi/permissions.json`, shows it first, and trusts it. A command with `*` in it is written escaped, so it only matches itself. A malformed rules file stops startup with an error naming the file, because ignoring it would drop deny rules silently.

In the SDK, `RuntimeBuilder.permissionRules(projectRoot)` loads the same files, or `permissions(rules)` takes a `PermissionRules` you built.

Known limits of permission rules:

- Bash matching is textual. A command that can't be split (a heredoc, an unterminated quote), or whose command word is quoted, escaped or a variable (`\rm`, `"rm"`, `r''m`, `$RM`, `{rm,x}`), is treated as unknown: denied when any `bash` deny rule exists. Wrappers and paths are not seen through: `/bin/rm`, `command rm`, `env rm`, `exec rm`, `sudo`, `xargs`, `bash -c` and `eval` must be named in the patterns.
- A bash part with an output redirect, or with a `NAME=value` prefix (`LD_PRELOAD=x git status`), is never allowed by a rule; it goes to the normal confirmation. Deny rules still see the command after the prefix. Redirects to `/dev/null` and `>&N` don't count, so they don't block an allow rule.
- `~` is not expanded in rule patterns; write absolute paths.
- Path subjects resolve symlinks and the on-disk case, so a path is matched as its real path. Patterns for paths outside the project must use the real path: on macOS `/private/etc/*`, not `/etc/*` (same for `/tmp` and `/var`). A symlink to a missing file can't be checked, so it fails closed.
- URL subjects are normalized (scheme and host lowercase, no userinfo or default port). Only the requested URL is checked, not its redirects.
- In `mcp-serve` an ask rule refuses the call, since nobody is there to answer.
- A scheduled daemon takes its project rules from the directory it was started in.
- sophi-web doesn't apply rules yet.
- Rules are not a sandbox: the real containment is a sandboxed backend.

**Sessions.** Each session is a JSONL file under `~/.sophi/sessions` that only grows: a save appends the entries that are new or changed, so saving a long session costs the same as a short one. A crash mid-write loses at most the last, partial line. The checked-out entry is saved too, so `--session <id>` resumes where `/checkout` left you, not at the last entry.

**Reports and your day.** In the chat, `/research <question>` runs one turn that researches, cites and saves a report, `/reports [words]` lists or searches them and `/day` shows your day; `/search` also lists matching reports after the sessions. Outside the chat, `sophi reports` lists your newest 20 saved reports (`date  id  title  (n sources)`, plus `unverified` when no checked source backs it: no sources, a `memory:` source, or a scheduled run's fallback), `sophi reports show <id>` prints one, and `sophi reports <words>` searches them (every word must match). `sophi day` shows what is still ahead today: calendar events, scheduled tasks, promises, plans waiting for you and today's reports, with a short lede from the model when one answers; from 18:00 it covers tonight and tomorrow. A calendar that can't be read leaves the day without events and ends with a `(calendar unavailable: ...)` line. Unlike `sophi briefing` it starts no new briefing window. `sophi briefing` itself now ends with a Today section (the calendar and the scheduled tasks still ahead). Reports live in the folder set by `reports-dir` (a TOOLS row in `/settings`, or `--reports-dir`; default `~/.sophi/reports`, `~` allowed); scheduled runs read the saved setting.

**Schedule settings.** Three rows in the TOOLS group of `/settings` configure checks (see [schedules](schedules.md#checks-and-alerts)): `schedule-workdir` (the folder the background scheduler runs in), `alert-channels` (default channels for new checks, comma-separated: `hub`, `desktop`, `discord`, `telegram`) and `alert-telegram-chat` (the Telegram chat id). Webhook and bot tokens are secrets and stay in the Keychain or env vars. `sophi schedule run <id>` runs one task now, logged and alerting like a scheduled run; `sophi schedule test <id>` probes a check once and says what a run would do, logging and sending nothing; `sophi schedule install-cron` prints the crontab line. `sophi doctor` checks the scheduler and its log.

**Updates.** When a newer release is out, `sophi` says so in one line under its banner: `SoPhi 1.6.0 is out (you have 1.5.0) · /update`. It asks GitHub's release list at most once a day (a failed try counts too), in the background (the answer shows from the next start), with a plain request that carries nothing about you or your machine; a development or snapshot build never asks. `update-check` in the DISPLAY group of `/settings`, or `--no-update-check` for one run, turns it off. `sophi update` (or `/update` inside a session) checks right away: a one-liner install on macOS or Linux gets the new jar (checksum checked; the old one stays if anything fails), a Windows one-liner install gets the PowerShell line to run, and a `.pkg` install downloads the matching installer to `~/Downloads`, checks it and opens it, a `.msi` install does the same with `msiexec` (inside a session `/update` only downloads the `.msi`, and `/restart` installs it and reopens the chat), a `.deb` install is downloaded and gets the `sudo apt install` line (a Linux jar somewhere else gets the `get-sophi.sh` line). Restart any other `sophi` still open after updating: it keeps running the old version until it exits.

**Runbooks.** A runbook is a saved change plan you run again with new inputs; no model is called, and a run always ends at a pending plan you approve.

| Command | Does |
|---|---|
| `sophi run <name> [--<input> value ...]` | Looks things up and makes the plan. In a terminal it asks for a missing input, shows the plan and replays it on your choice. Piped, it saves the pending plan, prints `Saved for approval: sophi plans approve <id>` and exits 0. A run that stops prints the reason and exits 2 (a run with nothing to change exits 0); a missing connector's stop names the server to add. A typo'd input stops before anything runs. `sophi plans` now also loads your permission rules. `--param k=v` also works. |
| `sophi runbooks [list]` | `name  vN  inputs  description` |
| `sophi runbooks show <name>` | The YAML, then where each argument comes from |
| `sophi runbooks save <plan-id> <name> [input=value ...]` | Saves a plan as the next version, or says why it can't |
| `sophi runbooks remove <name>` | Deletes the file; its versions are kept |

In the interactive session, `/run <name> k=v ...` does what `sophi run` does and reviews the plan in place, and `/runbooks` lists them; `/runbooks save <name> k=v ...` saves this session's newest plan that no runbook made. When a plan that no runbook made ends done, a muted line shows the save command.

**Status bar.** In a terminal, the last row stays put and shows what SoPhi is doing: `● Running · <tool or step>`, `● Needs you · permission` (also `plan`, `answer`, `stuck`, `3 actions`) or `● Idle`, then the permission mode (`Ask before writes`, `Auto · low-risk runs` or `God mode`), `Plan first · <mode>`, and `Context · 18% of 32k` once a model round has reported its tokens. Piped runs, `--mode rpc` and `--mode acp` never get one. If a crash or `kill -9` leaves the last row reserved, run `reset` in the shell. Turn it off with `status-bar` in `/settings` or `--no-status-bar` for one run; do that if your terminal or multiplexer redraws the last row badly, or if you copy the whole screen into logs.

**Settings.** `/settings` opens a menu of every `sophi` start flag, in groups (MODEL, SAFETY, TOOLS, MEMORY, DISPLAY, CONNECTIONS), one row each with its label, value and flag name: ↑↓ moves, Enter flips an on/off setting, steps through a choice or edits a value in place, `d` resets one to its default, Esc closes. Each change is saved to `~/.sophi/settings.json` and used as that flag's default from then on; a flag you type still wins for that run (every on/off flag has a `--no-…` opposite for that), and the help line under the menu says whether the selected value came from a flag, the file or the default. The sandbox, network, Docker image, auto mode, model, cost budget and status bar change the running session at once; the help line marks the rest "(applies next start)". API keys, `--session` and `--god-mode` are never saved, and a value in the file that doesn't fit is skipped with a warning rather than stopping `sophi`. Without a terminal, `/settings` lists them, and `/settings <key> <value>` sets one.

**Models and cost.** Each reply ends with a faint line showing the prompt size and the tokens the turn wrote. On a cloud provider it adds what the turn and the session cost: `claude-x · 12.3k in · 820 out · $0.0412 this turn · $0.31 session`. On a local model it shows the speed instead (`· 38 tok/s`). Prices, context windows and capabilities come from a [models.dev](https://models.dev) catalog. A snapshot ships with Sophi, and `sophi` refreshes it in the background at most once a day into `~/.sophi/models.json`; `--no-catalog-refresh` keeps it offline. Entries in `~/.sophi/models.local.json` (the same compact form) override it. A cloud model's window comes from the catalog unless you pass `--context-window-tokens`. A local model's window always comes from its server; the catalog gives only its base model's capabilities, and warns at start when that base model can't call tools. `sophi models <query>` looks a model up, and `sophi models --refresh` downloads the catalog now. `--max-cost-usd 5` (or the `max-cost-usd` setting) stops the session once its requests have cost $5, including `/goal`, `/plan`, subagents and compaction; the turn ends with what it did so far, and raising the budget lets the next turn run. The session total counts this run only. `/model <id>` switches the model from the next turn, within the same provider (a local server must list it), and the window follows the new model. In the SDK: `RuntimeBuilder.modelCatalog`, `priced`, `budget(maxUsd)`, then `SophiRuntime.costMeter` and `switchModel(model, window)`.

**Sandbox.** `bash` runs unsandboxed by default. `--sandbox seatbelt` (or the `sandbox` setting) runs each command in macOS's sandbox: it can read anywhere but write only to the workspace, temp folders and tool caches. `--sandbox docker` runs commands in one container per session that shares only the workspace (mounted at the same path), with all capabilities dropped and CPU, memory and process limits; `--docker-image` picks the image (default `buildpack-deps:bookworm-scm`). `--no-network` blocks the network in either, name lookups included. Under seatbelt, commands can't reach Docker's socket either, since a container they started could see the whole disk. Switching to Docker starts the container straight away, so the first image pull happens then. A mode this machine can't run is refused with the reason. Path checks that flag commands reaching outside the workspace still apply in every mode. In the SDK, `SophiRuntime.bashSandbox.set(...)` switches it.

**Questions.** When Sophi is blocked on a decision that's yours (a preference, a choice between approaches) it asks with `ask_user`: the question prints with numbered options; type a number or a reply and press Enter, or Esc to skip. Only in an interactive terminal; scheduled runs that ask time out after 4 minutes and carry on. In the SDK, `RuntimeBuilder.askUser(asker)`.

**Desktop.** In an interactive terminal Sophi can `notify` you when something long finishes (a macOS notification, `notify-send` on Linux, otherwise a terminal bell), read and write the clipboard (`clipboard_read` asks first unless auto mode allows it), and `open` an http(s) URL or an existing file in its default app. `open` won't launch programs: it opens only documents and media (web pages, PDFs, text, office files, images, audio, video); folders, executables, scripts, shortcut files and installers are refused. In the SDK, `RuntimeBuilder.desktop(desktop)`; a host passes its own `Desktop` to route these elsewhere.

**Todo list.** For a task with several steps the model keeps a checklist with the `todo` tool; the CLI prints it in gray under any turn that changed it. It is stored in the session and each turn shows the model its latest state, so it survives `/compact`, resume and `/checkout`. In the SDK, `currentTodos(session)` reads it.

**Background jobs.** `bash` with `background: true` starts a long-running command (a dev server, a watcher, a long build) and returns at once with a job id; the model reads its new output with `bash_output` (which can wait up to 120 s for more) and stops it with `bash_kill`. At most 8 run at once. `/jobs` lists them and `/jobs kill <id>` stops one. Every job is killed when Sophi exits. Output goes to `~/.sophi/jobs/<pid>/`. Under the Docker sandbox, background jobs are refused for now. In the SDK, `SophiRuntime.jobs`; `RuntimeBuilder.jobsHome` moves the logs.

**Undo.** Before each tool round that changes files, the CLI snapshots the workspace into a shadow git repo under `~/.sophi/checkpoints` (your own repo is untouched). `/undo` and `/revert` show what they would restore and ask first. When a turn changed files, its reply ends with a `Changed` list of the files changed since the turn's first tool round, including any you edited meanwhile (up to ten rows, then `… N more`; one row per file with its added and removed lines, and `new` or `deleted`) and the command that undoes it: `/undo` when one round changed them, `/revert <id>` with the first round's id when several did. `move_file` and `delete_file` are undoable too: deletes go to `~/.sophi/trash`. Bash commands that reach outside the workspace can't be undone and are listed as warnings. In the SDK, `RuntimeBuilder.checkpoints()` (needs `builtinTools`) turns snapshots on and `SophiRuntime.fileRestorer` does the restoring.

The terminal redraws in place while a turn streams, instead of scrolling
line by line:

- **Live output** — streamed tokens and tool-call status update a single in-place region.
- **ESC to interrupt** — cancel a turn mid-stream; the partial reply is kept, tagged `[interrupted]`, and the prompt returns immediately.
- **Type while it works** — Enter sends a steer Sophi reads before its next step; Alt+Enter queues a follow-up for after it answers; ESC puts unsent text back at the prompt. Ctrl+T toggles the token view. A multi-line paste stays one message. An approval that opens while you're typing waits until you stop for half a second, so a key mid-message never answers it. Steering from the companion or the web comes later.
- **Multi-line input** — end a line with `\` to continue on the next line, same convention as bash.
- **Non-interactive fallback** — piped stdin or non-TTY output drops to plain line-mode automatically, so scripted usage still works.

**Subagents:** `--agents-dir` points at a directory of Markdown files, each
describing a subagent the CLI can delegate a task to mid-session:

```markdown
---
name: researcher
description: "Looks things up without touching any files"
allowedTools: [read_file, web_search]
---

You are a research assistant. Investigate the task and report findings
concisely. You cannot modify any files.
```

The frontmatter's `name` and `description` are what the main agent sees when
choosing which subagent to delegate to; the Markdown body becomes that
subagent's system prompt. Delegation nests up to 3 levels deep by default.

**Profiles:** a profile is a named setup in the same file format, kept in
`~/.sophi/profiles/<name>.md`: a model and provider, text added to the system
prompt, the tools it may use (`*` as wildcard; none listed = every tool), a
permission mode (`ask`, `auto`, `god`), plan-first, skills and knowledge store
names. `sophi profile list|show|create|edit|remove` manages them, e.g.
`sophi profile create research --tools "web_search,fetch_url,read_file" --mode ask --prompt "Cite sources."`;
deny and ask `rules` are edited in the file. `sophi --profile research` starts
with it: a flag you type beats its model or provider, and it beats your saved
settings. A profile only narrows: the mode is the lower of yours and its, plan-first
the stricter, its rules add to yours, and tools it doesn't list are never loaded,
MCP ones included. A task created in a profiled chat carries the profile and
runs narrowed by it; updating an existing task from such a chat leaves its profile as it was.
`sophi schedule profile <task-id> <name>` (or `--none`) sets it, and a task whose profile is gone fails instead of running without it. Knowledge
stores are kept by name only until they ship. Works the same on macOS, Linux and Windows.

**Remote monitoring:** if `sophi-companion` is running, every `sophi-cli` session registers
with its embedded hub automatically — the companion's Sessions tab shows it live, and you can
send it a message or answer its confirmation prompts from there. No companion running, or
`--no-remote` passed: behaves exactly as before, no difference. See ADR-023.

**In your editor (ACP):** `sophi --mode acp` speaks the [Agent Client Protocol](https://agentclientprotocol.com)
(protocol version 1) on stdin/stdout, so Zed and other ACP clients can drive Sophi. In Zed's `settings.json`:

```json
{
  "agent_servers": {
    "Sophi": {
      "type": "custom",
      "command": "sophi",
      "args": ["--mode", "acp"]
    }
  }
}
```

Sophi works in the directory Zed starts it in (the project root) and asks before risky tool calls through
Zed's allow/reject prompt. Not supported yet: loading past sessions, images, MCP servers passed by the editor
(use the project's `.sophi/mcp.json`), and the editor's own file and terminal access (Sophi uses its own tools).

**Good for:** local dev-tool style usage, exploring the agent loop, quick
one-off tasks — same category as a REPL.

