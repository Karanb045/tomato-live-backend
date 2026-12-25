# Tomato Live

Tomato Live is a single-city food-delivery backend for order state, payment webhooks, dispatch, rider location, live tracking, and AI-assisted order support. Its design target is 50,000 orders per day in one city; the synthetic dispatch measurements are reported below and are not an SLA. It is implemented as a Java 21 / Spring Boot 3 application and deployed at <https://tomato-live-backend-production.up.railway.app>.

The project follows the eight implementation phases in [tomato_live_build_plan.md](./tomato_live_build_plan.md). The API, rather than a frontend, is the primary product surface. Swagger UI is available at `/docs`; the generated OpenAPI document is at `/v3/api-docs`.

## Architecture

- One Spring Boot deployable, organized into `auth`, `orders`, `payments`, `riders`, `dispatch`, `tracking`, `support`, `eval`, and `common` modules.
- MySQL 8/InnoDB and Flyway are authoritative for order state, payments, offers, rider capacity, idempotency, and the dispatch outbox. Transactions use READ COMMITTED and UTC.
- Redis stores the rider GEO index and last-seen timestamps, dispatch Streams, and tracking pub/sub state. Redis suggests dispatch candidates; MySQL locks and constraints decide assignment.
- Dispatch runs asynchronously from the READY transition through an outbox publisher and Redis Stream consumer group. Tracking streams snapshots and status, location, and ETA updates over SSE.
- JWT authentication protects customer, restaurant, rider, and admin operations. The signed payment webhook is authenticated by HMAC rather than JWT. Eval actor creation is disabled unless explicitly enabled.

## Environment variable names

The complete set used by the app, Docker Compose, and repository scripts is listed below. Names only:

```text
ADMIN_PASSWORD
ADMIN_USERNAME
EVAL_HOOKS_ENABLED
JAVA_TOOL_OPTIONS
JWT_EXPIRY_MINUTES
JWT_SECRET
LLM_API_KEY
LLM_BASE_URL
LLM_MODEL
RATE_LIMIT_DEFAULT_REQUESTS
RATE_LIMIT_ENABLED
RATE_LIMIT_EVAL_REQUESTS
RATE_LIMIT_LOGIN_REQUESTS
RATE_LIMIT_SUPPORT_REQUESTS
RATE_LIMIT_TRUSTED_PROXY_HOPS
RATE_LIMIT_WINDOW_SECONDS
MYSQL_DATABASE
MYSQL_PASSWORD
MYSQL_ROOT_PASSWORD
MYSQL_USER
PAYMENT_WEBHOOK_SECRET
PORT
SPRING_DATA_REDIS_HOST
SPRING_DATA_REDIS_PASSWORD
SPRING_DATA_REDIS_PORT
SPRING_DATASOURCE_PASSWORD
SPRING_DATASOURCE_URL
SPRING_DATASOURCE_USERNAME
SPRING_PROFILES_ACTIVE
TRACKING_HEARTBEAT_SECONDS
TRACKING_PREPARATION_SECONDS
TRACKING_SPEED_KMH
TZ
```

`.env.example` contains placeholders for required local values and leaves the optional model settings blank. `.env` is ignored and must not be committed. Railway uses the app-facing datasource/Redis variables and injects `PORT`; its service variables should be mapped to the app-facing names in Railway settings.

## API summary

`/docs` is public and lists the deployed operations. Protected routes use `Authorization: Bearer <JWT>` unless noted.
API errors use the common `{"error":{"code","message","details","request_id"}}` shape.

| Method and path | Access / purpose |
|---|---|
| `POST /api/auth/login` | Public; exchange username/password for a JWT |
| `POST /api/orders` | Customer; create an idempotent order |
| `GET /api/orders/{orderId}` | Owning customer/restaurant, assigned rider, or admin; fetch order |
| `POST /api/orders/{orderId}/status` | Authorized restaurant, assigned rider, customer cancellation, or admin transition |
| `POST /api/payments/webhook` | Public; signed `payment.succeeded` callback, no JWT |
| `POST /api/riders/{riderId}/location` | Matching rider; write a location ping |
| `GET /api/riders/{riderId}/offers` | Matching rider; list live offers |
| `POST /api/riders/{riderId}/offers/{offerId}/accept` | Matching rider; accept an offer |
| `GET /api/orders/{orderId}/track` | Owning customer or admin; SSE tracking stream |
| `POST /api/support/ask` | Customer for their own order, or admin; grounded AI/template support |
| `GET /api/admin/support/delays/{orderId}` | Admin; code-classified delay facts for operations |
| `POST /api/eval/actors` | Public only while eval hooks are enabled; create test actors |
| `GET /health` | Public application, database, and Redis health |
| `GET /api/admin/health` | Admin health endpoint |

