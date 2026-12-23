# Tomato Live – System Architecture

**Tomato Live** is an order dispatch and live tracking backend built as a **Modular Monolith** with **Java 21 LTS**, **Spring Boot 3.x**, **PostgreSQL**, and **Redis**.

---

## 1. High-Level Architecture

```mermaid
flowchart LR
    Client["Clients (Customer / Restaurant / Rider / Admin)"]
    Sec["Spring Security + JWT Filter"]
    Ctrl["REST Controllers (DTOs + Jakarta Validation)"]
    Svc["Domain Services (@Transactional)"]
    PG[("PostgreSQL (Source of Truth + Outbox)")]
    OutboxRelay["Outbox Relay Worker (FOR UPDATE SKIP LOCKED)"]
    Streams["Redis Streams (dispatch:orders + Consumer Group)"]
    Worker["Dispatch Worker (XACK + XPENDING/XAUTOCLAIM)"]
    RedisGEO[("Redis GEO + 60s Online TTL Keys")]
    PubSub["Redis Pub/Sub (tracking:orderId)"]
    SSE["SSE Emitters (GET /api/orders/{id}/track)"]

    Client --> Sec --> Ctrl --> Svc
    Svc --> PG
    Svc --> RedisGEO
    PG --> OutboxRelay --> Streams --> Worker
    Worker --> RedisGEO
    Worker --> PG
    Svc -- "Status / GPS Event" --> PubSub --> SSE --> Client
```

### Module Structure (13 Modules)

1. `auth` – Registration, login, JWT issuance/validation, `SecurityConfig`
2. `user` – `User` entity, roles (`CUSTOMER`, `RESTAURANT`, `RIDER`, `ADMIN`), lookup
3. `restaurant` – Restaurant profiles and ownership validation
4. `order` – Order lifecycle, state machine, `Idempotency-Key` enforcement, outbox insertion
5. `payment` – Payment records, HMAC-SHA256 webhook verification, replay protection
6. `rider` – Rider profiles, atomic capacity tracking, offer inbox
7. `location` – Redis GEO coordinates, 60-second TTL offline detection, nearest-rider search
8. `dispatch` – Transactional outbox relay, Redis Streams consumer/recovery, 30-second offer reaper
9. `tracking` – `SseEmitter` registry, Redis Pub/Sub subscriber, Haversine ETA calculation
10. `support` – Grounded AI support endpoint, DB-backed tools, delay classification
11. `admin` – Evaluation hooks (`POST /api/eval/actors`)
12. `common` – `@RestControllerAdvice` global exception handler, standard `ApiError` response, base exceptions
13. `config` – Redis, Springdoc OpenAPI (`/docs`), Async, Jackson, and scheduling configuration

All modules follow **`Controller → Service → Repository → Database`**. JPA entities are never exposed directly in API responses; all endpoints use DTOs.

---

## 2. Database ER Diagram

