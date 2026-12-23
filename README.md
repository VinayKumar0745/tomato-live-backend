# Tomato Live – Order Dispatch and Live Tracking Backend

Production-grade modular monolithic backend built with **Java 21 LTS**, **Spring Boot 3.4.1**, **PostgreSQL**, **Redis (GEO, Streams, Pub/Sub)**, **Flyway**, **Spring Security (JWT + BCrypt)**, and **Server-Sent Events (SSE)**.

---

## Technology Stack

- **Runtime**: Java 21 LTS, Maven 3.9+
- **Framework**: Spring Boot 3.4.1 (Web, Data JPA, Data Redis, Security, Validation, Actuator)
- **Database**: PostgreSQL 16 + Flyway Migrations
- **Caching & Messaging**: Redis 7 (Redis GEO, Redis Streams, Redis Pub/Sub)
- **Security**: Spring Security, JWT (`jjwt 0.12.6`), BCrypt
- **API Docs**: Springdoc OpenAPI / Swagger UI at `/docs`
- **Testing**: JUnit 5, Mockito, MockMvc, Testcontainers

---

## Local Setup

1. **Start PostgreSQL and Redis**:
   ```powershell
   docker compose up -d
   docker compose ps
   ```
2. **Configure environment variables** (copy `.env.example` to `.env` or set in your shell; never commit secrets):
   - `APP_JWT_SECRET` (minimum 32 bytes for HS256)
   - `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD`
   - `SPRING_DATA_REDIS_HOST`, `SPRING_DATA_REDIS_PORT`
3. **Run the application**:
   ```powershell
   mvn spring-boot:run
   ```
4. **Open Swagger UI**:
   - `http://localhost:8080/docs`

---

## Authentication API Examples

### 1. Register (`POST /api/auth/register`)
Allowed roles: `CUSTOMER`, `RESTAURANT`, `RIDER`. Self-registration as `ADMIN` is rejected with `403 Forbidden`.

```bash
curl -X POST http://localhost:8080/api/auth/register \
  -H "Content-Type: application/json" \
  -d '{
    "fullName": "Aarav Sharma",
    "email": "aarav@example.com",
    "password": "StrongPassword123",
    "role": "CUSTOMER"
  }'
```

### 2. Login (`POST /api/auth/login`)

```bash
curl -X POST http://localhost:8080/api/auth/login \
  -H "Content-Type: application/json" \
  -d '{
    "email": "aarav@example.com",
    "password": "StrongPassword123"
  }'
```

### 3. Current User (`GET /api/auth/me`)

```bash
curl http://localhost:8080/api/auth/me \
  -H "Authorization: Bearer <ACCESS_TOKEN>"
```

---

## Order API Examples

### 1. Create Order (`POST /api/orders`)
Requires `CUSTOMER` JWT and `Idempotency-Key` header. Totals are calculated server-side.

```bash
curl -X POST http://localhost:8080/api/orders \
  -H "Authorization: Bearer <CUSTOMER_TOKEN>" \
  -H "Idempotency-Key: order-key-001" \
  -H "Content-Type: application/json" \
  -d '{
    "restaurantId": "<RESTAURANT_ID>",
    "items": [
      { "itemName": "Margherita Pizza", "quantity": 2, "unitPrice": 250.00 }
    ],
    "deliveryLat": 17.385,
    "deliveryLng": 78.4867
  }'
```

### 2. Update Order Status (`POST /api/orders/{id}/status`)
Lifecycle: `PLACED -> ACCEPTED -> READY -> PICKED_UP -> DELIVERED` (or `CANCELLED`). `ACCEPTED` requires `paymentStatus == PAID`.

```bash
curl -X POST http://localhost:8080/api/orders/<ORDER_ID>/status \
  -H "Authorization: Bearer <RESTAURANT_TOKEN>" \
  -H "Content-Type: application/json" \
  -d '{ "status": "ACCEPTED" }'
```

### 3. Get Order (`GET /api/orders/{id}`)

```bash
curl http://localhost:8080/api/orders/<ORDER_ID> \
  -H "Authorization: Bearer <TOKEN>"
```

---

## Rider Location API Example

### Update Rider Location (`POST /api/riders/{id}/location`)
Requires `RIDER` JWT matching `{id}`. Stores coordinates in Redis GEO (`riders:geo`) and refreshes a 60-second online TTL (`rider:online:{riderId}`).

