# Local-model numbers

What Sophi does on a local model, measured by the evals/playbook cases. Each table cell is `passes/valid runs` for one
case on one model, from `evals/playbook/runs/results.tsv`. The reference model is Qwen3-8B Q4_K_M. It gates a release
and is what ships. Any other column is published only.

> A block is done when every one of its cases passes at least 2 of 3 valid runs on Qwen3-8B Q4_K_M, at the release's
> commit, and no case in the block's regression set dropped by more than one pass against the last published section.

A valid run is one `run.sh` did not mark `void`. Each section is printed by `evals/playbook/numbers.sh` and pasted here, newest first.

No release has been measured yet.
