# Tomato black-box acceptance suite

This suite exercises the deployed HTTP API only. It creates its own users through
`POST /api/eval/actors`, never connects to MySQL or Redis, and never reads `.env`.
The default webhook secret is the organisers' literal test secret
`whsec_aiopen_r2_test`; override it with `--webhook-secret` when validating another
deployment.

## Run

Install the only third-party dependency and run one command:

```powershell
python -m pip install requests
python acceptance/run.py --base-url http://localhost:8080
```

For Railway, use the HTTPS URL:

```powershell
python acceptance/run.py --base-url https://tomato-live-backend-production.up.railway.app
```

The target must have `EVAL_HOOKS_ENABLED=true`. The runner does not change the
deployment environment. It prints grouped PASS/FAIL checks, HTTP status and a
short redacted response excerpt for failures, counts HTTP 429 responses, and exits
non-zero if any check fails.

### Flags

| Flag | Meaning |
|---|---|
| `--base-url URL` | Required API base URL. |
| `--webhook-secret SECRET` | Override `whsec_aiopen_r2_test`. |
| `--slow` | Include stale-location, 30-second offer expiry, and 30-second ping checks. |
| `--load` | Include the heavy 100-rider / 300-order dispatch scenario. |

## Evaluation areas

| Area | Points |
|---|---:|
| API design and auth | 10 |
| State machine and idempotency | 15 |
| Location store | 10 |
| Dispatch under concurrency | 20 |
| Realtime tracking and ETA | 15 |
| Payment webhook | 10 |
| AI support | 10 |
| Engineering | 10 |
| **Total** | **100** |

Checks use fresh eval actors per area. A failed check is recorded and does not
stop the other areas. Tokens, signatures and secrets are redacted from output.
