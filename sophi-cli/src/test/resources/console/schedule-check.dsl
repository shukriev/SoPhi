f:you ›|t: /schedule test acme-api-health
del:bad|t: · HTTP 503 in 1184ms (expected 2xx) · |f:would fire
f:you ›|t: /schedule run acme-api-health
m:acme-api-health|t:  Succeeded  |del:Alert firing: acme-api health · HTTP 503 in 1184ms (expected 2xx)
f:  |t:The upstream database refuses connections. Check that postgres is running on :5432.
f:you ›|t: /schedule list
t:acme-api-health  enabled  acme-api health  (Check)  |del:firing since 10:55
t:acme-web-health  enabled  acme-web health  (Check)  ok
t:acme-db-health  enabled  acme-db health  (Check)  bad 1/2
