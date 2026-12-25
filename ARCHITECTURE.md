# Tomato Live: System Architecture

Tomato Live is a modular monolithic backend for city-scale food delivery, designed for about 50,000 orders per day. It provides concurrency-safe rider dispatch, high-frequency GPS ingestion, real-time order tracking, signed payment webhooks, grounded AI support and distributed rate limiting.

**Stack:** Java 23 (virtual threads) · Spring Boot 3.5 · PostgreSQL 16 · Redis 7 · Flyway · Caddy 2 · Gemini

## Contents

1. [System Overview](#1-system-overview)
2. [Authentication and API Conventions](#2-authentication-and-api-conventions)
3. [Orders and Payments](#3-orders-and-payments)
4. [Rider Location Store](#4-rider-location-store)
5. [Dispatch](#5-dispatch)
6. [Live Tracking](#6-live-tracking)
7. [AI Support](#7-ai-support)
8. [Rate Limiting](#8-rate-limiting)
9. [Data Storage](#9-data-storage)
10. [Verification and Load Testing](#10-verification-and-load-testing)
11. [Scaling Roadmap](#11-scaling-roadmap)

---

## 1. System Overview

```mermaid
flowchart TB
    clients["Clients, riders, evaluators,<br/>payment provider"]
    caddy["Caddy 2 reverse proxy<br/>TLS 1.3, unbuffered SSE"]

    subgraph app["Spring Boot application"]
        auth["Auth and RBAC<br/>JWT filter"]
        limit["Rate limiter"]
        orders["Order and payment API"]
        riders["Rider API"]
        dispatch["Dispatch workers<br/>and expiry sweeper"]
        tracking["SSE gateway"]
        support["AI support"]
    end

    pg[("PostgreSQL 16")]
    redis[("Redis 7")]
    gemini["Gemini API"]

    clients -->|HTTPS| caddy
    caddy -->|"HTTP :8080"| auth
    auth --> limit
    limit --> orders
    limit --> riders
    limit --> tracking
    limit --> support
    limit <--> redis
    orders --> pg
    orders -->|after commit| redis
    riders --> redis
    redis -->|queue| dispatch
    dispatch --> pg
    redis -->|Pub/Sub| tracking
    support --> pg
    support --> redis
    support --> gemini
```

### Design principles

| Principle | How it is applied |
|---|---|
| PostgreSQL is the source of truth | Orders, offers and payments are transactional. |
| Keep the GPS hot path off the database | Location pings are written to Redis. |
| Publish side effects after commit | Dispatch jobs are enqueued only once the order change is durable. |
| Make retries safe | Order creation and payment webhooks are idempotent. |
| Degrade gracefully | AI support falls back to deterministic, data-backed answers. |

## 2. Authentication and API Conventions

- **Authentication:** stateless JWT signed with HMAC-SHA256.
- **Roles:** `CUSTOMER`, `RESTAURANT`, `RIDER`, `ADMIN`.
- **Errors:** `GlobalExceptionHandler` returns one JSON contract (`code`, `message`, `status`, `timestamp`, `details`). It also suppresses normal SSE client disconnects without corrupting `text/event-stream` responses.
- **API docs:** OpenAPI 3 and Swagger UI are served at `/docs`.

### Key endpoints

| Method | Path | Purpose |
|---|---|---|
| `POST` | `/api/eval/actors` | Seed riders, restaurants and customers (env-gated test hook) |
| `POST` | `/api/orders` | Create an order (requires `Idempotency-Key`) |
| `GET` | `/api/orders/:id` | Fetch order state and details |
| `POST` | `/api/orders/:id/status` | Transition order state (`ACCEPTED`, `READY`, `PICKED_UP`, `DELIVERED`, `CANCELLED`) |
| `GET` | `/api/orders/:id/track` | Stream live order updates and ETA (SSE) |
| `POST` | `/api/riders/:id/location` | Report rider GPS position (refreshes 60 s online TTL) |
| `GET` | `/api/riders/:id/offers` | List pending dispatch offers for a rider |
| `POST` | `/api/riders/:id/offers/:offerId/accept` | Atomically accept an offer within the 30 s window |
| `POST` | `/api/payments/webhook` | Receive HMAC-SHA256 signed payment events |
| `POST` | `/api/support/ask` | Ask the AI support assistant about an order |

## 3. Orders and Payments

### Order state machine

```mermaid
stateDiagram-v2
    [*] --> PLACED
    PLACED --> ACCEPTED: payment SUCCEEDED
    ACCEPTED --> READY
    READY --> PICKED_UP
    PICKED_UP --> DELIVERED
    DELIVERED --> [*]
```

Only legal transitions are permitted. Cancellation follows separate rules, which are not shown in the diagram.

### Idempotent order creation

`POST /api/orders` requires an `Idempotency-Key` header. A unique constraint on `(customer_id, idempotency_key)` ensures that a duplicate submission returns the original order instead of creating another.

### Payment webhooks

- The `X-Signature: t=<unix>,v1=<hex>` header is verified with HMAC-SHA256 against the raw request body.
- Forged signatures and timestamps older than 5 minutes are rejected.
- Event IDs are recorded in `processed_webhook_events`, so replays are harmless.
- An order cannot move to `ACCEPTED` until `payment_status = SUCCEEDED`.

## 4. Rider Location Store

Location writes never touch PostgreSQL. Each ping runs:

```redis
GEOADD rider:geo <lng> <lat> <riderId>
SETEX  rider:online:<riderId> 60 "1"
```

- `GEOADD` maintains the spatial index used by nearest-rider `GEOSEARCH` queries.
- The 60-second TTL marks silent riders offline without polling or cron cleanup.

Before fanning out a ping, `TrackingPublisher` reads `rider:active_orders:<riderId>`. Idle riders cause no PostgreSQL queries. Only riders carrying active orders trigger a Haversine ETA recalculation and a Pub/Sub broadcast.

## 5. Dispatch

### Flow

```mermaid
sequenceDiagram
    participant O as OrderService
    participant R as Redis
    participant W as Dispatch worker
    participant P as PostgreSQL
    participant D as Rider

    O->>P: Mark order READY and commit
    O->>R: SETNX dedup key, then RPUSH dispatch queue
    W->>R: BLPOP orderId
    W->>P: Lock order row
    W->>R: GEOSEARCH with expanding radius
    W->>P: Batch-load candidates (findAllById)
    W->>P: Create PENDING offer (expires in 30 s)
    D->>P: Accept offer via API
    Note over P: Lock offer, order and rider, then validate
    P-->>D: Success or 409 Conflict
```

### Enqueue

When an order becomes `READY`, `OrderService` registers an `afterCommit()` hook that pushes the order ID to `dispatch:queue`. A 30-second `SETNX` key (`dispatch:queued:<orderId>`) prevents duplicate jobs.

### Workers

Four virtual-thread workers block on `BLPOP`. Each one locks the order row, searches for nearby online riders across expanding radii, loads candidates in a single query (avoiding N+1 reads), skips riders already tried or at capacity, and creates an offer.

### Concurrency guarantees

`acceptOffer()` runs in one transaction and takes `SELECT ... FOR UPDATE` locks on `dispatch_offers`, `orders` and `riders`. Under those locks it verifies:

| Check | Protects against |
|---|---|
| `offer.status == PENDING` and `offer.expiresAt > now` | Stale or late acceptance |
| `order.assignedRiderId == null` | Double assignment |
| `rider.activeOrdersCount < rider.capacity` | Capacity overflow |

All three tables are then updated atomically. Concurrent requests serialize on the locks, and the losers receive `409 Conflict`.

### Timeout and rollover

- A sweeper runs every 3 seconds, marks expired offers `EXPIRED` and re-enqueues unassigned `READY` orders.
- Workers exclude riders already tried, so the order moves to the next nearest online rider.
- Expiry is also checked inside `acceptOffer()`. A late accept is rejected with `409 OFFER_NOT_PENDING`, even if the sweeper has not yet run.

## 6. Live Tracking

`GET /api/orders/:id/track` opens a Server-Sent Events stream using Spring `SseEmitter`.

| Frame | When it is sent | Content |
|---|---|---|
| `snapshot` | On connect | Order state, rider coordinates, distance, ETA |
| `update` | On order transition or active rider ping | Latest tracking event |
| `:keepalive` | Every 15 seconds | Comment frame that holds the connection open |

Events are published to `order:track:<orderId>`. `TrackingRegistry` subscribes to the pattern `order:track:*` and forwards events to the matching emitters. Caddy uses `flush_interval -1` so chunks are not buffered.

## 7. AI Support

`POST /api/support/ask` first authorizes access to the order (cross-user reads receive `403`). It then runs a Gemini (`gemini-3.5-flash-lite`) function-calling loop with four read-only tools:

| Tool | Provides |
|---|---|
| `get_order_details` | Order state |
| `get_live_tracking` | Rider position and ETA |
| `get_dispatch_history` | Offer history |
| `classify_delay_reason` | Delay analysis |

Responses are grounded in live database and Redis state. They include a structured `delay_classification` with `reason`, `severity`, `elapsed_minutes`, `ops_summary` and `recommended_action`.

If the model is unavailable or returns `429`, the service builds a deterministic response from the same tool outputs. It never invents an order status.

## 8. Rate Limiting

A servlet filter implements a sliding window using Redis sorted sets, keyed by authenticated actor and endpoint group.

- `/api/support/ask` is limited to 20 requests per minute.
- Order and rider traffic use a configurable default ceiling.
- Excess requests receive `429 Too Many Requests` in the standard error format, with `X-RateLimit-Limit` and `Retry-After` headers.

## 9. Data Storage

### PostgreSQL

Migrations are managed by Flyway in `src/main/resources/db/migration/`.

| Migration | Contents |
|---|---|
| V1, V2 | `users`, `riders`, `orders`, `dispatch_offers`, `processed_webhook_events`, plus unique constraints on `(customer_id, idempotency_key)` and webhook `event_id` |
| V3 | `dispatch_offers` indexes on `(rider_id, status, expires_at)`, `(status, expires_at)` and `(order_id, status, expires_at)` |

`spring.jpa.open-in-view` is `false`, so HikariCP connections are released at transaction boundaries.

### Redis keyspace

| Key or channel | Type | Purpose |
|---|---|---|
| `rider:geo` | Geo set | Rider positions |
| `rider:online:<riderId>` | String, 60 s TTL | Online presence |
| `rider:active_orders:<riderId>` | Set | Orders a rider is carrying |
| `dispatch:queue` | List | Pending dispatch jobs |
| `dispatch:queued:<orderId>` | String, 30 s TTL | Job deduplication |
| `order:track:<orderId>` | Pub/Sub channel | Tracking events |
| `rate_limit:<actor>` | Sorted set | Sliding-window counters |

## 10. Verification and Load Testing

### Functional suite (`scripts/verify_all.py`)

All suites passed against the live system. Coverage:

- Authentication, RBAC and API docs
- State machine and idempotency
- Signed webhooks and replay protection
- Nearest-rider dispatch, 30-second rollover and late-accept rejection
- SSE tracking with a shrinking ETA
- Grounded AI support and delay classification
- Rate limiting
- 60-second offline detection and recovery

### Load test (`scripts/simulator.py`)

Run on an Azure VM with 100 moving riders and 300 concurrent orders.

| Metric | Result |
|---|---|
| Orders delivered | 300 of 300 |
| Duration | 30.0 s |
| Double assignments | 0 |
| Capacity violations | 0 |
| Errors | 0 |

### Integration tests (`mvn test`)

JUnit race tests cover parallel offer acceptance, capacity enforcement and webhook replay idempotency.

## 11. Scaling Roadmap

These items are planned and not yet implemented.

| Initiative | Description |
|---|---|
| Two-order batching | Match nearby `READY` orders in the same bearing corridor to an assigned rider with spare capacity. |
| Surge-aware dispatch | Track regional order-to-idle-rider ratios to adjust search radius and pickup priority. |
| Redis Streams | Replace `RPUSH`/`BLPOP` with `XADD`/`XREADGROUP`/`XACK` so in-flight jobs survive worker crashes. |
| Horizontal tracking gateway | Run multiple stateless replicas behind a load balancer, using the existing Pub/Sub fan-out. |