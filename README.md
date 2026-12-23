# Tomato Live

Phase 1 provides the Spring Boot skeleton, MySQL 8/Flyway schema, Redis connectivity, JWT authentication, uniform API errors, `/health`, `/docs`, and eval actor creation.

## Run locally with Docker Compose (PowerShell)

Requirements: Java 21, Maven 3.9+, Docker Desktop with its engine running, and network access to pull the MySQL 8, Redis, and Java images.
MySQL is exposed on host port `3307` (container port `3306`) to avoid colliding with a local MySQL server.

Compose automatically loads the repository-root `.env` file. Create it from `.env.example` if needed, replace the placeholders, and keep the MySQL passwords consistent with an existing database volume. `.env` is ignored by Git and excluded from the Docker build context.

Run from PowerShell:

```powershell
Set-Location D:\project\Tomato
if (-not (Test-Path .env)) { Copy-Item .env.example .env; throw "Set the required values in .env before continuing" }

docker compose up --build -d
docker compose ps
$health = $null
for ($i = 0; $i -lt 60 -and $null -eq $health; $i++) {
  try {
    $probe = Invoke-RestMethod http://localhost:8080/health
    if ($probe.status -eq "UP") { $health = $probe }
  } catch {
    Start-Sleep -Seconds 2
  }
}
if ($null -eq $health) { docker compose logs app; throw "App health check did not become UP" }
$health
mvn test
```

Expected health response when both dependencies are reachable:

```json
{"status":"UP","components":{"database":{"status":"UP"},"redis":{"status":"UP"}}}
```

`/docs` is the public OpenAPI UI. Admin login:

```powershell
$login = Invoke-RestMethod -Method Post http://localhost:8080/api/auth/login `
  -ContentType "application/json" `
  -Body (@{username=$env:ADMIN_USERNAME;password=$env:ADMIN_PASSWORD} | ConvertTo-Json)
$login.token
```

## Phase 2: orders

`POST /api/orders` requires a customer JWT and an `Idempotency-Key` header. The request uses the assumed body from the build plan: `restaurant_id`, `items` (`name`, `qty`, integer `price`), and `delivery_location` (`lat`, `lng`). Prices and `total` are integer minor currency units; `total` is calculated as the sum of `qty * price`.

New orders are `PLACED` with `payment_status` `PENDING`. Reusing an idempotency key and the same validated request returns the original `201` response; using that key with a different body returns `409`. Order creation, its items, event, and idempotency record are stored in one transaction. Duplicate-key races return the winning response, and MySQL deadlocks are retried up to three attempts.

`POST /api/orders/{id}/status` accepts `{"status":"..."}`. Restaurants can accept/ready their own orders; acceptance requires `payment_status=PAID`. Only the assigned rider can mark `PICKED_UP` or `DELIVERED`. Customers can cancel their own `PLACED` orders; restaurants can cancel their own `PLACED`/`ACCEPTED` orders; admins can cancel `PLACED`/`ACCEPTED`/`READY` orders. Illegal transitions return `409`. `GET /api/orders/{id}` allows the owning customer, owning restaurant, assigned rider, or admin. Phase 2 creates a new Flyway `V2` migration; it does not edit `V1`.

## Phase 3: payment webhook

`POST /api/payments/webhook` is public and authenticates requests only with `X-Signature`; it does not require a JWT. The required header format is `t=<unix seconds>,v1=<hex HMAC-SHA256>`, where the HMAC key is `PAYMENT_WEBHOOK_SECRET` and the signed bytes are the exact UTF-8 bytes of `<timestamp>.<raw request body>`. Missing, malformed, incorrect, or more-than-five-minute-old/future signatures return `401`. The request body must be a `payment.succeeded` event with `id`, `data.order_id`, and integer `data.amount`; amounts use the same integer minor currency units as order totals.

