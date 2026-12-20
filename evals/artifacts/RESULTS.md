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
