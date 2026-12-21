p:you ›|t: /run offboard user=lee@acme.com
del:✗ offboard needs slack, which isn't connected here. Nothing ran.
m:  Add slack to .sophi/mcp.json or ~/.sophi/mcp.json and restart (a remote server then needs /mcp login slack), then run it again.

p:you ›|t: /run offboard user=sam@acme.com
ok:✓|t: |tool:okta find_user                                                                          |f:read-only, ran at once
t:    |f:→ 00u7c…
ok:✓|t: |tool:github list_org_members                                                                 |f:read-only, ran at once
t:    |f:→ 3 members
ok:✓|t: |tool:slack lookup_by_email                                                                   |f:read-only, ran at once
t:    |f:→ U07…
bar:●|t: |ny:Plan first · 2 changes in 2 systems wait for you · runbook offboard v3
bar:┃
bar:┃|t: 1  okta   deactivate_user  id=00u7c…
bar:┃|t: 3  slack  deactivate_user  user=U07…
bar:┃|t: |warn:skipped|m: 2 github remove_org_member: no match for email = sam@acme.com in r2 (optional step)
bar:┃
bar:┃|t: |key: A |t: Approve all
bar:┃|t: |key: B |t: View arguments
bar:┃|t: |key: C |t: Drop steps…
bar:┃|t: |key: D |t: Cancel
bar:┃
t:  |f:t 18:00 runs it later · s saves it for later
f:you ›|t: A
ok:✓|t: okta   deactivate_user  |f:done
ok:✓|t: slack  deactivate_user  |f:done
f:2 of 2 changes done · each one is in the audit log
