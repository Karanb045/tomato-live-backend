# Runtime Validation Report

**Generated:** 2026-12-26 14:35:52 +05:30
**Repository:** `D:\project\Tomato`
**Branch:** `main`
**Baseline HEAD:** `725dfb6`
**Working tree:** dirty; existing user changes were preserved. No commit, push, deploy, or ignored-file cleanup was performed by this validation.

## Scope

This report records validation of the current Java/Spring Boot source tree after the package organization and naming changes. The validation covers compilation, test execution, Flyway migration startup inside Testcontainers, MySQL/Redis integration, dispatch behavior, test-package discovery, the 300-order/100-rider simulator, and the deployed HTTPS acceptance suite.

The deployed acceptance run uses the configured Railway environment. Local Compose acceptance scripts and production capacity sizing remain outside this report.

## Environment

- Windows host
- Maven 3.9.10
- Test JVM: Java 24.0.1
- Project compiler release: Java 21
- Docker Desktop available to Testcontainers
- Testcontainers services: MySQL 8 and Redis 7
- Spring Boot 3.4.1

## Build and test result

Latest run completed at `2026-12-26 14:35:52 +05:30`.

Command:

```powershell
mvn clean test
```

Result:

| Tests | Failures | Errors | Skipped | Exit code | Result |
|---:|---:|---:|---:|---:|---|
| 75 | 0 | 0 | 0 | 0 | PASS |

The clean run recompiled **52 main Java sources** and **14 test sources**. Testcontainers provisioned MySQL 8 and Redis 7 successfully. Flyway validated and applied all five migrations in the integration contexts.

## Test coverage by area

| Area | Test class or classes | Tests |
|---|---|---:|
| Orders | `OrdersIntegrationTest` | 10 |
| Payments | `PaymentWebhookIntegrationTest` | 9 |
| Dispatch | `DispatchIntegrationTest` | 17 |
| Tracking | `TrackingIntegrationTest` | 3 |
| Support | `SupportIntegrationTest` | 12 |
| Rate limiting | `RateLimitingIntegrationTest`, `RateLimitServiceTest` | 5 |
| Security | `Phase1SecurityIntegrationTest`, `AdminSeederTest`, `JwtServiceTest` | 13 |
| Eval | `EvalControllerTest`, `EvalEnabledIntegrationTest` | 3 |
| Configuration | `RailwayConfigurationTest` | 3 |
| **Total** |  | **75** |

The dispatch total includes the consumer-group recovery regression coverage. The package organization was verified by a clean compile and clean test compilation; no old `api` or `application` package references remain.

## Runtime and operational observations

- Flyway schema validation and migration succeeded against MySQL 8.
- Redis-backed integration contexts started successfully.
- Dispatch stream publishing, worker processing, retry behavior, and consumer-group recovery tests passed.
- The dispatch simulator completed 300 orders with 100 riders and rider capacity 4 without assignment or capacity violations.
- The deployed acceptance suite passed all 100 points with zero failed checks and zero HTTP 429 responses.
- Redis reconnect warnings appeared while Testcontainers instances were being torn down between test contexts. They did not cause test failures.
- Java/Mockito and Spring test deprecation warnings remain; they are warnings, not validation failures.

## Not run in this report

The following were not run against a deployed or Compose HTTP endpoint during this report generation:

- `acceptance/run.py`
- `scripts/verify-phase4-live.ps1`
- `scripts/verify-phase6-live.ps1`
- `scripts/verify-phase7-live.ps1`
- Local Compose acceptance scripts that rebuild/restart the local stack

The repository test suite does not prove external deployment availability, production secrets, DNS, proxy behavior, or live service sizing. The deployed acceptance run below verifies the current Railway environment but is not a capacity test for production traffic.

## Deployed HTTPS verification

Target: `https://tomato-live-backend-production.up.railway.app/`
Verified: `2026-12-26 15:03 +05:30`

| Check | Result |
|---|---|
| `/health` | PASS; database and Redis UP |
| `/docs` | PASS; HTTP 200 |
| `/v3/api-docs` | PASS; HTTP 200 and required paths present |
| Black-box acceptance suite | **PASS; 100.0/100 points** |
| Failed acceptance checks | 0 |
| HTTP 429 responses | 0 |

Acceptance points: API/auth 10/10, state machine/idempotency 15/15, location store 10/10, dispatch concurrency 20/20, realtime tracking/ETA 15/15, payment webhook 10/10, AI support 10/10, and engineering 10/10.

## Dispatch simulator evidence

Command:

```powershell
& .venv/Scripts/python.exe scripts/simulate_phase5.py --base-url http://localhost:8080 --orders 300 --riders 100 --duration-seconds 120 --drain-timeout-seconds 90 --complete-orders
```

Result:

| Metric | Result |
|---|---:|
| Orders ready | 300 / 300 |
| Accepted assignments | 300 |
| Double assignments | 0 |
| Riders over capacity | 0 |
| Orders stuck while a rider was free | 0 |
| Unassigned orders after drain | 0 |
| Average assignment time | 1.143s |
| p95 assignment time | 2.251s |
| Client network errors | 0 |
| Application/order errors | 0 |
| HTTP 429 responses | 0 |
| Result | PASS |

The simulator was run with `--complete-orders` so accepted riders delivered orders and released capacity before final truth reconciliation. Its default mode records accepted assignments correctly but reports orders as unassigned because it only considers `ACCEPTED`, `PICKED_UP`, and `DELIVERED` server states, while rider offer acceptance alone leaves the order in `READY`.

## Documentation consistency

Updated references:

- `README.md` now reports 75 tests and 17 dispatch tests.
- `README.md` distinguishes repository test evidence from live acceptance evidence.
- `ARCHITECTURE.md` reflects the `controller`/`service` package naming and current dispatch recovery behavior.
- `.gitignore` excludes Python bytecode generated by acceptance tooling.

## Release conclusion

The current source tree passes the clean automated Java validation suite. It is suitable for the next deployment-validation step, but a release still requires a target-environment smoke test using `/health`, OpenAPI, the signed webhook, and the acceptance runner.
