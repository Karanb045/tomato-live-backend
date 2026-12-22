# Runtime Validation Report

**Generated**: 2026-12-22
**Target**: `D:\project\Tomato`

## Summary

| Step | Status | Exit Code | Details |
|---|---|---:|---|
| Maven tests | PASS | 0 | `mvn clean test`: 42 tests, 0 failures, 0 errors, 0 skipped |
| Compose rebuild/restart | PASS | 0 | Services started; `/health` reported database and Redis UP |
| Migration | PASS | 0 | Flyway V4 and both `dispatch_round` columns verified |
| Authentication errors | PASS | 0 | Missing token and wrong-rider requests returned standard JSON including `request_id` |
| Live API flow | PASS | 0 | Actor setup, order creation, signed payment, ACCEPTED, READY, location pings, offer accept, PICKED_UP, and DELIVERED |
| Expiry/reassignment | PASS | 0 | Offer moved to the other rider; late acceptance returned `409 OFFER_EXPIRED` |
| Load release | PASS | 0 | Both riders had `current_load=0` and `reserved_load=0` after delivery |
| Eval safety | PASS | 0 | Eval endpoint returned `404 EVAL_DISABLED` after verification |

**Overall**: PASS

## Environment and Evidence

- Docker daemon: available (`docker info` succeeded).
- Node.js: available (`v24.14.0`).
- App type: REST API; no browser tier applies.
- Maven command: `mvn clean test`; Surefire reported 42 tests, 0 failures, 0 errors, 0 skipped.
- Live verification command: `powershell -NoProfile -ExecutionPolicy Bypass -File .\scripts\verify-phase4-live.ps1`
- Final live verification result: exit code 0; all script assertions passed.
- One earlier live run timed out waiting for offer reassignment; the subsequent complete run passed.
- No Docker volume was removed. Compose used build and force-recreate only.
- Eval hooks were disabled after verification; final `/health` reported database and Redis UP.
- No literal tokens, passwords, or secret values are included in this report or the verification script.