The webhook rejects unknown orders with `404` and mismatched amounts with `409`. The unique event ID and payment update are committed together; replaying an event returns `409` without applying it again. A successful payment always records `payment_status=PAID`, but payment for an already-cancelled order is saved with outcome `REFUND_REQUIRED` and does not change the order’s `CANCELLED` status. If cancellation happens after payment was applied, its event is also marked `REFUND_REQUIRED`. The new Flyway `V3` migration adds this outcome; earlier migrations are unchanged.

`PAYMENT_WEBHOOK_SECRET` is required and non-blank for every profile; the app fails to start if it is missing. Docker Compose also requires it. Supply it from a secret manager in deployments and never commit it. For local Compose, provide it in `.env`.

Eval is **off by default**; a request to `/api/eval/actors` returns HTTP 404 with the standard error object. To explicitly enable it for local testing, set `$env:EVAL_HOOKS_ENABLED = "true"` and run `docker compose up -d --force-recreate app`. Run it with `"false"` (or unset) to disable it again and recreate the app container.

`mvn test` runs the unit and Testcontainers integration tests against fresh real MySQL 8 and Redis containers. A functioning Docker engine is required. `docker compose down` stops the app and dependencies while preserving the database volume.

## Phase 4: rider locations and dispatch

`POST /api/riders/{id}/location` accepts `{"lat","lng"}` and is restricted to that rider's JWT. Each ping writes the rider's coordinates to Redis GEO (`riders:geo`) and its timestamp to `riders:last_seen`; it does not write to MySQL. Dispatch treats a rider as online only while its last ping is less than 60 seconds old, and a scheduled cleanup removes stale entries from both Redis indexes.

`GET /api/riders/{id}/offers` returns only that rider's unexpired pending offers as `{"offers":[{"offer_id","order_id"}]}`. `POST /api/riders/{id}/offers/{offerId}/accept` is also restricted to the matching rider. Offers expire after 30 seconds; a late accept returns `409` with `OFFER_EXPIRED`.

The restaurant's `READY` transition inserts a dispatch outbox row in the same MySQL transaction as the status change. A publisher sends outbox records to the Redis Stream `dispatch:ready`; a consumer group worker creates offers asynchronously and acknowledges records only after successful processing. Abandoned messages are reclaimed, and duplicate delivery is safe. Dispatch timing evidence is available from the `READY` status event, outbox `created_at`/`published_at`, `RIDER_OFFERED`, and `RIDER_ASSIGNED` events. Structured `dispatch_stage` logs correlate stream publication and worker pickup by order, outbox, and stream IDs. `DISPATCH_CAPACITY_BLOCKED` order events record retries where online candidate riders had no free capacity; pair these with the next `RIDER_OFFERED` event to measure capacity wait. MySQL remains authoritative for assignment and capacity: dispatch locks order, offer, then rider; the order lock and unique live-offer index prevent duplicate assignment, while the rider capacity check and transactional reservation prevent over-capacity. Acceptance moves reserved load to current load. Candidate search checks all nearby online riders, so full/previously tried nearby riders do not hide free riders. The 5-second retry sweeper enqueues due work without postponing its retry timestamp; a failed dispatch attempt schedules the next backoff. If all online riders have been offered in the current round, the next round starts after 60 seconds.

Cancellation releases either reserved or current rider load and cancels the offer. Delivery releases current load. Expiry releases reserved load and queues the order again. These changes are transactional and protected by the same order → offer → rider lock order. V4 adds dispatch retry/round state and indexes; V1–V3 remain unchanged.

To apply V4 and run the Phase 4 integration tests:

```powershell
docker compose up --build -d
mvn test
```

The integration suite uses Testcontainers with real MySQL 8 and Redis. Phase 4 coverage includes migrations and rider endpoint ownership, the READY outbox/stream path and abandoned-message reclaim, 100 concurrent accepts, 300 orders with 100 riders, late acceptance and reassignment, expiry/cancellation races, stale riders, and capacity release. Docker Desktop must be running for `mvn test`.