### Request examples and assumed bodies

The request shapes below are the implemented assumptions for bodies that were not fully specified in the original brief. Monetary `price` and `amount` values are integer minor currency units.

Login:

```http
POST /api/auth/login
Content-Type: application/json

{"username":"<admin-username>","password":"<admin-password>"}
```

Create an order (requires a unique `Idempotency-Key` header):

```http
POST /api/orders
Authorization: Bearer <customer-jwt>
Idempotency-Key: <unique-request-key>
Content-Type: application/json

{"restaurant_id":"<restaurant-uuid>","items":[{"name":"Meal","qty":1,"price":1200}],"delivery_location":{"lat":12.97,"lng":77.59}}
```

Change order status:

```http
POST /api/orders/<order-uuid>/status
Authorization: Bearer <restaurant-jwt>
Content-Type: application/json

{"status":"ACCEPTED"}
```

Record a rider ping:

```http
POST /api/riders/<rider-uuid>/location
Authorization: Bearer <rider-jwt>
Content-Type: application/json

{"lat":12.971,"lng":77.591}
```

Payment webhook (the HMAC is over `<timestamp>.<exact raw body bytes>`):

```http
POST /api/payments/webhook
X-Signature: t=<unix-seconds>,v1=<64-hex-character-hmac>
Content-Type: application/json

{"id":"<unique-event-id>","type":"payment.succeeded","data":{"order_id":"<order-uuid>","amount":1200}}
```

Ask support:

```http
POST /api/support/ask
Authorization: Bearer <customer-jwt>
Content-Type: application/json

{"order_id":"<order-uuid>","question":"Where is my order?"}
```

Eval actor request (temporarily enable eval hooks only in a controlled environment):

```http
POST /api/eval/actors
Content-Type: application/json

{"riders":1,"restaurants":1,"customers":2,"near":{"lat":12.97,"lng":77.59},"rider_capacity":2}
```

Bodyless offer, order, and operations requests:

```http
GET /api/orders/<order-uuid>
Authorization: Bearer <customer-jwt>

GET /api/riders/<rider-uuid>/offers
Authorization: Bearer <rider-jwt>

POST /api/riders/<rider-uuid>/offers/<offer-uuid>/accept
Authorization: Bearer <rider-jwt>

GET /api/orders/<order-uuid>/track
Authorization: Bearer <customer-jwt>
Accept: text/event-stream

GET /api/admin/support/delays/<order-uuid>
Authorization: Bearer <admin-jwt>
```

The tracking endpoint emits SSE events; browser `EventSource` clients may authenticate with `?token=<JWT>`, which must not be logged.

## Run locally with Docker Compose (PowerShell)

Requirements: Java 21, Maven 3.9+, Docker Desktop with its engine running, and network access to pull the MySQL 8, Redis, and Java images.
MySQL is exposed on host port `3307` (container port `3306`) to avoid colliding with a local MySQL server.

From an empty working folder, clone the repository. Compose automatically loads the repository-root `.env` file. Replace required placeholders with local-only values before starting; use a new local database volume or keep the application and root MySQL passwords consistent with an existing volume. Leave the three optional LLM settings blank for template-only support. `.env` is ignored by Git and excluded from the Docker build context.

Run from PowerShell:

