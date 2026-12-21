p:you ›|t: offboard Quinn Tempest
ok:✓|t: |tool:idp list_users                                                                          |f:read-only, ran at once
t:    |f:→ u-104…
bar:●|t: |ny:Plan first · 1 change in 1 system waits for you
bar:┃
bar:┃|t: 1  idp  disable_user  user_id=u-104
bar:┃
bar:┃|t: |key: A |t: Approve
bar:┃|t: |key: B |t: Save for later
bar:┃|t: |key: C |t: Cancel
f:you ›|t: A
ok:✓|t: idp  disable_user  |f:done
f:1 of 1 changes done · each one is in the audit log
f:Save it to run again: /runbooks save plan_7f3c <name> <input>=<value>
p:you ›|t: /runbooks save plan_7f3c offboard name=Quinn Tempest
ok:✓ Saved offboard v1|f: · run it with: sophi run offboard
t:  step 1  user_id  r1 [name=name].id