```mermaid
erDiagram
    USERS ||--o| RESTAURANTS : "owns"
    USERS ||--o| RIDERS : "is"
    USERS ||--o{ ORDERS : "places"
    RESTAURANTS ||--o{ ORDERS : "receives"
    ORDERS ||--|{ ORDER_ITEMS : "contains"
    ORDERS ||--o{ ORDER_STATUS_HISTORY : "logs"
    ORDERS ||--o| PAYMENTS : "paid by"
    ORDERS ||--o{ DISPATCH_OUTBOX : "emits"
    ORDERS ||--o{ RIDER_OFFERS : "offered via"
    ORDERS ||--o| RIDER_ASSIGNMENTS : "assigned once"
    RIDERS ||--o{ RIDER_OFFERS : "receives"
    RIDERS ||--o{ RIDER_ASSIGNMENTS : "fulfills"

    USERS {
        varchar id PK
        varchar email UK
        varchar password_hash
        varchar role
        varchar full_name
        timestamptz created_at
    }
    RESTAURANTS {
        varchar id PK
        varchar owner_user_id FK
        varchar name
        double lat
        double lng
        timestamptz created_at
    }
    RIDERS {
        varchar id PK
        varchar user_id FK
        int max_capacity
        int active_assignments
        boolean is_online
        double last_lat
        double last_lng
        timestamptz last_ping_at
    }
    ORDERS {
        varchar id PK
        varchar customer_id FK
        varchar restaurant_id FK
        varchar idempotency_key
        varchar request_hash
        varchar status
        varchar payment_status
        numeric total_amount
        double delivery_lat
        double delivery_lng
        timestamptz created_at
        timestamptz updated_at
    }
    ORDER_ITEMS {
        varchar id PK
        varchar order_id FK
        varchar item_name
        int quantity
        numeric unit_price
    }
    ORDER_STATUS_HISTORY {
        varchar id PK
        varchar order_id FK
        varchar from_status
        varchar to_status
        varchar changed_by
        timestamptz changed_at
    }
    PAYMENTS {
        varchar id PK
        varchar order_id FK
        numeric amount
        varchar status
        timestamptz updated_at
    }
    PAYMENT_WEBHOOK_EVENTS {
        varchar id PK
        varchar event_id UK
        varchar event_type
        varchar order_id
        timestamptz processed_at
    }
    DISPATCH_OUTBOX {
        varchar id PK
        varchar order_id FK
        varchar event_type
        text payload
        varchar status
        int retry_count
        timestamptz next_attempt_at
        timestamptz created_at
        timestamptz published_at
    }
    RIDER_OFFERS {
        varchar id PK
        varchar order_id FK
        varchar rider_id FK
        varchar status
        double distance_km
        timestamptz expires_at
        timestamptz created_at
    }
    RIDER_ASSIGNMENTS {
        varchar id PK
        varchar order_id UK
        varchar rider_id FK
        varchar status
        timestamptz assigned_at
        timestamptz completed_at
    }
```

---

## 3. Order Lifecycle & Payment Separation

```text
Order Status:    PLACED ──▶ ACCEPTED ──▶ READY ──▶ PICKED_UP ──▶ DELIVERED
                   │           │           │
                   └───────────┴───────────┴──▶ CANCELLED

Payment Status:  PENDING ──(webhook: payment.succeeded)──▶ PAID
```

- **Strict Separation**: `payment_status` and `order.status` are independent fields.
- **Payment Prerequisite**: When `POST /api/payments/webhook` verifies `payment.succeeded` and confirms `amount == order.total_amount`, it updates `payment_status = PAID` (and `payments.status = SUCCEEDED`), **without** automatically changing `order.status`.
- **Restaurant Acceptance**: The restaurant must explicitly call `POST /api/orders/{id}/status` with `ACCEPTED`. That transition is rejected unless `payment_status == PAID`.

---

## 4. Transactional Outbox & Dispatch Algorithm

### Reliable Event Publishing (Transactional Outbox Pattern)
1. When an order transitions to `READY`, `OrderService` writes a `PENDING` record to `dispatch_outbox` inside the **same PostgreSQL transaction** as the order status update.
2. An **Outbox Relay Worker** polls `dispatch_outbox` using `SELECT ... FOR UPDATE SKIP LOCKED` (`WHERE status = 'PENDING' AND next_attempt_at <= NOW()`), publishes `{ orderId, restaurantLat, restaurantLng, attempt }` to Redis Stream `dispatch:orders`, and marks the row `PUBLISHED`.
3. If Redis is temporarily unavailable, the relay increments `retry_count`, schedules `next_attempt_at` with exponential backoff, and retries safely without losing events.

### Redis Streams Consumer Reliability
- **Consumer Group**: Workers read from `dispatch:orders` via consumer group `dispatch-workers`.
- **Explicit Acknowledgements (`XACK`)**: Messages are acknowledged only after the dispatch transaction commits.
- **Pending Recovery (`XPENDING` / `XAUTOCLAIM`)**: A recovery task periodically inspects messages pending longer than 30 seconds (e.g., from a crashed worker), reclaims them, and re-processes them.
- **Retry & Dead-Letter Handling**: Failed dispatches retry up to a configured max attempts with backoff; unrecoverable failures are moved to a dead-letter stream/table for inspection.

