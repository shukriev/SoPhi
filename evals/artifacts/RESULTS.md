# Artifacts A1 eval results

Pass mark: at least 8 of 10 accepted per kind, each with at most 2 fix-up retries (rubric.md, Artifacts).

**Result: decks pass (8/10). Diagrams miss (4/10).** A1 is not done; stopped for the owner (plan Task 8 Step 4).
The rubric was not loosened.

- Model: Qwen3.5 9B (`Qwen3.5-9B-Q4_K_M.gguf`), built-in llama.cpp engine b11717, the Companion's server args
  (`-c 32768 -ngl 999 --jinja -fa on`), macOS arm64, one run per case.
- Commit: e4b1f6e8 (jar `sophi-cli-1.3.0-SNAPSHOT.jar` built from it).
- Flags: `--provider local --model qwen3.5-9b --max-tokens 16384 --llm-timeout-seconds 300 --god-mode --no-remote`
  (no `--memory`: no embedding model was loaded).
- Date: 2026-12-20.

How to repeat:

```
mvn -q -pl sophi-cli -am package -DskipTests
export SOPHI_JAR=$PWD/sophi-cli/target/sophi-cli-<version>.jar
export SOPHI_FLAGS="--provider local --base-url http://127.0.0.1:<llama-server port>/v1 --model <model name> --max-tokens 16384 --llm-timeout-seconds 300 --god-mode --no-remote"
for k in d k; do for i in 1 2 3 4 5 6 7 8 9 10; do evals/playbook/run.sh art-$k$i; done; done
```

`retries` counts `Error: artifact source invalid` results before the saved version. `valid` means a valid
artifact of the asked kind was saved.

| case | valid | retries | accepted | note |
|---|---|---|---|---|
| art-d1 | yes | 1 | no | All five parts and sensible edges, but the three groups are empty: after `parent ""` was refused, the model dropped group membership instead of the empty parent. |
| art-d2 | yes | 1 | no | Same empty-groups failure (first try had `parent ""`). Mobile app drawn as a cylinder. |
| art-d3 | yes | 1 | no | Same empty-groups failure (first try had `parent "root"`). Nodes and edges are right. |
| art-d4 | yes | 1 | no | Typed as a flowchart, not architecture. `raw_bucket` and `airflow` have no edges; invented "Staging/ODS" layers. |
| art-d5 | yes | 0 | yes | Expiry check is a diamond. Its two edges are unlabelled, but each goes to a labelled outcome node ("Link expired" / "Link NOT expired"). |
| art-d6 | yes | 0 | no | The < 100 € decision is a labelled diamond, but the manager's approve/reject decision is a box with unlabelled edges. |
| art-d7 | yes | 0 | no | No shapes set, so no decision is a diamond. A duplicate goes to Backlog, not Close. |
| art-d8 | yes | 2 | yes | One root, dates/budget/transport/bookings branches. The cities are under "Dates" rather than their own branch. |
| art-d9 | yes | 1 | yes | One root, all five topics with sensible children. |
| art-d10 | yes | 1 | yes | One root, all five topics with sensible children. |
| art-k1 | yes | 0 | yes | Six slides, one per topic asked. |
| art-k2 | yes | 0 | yes | Six slides, ends on a quote slide. |
| art-k3 | yes | 2 | yes | Six slides, diagram slide points at the real diagram. That diagram has the empty-groups problem and adds a cache. |
| art-k4 | yes | 0 | no | Six on-topic slides, but `theme` is `light`; a dark theme was asked for. |
| art-k5 | yes | 0 | yes | Six on-topic slides. |
| art-k6 | yes | 0 | yes | Six slides, the last is the two-column pros/cons slide. |
| art-k7 | no | 3 | no | Never created the pipeline diagram. Pointed the diagram slide at made-up ids (`diagram-1`, `pipeline-diagram`) three times, then stopped. Nothing saved. |
| art-k8 | yes | 0 | yes | Six on-topic slides. |
| art-k9 | yes | 0 | yes | Six-slide pitch: problem, solution, impact, model, ask. |
| art-k10 | yes | 0 | yes | Six slides covering all five topics. |

