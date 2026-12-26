# Tomato Live

Tomato Live is a Java 21/Spring Boot 3 REST backend for food orders, signed payments, rider dispatch, live tracking, ETA, and grounded order support. The deployable runtime is a stateless API/worker process backed by MySQL 8 and Redis 7. The live deployment is [https://tomato-live-backend-production.up.railway.app](https://tomato-live-backend-production.up.railway.app).

See [ARCHITECTURE.md](./ARCHITECTURE.md) for the system view, package boundaries, data model, consistency rules, and operational decisions.

## Production-oriented layout

The code is organized by business capability rather than by technical type:

```text
src/main/java/com/tomato/
├── auth/       controller, service, security
├── orders/     controller, service, domain, dto
├── payments/   controller, service, dto
├── riders/     controller, service, dto
├── dispatch/   service, infrastructure
├── tracking/   controller, service, config
├── support/    controller, service, domain, dto, exception, infrastructure
├── eval/       controller
└── shared/     api, config, health, ratelimit
```

Controllers are HTTP adapters, services own use-case and transaction logic, and Flyway migrations own the database schema. There are intentionally no JPA entities: the transactional hotspots use explicit SQL and row locks so MySQL remains the source of truth for assignment and capacity.

## Setup

Prerequisites: Java 21, Maven 3.9+, Python for the simulator, Docker Desktop with its engine running, PowerShell, and network access for Maven and Docker image pulls. The test suite uses Testcontainers with MySQL 8 and Redis 7.

From a fresh clone:

```powershell
Copy-Item .env.example .env
# Replace every placeholder in .env with local-only values; do not commit .env.
docker compose config
docker compose up --build -d
Invoke-RestMethod http://localhost:8080/health
Start-Process http://localhost:8080/docs
mvn clean test
```

The health response is `UP` only when both `database` and `redis` are `UP`. The OpenAPI UI is at `http://localhost:8080/docs`; the JSON document is at `http://localhost:8080/v3/api-docs`. Compose exposes the application on port `8080`, MySQL on host port `3307`, and Redis on `6379`. Stop the stack with `docker compose down`.

### Environment variables

No values below are credentials. Required means startup or Compose requires a non-blank value; optional values have the defaults shown in the source.

| Variable | Purpose | Required/default |
|---|---|---|
| `MYSQL_PASSWORD` | MySQL application-user password and Spring datasource password in Compose | Required by Compose |
| `MYSQL_ROOT_PASSWORD` | MySQL root password | Required by Compose |
| `JWT_SECRET` | JWT signing key | Required; use at least 32 random bytes |
| `ADMIN_PASSWORD` | Seeded admin password | Required |
| `ADMIN_USERNAME` | Seeded admin username | Optional; `admin` |
| `PAYMENT_WEBHOOK_SECRET` | HMAC-SHA256 key for `X-Signature` | Required |
| `SPRING_DATASOURCE_URL` | JDBC URL | Optional; local MySQL URL |
| `SPRING_DATASOURCE_USERNAME` | JDBC username | Optional; `tomato` |
| `SPRING_DATASOURCE_PASSWORD` | JDBC password | Required by the application; Compose maps `MYSQL_PASSWORD` |
| `SPRING_DATA_REDIS_HOST` | Redis host | Optional; `localhost` locally, `redis` in Compose |
| `SPRING_DATA_REDIS_PORT` | Redis port | Optional; `6379` |
| `SPRING_DATA_REDIS_PASSWORD` | Redis password | Optional; blank |
| `PORT` | HTTP port | Optional; `8080` |
| `TZ` | Process/container timezone | Optional; Compose sets `UTC` |
| `JAVA_TOOL_OPTIONS` | JVM options | Optional; Compose sets UTC timezone |
| `SPRING_PROFILES_ACTIVE` | Active Spring profile | Optional |
| `JWT_EXPIRY_MINUTES` | JWT lifetime | Optional; `1440` |
| `EVAL_HOOKS_ENABLED` | Enables `/api/eval/actors` | Optional; `false` |
| `DISPATCH_RADIUS_KM` | Rider search radius measured from the restaurant | Optional; `100` |
| `TRACKING_SPEED_KMH` | ETA speed | Optional; `20` |
| `TRACKING_PREPARATION_SECONDS` | Default preparation duration used by ETA | Optional; `900` |
| `TRACKING_HEARTBEAT_SECONDS` | SSE heartbeat interval | Optional; `15` |
| `LLM_BASE_URL` | OpenAI-compatible chat-completions base URL | Optional; blank disables model calls |
| `LLM_MODEL` | Model name sent to the provider | Optional; blank disables model calls |
| `LLM_API_KEY` | Provider bearer key | Optional; blank disables model calls |
| `RATE_LIMIT_ENABLED` | Enables fixed-window Redis rate limiting | Optional; `true` |
| `RATE_LIMIT_WINDOW_SECONDS` | Fixed-window duration | Optional; `60` |
| `RATE_LIMIT_DEFAULT_REQUESTS` | General authenticated-user/IP limit | Optional; `3000` |
| `RATE_LIMIT_LOGIN_REQUESTS` | Login per-IP limit | Optional; `10` |
| `RATE_LIMIT_SUPPORT_REQUESTS` | Support per-user/IP limit | Optional; `20` |
| `RATE_LIMIT_EVAL_REQUESTS` | Eval actor per-IP limit | Optional; `60` |
| `RATE_LIMIT_TRUSTED_PROXY_HOPS` | Trusted proxy hops for client-IP resolution | Optional; `1` |
| `DISPATCH_WORKER_CONCURRENCY` | Dispatch worker thread count | Optional; `8` |
| `DISPATCH_JOBS_ENABLED` | Enables outbox, dispatch, expiry, and stale-location jobs | Optional; `true` |

## Test logins

The admin username is the `ADMIN_USERNAME` value, defaulting to `admin`; the password is always the local `ADMIN_PASSWORD` value. Never put the password in this document or in shell history. Login with:

```powershell
$adminUsername = if ($env:ADMIN_USERNAME) { $env:ADMIN_USERNAME } else { 'admin' }
$adminPassword = Read-Host 'Enter ADMIN_PASSWORD'
$login = Invoke-RestMethod -Method Post http://localhost:8080/api/auth/login `
  -ContentType 'application/json' `
  -Body (@{username=$adminUsername; password=$adminPassword} | ConvertTo-Json -Compress)
$adminToken = $login.token
```

For customer, restaurant, and rider credentials, enable eval hooks only in a controlled local environment. The exact request is:

```http
POST /api/eval/actors
Content-Type: application/json

{"riders":1,"restaurants":1,"customers":1,"near":{"lat":12.97,"lng":77.59},"rider_capacity":2}
```

The response shape is:

```json
{"riders":[{"id":"00000000-0000-0000-0000-000000000001","token":"fake-rider-jwt","capacity":2}],"restaurants":[{"id":"00000000-0000-0000-0000-000000000002","token":"fake-restaurant-jwt"}],"customers":[{"id":"00000000-0000-0000-0000-000000000003","token":"fake-customer-jwt"}]}
```

The IDs and tokens above are examples only. Use a returned token as `Authorization: Bearer <token>`.

The eval walkthrough must run against an application started with `EVAL_HOOKS_ENABLED=true`; set that variable in `.env` before `docker compose up --build -d` (and restore it to `false` afterward for a normal local stack).

### Complete local flow

The following PowerShell walkthrough uses returned IDs and tokens, never hard-codes credentials, and signs the exact webhook body bytes. Run the SSE command in a second terminal because it stays open.

```powershell
$base = 'http://localhost:8080'
$env:PAYMENT_WEBHOOK_SECRET = Read-Host 'Enter the PAYMENT_WEBHOOK_SECRET used by the running app'

$actors = Invoke-RestMethod -Method Post "$base/api/eval/actors" `
  -ContentType 'application/json' `
  -Body (@{riders=1; restaurants=1; customers=1; near=@{lat=12.97; lng=77.59}; rider_capacity=2} | ConvertTo-Json -Compress)
$rider = $actors.riders[0]
$restaurant = $actors.restaurants[0]
$customer = $actors.customers[0]

$headers = @{Authorization = "Bearer $($customer.token)"}
$orderBody = @{restaurant_id=$restaurant.id; items=@(@{name='Meal'; qty=1; price=1200}); delivery_location=@{lat=12.97; lng=77.59}} | ConvertTo-Json -Compress
$order = Invoke-RestMethod -Method Post "$base/api/orders" -Headers (@{Authorization="Bearer $($customer.token)"; 'Idempotency-Key'='local-walkthrough-1'}) -ContentType 'application/json' -Body $orderBody

$paymentBody = @{id='local-payment-event-1'; type='payment.succeeded'; data=@{order_id=$order.id; amount=$order.total}} | ConvertTo-Json -Compress
$timestamp = [DateTimeOffset]::UtcNow.ToUnixTimeSeconds()
$hmac = [System.Security.Cryptography.HMACSHA256]::new([Text.Encoding]::UTF8.GetBytes($env:PAYMENT_WEBHOOK_SECRET))
$digest = -join ($hmac.ComputeHash([Text.Encoding]::UTF8.GetBytes("$timestamp.$paymentBody")) | ForEach-Object { $_.ToString('x2') })
Invoke-RestMethod -Method Post "$base/api/payments/webhook" -Headers @{'X-Signature'="t=$timestamp,v1=$digest"} -ContentType 'application/json' -Body $paymentBody

$restaurantHeaders = @{Authorization="Bearer $($restaurant.token)"}
Invoke-RestMethod -Method Post "$base/api/orders/$($order.id)/status" -Headers $restaurantHeaders -ContentType 'application/json' -Body '{"status":"ACCEPTED"}'
Invoke-RestMethod -Method Post "$base/api/orders/$($order.id)/status" -Headers $restaurantHeaders -ContentType 'application/json' -Body '{"status":"READY"}'

$riderHeaders = @{Authorization="Bearer $($rider.token)"}
Invoke-RestMethod -Method Post "$base/api/riders/$($rider.id)/location" -Headers $riderHeaders -ContentType 'application/json' -Body '{"lat":12.9700,"lng":77.5900}'
$offer = $null
for ($attempt=0; $attempt -lt 30; $attempt++) {
  $offers = Invoke-RestMethod -Method Get "$base/api/riders/$($rider.id)/offers" -Headers $riderHeaders
  $offer = @($offers.offers | Where-Object { $_.order_id -eq $order.id }) | Select-Object -First 1
  if ($null -ne $offer) { break }
  Start-Sleep -Seconds 1
}
if ($null -eq $offer) { throw 'No offer arrived' }
Invoke-RestMethod -Method Post "$base/api/riders/$($rider.id)/offers/$($offer.offer_id)/accept" -Headers $riderHeaders
Invoke-RestMethod -Method Post "$base/api/orders/$($order.id)/status" -Headers $riderHeaders -ContentType 'application/json' -Body '{"status":"PICKED_UP"}'
Invoke-RestMethod -Method Post "$base/api/orders/$($order.id)/status" -Headers $riderHeaders -ContentType 'application/json' -Body '{"status":"DELIVERED"}'

Invoke-RestMethod -Method Post "$base/api/support/ask" -Headers $headers -ContentType 'application/json' -Body (@{order_id=$order.id; question='Where is my order?'} | ConvertTo-Json -Compress)
```

In a second terminal, authenticated customer SSE tracking is:

```powershell
curl.exe -N -H "Authorization: Bearer <customer-token>" "http://localhost:8080/api/orders/<order-id>/track"
```

The webhook signature is `t=<unix-seconds>,v1=<lowercase-hex-HMAC-SHA256>` over the exact bytes of `ASCII(timestamp) + "." + raw JSON body`. The application accepts timestamps within five minutes of the current time, requires `payment.succeeded`, and requires the integer amount to equal the order total.

## API summary

Request bodies use the assumed shapes below. Unknown JSON fields are ignored. `restaurant_id` also accepts `restaurantId`; `delivery_location` accepts `deliveryLocation`; item `qty` accepts `quantity`; item `price` accepts `unit_price`; status `status` accepts `new_status` and `newStatus`.

| Method and path | Role/authentication | Example body or result |
|---|---|---|
| `POST /api/auth/login` | Public | `{"username":"<username>","password":"<password>"}` Ã¢â€ â€™ `{"token":"<jwt>"}` |
| `POST /api/orders` | Customer; requires `Idempotency-Key` | `{"restaurant_id":"<restaurant-id>","items":[{"name":"Meal","qty":1,"price":1200}],"delivery_location":{"lat":12.97,"lng":77.59}}` |
| `GET /api/orders/{orderId}` | Owning customer, restaurant, assigned rider, or admin | Returns `id`, `status`, and `total` |
| `POST /api/orders/{orderId}/status` | Restaurant for `ACCEPTED`/`READY`; assigned rider for `PICKED_UP`/`DELIVERED`; customer/restaurant/admin according to cancellation rules | `{"status":"READY"}` |
| `POST /api/riders/{riderId}/location` | Matching rider only | `{"lat":12.971,"lng":77.591}` |
| `GET /api/riders/{riderId}/offers` | Matching rider only | `{"offers":[{"offer_id":"<offer-id>","order_id":"<order-id>"}]}` |
| `POST /api/riders/{riderId}/offers/{offerId}/accept` | Matching rider only | No body; returns accepted offer/order identifiers |
| `GET /api/orders/{orderId}/track` | Owning customer or admin; SSE | `snapshot`, `status`, `location`, and `eta` events; browser clients may use `?token=<jwt>` |
| `POST /api/payments/webhook` | Signature only; no JWT | `{"id":"<event-id>","type":"payment.succeeded","data":{"order_id":"<order-id>","amount":1200}}` plus `X-Signature` |
| `POST /api/support/ask` | Customer for own order or admin | `{"order_id":"<order-id>","question":"Why is it late?"}` |
| `GET /api/admin/support/delays/{orderId}` | Admin | Returns deterministic delay facts |
| `POST /api/eval/actors` | Public only when `EVAL_HOOKS_ENABLED=true` | `{"riders":1,"restaurants":1,"customers":1,"near":{"lat":12.97,"lng":77.59},"rider_capacity":2}` |
| `GET /health` | Public | Application, database, and Redis status |
| `GET /api/admin/health` | Authenticated admin | `{"status":"UP"}` |
| `GET /docs` | Public | Swagger UI |

Order states are `PLACED -> ACCEPTED -> READY -> PICKED_UP -> DELIVERED`, with `CANCELLED` as a terminal state. Payment status is separate: `PENDING` or `PAID`. `ACCEPTED` requires `PAID`. Errors use `{"error":{"code","message","details","request_id"}}`.

## Feature status

| Feature | Status | Verification in this repository |
|---|---|---|
| M1 foundation, auth, migrations, Compose, eval hooks | Done | 13 security/configuration tests passed; deployed health and OpenAPI checks passed. |
| M2 orders, state machine, idempotency | Done | `OrdersIntegrationTest`: 10 tests passed in each full Maven run. |
| M3 signed payment webhook | Done | `PaymentWebhookIntegrationTest`: 9 tests passed in each full Maven run. |
| M4 locations and dispatch | Done | `DispatchIntegrationTest`: 17 tests passed in the current clean Maven run. |
| M5 dispatch race/load simulation | Done | 300 orders / 100 riders passed with zero double assignments, zero capacity violations, zero stuck orders, and p95 assignment time of 2.251s. |
| M6 SSE tracking and ETA | Done | `TrackingIntegrationTest`: 3 tests passed; deployed acceptance tracking and ETA checks passed. |
| M7 support and grounded tool use | Done | `SupportIntegrationTest`: 12 tests passed; deployed AI support checks passed. |
| G1 race tests | Done | Parallel race tests passed in the orders, payment, and dispatch integration classes. |
| G2 dispatch simulator | Done | `scripts/simulate_phase5.py` passed the 300-order / 100-rider run with `--complete-orders`; see the runtime report for metrics. |
| Rate limiting | Done | 5 rate-limit tests passed in each full Maven run. |

Not implemented: surge-aware assignment and order batching.

Known limits:

- The deployment target is one city and one application. The local simulator result is not a substitute for measuring the production tier under production network conditions.
- Rider locations live in Redis; each ping writes GEO and last-seen data and is not persisted to MySQL. Riders older than 60 seconds are stale.
- ETA uses straight-line haversine distance multiplied by 1.3 and the configured speed; it is not road routing or traffic-aware.
- The support model provider may return rate-limit/quota errors or be unavailable. The endpoint returns deterministic template answers with facts when the model is unset, unavailable, times out, exceeds quota, calls the wrong tools, or contradicts facts.

## Verification and performance

The black-box acceptance suite is in [`acceptance/`](./acceptance/). Run it with
`python acceptance/run.py --base-url <url>`; see [`acceptance/README.md`](./acceptance/README.md)
for the `--slow` and `--load` options.

The current local dispatch simulation passed with 300 orders and 100 riders using:
`python scripts/simulate_phase5.py --base-url http://localhost:8080 --orders 300 --riders 100 --duration-seconds 120 --drain-timeout-seconds 90 --complete-orders`.


The current validation is documented in [runtime-validation-report.md](./runtime-validation-report.md), generated 2026-12-26. `mvn clean test` completed with **75 tests, 0 failures, 0 errors, and 0 skipped**. Testcontainers provisioned MySQL 8 and Redis 7 successfully during the run. The deployed HTTPS acceptance suite also passed **100.0/100 points**, with zero failed checks and zero HTTP 429 responses.

The dispatch worker creates `dispatch:ready` and the `dispatch-workers` consumer group during initialization and before scheduled reads. If Redis data is cleared or the group is removed, the next scheduled cycle recreates it. A release should still verify `/health`, `/docs`, and the acceptance flow against the actual deployment because repository tests do not prove external service availability.

### Release checklist

- Provide non-placeholder `JWT_SECRET`, `ADMIN_PASSWORD`, `PAYMENT_WEBHOOK_SECRET`, and database credentials through the deployment secret store.
- Keep `spring.jpa.hibernate.ddl-auto=validate`; apply schema changes only through a reviewed Flyway migration.
- Keep `EVAL_HOOKS_ENABLED=false` in production.
- Run `mvn clean test`, build the image, and confirm the container runs as its non-root `appuser`.
- Verify `/health`, `/actuator/health`, `/docs`, and the signed payment webhook in the target environment.
- Review logs for `dispatch_stage=stream_published` and `dispatch_stage=worker_picked_up` during a controlled order-flow test.

## AI usage log

| Area | What AI did | What I did | How it was verified |
|---|---|---|---|
| Architecture | Reviewed domain boundaries, data ownership, dispatch consistency, and operational risks | Confirmed package layout and transaction boundaries | `ARCHITECTURE.md`, integration tests, and runtime report |
| Implementation | Applied configuration and container hardening updates | Reviewed the resulting diff and retained existing API contracts | Maven build/test and source inspection |
| Tests | Executed the clean Maven test suite after the package reorganization | Reviewed the result and confirmed no failures or errors | `mvn clean test`: 75 passed |
| Documentation | Updated setup, layout, configuration, release checklist, and validation caveats | Kept historical test claims labeled as historical | `README.md` and `ARCHITECTURE.md` |

Runtime support is `POST /api/support/ask`. The application sends tool-enabled chat-completion requests to the OpenAI-compatible endpoint formed from `LLM_BASE_URL` plus `/chat/completions`, using `LLM_MODEL` and `LLM_API_KEY`. The model is required to use the owned-order tools `get_order`, `get_rider_location`, `get_eta`, and `get_delay_facts`; code checks ownership and validates the answer. If the provider is not configured, unavailable, times out, rate-limits, exceeds quota, omits a required tool, or contradicts facts, the service returns a deterministic template answer and the collected facts.
