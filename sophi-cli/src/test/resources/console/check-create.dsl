bar:●|t: |ny:SoPhi needs your approval to:
bar:┃
bar:┃|t: |tool:manage_scheduled_task|t:  |warn: DESTRUCTIVE
bar:┃|t: action: create
bar:┃|t: name: acme-api health
bar:┃|t: mode: check
bar:┃|t: check_type: http
bar:┃|t: target: http://localhost:8080/health
bar:┃|t: trigger_type: interval
bar:┃|t: every_seconds: 60
bar:┃|t: confirm_runs: 2
bar:┃|t: alert_via: ["discord"]
bar:┃
bar:┃|t: |key: A |t: Allow once
bar:┃|t: |key: B |t: Allow for this session  |f:allows manage_scheduled_task create check http until sophi exits
bar:┃|t: |key: C |t: Always allow  |f:saves manage_scheduled_task create check http to .sophi/permissions.json
bar:┃|t: |key: D |t: Deny
bar:┃
t:  |f:Press A to D · Enter or Esc denies