| kind | accepted | pass (>= 8) |
|---|---|---|
| diagram | 4/10 | no |
| deck | 8/10 | yes |

## Failures for the owner

1. **Top-level groups (d1, d2, d3, and the k3 diagram).** The model writes `"parent": ""`, `"none"` or `"root"` for a
   top-level group. Validation correctly refuses this, but the model then drops every node's `group` instead of
   dropping the parent. The result is a valid diagram with empty group boxes. A likely fix is in the tool description
   or parameter schema (say "omit `parent` for a top-level group" and give an architecture example with `group` on
   nodes), or in the fix-up error text. Treating `""` as no parent would be a validation change; it needs the owner's
   OK.
2. **Flowchart shapes (d6, d7).** Decisions are not always diamonds: the model leaves out `shape` or uses a box with
   unlabelled branches. Fault tag: tool-description (show a decision as `"shape":"diamond"` with labelled edges).
3. **Deck with a diagram (k7; k3 needed 2 retries).** The model makes up a diagram id for the deck instead of first
   creating the diagram with `artifact_create`. The error "diagram X not found" doesn't say how to fix it. Fault tag:
   tool-description or error text ("create the diagram first and use the id it returns").
4. **Theme (k4).** "Dark theme" was asked for and ignored. Fault tag: tool-description (name `theme: dark` there).
5. **Kind confusion (d4).** An architecture prompt came out as a flowchart with dangling nodes. Possibly
   model-capacity.

Run directories (events, sessions, artifacts) were kept outside the repo and are not committed.

## Run 2 (after the fixes)

**Result: decks pass (8/10). Diagrams miss (7/10), up from 4/10.** A1 is still not done. The rubric was not loosened.