The live PowerShell check defaults to local Compose and accepts `-BaseUrl` for an HTTP deployment, for example `.\scripts\verify-phase4-live.ps1 -BaseUrl https://your-app.up.railway.app`. For a non-local URL it does not run Docker commands or change deployment variables. The full remote flow signs a test webhook using `PAYMENT_WEBHOOK_SECRET` from the local ignored `.env` file; it does not print the value or remove the delivered test orders it creates. The V4 migration and rider-load database assertions are reported as `SKIPPED (needs database access)` remotely; they remain hard checks in local mode. The script prints passed/failed/skipped counts and exits `0` when no check failed, or `1` when any check fails.

## Phase 5: dispatch race tests and simulator

`DispatchIntegrationTest` covers 100 concurrent accepts of one offer (one winner), 300 READY orders across 100 capacity-4 riders, late acceptance and reassignment, and accept races with both offer expiry and order cancellation. These tests use Testcontainers with MySQL 8 and Redis and run with `mvn test`.

The HTTP simulator creates its own eval riders, restaurants, and customers, then creates and readies 300 paid orders over 120 seconds by default. Its 100 riders send a moving location ping every five seconds and poll for offers. Riders accept offers, and with `--complete-orders` they also mark orders `PICKED_UP` and `DELIVERED`, releasing capacity for waiting orders. It reports double assignments, observed peak capacity violations, READY orders left unassigned while any rider capacity remains free, and average/p95 time from READY to acceptance. Any API/order error, unassigned order after draining, or capacity violation produces a non-zero exit code.

Set `EVAL_HOOKS_ENABLED=true` for the target application and provide the deployment's `PAYMENT_WEBHOOK_SECRET` as an environment variable or in the ignored repository-root `.env` file. Eval actor creation is intentionally disabled by default; enable it only for the duration of a controlled run. Start local services with eval enabled and run the simulator from PowerShell:

```powershell
$env:EVAL_HOOKS_ENABLED = "true"
docker compose up -d --force-recreate app
python .\scripts\simulate_phase5.py --base-url http://localhost:8080 --rider-capacity 2 --complete-orders
```

Disable the eval actor endpoint again after the run:

```powershell
$env:EVAL_HOOKS_ENABLED = "false"
docker compose up -d --force-recreate app
```

For Railway, pass the app's public base URL:

```powershell
python .\scripts\simulate_phase5.py --base-url https://your-app.up.railway.app --rider-capacity 2 --complete-orders
```

Optional arguments `--orders`, `--riders`, `--duration-seconds`, `--rider-capacity`, and `--drain-timeout-seconds` tune the workload; the required run defaults are 300 orders, 100 riders, and 120 seconds.

## Phase 6: live tracking and ETA

`GET /api/orders/{id}/track` is an SSE endpoint. A connection sends a `snapshot` event immediately, followed by `status`, `location`, and `eta` events published through Redis pub/sub. SSE comments named `heartbeat` keep the connection alive. Redis pub/sub is instance-independent: publishing on any app instance reaches subscribers connected to every app instance.

Tracking is restricted to the order customer and admins. Browser `EventSource` clients may send the JWT as `?token=<jwt>`; normal API clients may use `Authorization: Bearer <jwt>`. Query tokens are accepted only for authentication and are never logged by application code.

The ETA uses a configurable average speed, default `20` km/h, and a configurable preparation window, default `900` seconds:

- Before `PICKED_UP`, ETA is the larger of remaining preparation time and rider-to-restaurant travel, plus restaurant-to-customer travel.
- After `PICKED_UP`, ETA is rider-to-customer travel.
- Both distance calculations use haversine distance multiplied by `1.3`.
- A missing assigned rider returns ETA `null` with reason `NO_RIDER_ASSIGNED`.
- A missing or older-than-60-second rider location returns ETA `null` with reason `RIDER_LOCATION_STALE`.

