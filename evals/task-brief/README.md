# Task brief: eval

20 messages through the real `TaskBriefJudgment` on a local model (see `TaskBriefEvalTest` in sophi-core).
`cases.jsonl`: `id`, `message`, `recent`, `current` (the stored brief, or null), `expectKind`, `mustFind`
(substrings that must appear in `find[].item` or `find[].how`), `mustNotAsk` (substrings that must not appear in any question).
Every case uses today = 2026-12-25, time zone Europe/Sofia.

Run (an OpenAI-compatible local server, e.g. llama.cpp):

    SOPHI_TASK_BRIEF_BASE_URL=http://localhost:8080/v1 SOPHI_TASK_BRIEF_MODEL=<model> \
      mvn -q -Dmaven.repo.local=<scratch m2> -pl sophi-core -am test -Dtest=TaskBriefEvalTest -Dsurefire.failIfNoSpecifiedTests=false

PowerShell:

    $env:SOPHI_TASK_BRIEF_BASE_URL = "http://localhost:8080/v1"; $env:SOPHI_TASK_BRIEF_MODEL = "<model>"
    mvn -q "-Dmaven.repo.local=<scratch m2>" -pl sophi-core -am test -Dtest=TaskBriefEvalTest -Dsurefire.failIfNoSpecifiedTests=false

Without the two variables the test is skipped. It prints one line per case and the four totals; it asserts nothing about them.

Scores: kind right = parsed kind equals `expectKind` (an unparseable reply counts as wrong); asked findable = a question
contains a `mustNotAsk` substring; vague under find = a `mustFind` substring is missing from `find`; over 3 questions = `ask` has more than 3.
`table-friday` has `mustFind` restaurant (SoPhi should look for the place or availability).
A failed model call counts as an unparsed reply.
In SHADOW/SYSTEM1 modes the System-1 sink records each user message, as it does for other judgments.
Bar: kind right at least 17/20.

| Date | Commit | Model | n | kind right | asked findable | vague under find | over 3 questions |
|---|---|---|---|---|---|---|---|
| 2026-12-26 | thinking off (reasoningEffort none) | Qwen3.5-9B Q4_K_M (built-in, llama.cpp b11717, Apple Silicon) | 20 | 19 | 1 (invoice-bob) | 2 missed (email-ann, invoice-bob) | 0 |
| 2026-12-26 | thinking on (before the fix) | same | 20 | 3 (17 unparsed: thinking used the 400 tokens) | 0 | — | 0 |
