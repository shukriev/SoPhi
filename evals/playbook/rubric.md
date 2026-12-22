# Rubric

Claude fills one scorecard per run at `runs/YYYY-MM-DD-<case>-<n>.md`.

## Rules

1. **No evidence, no fault tag.** Quote the exact JSONL line (or `events.jsonl` line) that shows the
   failure.
2. **Exactly one fault tag and one prescription** per non-passing run.
3. **Delegation.** `delegate-1` asks for delegation explicitly: it passes only if `invoke_claude_code`
   was called, not denied, and the end state is correct. plan-4 and coding-4 are **outcome cases**:
   a correct end state passes however it was reached (solo is fine), and delegation is recorded in
   `results.tsv`. A plan-4/coding-4 *fail* where Sophi never tried to delegate gets
   `fault: missed-delegation`.
4. **`result=void` runs are not scored.** `run.sh` voids a run when Sophi did not start (no `ready` event),
   a `turn_ended` had `stopReason` Error (model backend), memory was requested but is off, the session
   touched `evals/playbook`, or `invoke_claude_code` was pointed outside the run dir (check that project for changes!). Fix the
   cause and re-run; void rows are excluded from A/B counts. A `/goal` whose run failed ends with
   `stopReason` Error, so it is voided like a backend error. An Exhausted, Declined or Interrupted `/goal` ends `Completed` with that `goalStatus`; run.sh prints `GOAL: <status>` and scores it `fail`, not void.
5. **`unclear`** is the only tag that triggers a Claude-backed re-run (command in `README.md`).
   Claude passes → retag `model-capacity`. Claude fails → retag with the harness fault it shows.

## Artifacts (art-d*, art-k*, art-s*)

The check only proves an artifact of the right kind was saved with at most 2 `Error: artifact source invalid`
results. Open it (`sophi artifacts open <id>` with `-Duser.home=<RUN>/home`) and mark it **accepted** or not:

- **Diagrams:** every element the prompt names is a node (or group); the edges make sense (direction, no dangling
  or invented steps); architecture groups are right (nothing in the wrong group); flowchart decisions are diamonds
  with labelled outcomes; a mindmap has the prompt's subject as its one root.
- **Decks:** six slides, on topic, the layouts the prompt asks for are used (a diagram slide pointing at a real
  diagram, a quote slide, a two-column slide, a dark theme).
- **Sheets (art-s\*):** every item and number the prompt gives is a row or cell, in sensible columns; totals, running
  totals, averages and line totals are formulas (not typed results) and compute the right values (`artifact_read`
  gives the values); no `#` error codes in the result.
- **Charts (art-s4, s5, s6, s8, s10):** the chart type asked for, drawn from the sheet (`sheet`, `x`, `series` name
  its columns), the right columns as series (s8: revenue and costs, not the profit or the quarter).
- Count the fix-up retries (invalid results before the saved one). Record valid, retries, accepted and a note per
  case in `evals/artifacts/RESULTS.md`. Never loosen these to reach the pass mark (8/10 per kind).

## Fault tags

| tag | prescription |
|---|---|
| `prompt` | a diff to the system prompt |
| `tool-description` | a diff to that tool's description or parameter schema |
| `missing-knowledge` | a lesson (`kind` ∈ tool_usage, environment, approach, user_context, preference + `text`) or a skill edit, placed in `home-seed/` |
| `harness-bug` | an issue describing the code defect; not fixed inside the run |
| `model-capacity` | none; mark the run as a Phase B candidate |
| `missed-delegation` | a lesson or prompt change about when to hand work to Claude Code (outcome cases only) |
| `too-slow` | the run hit the 20-min cap (`TIMEOUT` in the run output); usually means missed delegation or flailing — say which |
| `case-bug` | fix the case in `cases.sh`; discard the run |
| `unclear` | Claude-backed re-run, then retag |

## Scorecard template

    # <case> run <n> — <date>

    - RUN: <path>
    - outcome: pass | partial | fail
    - tool use (0–2): <n> — <one line why>
    - planning (0–2): <n> — <one line why>
    - efficiency: <tool calls made> vs <estimated minimum>
    - delegation: correct | missed | unnecessary | n/a
    - fault: <tag>            (omit on pass)
    - evidence: <quoted line> (omit on pass)
    - prescription: <the one fix, concrete enough to apply as-is> (omit on pass)
