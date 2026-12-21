# Tomato Live

Phase 1 provides the Spring Boot skeleton, MySQL 8/Flyway schema, Redis connectivity, JWT authentication, uniform API errors, `/health`, `/docs`, and eval actor creation.

## Run locally with Docker Compose (PowerShell)

Requirements: Java 21, Maven 3.9+, Docker Desktop with its engine running, and network access to pull the MySQL 8, Redis, and Java images.
MySQL is exposed on host port `3307` (container port `3306`) to avoid colliding with a local MySQL server.

Run from PowerShell:

```powershell
Set-Location D:\project\Tomato
$bytes = New-Object byte[] 48
$rng = [Security.Cryptography.RandomNumberGenerator]::Create()
$rng.GetBytes($bytes)
$env:JWT_SECRET = [Convert]::ToBase64String($bytes)
$rng.Dispose()
$env:ADMIN_PASSWORD = Read-Host "Choose an admin password"
$env:MYSQL_PASSWORD = Read-Host "Choose a local MySQL application password"
$env:MYSQL_ROOT_PASSWORD = Read-Host "Choose a local MySQL root password"
$env:ADMIN_USERNAME = "admin"
$env:EVAL_HOOKS_ENABLED = "false"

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

Eval is **off by default**; a request to `/api/eval/actors` returns HTTP 404 with the standard error object. To explicitly enable it for local testing, set `$env:EVAL_HOOKS_ENABLED = "true"` and run `docker compose up -d --force-recreate app`. Run it with `"false"` (or unset) to disable it again and recreate the app container.

`mvn test` runs the unit and Testcontainers integration tests against fresh real MySQL 8 and Redis containers. A functioning Docker engine is required. `docker compose down` stops the app and dependencies while preserving the database volume.

## Configuration and security

- The default profile requires non-blank `JWT_SECRET` (at least 32 bytes), `ADMIN_PASSWORD`, and `SPRING_DATASOURCE_PASSWORD`. The application refuses to start if the JWT secret or admin password is missing. Docker Compose also requires `MYSQL_PASSWORD` and `MYSQL_ROOT_PASSWORD`.
- The explicit `local` Spring profile provides development-only JWT/admin-password defaults; activate it deliberately with `$env:SPRING_PROFILES_ACTIVE = "local"`. Do not use that profile or its defaults in a public deployment.
- Compose passes `JWT_SECRET`, `ADMIN_PASSWORD`, and `SPRING_PROFILES_ACTIVE` through only when set. To use the explicit local-profile exception with Compose, set `$env:SPRING_PROFILES_ACTIVE = "local"` and `$env:MYSQL_PASSWORD` / `$env:MYSQL_ROOT_PASSWORD` to local database passwords, then run `docker compose up --build -d`; the local profile will provide the two development credentials.
- Eval hooks default to disabled (`EVAL_HOOKS_ENABLED=false`).
- Compose secrets are supplied via environment variables, not committed to this repository.
- MySQL uses InnoDB, READ COMMITTED connection isolation, and UTC server/session/JVM timezones. Offer-expiry comparisons in the dispatch phase must use MySQL `SYSDATE(6)`.
- Since MySQL does not support partial unique indexes, `offer.live_order_id` is a stored generated column containing `order_id` only while status is `PENDING` or `ACCEPTED`; its unique index enforces one live offer per order.
- `/api/auth/login` accepts `{"username","password"}`. Eval actors receive UUID-based identities and JWTs directly.
- Eval rider and restaurant locations are seeded near the supplied `near` coordinates.

## MySQL switch verification

- `mvn test`: 13 tests run, 0 failures, 0 errors, 0 skipped. The Testcontainers integration tests used MySQL 8 and Redis.
- The integration suite verified the Flyway migration, app authentication/error behavior, eval hooks, Redis health, and MySQL InnoDB, READ COMMITTED isolation, and UTC session timezone.
- `docker compose config` validated, `docker compose up --build -d` built and started all services, and `/health` reported database and Redis `UP`.
- Docker Compose maps host MySQL port `3307` to container port `3306`; port `3306` was already occupied locally.
- No Phase 2 order endpoints, idempotency behavior, or order state machine were implemented.
