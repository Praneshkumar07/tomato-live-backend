# Tomato Live: Real-Time Food Delivery Backend

![Java 23](https://img.shields.io/badge/Java-23-orange)
![Spring Boot 3.5](https://img.shields.io/badge/Spring%20Boot-3.5-6DB33F)
![PostgreSQL 16](https://img.shields.io/badge/PostgreSQL-16-4169E1)
![Redis 7](https://img.shields.io/badge/Redis-7-DC382D)

A Spring Boot backend for city-scale food delivery, with concurrency-safe rider dispatch, live order tracking and grounded AI support.

## Features

- **Concurrency-safe dispatch** using PostgreSQL row locks, with 30-second offer timeout and rollover
- **Rider tracking** on Redis GEO, with automatic offline detection
- **Live ETA streaming** over Server-Sent Events
- **HMAC-verified payment webhooks** with replay protection
- **AI support** using Gemini tool calling, with a deterministic fallback
- **Sliding-window rate limiting** backed by Redis

## Live Deployment

| Service | URL |
|---|---|
| Base API | <https://172.198.70.42.sslip.io> |
| Health check | <https://172.198.70.42.sslip.io/health> |
| Swagger UI | <https://172.198.70.42.sslip.io/docs> |
| OpenAPI JSON | <https://172.198.70.42.sslip.io/v3/api-docs> |

## Realtime Tracking (SSE)

Subscribe to live order status, rider coordinates and Haversine ETA updates.

- **Endpoint:** `GET /api/orders/{id}/track`
- **Headers:** `Authorization: Bearer <token>`, `Accept: text/event-stream`
- **Events:**
  - `event: snapshot`: sent on connect with the current state and ETA
  - `event: update`: pushed on order transitions and active rider GPS pings
  - `:keepalive`: comment heartbeat every 15 seconds

Example event data:

```json
{
  "order_id": "uuid",
  "status": "PICKED_UP",
  "rider_id": "uuid",
  "rider_lat": 13.0842,
  "rider_lng": 80.2719,
  "distance_km": 1.42,
  "eta_minutes": 4,
  "timestamp": "2026-12-25T16:20:00Z"
}
```

## Architecture

See [ARCHITECTURE.md](./ARCHITECTURE.md) for system diagrams, the locking strategy, Redis data structures and the scaling roadmap.

## Tech Stack

| Layer | Technology |
|---|---|
| Backend | Java 23 (virtual threads), Spring Boot 3.5, Spring Data JPA, Flyway |
| Data | PostgreSQL 16, Redis 7 |
| AI | Gemini (`gemini-3.5-flash-lite`) |
| Deployment | Docker Compose, Caddy 2 (automatic TLS), Azure Linux VM |

## Getting Started

### Prerequisites

- JDK 23
- Maven 3.9+
- Docker with Docker Compose
- Python 3 (for the verification and load scripts)

### 1. Configure the environment

Create a `.env` file in the repository root. Do not commit it.

```env
DATABASE_URL=jdbc:postgresql://localhost:5432/tomato
DATABASE_USER=tomato
DATABASE_PASSWORD=tomato_dev_password
REDIS_URL=redis://localhost:6379
JWT_SECRET=your_32_plus_char_jwt_secret_key
PAYMENT_WEBHOOK_SECRET=your_webhook_signing_secret
EVAL_HOOKS_ENABLED=true
GEMINI_API_KEY=your_gemini_api_key
```

`EVAL_HOOKS_ENABLED=true` enables test-data seeding for local evaluation. Leave it off on public servers unless an evaluation needs it.

### 2. Run locally

```bash
docker compose up -d
set -a; source .env; set +a
mvn spring-boot:run
```

### 3. Deploy to production

```bash
docker compose -f docker-compose.prod.yml up -d --build
```

## Testing and Benchmarks

**Verified live:** 7/7 functional suites passing. 300/300 orders delivered in 30.0 s with 0 double assignments, 0 capacity violations and 0 errors.

### Unit and integration tests

```bash
mvn test
```

### Evaluation suite (M1–M7 and rate limiting)

```bash
python scripts/verify_all.py --base-url https://172.198.70.42.sslip.io
```

### Load simulator (300 orders, 100 moving riders)

Set `PAYMENT_WEBHOOK_SECRET` in your shell to match the target server.

```bash
python scripts/simulator.py \
  --base-url https://172.198.70.42.sslip.io \
  --orders 300 \
  --riders 100 \
  --restaurants 10 \
  --customers 40 \
  --webhook-secret "$PAYMENT_WEBHOOK_SECRET" \
  --timeout 120
```