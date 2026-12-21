p:you ›|t: /run offboard user=jane@acme.com
ok:✓|t: |tool:okta find_user                                                                          |f:read-only, ran at once
t:    |f:→ 00u9f…
ok:✓|t: |tool:github list_org_members                                                                 |f:read-only, ran at once
t:    |f:→ jdoe
ok:✓|t: |tool:slack lookup_by_email                                                                   |f:read-only, ran at once
t:    |f:→ U04…
bar:●|t: |ny:Plan first · 3 changes in 3 systems wait for you · runbook offboard v3
bar:┃
bar:┃|t: 1  okta    deactivate_user    id=00u9f…
bar:┃|t: 2  github  remove_org_member  org=acme user=jdoe
bar:┃|t: 3  slack   deactivate_user    user=U04… okta_id ← step 1 id
bar:┃
bar:┃|t: |key: A |t: Approve all
bar:┃|t: |key: B |t: View arguments
bar:┃|t: |key: C |t: Drop steps…
bar:┃|t: |key: D |t: Cancel
bar:┃
t:  |f:t 18:00 runs it later · s saves it for later
f:you ›|t: A
ok:✓|t: okta    deactivate_user    |f:done
ok:✓|t: github  remove_org_member  |f:done
ok:✓|t: slack   deactivate_user    |f:done
f:3 of 3 changes done · each one is in the audit log
