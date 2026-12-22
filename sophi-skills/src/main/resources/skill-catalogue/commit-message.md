---
title: Write a commit message
description: Write a clear git commit message for the staged changes, following the repository's existing style.
tags: [git, code, writing]
---

Use this when the user asks you to write or suggest a commit message.

1. Look at what will be committed: `git diff --staged` (or `git diff` if nothing is staged, and
   say so). Read `git log --oneline -15` to learn the repository's style, for example
   Conventional Commits (`feat(scope): ...`) or plain sentences.
2. Work out the one main reason for the change. If the diff does several unrelated things,
   say so and suggest splitting it into separate commits.
3. Write the message:
   - Subject line: imperative mood ("Add", "Fix", not "Added"), about 50 characters, at most 72,
     no full stop, in the repository's style.
   - Blank line, then a short body that says **why** the change was made and anything a
     reviewer should know. Wrap at 72 characters. Skip the body for a trivial change.
   - Mention an issue number only if the user or the branch name gives one.
4. Show the message to the user. Only run `git commit` if they ask you to.