Configure tracking with `TRACKING_SPEED_KMH`, `TRACKING_PREPARATION_SECONDS`, and `TRACKING_HEARTBEAT_SECONDS` (default `15` seconds). Railway Redis authentication is supported through `SPRING_DATA_REDIS_PASSWORD`.

### Phase 6 verification

- `mvn clean test`: 50 tests passed, 0 failures, 0 errors, 0 skipped. The Testcontainers integration tests used real MySQL 8 and Redis.
- Run the end-to-end tracking check locally with Docker Compose using `.\scripts\verify-phase6-live.ps1`. It temporarily enables eval actors, verifies the open SSE stream and auth behavior, then recreates the app with eval hooks disabled and confirms the endpoint returns `404 EVAL_DISABLED`. It does not remove the MySQL volume.
- For a controlled remote check, pass `-BaseUrl https://your-app.example`. Remote mode never changes deployment configuration, skips Docker and container-log checks, and requires eval actors to already be enabled. It measures event delivery against a 5-second no-buffering threshold and keeps the SSE connection open for a 60-second quiet period to observe heartbeats. If remote eval hooks are disabled, actor-dependent checks are reported as skipped.

## Phase 7: AI support

`POST /api/support/ask` accepts `{"order_id":"<uuid>","question":"..."}` and requires a customer or admin JWT. Customers can ask about their own orders; admins can ask about any order. The endpoint returns `answer`, the `facts` used (order status/payment, rider location freshness, ETA and ETA reason, delay reason/evidence), `mode` (`MODEL` or `TEMPLATE`), and `fallback_reason` (`null` for model answers). Template fallbacks use fixed reason codes: `LLM_NOT_CONFIGURED`, `RATE_LIMIT_OR_QUOTA`, `TIMEOUT`, `TOOL_CALL_ERROR`, `ANSWER_CONTRADICTS_FACTS`, or `MODEL_UNAVAILABLE`. When an answer is rejected for contradicting facts, `fallback_check` identifies the first fixed validation check that failed; otherwise it is `null`. Neither field contains provider error text, rejected answer text, or credentials. An unknown order returns `404`; another customer's order returns `403`.

When configured, the assistant uses the OpenAI-compatible chat-completions endpoint and the `get_order`, `get_rider_location`, `get_eta`, and `get_delay_facts` tools. Each tool independently rechecks authenticated order ownership and returns the request's original fact snapshot. Tool facts come from MySQL and the existing Redis-backed tracking data; code determines order status, ETA, and delay reason. The validator compares the model answer against the same snapshot sent through the tools, so an intervening rider ping cannot make an otherwise matching answer fail validation. Model output that omits/changes those facts is replaced with the code-generated template. Tool calling is limited to three model requests per question. Rate-limit, quota, timeout, and other model failures immediately use the template, without retrying; the model credential and upstream error details are never logged or returned.

Set `LLM_BASE_URL`, `LLM_MODEL`, and `LLM_API_KEY` in the app environment to enable model answers. For Gemini, use its OpenAI-compatible API base URL (for example `https://generativelanguage.googleapis.com/v1beta/openai`) and a model that supports function calling. Compose passes these variables through from the repository `.env`. **If `LLM_API_KEY` is unset or blank, support remains available in template-only mode**; configure all three variables to enable model wording. Keep the API key in a secret manager for deployments. These settings are optional in Railway too.

The admin-only `GET /api/admin/support/delays/{orderId}` endpoint returns the code-classified delay facts for operations. Classification uses these UTC elapsed-time thresholds:

| Delay reason | Classification threshold |
|---|---|
| `PAYMENT_DELAY` | Payment is still `PENDING` 5 minutes after order creation |
| `RESTAURANT_DELAY` | Order remains `ACCEPTED` for 15 minutes |
| `NO_RIDER_AVAILABLE` | Order remains `READY` without an assigned rider for 5 minutes |
| `RIDER_LOCATION_STALE` | Assigned rider has no location ping in the last 60 seconds |
| `RIDER_TRAVEL_DELAY` | Assigned rider has not picked up within 15 minutes of `READY`, or the order has remained `PICKED_UP` for 30 minutes |
| `UNKNOWN` | None of the applicable thresholds has been exceeded |

