# Live checks before a release

Unit tests use scripted models. These checks run the real thing: a real model, a
real terminal, real MCP servers. Run them against the release candidate jar
(`java -jar sophi-cli/target/sophi-cli-*.jar`, shown as `sophi` below) before
tagging, in a scratch project folder. A failure becomes an issue before the tag.

Fill in the last column when a check passes: date and `sophi --version`.

| # | Area (PR) | Do this | Expect | Last passed |
|---|---|---|---|---|
| 1 | Version | `sophi --version` | `sophi version X.Y.Z`, the tag's version | |
| 2 | Local model (#127) | Start LM Studio, Ollama or llama.cpp with a model loaded, then `sophi` | Finds the server with no flags; the status line names the loaded model | |
| 3 | Cost (#145) | `sophi --provider claude --model <id> --max-cost-usd 0.01`, ask for a long answer | A per-turn usage line with a cost; the session stops with a budget message | |
| 4 | Model switch (#145) | In a session: `/model <other id>`, then ask something; then `/goal <small goal>` | The reply and the goal both use the new model | |
| 5 | Undo (#130) | Ask Sophi to edit a file, then `/undo` | The file is back as it was | |
| 6 | Scheduled undo (this release) | In a project folder: `sophi schedule` a one-off task that edits a file, `sophi schedule run-due`, open the run's session and `/undo`. Then run `sophi schedule run-due` from your home folder | The file is back as it was. From the home folder, the scheduler prints that checkpoints are off (too broad) | |
| 7 | ask_user (#147) | Ask something ambiguous ("rename the config file") in a folder with two config files | Sophi stops and asks with numbered options; Esc skips | |
| 8 | Desktop tools (#147) | Ask: "notify me when done", "copy 'hello' to the clipboard", "open https://example.com" | A notification; `hello` on the clipboard; the page opens. A script path given to `open` is refused | |
| 9 | Stored secret (#149) | `sophi secret set demo`, use `${secret:demo}` in a stdio server's `env` in `.sophi/mcp.json`, call one of its tools | The server gets the value; it is masked in the result and in `~/.sophi/audit.jsonl` | |
| 10 | MCP sign-in (#149) | `sophi mcp login <server>` against a real OAuth server (Sentry, Linear), call a tool; again after the token expires | The browser sign-in completes; calls work; renewal is silent | |
| 11 | Plan-first (#150) | With an MCP server that changes things, ask for a change; then `/goal` with one | A plan to approve instead of the change; approving replays it; `sophi plans` lists it | |
| 12 | Unattended deny (#154) | Schedule a task that needs a tool it was not granted | The run stops at the 3rd blocked call with the masked arguments | |
| 13 | Session search (#155) | `/search <word from an earlier session>` | That session is listed | |
| 14 | Setup local (#156) | `sophi setup local` on a machine without a model server | Lists the download and asks first; checksums verified; prints the `llama-server` command | |
| 15 | Skills lock (#158) | `sophi install` a skill, edit its file, start `sophi` | The edited skill is left out with a warning | |
| 15b | Other agents' skills (#159) | Put a `SKILL.md` skill in `~/.claude/skills/<name>/`, turn on the `other-agent-skills` setting, start `sophi` and ask for that skill's task | The skill is listed and used | |
| 16 | Hooks (#157) | A plugin jar (`sophi install`, see extending.md) whose `BEFORE_TOOL` hook vetoes `bash`; ask Sophi to run `ls` | The call is refused with the hook's reason | |
| 17 | Fallback (#160) | `--fallback-models <a>,<b>` with model `<a>` unloaded | The turn runs on `<b>` and says so | |
| 18 | RPC (#162) | `evals/playbook/run.sh <case-id>` | The case finishes with a `stopReason`; no stray confirmations | |
| 19 | ACP (#211) | Connect an ACP editor to `sophi --mode acp`, run a turn that needs approval | The editor shows the approval and the stop reason | |
| 20 | Export (#213) | `sophi export --html <session>` | One HTML file; secrets redacted | |
| 21 | Doctor (#192) | `sophi doctor` with the model server stopped | Names the missing server and how to start one | |
