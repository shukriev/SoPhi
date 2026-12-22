# Retry policy

Updated 2026-03. Calls to the card processor are retried with exponential backoff:

- max 5 attempts, 250 ms base
- only 5xx responses and connection resets are retried; a 4xx is final
- configured in `config/payments.yaml` under `processor.retry`
