# Tomato Live architecture

## System view

```mermaid
flowchart LR
  Client[Customer / Restaurant / Rider / Admin]
  API[Spring Boot REST API]
  MySQL[(MySQL 8 / InnoDB / Flyway)]
  Redis[(Redis 7)]
  Geo[GEO riders:geo + last_seen]
  Streams[Redis Stream dispatch:ready]
  PubSub[Redis pub/sub tracking:orders]
  Outbox[dispatch_outbox]
  Publisher[Outbox publisher]
  Worker[Dispatch stream worker]
  Jobs[Scheduler jobs]
  SSE[SSE tracking subscribers]
  Webhook[Payment webhook]
  Support[Support service]
  LLM[Configured OpenAI-compatible LLM provider]

  Client --> API
  API --> MySQL
  API --> Redis
  API --> Webhook
  API --> Support
  API --> SSE
  API -->|READY transaction| Outbox
  Publisher --> Outbox
  Publisher --> Streams
  Worker --> Streams
  Worker --> MySQL
  Worker --> Geo
  Jobs --> Publisher
  Jobs --> Worker
  Jobs --> MySQL
  Jobs --> Geo
  API -->|location and status events| PubSub
  PubSub --> SSE
  Support -->|four owned tools| MySQL
  Support -->|location and ETA facts| Redis
  Support --> LLM
  Webhook --> MySQL
```

The API is the only deployable. MySQL is authoritative for order, payment, offer, capacity, and idempotency state. Redis supplies rider GEO/last-seen candidate hints, dispatch Streams, and tracking pub/sub. The application uses UTC and READ COMMITTED. The container runs as a non-root user; secrets are injected by the environment rather than stored in the image.

### Code organization

The Java source is organized by business capability, with explicit internal boundaries:

| Package | Responsibility | Boundary rule |
|---|---|---|
| `auth` | JWT parsing, security filter chain, admin seeding | Owns authentication and role decisions |
| `orders` | Order requests/responses and lifecycle transitions | Owns order-state invariants and idempotency |
| `payments` | HMAC webhook and payment outcomes | Never trusts webhook identity without signature validation |
| `riders` | Location updates and rider-facing offer APIs | Delegates assignment decisions to `dispatch` |
| `dispatch` | Outbox, stream worker, assignment, retries, capacity | MySQL locks decide assignment; Redis is a candidate/transport layer |
| `tracking` | Redis location state and SSE updates | Publishes only authorized order updates |
| `support` | Facts collection and optional model wording | Code-owned facts constrain model output |
| `shared` | Cross-cutting HTTP errors, health, OpenAPI, rate limiting | Contains no business workflow |

Within a feature, `controller` contains HTTP adapters, `service` contains use cases and transaction orchestration, `domain` contains business types and rules, `dto` contains transport contracts, and `infrastructure` contains external-system integrations. Configuration is isolated under `config` packages.

Controllers stay thin and translate HTTP input/output. Services contain use-case logic and transaction boundaries. Flyway migrations are the only schema evolution mechanism; `spring.jpa.hibernate.ddl-auto=validate` is deliberately used to detect drift without mutating production data.

### Operational validation

`DispatchStreamWorker` creates the stream and consumer group at startup and before scheduled reads. This makes a clean Redis instance and a deleted consumer group recoverable. A deployment must still verify Redis connectivity and the full order flow: startup initialization is not a substitute for an environment-level smoke test.

## Data model

The five Flyway migrations create or alter these tables:

| Table | Important columns and constraints |
|---|---|
| `app_user` | `id` primary key, unique `username`, `password_hash`, enum `role` (`CUSTOMER`, `RESTAURANT`, `RIDER`, `ADMIN`), `active` |
| `restaurant` | `id` primary/foreign key to `app_user`, `lat`, `lng` |
| `rider` | `id` primary/foreign key, `capacity`, `current_load`, `reserved_load`, `online`, optional `lat`/`lng`; checks require non-negative capacity/load and `current_load + reserved_load <= capacity` |
| `customer` | `id` primary/foreign key, optional `lat`/`lng` added by V5 |
| `orders` | customer/restaurant/rider references, enum status, payment status, integer `total`, delivery coordinates, `dispatch_round`, `dispatch_retry_at`, `dispatch_failures`; checks require positive round and non-negative failures |
| `order_items` | `order_id`, `name`, `qty`, `price`; `qty > 0`, `price >= 0`, cascade delete from order |
| `order_events` | `order_id`, `type`, JSON `data`, `created_at`; indexed by order and time |
| `order_idempotency` | composite primary key `(customer_id, idempotency_key)`, SHA-256 `body_hash`, `order_id`, saved response status/total |
| `offer` | order/rider references, enum status, `expires_at`, `dispatch_round`; stored generated `live_order_id` is `order_id` only for `PENDING`/`ACCEPTED`, otherwise `NULL`; unique `one_live_offer_per_order` |
| `payment_event` | unique `event_id`, order, integer amount, outcome (`APPLIED` or `REFUND_REQUIRED`) |
| `dispatch_outbox` | order, JSON payload, nullable `published_at`, creation time |