These are operational classification thresholds, not promises of delivery time. When multiple conditions apply, payment, restaurant, and no-rider thresholds are checked before stale location and rider travel; stale location takes priority over rider travel.

Phase 7 integration tests use a fake chat-completions client and Testcontainers MySQL 8 and Redis, so no LLM key or network access is needed to run them. The tests cover all order statuses, ownership, unknown orders, model failure/timeout fallback, fact contradiction/prompt injection, admin delay classification, and validation against an unchanged ETA snapshot when a rider ping arrives mid-request.

### Phase 7 verification

- `mvn test`: 62 tests passed, 0 failures, 0 errors, 0 skipped. Integration tests used Testcontainers MySQL 8 and Redis.
- `.\scripts\verify-phase7-live.ps1`: 16 checks passed, 0 failed, 0 skipped across the five order stages and both customer-authored questions.
- A local Gemini-backed `/api/support/ask` request returned `mode=MODEL` with the validated `PLACED` status and facts. The API key was not printed. Eval hooks were disabled again after the check.
- Docker Compose configuration validated; the rebuilt local app and its MySQL/Redis dependencies reported healthy.

Run the end-to-end Phase 7 flow locally with `.\scripts\verify-phase7-live.ps1`. It creates eval actors, creates and pays an order with a signed webhook, asks both support questions at each order stage, and checks customer ownership and missing-token responses. For a remote deployment use `.\scripts\verify-phase7-live.ps1 -BaseUrl https://your-app.example`; remote eval actors must already be enabled. Remote mode does not modify deployment settings, so disable remote eval hooks in the deployment environment after the run. The script prints each answer, model/template source, and facts, but never prints actor tokens or the API key. The order GET endpoint returns status and total but no ETA; the script checks answer status against that endpoint and checks answer ETA against the returned `facts.eta` from the code-owned `get_eta` tool.

## Railway deployment

The app listens on the `PORT` environment variable supplied by Railway; if it is absent (local development and Docker Compose), the app listens on port `8080`. Railway should route traffic to the injected port. No port value needs to be hardcoded in Railway.

Set these environment variables on the **app service** in Railway:

| Variable | Required | Notes |
|---|---|---|
| `SPRING_DATASOURCE_URL` | Yes | JDBC URL for the Railway MySQL service, including database name and required connection parameters |
| `SPRING_DATASOURCE_USERNAME` | Yes | MySQL application user |
| `SPRING_DATASOURCE_PASSWORD` | Yes | MySQL application user's password |
| `SPRING_DATA_REDIS_HOST` | Yes | Railway Redis hostname |
| `SPRING_DATA_REDIS_PORT` | Yes | Railway Redis port |
| `SPRING_DATA_REDIS_PASSWORD` | If Redis requires authentication | Standard Spring Boot Redis property binding; omit it for an unauthenticated Redis service |
| `JWT_SECRET` | Yes | At least 32 bytes |
| `ADMIN_PASSWORD` | Yes | Seeded admin password |
| `PAYMENT_WEBHOOK_SECRET` | Yes | Webhook signing secret |
| `ADMIN_USERNAME` | No | Defaults to `admin` |
| `EVAL_HOOKS_ENABLED` | No | Defaults to `false`; leave unset or set to `false` in production |
| `JWT_EXPIRY_MINUTES` | No | Defaults to `1440` |
| `TRACKING_SPEED_KMH` | No | Defaults to `20` km/h |
| `TRACKING_PREPARATION_SECONDS` | No | Defaults to `900` seconds |
| `TRACKING_HEARTBEAT_SECONDS` | No | Defaults to `15` seconds |
| `LLM_BASE_URL` | No | OpenAI-compatible API base URL; blank disables model answers |
| `LLM_MODEL` | No | Chat-completions model with tool-calling support |
| `LLM_API_KEY` | No | Secret API key; blank enables template-only mode |
| `PORT` | Railway-provided | The app binds to this value; do not set a fixed port in production |