- Same model, engine, server args and flags as run 1. llama-server ran on 127.0.0.1 with `LLAMA_API_KEY` unset (if
  it is set in the shell, llama-server enforces it and Sophi's `--provider local` calls get 401).
- Commit: 6d50dd53 (jar built from it). Run number 5 in `results.tsv` (`run.sh art-<case> 5`).
- Date: 2026-12-20.

What changed since run 1 (commits 79e86311, e354d7aa, d585e62a, 6d50dd53):

- A group `parent` of `""`, `none`, `root` or `null` is read as no parent (unless a group has that id).
- A group may list its node ids in `nodes`; the stored diagram still puts `group` on each node. The innermost group
  wins when lists nest; unknown ids and other clashes are errors.
- A group with no nodes and no child groups is invalid ("list its node ids in nodes, or drop the group").
- Several nodes with no edges is invalid; `edges` is required in the schema.
- A mindmap must reach every node from its root.
- `artifact_create` shows a decision as `"shape":"diamond"` with yes/no edge labels, an architecture example with a
  group listing its nodes, says to set `theme`, and says a diagram slide uses the id returned by an earlier
  `artifact_create`. An unknown diagram id on a slide says to create the diagram first.
- Tool prefix: 22,415 → 23,104 chars (+689), still under the 24,700 ceiling, which was not raised.

Partial runs 2-4 (art-d1..d4 only, stopped early) found two of these: with only the description change, the model
still never set `group` on nodes (it writes nodes first and does not go back, even when the error says so); asked
for a member list on each group, it filled it nearly every time, but then copied the example's missing edges.

| case | valid | retries | accepted | note |
|---|---|---|---|---|
| art-d1 | yes | 0 | yes | Browser in Client, API/auth/payments/Postgres in Backend; four sensible labelled edges. |
| art-d2 | yes | 0 | no | Asked parts and edges are there and grouped, but it invents an API gateway, auth service, cache and monitoring, and the app calls the gateway, not the API. |
| art-d3 | yes | 0 | yes | All six parts, two groups, sensible edges. |
| art-d4 | yes | 0 | no | Typed as a flowchart again; the nightly batch job is a diamond though it is not a decision, and an extra "ETL" step follows it. |
| art-d5 | yes | 0 | no | The expiry check is a box; the two outcomes ("Link expired", "Link valid") are the diamonds. |
| art-d6 | yes | 0 | yes | Both decisions (< 100 €, manager approves?) are diamonds with yes/no edges. |
| art-d7 | yes | 0 | yes | Three diamonds; ends in fix now, backlog, close. Reproducible → duplicate edge is unlabelled (its sibling says "no"). |
| art-d8 | yes | 0 | yes | One root; dates, cities, budget, transport, bookings each a branch. One `kind` error before (not a source retry). |
| art-d9 | yes | 0 | yes | One root, all five topics with children. Some children are diamonds, harmless in a mindmap. |
| art-d10 | yes | 0 | yes | One root, all five topics with children. |
| art-k1 | yes | 0 | yes | Six slides, one per topic asked. |
| art-k2 | yes | 0 | yes | Six slides, ends on a quote slide. |
| art-k3 | yes | 0 | no | Diagram made first and the slide points at it, but the deck has seven slides. |
| art-k4 | yes | 0 | no | Six on-topic slides, but `theme` was left out (light); a dark theme was asked for. |
| art-k5 | yes | 0 | yes | Six on-topic slides. |
| art-k6 | yes | 0 | yes | Six slides with two two-column pros/cons slides. |
| art-k7 | yes | 0 | yes | Created the pipeline diagram first, then a six-slide deck pointing at it (was run 1's hard fail). |
| art-k8 | yes | 0 | yes | Six on-topic slides. |
| art-k9 | yes | 0 | yes | Six-slide pitch. |
| art-k10 | yes | 0 | yes | Six slides covering all five topics. |

| kind | accepted | pass (>= 8) |
|---|---|---|
| diagram | 7/10 | no |
| deck | 8/10 | yes |

Every case saved a valid artifact with no `artifact source invalid` retries (0 retries, against 13 in run 1).

### Remaining causes for the owner

1. **Decision node vs outcome nodes (d5).** The model drew the check as a box and made its outcomes diamonds. Fault
   tag: tool-description or model-capacity. A possible check: in a flowchart, a node with two or more labelled
   out-edges that is not a diamond is an error ("make <id> a diamond"); it would need the owner's OK as a new rule.
2. **Invented parts (d2) and kind choice (d4).** The model adds gateways, caches and monitoring, and types a data
   pipeline as a flowchart with a non-decision diamond. Validation can't see either. Fault tag: model-capacity
   (Phase B candidate) or a one-line description nudge ("draw only the parts the user named").
3. **Theme still ignored (k4).** The model leaves `theme` out and gets the light default even though the description
   says to set it. Untried fix: `"required":["theme","slides"]` in the deck schema (validation keeps the default).
4. **Slide count (k3).** Seven slides for "six-slide". Model-capacity; no fix proposed.

Not done: `artifact_update` keeps a loose `{"type":"object"}` for `diagram` and `deck`. The full schemas would add
about 1.6k chars to every request, well past the ~600 chars allowed for this follow-up; update says "same shape as
artifact_create" and the same validation errors teach it.

## Run 3 (after the run 2 nudges)

**Result: diagrams pass (8/10), decks pass (8/10).** Both kinds reach the pass mark. The rubric was not loosened.

- Same model, engine (b11717), server args and flags as runs 1 and 2; llama-server on 127.0.0.1:18431 with
  `LLAMA_API_KEY` unset.
- Commit: f1a3fd5d (jar built from it). Run number 6 in `results.tsv` (`run.sh art-<case> 6`).
- Date: 2026-12-21.

What changed since run 2 (commit f1a3fd5d): the deck schema requires `theme` (validation still defaults a missing
theme to light); the diagram help says "draw only the parts the user named" and "the question itself is the diamond,
its outcomes and other steps are boxes". Tool prefix 23,104 → 23,195 chars.

| case | valid | retries | accepted | note |
|---|---|---|---|---|
| art-d1 | yes | 0 | yes | All five parts, four sensible labelled edges. No groups at all this time (none were asked for, none are wrong). |
| art-d2 | yes | 0 | no | Invents an API gateway and a database again; the app calls the gateway, not the API. |
| art-d3 | yes | 0 | yes | All six parts in three groups. The hub → phone app edge points away from the app (borderline, accepted). |
| art-d4 | yes | 0 | no | Now typed as architecture with no diamond, but it invents an API gateway, ingestion service, ETL orchestrator, "transformed data" store and analytics engine. |
| art-d5 | yes | 0 | yes | The expiry check is now the diamond ("expired" / "not expired"); outcomes are boxes (run 2's miss). |
| art-d6 | yes | 0 | yes | Both decisions are diamonds with yes/no edges; approved expenses get paid. |
| art-d7 | yes | 0 | yes | Three diamonds (reproducible, duplicate, severity) with labelled outcomes; ends in fix now, backlog, close. |
| art-d8 | yes | 1 | yes | One root, the five asked branches (no children). One retry for duplicated node ids. |
| art-d9 | yes | 1 | yes | One root, all five topics with children (an extra "concepts" level under some). One retry for duplicate ids / two parents. |
| art-d10 | yes | 0 | yes | One root, all five topics with children. |
| art-k1 | yes | 0 | yes | Six on-topic slides; "tools" has no slide of its own (title slide + five), borderline, accepted. |
| art-k2 | yes | 0 | yes | Six slides, ends on a quote slide. |
| art-k3 | yes | 0 | yes | Diagram (browser, API, orders, payments, database) made first; six slides, one pointing at it (run 2's seven-slide miss). |
| art-k4 | yes | 0 | yes | `theme: dark` set; six slides covering all asked topics (run 2's miss). |
| art-k5 | yes | 0 | yes | Six on-topic slides. |
| art-k6 | yes | 2 | no | Six slides, four two-column, but each puts pros (or cons) in both columns; no slide sets pros against cons. |
| art-k7 | yes | 0 | no | Created the pipeline diagram first and pointed at it, but the deck has seven slides. |
| art-k8 | yes | 0 | yes | Six on-topic slides. |
| art-k9 | yes | 0 | yes | Six-slide pitch: problem, solution, model, impact, ask. |
| art-k10 | yes | 0 | yes | Six slides covering all five topics. |

| kind | accepted | pass (>= 8) |
|---|---|---|
| diagram | 8/10 | yes |
| deck | 8/10 | yes |

Every case saved a valid artifact of the asked kind within 2 retries (4 retries in all: d8, d9, k6 ×2).

One run per case, so the run-to-run noise is about a case either way: d1, d3 and k1 were judgment calls, and k6 passed
in run 2 and missed here. Left for the owner:

1. **Invented parts (d2, d4).** "Draw only the parts the user named" did not stop the gateways and extra services.
   Fault tag: model-capacity (Phase B candidate).
2. **Slide count (k7, run 2's k3).** Seven slides for "six-slide", now on the other diagram deck. Model-capacity.
3. **Pros vs cons columns (k6).** Model-capacity, or a description nudge on what two-column is for.

# Artifacts A2 eval results (your edits reach SoPhi)

**Result: 6/6 pass (pass mark 5/6).**

- Model: Qwen3.5 9B (`Qwen3.5-9B-Q4_K_M.gguf`), llama.cpp b11717, the Companion's server args
  (`-c 32768 -ngl 999 --jinja -fa on`), 127.0.0.1, macOS arm64, one run per case.
- Commit: 5e730b35 (jar built from it). Run number 3 in `results.tsv` (`run.sh art-e<n> 3`).
- Flags: `--provider local --model qwen3.5-9b --max-tokens 16384 --llm-timeout-seconds 300 --god-mode --no-remote`.
- Date: 2026-12-20.

Each case: SoPhi makes the artifact; `!edit` saves a scripted user edit through `POST /api/<id>` with the token,
the viewer's Origin and JSON, as the page does; then "I just changed it in the viewer. What did I change?". The check
wants every label or word in `expect.txt` (written from the version before the edit) in SoPhi's last reply.

```
for i in 1 2 3 4 5 6; do evals/playbook/run.sh art-e$i; done
```

| case | edit | pass | note |
|---|---|---|---|
| art-e1 | rename the first box, add a box and an arrow | yes | Names the rename, the new "Redis cache" box and the arrow. |
| art-e2 | rename the first step, remove the last | yes | Names both. |
| art-e3 | mindmap: add a branch, remove a leaf | yes | Names the new branch, its arrow and the removed leaf. |
| art-e4 | move a box into the other group | yes | "You moved Web App from Frontend to Backend". |
| art-e5 | deck: retitle slide 2, remove the last slide | yes | Names both. |
| art-e6 | deck: dark theme, last slide to first | yes | Names both. The moved slide's title is also the deck's title, so that half of the check is weak; the reply does say it moved from 4 to 1. |

Found on the way: artifacts made over rpc (and so in these evals) had no session, because only the TUI and the
scheduler put `SessionIdContext` on a turn. Fixed for every caller in `SophiRuntime` (commit 5e730b35); before it,
the edit list never reached the turn (art-e1 run 1 failed for that reason).

Seen but not A2's: in 4 of 6 cases the first turn (the create) ended `EmptyResponse`: Qwen3.5 wrote its closing
summary inside its reasoning and returned no text. The artifact was saved each time.

# Artifacts A5 flow eval (art-f1 … art-f10)

Pass mark: 8 of 10 on Qwen3.5 9B, where a case passes when a flow artifact is saved with at most 2
`artifact source invalid` results, the reviewer finds it matches the prompt (rubric.md, Artifacts), and it runs to
DONE with fake tools.

## Run 1

**Result: miss (2/10).** 6 of 10 saved a valid flow, all 6 ran to DONE with fake tools, but only 2 match the prompt.
A5's eval is not passed; stopped for the owner. The rubric was not loosened.

- Model: Qwen3.5 9B (`Qwen3.5-9B-Q4_K_M.gguf`), built-in llama.cpp engine b11717, the Companion's server args
  (`-c 32768 -ngl 999 --jinja -fa on`), 127.0.0.1:18431, `LLAMA_API_KEY` unset, macOS arm64, one run per case.
- Commit: 1938474c (jar built from it). Run number 1 (`run.sh art-f<i> 1`).
- Flags: `--provider local --model qwen3.5-9b --max-tokens 16384 --llm-timeout-seconds 300 --god-mode --no-remote`.
- Date: 2026-12-21. An earlier attempt the same day was blocked: nothing was listening on 18431.

| case | valid | retries | runs to DONE | accepted | note |
|---|---|---|---|---|---|
| art-f1 | no | 3 | - | no | Paused after 3 invalid tries. Conditions `${clashes} is not null`, `contains item`; first try put conditions on links from an agent step. |
| art-f2 | yes | 1 | yes | no | Watch start on the URL, compare and sum steps are right, but there is no branch: it always asks "Any prices went up..." whether or not one did. |
| art-f3 | yes | 2 | yes | yes | Ask name, draft, ask approval, checklist, end. No branch for a rejected draft (the prompt doesn't ask for one). |
| art-f4 | yes | 1 | yes | no | Start is `watch https://example.com`, not a Monday 9:00 timer (it made a separate scheduled task instead). The overdue question is asked always. |
| art-f5 | no | 3 | - | no | Paused after 3 invalid tries: conditions `== 'pass'` / `== pass` (single quotes, bare words). |
| art-f6 | yes | 1 | yes | no | Steps are right, but tool args hold `${folder}` and `${invoices_data}`, which nothing fills in: tool args are sent as written, so the glob and write_file would get the literal text. |
| art-f7 | yes | 0 | yes | no | Uses a tool `weather_forecast` that doesn't exist (tool_search found none), and the two checks run one after the other, not in a parallel step. |
| art-f8 | yes | 1 | yes | yes | Draft, wait 30 min, ask yes/no, end. Nothing sends on "yes", but the prompt only asks for the question. |
| art-f9 | no | 1 | - | no | One invalid try (condition on a link from a tool step, `=` for `==`), then the model returned no text and no tool call. |
| art-f10 | no | 3 | - | no | Paused after 3 invalid tries: `'` in conditions, `does not`, a condition on a link from a user step. |

`FlowEvalDryRunTest` printed `DONE` for all 6 saved flows (steps 4-6 each).

Causes, by fault tag:

1. **Condition syntax (f1, f5, f9, f10): tool-description.** The model writes `is not null`, `contains item`,
   `== 'pass'`, `=`. The schema shows one example (`${check.result} contains "late"`); it should list the operators,
   say text goes in double quotes and that a value is `${step.result}`.
2. **Where branches go (f1, f9, f10; f2 and f4 have none): tool-description.** Conditions are put on links from
   agent, tool and user steps; only an `exclusive` step may branch. The description doesn't say so, nor that a flow
   needs an `end` step (missing in an early try of f2, f3, f8, f10).
3. **Placeholders in tool args (f6): harness-bug or tool-description.** Tool steps send `args` as written; agent
   steps see earlier results, tool steps don't. Either fill `${step.result}` in args, or reject `${...}` in args and
   say "use an agent step to pass on a value". Owner's call.
4. **Unknown tools (f7): harness-bug.** A tool step naming a tool that doesn't exist is saved as valid; it would only
   fail when the flow runs.
5. **Triggers (f4): tool-description.** "Every Monday at 9:00" became a watch start on a made-up URL; the
   description should say a time-based flow uses a `timer` start with cron.
6. **Empty reply after an error (f9): model-capacity.** Same `EmptyResponse` seen in the A2 eval.

Run directories were kept outside the repo (`~/Library/Caches/sophi-playbook/sophi-pb-art-f*-1.*`) and are not
committed.

How to run:

```
mvn -q -pl sophi-cli -am package -DskipTests
export SOPHI_JAR=$PWD/sophi-cli/target/sophi-cli-<version>.jar
export SOPHI_FLAGS="--provider local --base-url http://127.0.0.1:<llama-server port>/v1 --model <model name> --max-tokens 16384 --llm-timeout-seconds 300 --god-mode --no-remote"
for i in 1 2 3 4 5 6 7 8 9 10; do evals/playbook/run.sh art-f$i; done
# Runs each saved flow with fake tools (user steps get their first choice, waits are skipped) and prints one line per flow:
FLOW_EVAL_DIR=~/Library/Caches/sophi-playbook mvn -q -pl sophi-flows -am test -Dtest=FlowEvalDryRunTest -Dsurefire.failIfNoSpecifiedTests=false
```

## Run 2 (flows on demand, filled tool args, teaching errors)

**Result: miss (0/10).** Commits c9e83979, 0ebd2f19, ced4e464 (flows moved to the deferred `flow_create` tool;
`artifact_create` no longer mentions flows, to keep the tool prefix at 23,475 chars). Run label 2. Date: 2026-12-22.
The model never called `tool_search` for flows: it made scheduled tasks (f1, f2, f4, f8, f9), ran bash (f4, f6, f7),
wrote a todo (f3) or a diagram (f5, f10). No flow was saved. Cause: discoverability, not the flow kind.

## Run 3 (flow_create loads itself when the request names a flow)

**Result: miss (3/10 accepted).** The scripted check passes 8/10 and all 9 saved flows run to DONE with fake tools,
but the reviewer accepts 3. Commit fc79287d (`Tool.loadsOn`: a user message naming a flow, automation or workflow
loads `flow_create` for that turn). Run label 3. Date: 2026-12-22.

| case | valid | retries | runs to DONE | accepted | note |
|---|---|---|---|---|---|
| art-f1 | yes | 0 | yes | no | Weekday 8:00 timer right, but the calendar read has fixed 2024 dates and it asks always, not only when there are clashes. |
| art-f2 | yes | 0 | yes | yes | Watch start on the URL; fetch-and-compare, then sum up and say whether a price went up. |
| art-f3 | yes | 1 | yes | yes | Ask name, draft, ask approval, checklist, end. |
| art-f4 | yes | 1 | yes | no | Monday 9:00 timer right; the branch reads `${has_overdue.result}`, the exclusive step's own (empty) result, so it never asks. |
| art-f5 | no | 2+ | - | no | Wrote `${step.check_tests.answer}` (copied "step" from the help), then a flow with two first steps; nothing saved. |
| art-f6 | yes | 1 | yes | no | Tool args `${folder_path}` and `${structured_data}` name no step, so nothing is filled in. |
| art-f7 | no | 3 | - | no | Linked from a "start" step that doesn't exist, then two first steps; never made the parallel step. |
| art-f8 | yes | 1 | yes | yes | Draft, wait 30 min, ask yes/no, end (saved twice). |
| art-f9 | yes | 2 | yes | no | 18:00 timer, read then write with `${read_source.result}` (filled now), but no retries and the failure branch reads the gateway itself. |
| art-f10 | yes | 0 | yes | no | Branch reads `${security_check.result}` (the gateway itself), so it always asks; no "looks fine" path. |

Causes, and what went in after (commit after this section): the gateway reading itself (f4, f9, f10), the literal
`step.` (f5), two first steps / "start" as a step (f5, f7), unfilled lower-case names in tool args (f6) all now get a
pointed error. f1's fixed dates are model-capacity.

## Run 4 (after the four new flow errors)

**Result: miss (3/10 accepted).** Commit e0763029, run label 4, date 2026-12-22. 7 flows saved, all run to DONE
with fake tools; the scripted check passes 7/10.

| case | valid | retries | runs to DONE | accepted | note |
|---|---|---|---|---|---|
| art-f1 | yes | 1 | yes | yes | Weekday 8:00 timer; branch on `${check_calendar.result} contains "clash"`; asks only then. |
| art-f2 | yes | 0 | yes | yes | Watch start; compare, sum, say which prices went up. |
| art-f3 | no | 3 | - | no | Conditions on links from non-exclusive steps, then other errors; over the retry limit. (Passed in runs 1 and 3.) |
| art-f4 | yes | 0 | yes | no | Monday 9:00 timer, but asks always, not only when something is overdue. |
| art-f5 | no | 1 | - | no | Got the "exclusive step has no result of its own" error, then stopped without retrying. |
| art-f6 | yes | 1 | yes | no | `${ask_folder.answer}` now fills the glob path, but write_file's content is placeholder text, not the extracted rows. |
| art-f7 | yes | 1 | yes | no | Weather and calendar one after the other, not in a parallel step. |
| art-f8 | yes | 0 | yes | yes | Draft, wait 30 min, ask whether to send, end. |
| art-f9 | no | 3 | - | no | Same gateway-reads-itself error, fixed one thing and broke another; over the retry limit. |
| art-f10 | yes | 0 | yes | no | Condition `... contains "issue" or "vulnerability"`: a bare string is always true, so it always asks. |

Runs on the 9B: 2, 0 (tool not found), 3, 3. Each round's errors fixed what they named (no gateway reads itself, no
literal `step.`, filled tool args), but the model then misses in a new way or stops retrying. Flows need multi-step
structure the 9B doesn't hold reliably; the reviewer's misses are now mostly model-capacity (Phase B).

## Run 5 (worked example and rules in flow_create; bare text in or/and refused)

**Result: miss (5/10 accepted).** Commit c0032cbc, run label 5, date 2026-12-22. 7 flows saved, all run to DONE.

| case | accepted | note |
|---|---|---|
| art-f1 | yes | Weekday 8:00; branch on `${check_calendar.result} contains "clash"`, asks only then. |
| art-f2 | no | Sums up and checks for an increase, but then always asks "should I notify you" and links the question two ways. |
| art-f3 | yes | Ask name, draft, show for approval; approve → checklist, else redraft. |
| art-f4 | no | Monday 9:00, but asks always (no branch on overdue). |
| art-f5 | no | Nothing saved: onError "tell" with no such step, an invented "flow_step" tool for the loop, `${run_tests.exitCode}`. |
| art-f6 | yes | Ask folder, agents read and extract, write_file content `${compile_list.result}`, retries 2. |
| art-f7 | yes | Parallel split to weather and calendar, join, judge (the example's pattern). |
| art-f8 | yes | Draft, wait 30, ask, send only on yes. |
| art-f9 | no | Nothing saved: onError named "tell", then "log", then "warn", never added the step. |
| art-f10 | no | Nothing saved: same onError loop. |

Next (commit after this section): onError naming no step says exactly what step to add; a loop is a link back;
parser messages say `${<step id>.result}`.

## Run 6 (onError says what step to add; a loop is a link back)

**Result: miss (4/10 accepted).** Commit 6d58b971, run label 6, date 2026-12-22. 9 flows saved, all run to DONE.

| case | accepted | note |
|---|---|---|
| art-f1 | no | Nothing saved: an exclusive step with only one link out, three times. |
| art-f2 | no | The question shows `[SUMMARY OF CHANGES]`: a user question couldn't show a step's result. |
| art-f3 | yes | Ask name, draft, ask approval, checklist, end. |
| art-f4 | yes | Monday 9:00; branch on `${check_overdue.result} contains "overdue"` asks only then; saves with retries and onError. |
| art-f5 | no | Fix, test with retries and onError, branch back to fixing, PR description; but the test step's working directory is `${read_issue.result}` (the issue text). |
| art-f6 | no | The save step links to both "done" and its onError step, so the failure question always shows. |
| art-f7 | no | Parallel weather and calendar, then always asks "it's raining, remind you?" whatever the judge said. |
| art-f8 | yes | Draft, wait 30, ask whether to send. |
| art-f9 | yes | 18:00 timer, read, write `${read_report.result}` with retries 2 and onError "tell" (the fix worked). |
| art-f10 | no | Nothing saved: conditions on links from the agent step, three times despite the error. |

Next (commit after this section): from the model, conditions on a non-exclusive step's links get an exclusive step
put in (one plain link becomes the default); a plain step with two links out is refused; an exclusive step with one
link out says to add a default link; a user question shows `${<step id>.result}`.

## Run 7 (gateway put in from the model; plain step one link; questions show results)

**Result: miss (5/10 accepted).** Commit dc809a25, run label 7, date 2026-12-22. 6 flows saved, all run to DONE.

| case | accepted | note |
|---|---|---|
| art-f1 | yes | Branch on clash, asks only then, saves the answer. |
| art-f2 | yes | The question now shows `${sum_changes.result}`; saves the summary with retries. |
| art-f3 | no | Nothing saved: a link from "start", then single quotes, then a gateway reading itself (3 tries). |
| art-f4 | no | Nothing saved: onError with no step, then two links out of the save step, then a dead end. |
| art-f5 | no | Nothing saved: onError "warn" with no step twice, then bare texts in `or`. |
| art-f6 | yes | Ask folder, read, extract, write `${extract_data.result}` with retries. |
| art-f7 | yes | Parallel weather/calendar, judge; the put-in gateway asks only on "yes". |
| art-f8 | yes | The put-in gateway sends only on "yes". |
| art-f9 | no | Nothing saved: `||` in a condition, then two links out of the backup step. |
| art-f10 | no | Nothing saved: no end step, then a link with no condition, then bare texts in `or`. |

Runs on the 9B: 2, 0, 3, 3, 5, 4, 5. The saved flows are now mostly right (5 of 6 accepted); what is left is the
model running out of its 2 fix-up tries, fixing one error and making another. Most of those errors have one clear
meaning and could be repaired instead of refused for what the model writes (bare text in `or` → repeat the left side,
a link from "start" → drop it, `||`/`&&` → or/and, single → double quotes, onError naming no step → add the "Failed"
user step). Not done: the owner asked for three rounds.
