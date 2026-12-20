# ADR-043: Checks run without a model

**Date:** 2026-12-20
**Status:** Accepted

## Context

Users want Sophi to watch a health URL, a log or a command and tell them when it breaks. The scheduler already
runs prompts on a timer, but a prompt run needs a model server, costs tokens every minute, and a small local model
can misjudge a plain number. The moment something is down is also the moment the model server (often on the same
machine) is most likely to be down too.

## Decision

1. **A steady run never calls a model.** `TaskMode.Check` takes one reading through `AgentLoop.callTool`
   (the internal `check_probe` tool, or `bash` for commands), compares it with a pure `Threshold`, and works out
   the event from the task's previous `RunRecord`s in `runs.jsonl`: steady, firing, or resolved.
2. **An alert never depends on a model.** Firing and recovery go out first. A firing alert is then explained by
   one optional call (at most 2 sentences, `reasoningEffort = "none"`, 200 tokens, 60 s) with the scheduler's own
   model. With no model server the provider is `UnavailableProvider`, the explanation is skipped and the alert
   still sends. There is no fallback model, and never a cloud default.
3. **Alert once per change.** Firing once, recovery once with how long it was bad; `confirm_runs` bad readings
   in a row must come first. No repeat reminders.
4. **Channels are plain senders.** `hub`, `desktop`, Discord webhook, Telegram bot. Secrets stay in the Keychain
   or env vars. A failed send falls back to desktop and counts as a warning in the scheduler tick line.
5. **Every model request of a run goes through a per-run `UsageTally`**, which enforces per-task token and
   dollar caps (creation defaults 20,000 tokens, 0.10 USD for a priced model).
6. **Untrusted text** (task names, command output, probed evidence) is passed through `oneLine`/`modelLine`
   before it reaches a terminal, a log or a channel.

## Consequences

- A check costs a few milliseconds and no tokens while steady, so one-minute intervals are fine: a steady record keeps no evidence, each run reads its history once, and `runs.jsonl` is kept under 10 MB.
- A check cannot judge anything it cannot express as a number or a match; that stays a prompt task.
- Checks refuse `tool_grants` and `mcp_servers`: one probe, one implied grant.
- The scheduler log is the only evidence a tick ran; `sophi doctor` reads it by content, so idle ticks neither
  clear nor count against a standing problem.
- Not done: repeat reminders, escalation, and alert acknowledgement.