```bash
curl -X POST http://localhost:8080/api/riders/<RIDER_ID>/location \
  -H "Authorization: Bearer <RIDER_TOKEN>" \
  -H "Content-Type: application/json" \
  -d '{
    "lat": 17.385,
    "lng": 78.4867
  }'
```

### Get Rider Offers (`GET /api/riders/{id}/offers`)
```bash
curl http://localhost:8080/api/riders/<RIDER_ID>/offers \
  -H "Authorization: Bearer <RIDER_TOKEN>"
```

### Accept Offer (`POST /api/riders/{id}/offers/{offerId}/accept`)
```bash
curl -X POST http://localhost:8080/api/riders/<RIDER_ID>/offers/<OFFER_ID>/accept \
  -H "Authorization: Bearer <RIDER_TOKEN>"
```

---

## Payment Webhook API (`POST /api/payments/webhook`)

Authenticated via `X-Signature: t=<unix_seconds>,v1=<hex_hmac_sha256>` where:
`v1 = HMAC_SHA256(APP_PAYMENT_WEBHOOK_SECRET, "<t>.<raw_request_body>")`.

- Timestamps outside `±APP_PAYMENT_WEBHOOK_TOLERANCE_SECONDS` (default `300s` / 5 minutes) are rejected with `401 SIGNATURE_EXPIRED`.
- Invalid or missing signatures return `401 INVALID_SIGNATURE`.
- Amount mismatches return `400 AMOUNT_MISMATCH`.
- Duplicate `id` events are handled idempotently (`200 ALREADY_PROCESSED`).
- On `payment.succeeded`, `orders.payment_status` becomes `PAID`, while `orders.status` remains `PLACED` until the restaurant explicitly accepts.

```bash
BODY='{"id":"evt_test_123","type":"payment.succeeded","data":{"order_id":"<ORDER_ID>","amount":500.00}}'
TS=$(date +%s)
SIG=$(printf "%s.%s" "$TS" "$BODY" | openssl dgst -sha256 -hmac "whsec_aiopen_r2_test" | awk '{print $2}')

curl -X POST http://localhost:8080/api/payments/webhook \
  -H "Content-Type: application/json" \
  -H "X-Signature: t=$TS,v1=$SIG" \
  -d "$BODY"
```

---

## Live Order Tracking (`GET /api/orders/{id}/track`)

Streams real-time Server-Sent Events (`text/event-stream`) to the owning `CUSTOMER` (or `ADMIN`).

- **Events**: `SNAPSHOT` (immediate DB state), `TRACKING_UPDATE` (rider GPS or status change), `FINAL_UPDATE` (`DELIVERED`/`CANCELLED`), `HEARTBEAT` (every 15s).
- **ETA Assumptions**: Uses Haversine great-circle distance, configurable average speed (`25 km/h`), `10` minutes prep time when `PLACED`/`ACCEPTED`, and returns `null` when rider coordinates are missing or older than `60s`.

```bash
curl -N http://localhost:8080/api/orders/<ORDER_ID>/track \
  -H "Authorization: Bearer <CUSTOMER_TOKEN>"
```

---

## AI Customer Support (`POST /api/support/ask`)

Requires `CUSTOMER` JWT and order ownership. Grounded strictly in read-only PostgreSQL + Redis tools (`SupportToolsService`) with deterministic delay classification (`NONE`, `PAYMENT_DELAY`, `RESTAURANT_PREPARATION_DELAY`, `RIDER_ASSIGNMENT_DELAY`, `RIDER_TRAVEL_DELAY`, `UNKNOWN`). Uses OpenAI-compatible LLM when `APP_AI_API_KEY` is configured, and falls back deterministically when unavailable.

```bash
curl -X POST http://localhost:8080/api/support/ask \
  -H "Authorization: Bearer <CUSTOMER_TOKEN>" \
  -H "Content-Type: application/json" \
  -d '{
    "order_id": "<ORDER_ID>",
    "question": "Where is my order?"
  }'
```

---

## Evaluation Actors Hook (`POST /api/eval/actors`)

Disabled by default (`APP_EVAL_ENABLED=false`, returning `403 EVAL_DISABLED`). Set `APP_EVAL_ENABLED=true` in evaluation environments to seed real PostgreSQL + Redis GEO actors with valid JWTs:

```bash
curl -X POST http://localhost:8080/api/eval/actors \
  -H "Content-Type: application/json" \
  -d '{
    "riders": 100,
    "restaurants": 10,
    "customers": 50,
    "near": { "lat": 17.3850, "lng": 78.4867 },
    "rider_capacity": 2
  }'
```