```powershell
git clone https://github.com/Karanb045/tomato-live-backend.git
Set-Location .\tomato-live-backend
Copy-Item .env.example .env
# Replace the placeholder values in .env; do not commit that file.
docker compose config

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
mvn clean test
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

The live PowerShell check defaults to local Compose and accepts `-BaseUrl` for an HTTP deployment, for example `.\scripts\verify-phase4-live.ps1 -BaseUrl https://tomato-live-backend-production.up.railway.app`. For a non-local URL it does not run Docker commands or change deployment variables. The full remote flow signs a test webhook using `PAYMENT_WEBHOOK_SECRET` from the local ignored `.env` file; it does not print the value or remove the delivered test orders it creates. The V4 migration and rider-load database assertions are reported as `SKIPPED (needs database access)` remotely; they remain hard checks in local mode. The script prints passed/failed/skipped counts and exits `0` when no check failed, or `1` when any check fails.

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
python .\scripts\simulate_phase5.py --base-url https://tomato-live-backend-production.up.railway.app --rider-capacity 2 --complete-orders
```

Optional arguments `--orders`, `--riders`, `--duration-seconds`, `--rider-capacity`, and `--drain-timeout-seconds` tune the workload; the required run defaults are 300 orders, 100 riders, and 120 seconds.

### Observed performance

The following capacity-2 simulator runs created and completed 300 orders with 100 riders over a 120-second creation window, with pickup/delivery enabled. These are point-in-time synthetic results, not service-level objectives.

| Environment and run | Completed | Double assignments | Capacity violations | Stuck/unassigned after drain | Assignment average | Assignment p95 |
|---|---:|---:|---:|---:|---:|---:|
| Local, 2026-12-22 | 300/300 | 0 | 0 | 0 | 0.935 s | 1.408 s |
| Railway, 2026-12-23 | 300/300 | 0 | 0 | 0 | 4.018 s | 7.275 s |

The simulator's “stuck while a rider was free” metric is evaluated at the end of draining and can miss transient waits; its capacity metric is based on observed offers/acceptances rather than a final database audit. The MySQL integration tests separately assert assignment uniqueness and rider capacity for their test workload. Results vary with network, database, and deployment load.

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
- For a controlled remote check, pass `-BaseUrl https://tomato-live-backend-production.up.railway.app`. Remote mode never changes deployment configuration, skips Docker and container-log checks, and requires eval actors to already be enabled. It measures event delivery against a 5-second no-buffering threshold and keeps the SSE connection open for a 60-second quiet period to observe heartbeats. If remote eval hooks are disabled, actor-dependent checks are reported as skipped.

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
- `.\scripts\verify-phase7-live.ps1`: local verification passed across the five order stages and both customer-authored questions.
- A local Gemini-backed `/api/support/ask` request returned `mode=MODEL` with the validated `PLACED` status and facts. The API key was not printed. Eval hooks were disabled again after the check.
- Docker Compose configuration validated; the rebuilt local app and its MySQL/Redis dependencies reported healthy.

Run the end-to-end Phase 7 flow locally with `.\scripts\verify-phase7-live.ps1`. It creates eval actors, creates and pays an order with a signed webhook, asks both support questions at each order stage, and checks customer ownership and missing-token responses. For this deployment use `.\scripts\verify-phase7-live.ps1 -BaseUrl https://tomato-live-backend-production.up.railway.app`; remote eval actors must already be enabled. Remote mode does not modify deployment settings, so disable remote eval hooks in the deployment environment after the run. The script prints each answer, model/template source, and facts, but never prints actor tokens or the API key. The order GET endpoint returns status and total but no ETA; the script checks answer status against that endpoint and checks answer ETA against the returned `facts.eta` from the code-owned `get_eta` tool.

## Railway deployment

The live base URL is <https://tomato-live-backend-production.up.railway.app>; `/health` and `/docs` are available there. The app binds to Railway's `PORT` and uses port `8080` locally. Map Railway's MySQL and Redis service values to the app-facing names listed above. `MYSQL_DATABASE`, `MYSQL_USER`, `MYSQL_PASSWORD`, and `MYSQL_ROOT_PASSWORD` are for this repository's Compose MySQL service, not Railway's app connection.

## Rate limiting bonus

Rate limiting is enabled by default and uses an atomic fixed Redis window. The counter key is scoped to the JWT subject when a valid JWT is present, otherwise to the client IP. On Railway, the client IP is taken from the left-most `X-Forwarded-For` address using `RATE_LIMIT_TRUSTED_PROXY_HOPS=1` (one trusted Railway proxy hop); the direct socket address is the fallback when the header is absent. Redis errors are logged and requests are allowed (fail open).

