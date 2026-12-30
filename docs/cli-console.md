# Console screens

The interactive console prints through one palette and a fixed set of screens. Each screen has a golden file in `sophi-cli/src/test/resources/console/`, and `ConsoleGoldenTest` fails when the real output stops matching it. This page lists the screens, the palette and the prompt rules, and says how a change keeps the private mockup in step.

## Screens

| screen | artboard | golden | produced by |
|---|---|---|---|
| startup header, with the octopus | Settings (top) | `header.dsl` | `header(octopus = true)` |
| startup header, `--no-octopus` or too narrow | none | `header-plain.dsl` | `header()` |
| tool rows + result | Main, Coding | `tool-rows.dsl` | `toolRow()` |
| working: small octopus + spinner | Coding | `working.dsl` | `StreamingTurnPresenter.renderFrame` (octopus on) |
| update notice, under the header | Settings (top) | `update-notice.dsl` | `UpdateCheck.notice` |
| permission, single | Permission | `permission-single.dsl` | `TerminalConfirmationPolicy` |
| permission, batch with diff | Coding (start) | `permission-batch.dsl` | `TerminalConfirmationPolicy` |
| plan-first review + results | PlanFirst | `plan-first.dsl` | `PlanReview` (playbook `console-2`) |
| runbook run | Runbook | `runbook-plan.dsl` | `PlanReview` |
| runbook stops or skips | RunbookStops | `runbook-stops.dsl` | `stopLines`, `PlanReview` |
| runbook save | Runbook | `runbook-save.dsl` | `saveReport` |
| goal checklist | Goal | `goal-progress.dsl` | `GoalRenderer.checklist` |
| settings menu | Settings | `settings.dsl` | `SettingsMenu.render` |
| end-of-turn changed files | Coding | `changed-files.dsl` | `changedFiles` |
| status bar, three states | all (footer) | `status-bar.dsl` | `StatusBar` |
| ask_user | Coding (`Commit this?`) | `ask-user.dsl` | `TerminalUserAsker` |
| schedule check run, test, list | AlertFires | `schedule-check.dsl` | `scheduleRunLines`, `ScheduleList` |
| create a check (permission) | CheckCreate | `check-create.dsl` | `TerminalConfirmationPolicy` |
| my day | MyDay | `my-day.dsl` | `paintDay` / `dayText` |
| reports list | Research | `reports-list.dsl` | `reportsAction` |
| `/restart` question, work still running | none | `restart-question.dsl` | `restartQuestion` |
| slash hints under the prompt | none | `slash-hints.dsl` | `paintedHints` |

The artboards are in a private canvas, "SoPhi CLI console mockup". It is not part of this repository.

## Palette

Roles are the `Role` enum in `Console.kt`. Colours are tuned for a dark background. Tinted backgrounds are blended onto `#100f30` and used only at truecolor. Plain text keeps the terminal's own foreground. `NO_COLOR` (set and non-empty) or a terminal that is not interactive, or one with no colour support, gets plain text.

| role | truecolor | 256 | 16 | no colour |
|---|---|---|---|---|
| `t` text | terminal default | default | default | plain |
| `m` muted | `#a49fc3` | nearest | gray | plain |
| `f` faint | `#8a85b0` | nearest | gray | plain |
| `p` lavender | `#c9a0e8` bold | nearest, bold | magenta bold | plain |
| `ok` | `#7ee0b5` | nearest | green | plain |
| `tool` | `#e8d4f8` | nearest | bold | plain |
| `code` | `#e8d4f8` on `#2a234a` | nearest, no background | cyan | plain |
| `rule` | `#443864` | nearest | gray | `-` instead of `─` |
| `ny` | `#f7b8d0` bold | nearest, bold | bright magenta bold | plain |
| `bar` | `#f0a0c0` | nearest | bright magenta | plain |
| `warn` | `#f5c26b` bold on `#3a2f3a` | nearest, bold, no background | yellow bold | in brackets |
| `del` | `#ff9d9d` | nearest | red | plain |
| `add` | `#7ee0b5` on `#1b243d` | nearest, no background | green | plain |
| `rm` | `#ff9d9d` on `#281b39` | nearest, no background | red | plain |
| `hunk` | `#7c95ff` | nearest | blue | plain |
| `key` | `#e8d4f8` bold on `#3b3b8f` | reverse | reverse | in brackets |
| `keyon` | `#14144a` bold on `#c9a0e8` | reverse bold | reverse bold | in brackets |

Glyphs are single-width and none is an emoji. The set is `✓ ✗ → ← ● ┃ ◇ ◉ ○ ↻ ↑ ↓ ⤷ ↪ ▰ ▱ › ─`, the `·` separator, the `…` that marks every cut, the braille spinner, and the half blocks `▀ ▄ █` the octopus is drawn with (role `oct` in goldens, shape only) (the `—` and `–` in some messages are punctuation, not glyphs); `ConsoleGoldenTest` fails on any other.

## Prompt grammar

Applies to every prompt that needs the user (permission single and batch, ask_user, the loop guard and the `/goal` run question do).

- The header names the ask: "SoPhi needs your approval to:", "Plan first · ...", "SoPhi asks ...".
- Deny is the last option.
- Enter and Esc never grant anything.
- At most one hint line.

## Golden format

A golden file is what the renderer prints at width 112 with the DSL palette, one line per row. The test helper `dslLines` turns the raw output into the normal form:

- A line is `role:text` segments joined by `|`, with no trailing `|`. Role names are the `Role` names in lower case.
- Unpainted text (column padding, the space after `✓`) is its own `t:` segment and is never folded into a neighbour.
- Adjacent segments with the same role are merged, and empty segments are dropped.
- Trailing spaces at the end of a line are trimmed, and a segment left empty by that is dropped.
- A blank line is an empty string.

## Keeping the mockup in sync

The canvas is private and CI cannot see it, so this is a manual step.

1. Run the CLI tests. When the output changed on purpose, regenerate the goldens with `-Dconsole.golden.update=true` and review the diff.
2. In the canvas, paste the golden lines verbatim into the array marked `/* golden:<name> */`, and export the canvas to a private folder outside the repository.
3. Run `MockupSyncTest` with `-Dconsole.mockup.dir=<folder>` (or set `SOPHI_CONSOLE_MOCKUP_DIR`). It compares every marked array with its golden line for line, and is skipped when no folder is set.

A new screen needs a row in the table above, a golden file and a marked array on an artboard. The pull request template has a checkbox for this.
