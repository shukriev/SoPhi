# Security policy

## Reporting a vulnerability

Please report security problems privately, not in a public issue:
use **Report a vulnerability** on the repository's
[Security tab](https://github.com/shukriev/SoPhi/security/advisories/new)
(GitHub private vulnerability reporting).

Include what you found, how to reproduce it, and which version you ran
(`sophi --version`). You will get an answer within 7 days. Once a fix is
released, the advisory is published with credit to you unless you ask
otherwise.

## Supported versions

Only the latest release gets security fixes.

## What counts

SoPhi runs tools on your machine on a model's behalf, so these are in scope:
a way around permission rules, confirmation, plan-first, the bash sandbox or
`mcp-serve`'s refusal of destructive tools; secrets reaching the audit log,
session exports, memory or a model; undo restoring the wrong files; and
anything that lets a web page, MCP server or file the agent reads make it act
without your approval.