The `one_live_offer_per_order` generated-column index is the database-level guard that permits only one pending or accepted offer per order while allowing expired/cancelled history. Foreign keys connect every order, offer, payment, event, and idempotency record to its owner rows.

```mermaid
erDiagram
  APP_USER ||--o| CUSTOMER : has
  APP_USER ||--o| RESTAURANT : has
  APP_USER ||--o| RIDER : has
  APP_USER ||--o{ ORDERS : customer
  APP_USER ||--o{ ORDERS : restaurant
  RESTAURANT ||--o{ ORDERS : receives
  RIDER ||--o{ ORDERS : assigned
  ORDERS ||--|{ ORDER_ITEMS : contains
  ORDERS ||--o{ ORDER_EVENTS : records
  ORDERS ||--o{ OFFER : receives
  RIDER ||--o{ OFFER : gets
  ORDERS ||--o{ PAYMENT_EVENT : paid_by
  ORDERS ||--o{ DISPATCH_OUTBOX : queues
  APP_USER ||--o{ ORDER_IDEMPOTENCY : keys
  ORDERS ||--o{ ORDER_IDEMPOTENCY : references

  APP_USER { string id PK; string username UK; string role; boolean active }
  CUSTOMER { string id PK,FK; double lat; double lng }
  RESTAURANT { string id PK,FK; double lat; double lng }
  RIDER { string id PK,FK; int capacity; int current_load; int reserved_load; boolean online; double lat; double lng }
  ORDERS { string id PK; string customer_id FK; string restaurant_id FK; string rider_id FK; string status; string payment_status; int total; double delivery_lat; double delivery_lng; int dispatch_round; datetime dispatch_retry_at; int dispatch_failures }
  ORDER_ITEMS { string id PK; string order_id FK; string name; int qty; int price }
  ORDER_EVENTS { string id PK; string order_id FK; string type; json data; datetime created_at }
  OFFER { string id PK; string order_id FK; string rider_id FK; string status; datetime expires_at; string live_order_id UK; int dispatch_round }
  PAYMENT_EVENT { string id PK; string event_id UK; string order_id FK; int amount; string outcome }
  DISPATCH_OUTBOX { string id PK; string order_id FK; json payload; datetime published_at }
  ORDER_IDEMPOTENCY { string customer_id PK,FK; string idempotency_key PK; string body_hash; string order_id FK; string response_status; int response_total }
```

## Flows

### Order to delivery

1. A customer creates an order with an `Idempotency-Key`; the order, items, `ORDER_CREATED` event, and idempotency row commit together as `PLACED`/`PENDING`.
2. The signed payment webhook verifies the raw-body HMAC, timestamp, event shape, amount, and unique event ID, then marks payment `PAID`.
3. The restaurant changes the order to `ACCEPTED`, then `READY`. The READY transaction inserts a `dispatch_outbox` row.
4. The outbox publisher sends the message to `dispatch:ready`; the consumer-group worker creates a rider offer.
5. The rider accepts, then changes the order to `PICKED_UP` and `DELIVERED`. Tracking status/location/ETA events are published throughout.

### Dispatch and accept

1. The worker reads the restaurant coordinates from MySQL and asks Redis for online riders within the configured radius measured from that restaurant.
2. A MySQL transaction locks `order`, then `offer`, then `rider`, skips a live offer or assigned order, checks available capacity, increments `reserved_load`, and inserts a 30-second pending offer.
3. Accept locks in the same order, checks rider ownership, pending/unexpired state using `SYSDATE(6)`, sets the offer accepted, assigns the order, decrements `reserved_load`, and increments `current_load`.