### Dispatch Steps
1. Query Redis `GEOSEARCH` around the restaurant `(lat, lng)` within configurable radius, sorted ascending by distance.
2. Filter out offline riders (Redis key `rider:online:{riderId}` absent; 60s TTL refreshed by 5s location pings).
3. Filter out riders who already have an offer for this `order_id` or have `active_assignments >= max_capacity` in PostgreSQL.
4. Create a `RiderOffer` (`PENDING`, `expires_at = now + 30s`) for the nearest eligible rider.
5. A scheduled **Offer Expiration Reaper** checks `PENDING` offers where `expires_at <= NOW()`, marks them `EXPIRED`, and inserts a new `dispatch_outbox` / stream event to offer the order to the next nearest eligible rider.

---

## 5. Concurrency Strategy & Deadlock Prevention

In-memory locks cannot protect against concurrent requests across threads or instances. Correctness is enforced by PostgreSQL:

### Consistent Lock Acquisition Order
To eliminate deadlocks between concurrent dispatch workers, offer expiration, and rider acceptance, every transaction acquires `PESSIMISTIC_WRITE` (`SELECT ... FOR UPDATE`) locks in this strict order:
1. **`orders`** (by `order_id`)
2. **`rider_offers`** (by `offer_id` / `order_id`)
3. **`riders`** (by `rider_id`)

### Guarantees
- **Single Assignment per Order**: `rider_assignments` enforces `UNIQUE (order_id)`.
- **Atomic Capacity Enforcement**: During offer acceptance (`POST /api/riders/{id}/offers/{offerId}/accept`), after locking `orders` → `rider_offers` → `riders`, we execute an atomic conditional update:
  ```sql
  UPDATE riders
  SET active_assignments = active_assignments + 1
  WHERE id = :riderId AND active_assignments < max_capacity;
  ```
  If `0` rows are updated, the transaction rolls back and returns `409 Conflict`. Multiple pending offers for the same rider can never exceed `max_capacity`.
- **Capacity Release**: `active_assignments` is atomically decremented (`-1`) when an assigned order transitions to `DELIVERED` or `CANCELLED`.
- **Offer Expiration vs. Late Acceptance**: Both acceptance and expiration lock the `rider_offers` row and verify `status == PENDING AND expires_at > NOW()`. Whichever acquires the lock first wins; late acceptance is rejected with `409 Conflict`.

---

## 6. Payment Webhook, Live Tracking & AI Support

- **Payment Webhook (`POST /api/payments/webhook`)**: Reads the raw HTTP body before JSON parsing, validates `X-Signature: t=<unix>,v1=<hex>` using `Mac.getInstance("HmacSHA256")` and `MessageDigest.isEqual(...)`, checks timestamp freshness (anti-replay), deduplicates via `payment_webhook_events(event_id)` `UNIQUE` constraint, and verifies `amount == order.total_amount`.
- **Live Tracking (`GET /api/orders/{id}/track`)**: `SseEmitter` stream authorized for the order's customer.
  1. Sends an immediate `SNAPSHOT` event from PostgreSQL + Redis.
  2. `OrderService`, `DispatchService` (via `afterCommit()`), and `LocationService` publish lightweight `ORDER_UPDATED` / `RIDER_LOCATION` messages to Redis Pub/Sub channel `tracking:events`.
  3. `TrackingRedisListener` fans out updates to any active `SseEmitter`s for the affected `orderId`, computing Haversine ETA dynamically (returning `null` if coordinates are missing or stale > 60s) and closing connections on `DELIVERED` / `CANCELLED`.
- **AI Support (`POST /api/support/ask`)**: Uses read-only DB + Redis tools (`SupportToolsService`), deterministic delay classification (`DelayClassifierService`), and `AiAnswerGenerator` (OpenAI-compatible when `APP_AI_API_KEY` is set, with deterministic template fallback when unavailable). Customer questions are treated as untrusted input and scoped strictly to the authenticated customer's order.
- **Swagger UI**: Accessible at exactly `/docs`.

---

## 7. Scaling & Engineering Trade-offs

- **Modular Monolith vs. Microservices**: Chosen for transactional simplicity (single PostgreSQL ACID boundary for order + outbox + assignment) while keeping clean module boundaries for future extraction.
- **Redis GEO vs. PostGIS for 5s Pings**: Offloads high-frequency writes from PostgreSQL to Redis memory while keeping authoritative state (orders, assignments, capacity) in PostgreSQL.
- **Transactional Outbox vs. Direct Redis Publish**: Prevents dual-write inconsistency between PostgreSQL commits and Redis Stream publishing.