Configure the limiter with these environment variables:

| Variable | Default | Meaning |
|---|---:|---|
| `RATE_LIMIT_ENABLED` | `true` | Set to `false` to disable all rate limiting. |
| `RATE_LIMIT_WINDOW_SECONDS` | `60` | Fixed counter window length. |
| `RATE_LIMIT_DEFAULT_REQUESTS` | `3000` | General per-user/IP limit. |
| `RATE_LIMIT_LOGIN_REQUESTS` | `10` | `POST /api/auth/login` per IP. |
| `RATE_LIMIT_SUPPORT_REQUESTS` | `20` | `POST /api/support/ask` per JWT subject (or IP). |
| `RATE_LIMIT_EVAL_REQUESTS` | `60` | `POST /api/eval/actors` per IP when unauthenticated. |
| `RATE_LIMIT_TRUSTED_PROXY_HOPS` | `1` | Number of trusted proxy hops used to resolve `X-Forwarded-For`. |

Rider location pings, rider offer polling, rider offer acceptance, the payment webhook, `GET /api/orders/**`, `/health`, `/docs` and its documentation assets, and SSE tracking connections are exempt so normal dispatch and tracking traffic are not throttled. Tight limits remain only on login and support questions; eval actor creation has a 60/minute IP limit. Limited requests return `429` with the standard error shape and a `Retry-After` header. The response code is `RATE_LIMITED` and includes `details.retry_after_seconds`.

### Live rate-limit verification

- Login was limited to **10 attempts per minute per IP**: attempts 1–10 returned `401`, and attempts 11–12 returned `429` with `Retry-After` and the standard `RATE_LIMITED` error body. After the window expired, the same wrong-password request returned `401` again instead of `429`.
- Three local capacity-2 simulator runs and two Railway capacity-2 runs completed with **zero HTTP 429 responses**. Each run completed 300/300 orders with zero double assignments, capacity violations, stuck/unassigned orders, and application errors.
- The deployed defaults are `3000` general requests/minute/user, `10` login attempts/minute/IP, `20` support questions/minute/user, and `60` eval actor requests/minute/IP. Set `RATE_LIMIT_ENABLED=false` to turn rate limiting off.

## Configuration and security

- Normal-profile startup requires `JWT_SECRET` (at least 32 bytes), `ADMIN_PASSWORD`, `PAYMENT_WEBHOOK_SECRET`, and `SPRING_DATASOURCE_PASSWORD`; Compose supplies `SPRING_DATASOURCE_PASSWORD` from `MYSQL_PASSWORD`. Docker Compose also requires `MYSQL_PASSWORD` and `MYSQL_ROOT_PASSWORD`.
- The explicit `local` Spring profile provides development-only JWT/admin-password defaults; activate it deliberately with `$env:SPRING_PROFILES_ACTIVE = "local"`. Do not use that profile or its defaults in a public deployment.
- Compose passes `JWT_SECRET`, `ADMIN_PASSWORD`, and `SPRING_PROFILES_ACTIVE` through when set; `PAYMENT_WEBHOOK_SECRET` is always required. To use the explicit local-profile exception with Compose, set `$env:SPRING_PROFILES_ACTIVE = "local"` and `$env:MYSQL_PASSWORD` / `$env:MYSQL_ROOT_PASSWORD` to local database passwords, then run `docker compose up --build -d`; the local profile will provide the two development credentials, but `PAYMENT_WEBHOOK_SECRET` remains required.
- Eval hooks default to disabled (`EVAL_HOOKS_ENABLED=false`).
- Compose secrets are supplied via environment variables, not committed to this repository.
- MySQL uses InnoDB, READ COMMITTED connection isolation, and UTC server/session/JVM timezones. Offer-expiry comparisons in the dispatch phase must use MySQL `SYSDATE(6)`.
- Since MySQL does not support partial unique indexes, `offer.live_order_id` is a stored generated column containing `order_id` only while status is `PENDING` or `ACCEPTED`; its unique index enforces one live offer per order.
- `/api/auth/login` accepts `{"username","password"}`. Eval actors receive UUID-based identities and JWTs directly.
- Eval rider and restaurant locations are seeded near the supplied `near` coordinates.

## Dispatch and location behavior

