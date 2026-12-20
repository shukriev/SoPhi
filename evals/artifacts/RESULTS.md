# Artifacts A1 eval results

Pass mark: at least 8 of 10 accepted per kind, each with at most 2 fix-up retries (rubric.md, Artifacts).

**Not run yet.** Needs the jar and Qwen3.5 9B on the built-in llama.cpp server:

```
mvn -q -pl sophi-cli -am package -DskipTests
export SOPHI_JAR=$PWD/sophi-cli/target/sophi-cli-<version>.jar
export LMSTUDIO_URL=http://127.0.0.1:<llama-server port>/v1 PLAYBOOK_MODEL=<model name>
for k in d k; do for i in 1 2 3 4 5 6 7 8 9 10; do evals/playbook/run.sh art-$k$i; done; done
```

The default flags include `--memory`; with no embedding model loaded, set `SOPHI_FLAGS` without it, or the runs are voided.

- Model:
- Commit:

| case | valid | retries | accepted | note |
|---|---|---|---|---|
| art-d1 … art-d10 | | | | |
| art-k1 … art-k10 | | | | |

| kind | accepted | pass (>= 8) |
|---|---|---|
| diagram | | |
| deck | | |