Use Railway's MySQL and Redis service variables to populate the app-facing variables above. `MYSQL_PASSWORD` and `MYSQL_ROOT_PASSWORD` are consumed by this repository's Docker Compose MySQL service only; Railway's app connects using `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`, and `SPRING_DATASOURCE_PASSWORD`. The application does not require the MySQL root password.

## Configuration and security

- Normal-profile startup requires non-blank `JWT_SECRET` (at least 32 bytes), `ADMIN_PASSWORD`, `PAYMENT_WEBHOOK_SECRET`, and `SPRING_DATASOURCE_PASSWORD`; Compose supplies `SPRING_DATASOURCE_PASSWORD` from `MYSQL_PASSWORD`. The application refuses to start if the JWT secret, admin password, or payment webhook secret is missing. Docker Compose requires `MYSQL_PASSWORD`, `MYSQL_ROOT_PASSWORD`, `JWT_SECRET`, `ADMIN_PASSWORD`, and `PAYMENT_WEBHOOK_SECRET`.
- The explicit `local` Spring profile provides development-only JWT/admin-password defaults; activate it deliberately with `$env:SPRING_PROFILES_ACTIVE = "local"`. Do not use that profile or its defaults in a public deployment.
- Compose passes `JWT_SECRET`, `ADMIN_PASSWORD`, and `SPRING_PROFILES_ACTIVE` through when set; `PAYMENT_WEBHOOK_SECRET` is always required. To use the explicit local-profile exception with Compose, set `$env:SPRING_PROFILES_ACTIVE = "local"` and `$env:MYSQL_PASSWORD` / `$env:MYSQL_ROOT_PASSWORD` to local database passwords, then run `docker compose up --build -d`; the local profile will provide the two development credentials, but `PAYMENT_WEBHOOK_SECRET` remains required.
- Eval hooks default to disabled (`EVAL_HOOKS_ENABLED=false`).
- Compose secrets are supplied via environment variables, not committed to this repository.
- MySQL uses InnoDB, READ COMMITTED connection isolation, and UTC server/session/JVM timezones. Offer-expiry comparisons in the dispatch phase must use MySQL `SYSDATE(6)`.
- Since MySQL does not support partial unique indexes, `offer.live_order_id` is a stored generated column containing `order_id` only while status is `PENDING` or `ACCEPTED`; its unique index enforces one live offer per order.
- `/api/auth/login` accepts `{"username","password"}`. Eval actors receive UUID-based identities and JWTs directly.
- Eval rider and restaurant locations are seeded near the supplied `near` coordinates.

## Initial MySQL switch verification (Phase 1)

- `mvn test`: 13 tests run, 0 failures, 0 errors, 0 skipped. The Testcontainers integration tests used MySQL 8 and Redis.
- The integration suite verified the Flyway migration, app authentication/error behavior, eval hooks, Redis health, and MySQL InnoDB, READ COMMITTED isolation, and UTC session timezone.
- `docker compose config` validated, `docker compose up --build -d` built and started all services, and `/health` reported database and Redis `UP`.
- Docker Compose maps host MySQL port `3307` to container port `3306`; port `3306` was already occupied locally.

## Phase 3 verification

- `mvn clean test`: 31 tests run, 0 failures, 0 errors, 0 skipped. The Testcontainers integration tests used real MySQL 8 and Redis containers.
- Payment tests cover raw-byte HMAC signatures, missing/malformed/wrong and out-of-window signatures, malformed and unknown events, amount mismatch, replay, refund handling for cancelled orders, 100 parallel deliveries, and payment/cancellation races.