MySQL is the assignment authority. The READY outbox prevents dispatch work from running inside the status HTTP request. A worker locks the order before the offer and rider, checks that the order has no assigned rider or live offer, and reserves rider capacity in the same transaction that inserts the offer. A generated-column unique index allows only one `PENDING` or `ACCEPTED` offer per order. Accepting locks those rows in the same order and moves one unit from reserved to current rider load. Together, the order lock, live-offer uniqueness, and transactional capacity accounting prevent a concurrent assignment from creating a second rider or exceeding capacity.

Offers expire after 30 seconds. Accepting an expired offer returns `409 OFFER_EXPIRED`; expiry releases its reserved rider capacity, records the event, and queues the READY order for reassignment. The expiry worker and accept transaction use MySQL `SYSDATE(6)` so the race has one transactional outcome.

Each accepted rider location ping updates Redis GEO coordinates and a last-seen sorted-set score, then publishes a location update for tracking. There is no per-ping MySQL write. At a five-second ping interval, 100 riders produce 20 pings/second and 5,000 riders produce 1,000 pings/second. Each ping performs two Redis index writes plus one pub/sub publish; this is a sizing calculation, not a capacity guarantee. Riders older than 60 seconds are excluded at query time and removed by cleanup.

## Known limits and AI assistance

- The service models one city and one deployable application. There is no customer-facing web/mobile frontend.
- ETA is a straight-line haversine estimate multiplied by `1.3` and an average speed; it does not use road routing, live traffic, or a mapping provider.
- Payment is received through a signed webhook; the service does not call a payment processor. A late payment or cancellation can require an external refund, reported as `REFUND_REQUIRED`.
- Redis holds live rider location and coordination/tracking data. This implementation does not persist every location ping to MySQL.
- AI support is optional. With blank model settings or provider errors, it returns deterministic templates; the model cannot determine status, ETA, or delay classification.
- Surge-aware assignment and multi-order rider batching are not implemented.
- Eval hooks are disabled by default and should remain disabled in public production unless a controlled test explicitly requires them. The remote verifier does not modify deployment settings.

AI assistance was used while implementing and documenting this project. The code, tests, and operational evidence—not generated prose—are the source of truth for behavior and performance; review the API contract and deployment settings before relying on them operationally.

## Initial MySQL switch verification (Phase 1)

- `mvn test`: 13 tests run, 0 failures, 0 errors, 0 skipped. The Testcontainers integration tests used MySQL 8 and Redis.
- The integration suite verified the Flyway migration, app authentication/error behavior, eval hooks, Redis health, and MySQL InnoDB, READ COMMITTED isolation, and UTC session timezone.
- `docker compose config` validated, `docker compose up --build -d` built and started all services, and `/health` reported database and Redis `UP`.
- Docker Compose maps host MySQL port `3307` to container port `3306`; port `3306` was already occupied locally.

## Phase 3 verification

- `mvn clean test`: 31 tests run, 0 failures, 0 errors, 0 skipped. The Testcontainers integration tests used real MySQL 8 and Redis containers.
- Payment tests cover raw-byte HMAC signatures, missing/malformed/wrong and out-of-window signatures, malformed and unknown events, amount mismatch, replay, refund handling for cancelled orders, 100 parallel deliveries, and payment/cancellation races.

## Phase 8 final checks

- Fresh-clone workflow: copied `.env.example`, filled required local-only placeholders, validated Compose, built and started an isolated Compose stack, then confirmed `/health` reported the app, MySQL, and Redis `UP` and `/docs` returned HTTP 200. Host ports were remapped only in the temporary clone because this workstation already had the default ports in use.
- `mvn clean test` from the fresh clone: 62 tests run, 0 failures, 0 errors, 0 skipped. Testcontainers used real MySQL 8 and Redis.
- Railway `/health` reported the app, database, and Redis `UP`; `/docs` and `/v3/api-docs` returned HTTP 200. OpenAPI listed all required API operations plus the auth and health endpoints.
- `.env` is ignored and has never been tracked. Current local secret values were not found in reachable Git history; scans found no AWS, Google API, GitHub token, OpenAI key, private-key, or long webhook-key patterns. `.env.example` contains placeholders only; optional model settings are blank.