---

## Concurrency Simulator (`ConcurrencySimulatorTest`)

Runs a full HTTP-level simulation against PostgreSQL 16 + Redis 7 Testcontainers (200 orders, 100 moving riders pinging every 5s, 10 restaurants, 50 customers, duplicate webhook retries, and randomized offer expiration):

```powershell
mvn test -Dtest=ConcurrencySimulatorTest
```

Observed run (`NUM_ORDERS=200`, `NUM_RIDERS=100`, `RIDER_CAPACITY=2`, 35s dispatch window):
- Orders Created: `200`, Assigned: `116`, Delivered: `116`
- Offers Created: `126`, Accepted: `116`, Expired: `3`
- Failed Requests: `0`, Avg Order Latency: `364.69 ms`, Max Order Latency: `952 ms`
- PostgreSQL Invariants: `DoubleAssignments=0`, `CapacityViolations=0`, `AcceptedExpired=0`, `DeliveredActive=0`, `DupIdem=0`, `DupWebhooks=0`

---

## Running Tests

```powershell
mvn clean test
```

---

## Full-Stack Docker Deployment

Run PostgreSQL 16, Redis 7, and the Tomato Live Spring Boot backend together:

```powershell
docker compose up -d --build
docker compose ps
```

Swagger UI will be available at `http://localhost:8080/docs`, and health check at `http://localhost:8080/actuator/health`.

---

## Implemented Feature Checklist

- [x] **Phase 1**: System architecture, database ER design, dispatch & concurrency strategy (`ARCHITECTURE.md`)
- [x] **Phase 2**: Spring Boot 3.4.1 setup, Flyway migrations, Docker Compose, `common` & `config` modules
- [x] **Phase 3**: Authentication (`POST /api/auth/register`, `POST /api/auth/login`, `GET /api/auth/me`), BCrypt, JWT, RBAC
- [x] **Phase 4**: Order management & `Idempotency-Key`
- [x] **Phase 5**: Rider location management with Redis GEO & 60s offline detection
- [x] **Phase 6**: Transactional outbox & Redis Streams asynchronous dispatch
- [x] **Phase 7**: Concurrency-safe rider assignment & 30s offer expiration
- [x] **Phase 8**: Payment webhook HMAC-SHA256 verification
- [x] **Phase 9**: SSE live tracking & Haversine ETA
- [x] **Phase 10**: AI customer support & delay classification
- [x] **Phase 11**: Evaluation hooks (`/api/eval/actors`), Testcontainers & 200-order simulator
- [x] **Phase 12**: Deployment (`Dockerfile`, `docker-compose.yml`) & final documentation

---

## Test Logins & Evaluation Actors

Register test users via `POST /api/auth/register` (roles: `CUSTOMER`, `RESTAURANT`, `RIDER`) or seed batch actors with valid JWTs via `POST /api/eval/actors` when `APP_EVAL_ENABLED=true`:

| Role | How to Obtain JWT |
| :--- | :--- |
| `CUSTOMER` | `POST /api/auth/register` (`role: "CUSTOMER"`) or `customers[].token` from `/api/eval/actors` |
| `RESTAURANT` | `POST /api/auth/register` (`role: "RESTAURANT"`) or `restaurants[].token` from `/api/eval/actors` |
| `RIDER` | `POST /api/auth/register` (`role: "RIDER"`) or `riders[].token` from `/api/eval/actors` |
| `ADMIN` | Seeded directly in DB (`ADMIN` self-registration is blocked with `403`) |

---

## AI Usage Log

- **Development Assistance**: Used an AI coding assistant across Phases 1–12 for scaffolding Spring Boot modules, Flyway SQL migrations, Testcontainers concurrency tests, and documentation; all architecture decisions, lock ordering (`orders → rider_offers → riders`), Transactional Outbox, HMAC-SHA256 verification, and test suites were verified via `mvn clean test` (`48/48` passing) and live Docker Compose smoke tests.
- **Runtime AI Feature (`POST /api/support/ask`)**: Uses `OpenAiCompatibleAnswerGenerator` when `APP_AI_API_KEY` is configured, grounded strictly in read-only PostgreSQL + Redis tools (`SupportToolsService`) and `DelayClassifierService`, with `DeterministicFallbackAnswerGenerator` when no LLM key is set or on provider failure.