### Late accept

An expired accept returns `409 OFFER_EXPIRED`. The expiry path marks the offer `EXPIRED`, releases the reservation, records the event, and queues the READY order for another dispatch round. The scheduler checks expiry every second; the sweeper requeues eligible READY orders every five seconds, with dispatch backoff and a new round after the configured retry delay.

### Payment webhook

The endpoint accepts no JWT. It requires `X-Signature: t=<seconds>,v1=<hex>`, where HMAC-SHA256 covers `timestamp + "." + raw request bytes`. The timestamp window is five minutes. The transaction locks the order, requires a matching integer amount, inserts the unique event, and updates payment status. A duplicate event is a conflict; a payment for a cancelled order is recorded as `REFUND_REQUIRED`.

### Tracking

An authorized customer or admin opens `/api/orders/{orderId}/track`. The service immediately emits a snapshot, subscribes the order to Redis channel `tracking:orders`, and forwards `status`, `location`, and `eta` events. Rider pings update Redis GEO and last-seen data, then publish location and ETA for READY/PICKED_UP orders. SSE heartbeat comments run at the configured interval. A browser may supply `?token=` because `EventSource` does not set an Authorization header; query tokens are not logged by the application.

### Support

`POST /api/support/ask` first checks that the customer owns the order or the caller is an admin. It collects order, rider-location, ETA, and delay facts. When configured, the chat-completion client exposes exactly `get_order`, `get_rider_location`, `get_eta`, and `get_delay_facts`; every tool call is rebound to the requested owned order. The final answer must match the code facts. Otherwise the service returns a deterministic template with the facts and a fallback reason. `GET /api/admin/support/delays/{orderId}` exposes the deterministic delay classification to admins.

## Concurrency and consistency

- MySQL, not Redis, decides assignment. Redis is only a candidate hint.
- Dispatch and accept use the lock order `order`, then `offer`, then `rider` and run in transactions.
- Creating an offer checks `current_load + reserved_load < capacity` and reserves one slot before insert. The rider table check constraint prevents a committed load overrun.
- The generated `live_order_id` unique index prevents two `PENDING`/`ACCEPTED` offers for one order.
- Accept requires the same rider, an unexpired pending offer, a READY order, and no assigned rider. Expiry and accept compare with MySQL `SYSDATE(6)`.
- Terminal cancellation/delivery releases the held reservation/current load exactly once inside the transition transaction.
- Order creation stores a body hash under `(customer_id, idempotency_key)`. Reuse with the same body returns the original response; a different body conflicts. Parallel requests cannot create a second order for that key.
- Deadlock-prone database operations retry up to the code’s bounded attempt count. The outbox publisher only marks a message published after the Stream write. The worker acknowledges after dispatch success and claims abandoned Stream messages after the configured idle age.
- A five-second sweeper requeues READY orders with no rider and no live offer; dispatch failures use backoff, and a new dispatch round starts after a fixed 60-second delay.

## Trade-offs and alternatives

- **MySQL authority, Redis hint:** this keeps assignment correctness in transactional constraints and locks, at the cost of Redis candidate staleness and extra database work.
- **Outbox plus Redis Streams:** the outbox prevents a READY transaction from losing its dispatch event; Streams provide consumer groups and reclaiming. RabbitMQ would provide a fuller broker feature set but adds another operational dependency.
- **SSE:** SSE fits one-way order updates and browser `EventSource` with less protocol surface than WebSocket. WebSocket would be a better fit for bidirectional collaboration or high-frequency client commands.
- **Fixed-window rate limiting:** Redis counters are simple and atomic, but boundaries can allow bursts. A sliding-window or token-bucket design would smooth traffic.
- **Deterministic facts, LLM wording:** the code determines ownership, status, ETA, and delay reason; the model is used only for wording after four owned tools. This limits prompt-injection and hallucination impact but reduces conversational flexibility.
- **At 50,000 orders/day:** I would first load-test the actual deployment tier, split API/worker scaling, add durable queue capacity and observability, validate Redis/MySQL sizing, and measure the dispatch and location hot paths before changing the correctness model. The repository does not contain evidence for a specific capacity claim at that volume.
