# Spring Boot Idempotency Starter

[![CI](https://github.com/KHolodilin/spring-boot-idempotency-starter/actions/workflows/ci.yml/badge.svg)](https://github.com/KHolodilin/spring-boot-idempotency-starter/actions/workflows/ci.yml)
[![codecov](https://codecov.io/gh/KHolodilin/spring-boot-idempotency-starter/branch/main/graph/badge.svg)](https://codecov.io/gh/KHolodilin/spring-boot-idempotency-starter)
[![Maven Central](https://img.shields.io/maven-central/v/com.kholodilin/spring-boot-idempotency-starter.svg?label=boot4)](https://central.sonatype.com/artifact/com.kholodilin/spring-boot-idempotency-starter)
[![Maven Central (reactive)](https://img.shields.io/maven-central/v/com.kholodilin/spring-boot-idempotency-starter-reactive.svg?label=boot4%20reactive)](https://central.sonatype.com/artifact/com.kholodilin/spring-boot-idempotency-starter-reactive)
[![Maven Central Boot 3](https://img.shields.io/maven-central/v/com.kholodilin/spring-boot-idempotency-starter-boot3.svg?label=boot3)](https://central.sonatype.com/artifact/com.kholodilin/spring-boot-idempotency-starter-boot3)
[![Maven Central Boot 3 reactive](https://img.shields.io/maven-central/v/com.kholodilin/spring-boot-idempotency-starter-reactive-boot3.svg?label=boot3%20reactive)](https://central.sonatype.com/artifact/com.kholodilin/spring-boot-idempotency-starter-reactive-boot3)
[![Scarf downloads](https://api.scarf.sh/v2/packages/Kholodilin/3d9ac965-190f-46ad-a7b0-9306d6cda904/downloads-badge)](https://scarf.sh)
[![Scarf companies](https://api.scarf.sh/v2/packages/Kholodilin/3d9ac965-190f-46ad-a7b0-9306d6cda904/commercial-users-badge)](https://scarf.sh)
[![Java](https://img.shields.io/badge/Java-21-orange.svg)](https://openjdk.org/projects/jdk/21/)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-4.1-brightgreen.svg)](https://spring.io/projects/spring-boot)
[![Spring Boot 3](https://img.shields.io/badge/Spring%20Boot-3.2%2B-brightgreen.svg)](https://spring.io/projects/spring-boot)
[![License](https://img.shields.io/badge/License-Apache_2.0-blue.svg)](LICENSE)

Transactional idempotency for Spring Boot with a simple fluent API.
One SPI, four starters: pick **one** that matches your Boot line and stack.

| artifactId | Boot | Jackson |
|---|---|---|
| `idempotency-core`, `idempotency-core-reactive`, persistence, caches | n/a | no Jackson |
| `idempotency-jackson3` | n/a | Jackson 3 |
| `idempotency-jackson2` | n/a | Jackson 2 |
| `spring-boot-idempotency-starter` | 4.x | Jackson 3 |
| `spring-boot-idempotency-starter-reactive` | 4.x | Jackson 3 |
| `spring-boot-idempotency-starter-boot3` | 3.2+ | Jackson 2 |
| `spring-boot-idempotency-starter-reactive-boot3` | 3.2+ | Jackson 2 |

The call timed out, the client retried, and the payment went through
twice. You add a unique key to the table — now the retry fails with a
500 instead of returning the first result. You write the key in its own
transaction — now a crash between the two commits leaves a key marked as
used by an operation that never happened.

This starter removes that whole class of bugs. A repeated operation with
the same idempotency key does not run the business action again: the
stored outcome is replayed, business rejections included. The
idempotency record is committed **together with your business changes**,
so the two can never disagree — if the transaction rolls back, the
record rolls back with it, and no key is ever left stuck in
`PROCESSING`.

![Spring Boot Idempotency Starter](docs/images/spring-boot-idempotency-starter-hero.gif)

## 📚 Contents

- [Why this starter?](#-why-this-starter)
- [When to use it](#-when-to-use-it)
- [Quick Start](#-quick-start)
- [Architecture](#-architecture)
- [How it works](#-how-it-works)
- [Modules](#-modules)
- [Configuration](#-configuration)
- [Testing](#-testing)
- [Demo](#-demo)
- [See it under load](#-see-it-under-load)
- [FAQ](#-faq)
- [Breaking changes (1.2.0) / Boot 3](#-breaking-changes-120--boot-3)
- [Requirements](#-requirements)
- [Build](#-build)
- [Releasing](#-releasing)
- [Contributing and support](#-contributing-and-support)
- [License](#-license)

## ✨ Why this starter?

The usual shortcuts leave a hole under retries, crashes and duplicate
delivery. This starter closes it.

### Compared to the usual alternatives

| Approach | What it leaves on the table |
|---|---|
| Unique index + catch duplicate key | The retry gets an error instead of the original response; the same key with a *different* body is indistinguishable from an honest retry; a business rejection has nothing to replay |
| Idempotency at the HTTP layer (gateway, filter, interceptor) | The filter does not share your database transaction: a stored response can outlive a rolled-back business change, and a concurrent duplicate has nothing to wait on |
| `SETNX` lock in Redis | Redis is not the source of truth: an evicted or lost key re-executes the operation, and a crash mid-operation holds the lock until its TTL expires |

### What happens if…

| If… | Then… |
|---|---|
| The process dies between insert and commit | Rollback. No row, no business change. The retry executes from scratch. No stuck `PROCESSING` |
| Two instances hit the same key at once | The second blocks on the unique index until the first commits, then replays. The action runs once |
| The client reuses the key with a different body | `IdempotencyConflictException` (map to HTTP 409) |
| Redis is down | Default `fail-open`: a cache miss, PostgreSQL still decides. Correctness does not depend on Redis |
| A retry arrives days later | The stored outcome is replayed until the row is physically deleted. TTL does not hide it |
| The action returns a business rejection | `REJECTED` is committed and replayed identically — it cannot roll the transaction back |

### A small API

Servlet / JDBC:

```java
return idempotencyService
        .operation("CREATE_PAYMENT")
        .key(key)
        .request(request)
        .execute(PaymentResult.class, () -> createPayment(request));
```

Reactive / R2DBC — the same call, but the chain must be wrapped in a
`TransactionalOperator` (`@Transactional` alone does not start a
transaction for the reactive chain):

```java
return transactionalOperator.transactional(
        idempotencyService
                .operation("CREATE_PAYMENT")
                .key(key)
                .request(request)
                .execute(PaymentResult.class, () -> createPayment(request)));
```

## 🎯 When to use it

Good fit:

- **Operations a duplicate actually costs you** — payments, transfers,
  refunds, order creation, anything that moves money or stock.
- **At-least-once consumers** — a Kafka or SQS listener that must not
  process the same event twice. The key is the event id; nothing here
  is tied to HTTP.
- **Clients that retry on their own** — mobile apps, partner
  integrations, webhook senders, gateways with automatic retries.
- **Business rejections that have to stay stable** — "insufficient
  funds" should come back identical on every duplicate instead of being
  re-evaluated against a balance that has moved since.

### Limitations

Worth knowing before you adopt it:

- **PostgreSQL only.** The store relies on `INSERT ... ON CONFLICT DO
  NOTHING` and `JSONB`. Another database means writing your own
  `PersistenceStore` / `ReactivePersistenceStore`; the rest of the
  library is dialect-agnostic.
- **An active transaction is required.** A call outside a transaction
  throws `MissingTransactionException`, and on WebFlux `@Transactional`
  is not enough — the chain must run inside a `TransactionalOperator`.
- **No `@Idempotent` annotation and no HTTP filter.** The key is passed
  explicitly: read `Idempotency-Key` in the controller and hand it to
  the service. The unit of idempotency here is the business
  transaction, not the HTTP request.
- **One table for all operations.** Records are separated by the
  `operation` column inside `idempotency_records`; a table per
  operation needs a custom `PersistenceStore`.
- **Schema limits.** `operation` is `VARCHAR(128)`, `idempotency_key`
  is `VARCHAR(255)`, and the outcome is stored as `JSONB` — results and
  rejection details must be serializable by the configured
  `IdempotencySerializer` (Jackson by default).
- **Java 21+.** Boot **4.x** starters use Jackson 3; Boot **3.2+**
  starters use Jackson 2 (`*-boot3` artifacts).
- **TTL does not hide a row.** `expires_at` is only a marker for the
  cleanup job: until the row is physically deleted it keeps being
  replayed.

## 🚀 Quick Start

Choose the starter that matches your Spring Boot line and the way your
application writes to PostgreSQL.

|  | 🧱 Servlet / JDBC | ⚡ Reactive / R2DBC |
|---|---|---|
| Spring stack | Spring MVC | Spring WebFlux |
| Database access | JDBC / `DataSource` | R2DBC / `ConnectionFactory` |
| Service | `IdempotencyService` | `ReactiveIdempotencyService` |
| Transaction | `@Transactional` | `TransactionalOperator` |
| Boot 4.x | `spring-boot-idempotency-starter` | `spring-boot-idempotency-starter-reactive` |
| Boot 3.2+ | `spring-boot-idempotency-starter-boot3` | `spring-boot-idempotency-starter-reactive-boot3` |

All starters share the same `ExecutionResult` model and the same
`idempotency_records` table. Pick **one** starter per application.

> **Do not mix JDBC and R2DBC idempotency services in the same business
> transaction.** JDBC and R2DBC use different transaction models.

> **Do not add both Boot 4 and Boot 3 starters** on the same classpath.

The snippets below use `1.2.2`. The Maven Central badges at the top of
this page always show the latest release.

### Spring Boot 4.x — Servlet / JDBC

Maven:

```xml
<dependency>
    <groupId>com.kholodilin</groupId>
    <artifactId>spring-boot-idempotency-starter</artifactId>
    <version>1.2.2</version>
</dependency>

<!-- optional: L1 cache -->
<dependency>
    <groupId>com.kholodilin</groupId>
    <artifactId>idempotency-local-cache-caffeine</artifactId>
    <version>1.2.2</version>
</dependency>

<!-- optional: L2 cache (requires a RedisConnectionFactory, e.g. via spring-boot-starter-data-redis) -->
<dependency>
    <groupId>com.kholodilin</groupId>
    <artifactId>idempotency-distributed-cache-redis</artifactId>
    <version>1.2.2</version>
</dependency>
```

Gradle:

```kotlin
implementation("com.kholodilin:spring-boot-idempotency-starter:1.2.2")

// optional caches
implementation("com.kholodilin:idempotency-local-cache-caffeine:1.2.2")
implementation("com.kholodilin:idempotency-distributed-cache-redis:1.2.2")
```

A PostgreSQL `DataSource` in the context is all it takes — the starter
assembles the `IdempotencyService` automatically. The cache modules
activate simply by being present on the classpath.

#### Service

```java
@Service
public class PaymentService {

    private final IdempotencyService idempotencyService;
    private final IdempotencySerializer serializer;

    @Transactional
    public ExecutionResult<PaymentResult> createPayment(String key, CreatePaymentRequest request) {
        return idempotencyService
                .operation("CREATE_PAYMENT")
                .key(key)
                .request(request)
                .execute(PaymentResult.class, () -> {
                    if (request.amount().compareTo(balance) > 0) {
                        // deterministic business rejection: persisted and replayed on duplicates
                        return ExecutionResult.rejected("INSUFFICIENT_FUNDS",
                                new InsufficientFundsDetails(request.amount(), balance), serializer);
                    }
                    paymentRepository.insert(...); // business changes in the same transaction
                    return ExecutionResult.success(new PaymentResult(...));
                });
    }
}
```

#### Controller: `valueOrThrow()` + a global handler

```java
import com.kholodilin.idempotency.exception.IdempotencyConflictException;
import com.kholodilin.idempotency.exception.IdempotencyRejectedException;

@PostMapping("/payments")
@ResponseStatus(HttpStatus.CREATED)
PaymentResult create(@RequestHeader("Idempotency-Key") String key,
                     @RequestBody CreatePaymentRequest request) {
    return paymentService.createPayment(key, request).valueOrThrow();
}

@RestControllerAdvice
class ApiExceptionHandler {

    @ExceptionHandler(IdempotencyRejectedException.class)   // business rejection (422)
    ResponseEntity<?> onRejected(IdempotencyRejectedException e) {
        return ResponseEntity.unprocessableEntity()
                .body(Map.of("code", e.errorCode(), "details", e.detailsJson()));
    }

    @ExceptionHandler(IdempotencyConflictException.class)   // same key, different payload (409)
    ResponseEntity<?> onConflict(IdempotencyConflictException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(Map.of("code", "IDEMPOTENCY_KEY_CONFLICT"));
    }
}
```

`valueOrThrow()` throws **outside** the transaction — a business
rejection can never cause a rollback, so `REJECTED` is committed and
replayed correctly.

#### Alternative: `fold()`

```java
return paymentService.refund(key, request).fold(
        ResponseEntity::ok,
        rejected -> ResponseEntity.unprocessableEntity()
                .body(Map.of("code", rejected.errorCode(), "details", rejected.detailsJson())));
```

Typed access to rejection details (needs the app's `IdempotencySerializer`):
`rejected.detailsAs(InsufficientFundsDetails.class, serializer)`.

### Spring Boot 3.2+ — Servlet / JDBC

Do not add both Boot 4 and Boot 3 starters.

```xml
<dependency>
    <groupId>com.kholodilin</groupId>
    <artifactId>spring-boot-idempotency-starter-boot3</artifactId>
    <version>1.2.2</version>
</dependency>
```

```kotlin
implementation("com.kholodilin:spring-boot-idempotency-starter-boot3:1.2.2")
```

Optional caches are the same modules as Boot 4 (`idempotency-local-cache-caffeine`,
`idempotency-distributed-cache-redis`). API, properties, and schema match the Boot 4
servlet starter; auto-config wires Jackson 2 via `idempotency-jackson2`.

### Spring Boot 3.2+ — WebFlux / R2DBC

```xml
<dependency>
    <groupId>com.kholodilin</groupId>
    <artifactId>spring-boot-idempotency-starter-reactive-boot3</artifactId>
    <version>1.2.2</version>
</dependency>
```

```kotlin
implementation("com.kholodilin:spring-boot-idempotency-starter-reactive-boot3:1.2.2")
```

Same fluent API and `TransactionalOperator` requirement as the Boot 4 reactive
starter; use `idempotency-distributed-cache-redis-reactive` for L2 when needed.
Runnable app: [`idempotency-demo-reactive-boot3`](#-demo).

<details>
<summary>WebFlux / R2DBC (Boot 4.x) — same API, <code>TransactionalOperator</code> instead of <code>@Transactional</code></summary>

The JDBC starter cannot share a transaction with R2DBC business writes.
Use the separate artifact `spring-boot-idempotency-starter-reactive`.
Replay, fingerprint conflict and `ExecutionResult` are the same types as
JDBC; the table is the same `idempotency_records` schema
(`PRIMARY KEY (operation, idempotency_key)`).

Maven:

```xml
<dependency>
    <groupId>com.kholodilin</groupId>
    <artifactId>spring-boot-idempotency-starter-reactive</artifactId>
    <version>1.2.2</version>
</dependency>

<!-- optional: L1 cache (same module as the JDBC starter) -->
<dependency>
    <groupId>com.kholodilin</groupId>
    <artifactId>idempotency-local-cache-caffeine</artifactId>
    <version>1.2.2</version>
</dependency>

<!-- optional: L2 cache (requires a ReactiveRedisConnectionFactory) -->
<dependency>
    <groupId>com.kholodilin</groupId>
    <artifactId>idempotency-distributed-cache-redis-reactive</artifactId>
    <version>1.2.2</version>
</dependency>
```

Gradle:

```kotlin
implementation("com.kholodilin:spring-boot-idempotency-starter-reactive:1.2.2")

// optional caches
implementation("com.kholodilin:idempotency-local-cache-caffeine:1.2.2")
implementation("com.kholodilin:idempotency-distributed-cache-redis-reactive:1.2.2")
```

A PostgreSQL `ConnectionFactory` and `DatabaseClient` in the context are
enough — the starter assembles `ReactiveIdempotencyService`. You also
need WebFlux + R2DBC on the classpath (`spring-boot-starter-webflux`,
`spring-boot-starter-data-r2dbc` or `spring-boot-starter-r2dbc`,
`r2dbc-postgresql`).

`@Transactional` on a WebFlux service method is **not** enough. Register
a `TransactionalOperator` and wrap the chain:

```java
@Bean
TransactionalOperator transactionalOperator(ReactiveTransactionManager tm) {
    return TransactionalOperator.create(tm);
}
```

#### Service

```java
@Service
public class PaymentService {

    private final ReactiveIdempotencyService idempotencyService;
    private final TransactionalOperator transactionalOperator;
    private final IdempotencySerializer serializer;

    public Mono<ExecutionResult<PaymentResult>> createPayment(String key, CreatePaymentRequest request) {
        return transactionalOperator.transactional(
                idempotencyService
                        .operation("CREATE_PAYMENT")
                        .key(key)
                        .request(request)
                        .execute(PaymentResult.class, () -> doCreatePayment(request)));
    }

    private Mono<ExecutionResult<PaymentResult>> doCreatePayment(CreatePaymentRequest request) {
        if (request.amount().compareTo(balance) > 0) {
            return Mono.just(ExecutionResult.rejected("INSUFFICIENT_FUNDS",
                    new InsufficientFundsDetails(request.amount(), balance), serializer));
        }
        return paymentRepository.insert(...)
                .thenReturn(ExecutionResult.success(new PaymentResult(...)));
    }
}
```

#### Controller: `valueOrThrow()` + a global handler

```java
@PostMapping("/payments")
@ResponseStatus(HttpStatus.CREATED)
Mono<PaymentResult> create(@RequestHeader("Idempotency-Key") String key,
                           @RequestBody CreatePaymentRequest request) {
    return paymentService.createPayment(key, request).map(ExecutionResult::valueOrThrow);
}
```

The same `@RestControllerAdvice` as in the JDBC example works for
WebFlux: `IdempotencyRejectedException` → 422,
`IdempotencyConflictException` → 409. `valueOrThrow()` still runs
**outside** the transaction (`map` after `TransactionalOperator`
completes), so a business rejection cannot roll back a committed
`REJECTED` row.

#### Alternative: `fold()`

```java
return paymentService.refund(key, request).map(result -> result.fold(
        ResponseEntity::ok,
        rejected -> ResponseEntity.unprocessableEntity()
                .body(Map.of("code", rejected.errorCode(), "details", rejected.detailsJson()))));
```

</details>

## 🏗 Architecture

```mermaid
flowchart LR
    C[Controller] --> S["PaymentService<br/>@Transactional"]
    S --> I[IdempotencyService]
    I --> L1["L1 Caffeine<br/>(optional)"]
    I --> L2["L2 Redis<br/>(optional, fail-open)"]
    I --> PG[("PostgreSQL<br/>source of truth")]
    I --> A["business action<br/>Supplier&lt;ExecutionResult&gt;"]
```

WebFlux / R2DBC is the same picture: `ReactiveIdempotencyService`,
`TransactionalOperator` instead of `@Transactional`, R2DBC instead of
JDBC. Caffeine L1 stays synchronous; Redis L2 uses the reactive client.

## 🔄 How it works

The main flow of `operation(...).execute(...)` is:

1.  The request fingerprint is calculated (canonical JSON + SHA-256).
2.  Cache lookup: L1 → L2 (a hit in L2 is promoted to L1).
3.  Optional persistence find when
    `idempotency.persistence.lookup-before-acquire=true` (default is
    `false`: insert-first).
4.  Cache/optional-find miss → `INSERT ... ON CONFLICT DO NOTHING`. On
    conflict the service finds the committed terminal row and replays
    it. A concurrent duplicate blocks on the unique index until the
    first transaction commits or rolls back.
5.  Matching fingerprint → replay (action **not** executed). Different
    fingerprint → `IdempotencyConflictException`.
6.  The action returns an `ExecutionResult`: `Success` → `COMPLETED`,
    `Rejected` → `REJECTED`. The outcome is persisted in the caller's
    transaction.
7.  A technical exception from the action propagates → rollback → no
    record → a retry executes the operation from scratch.
8.  After the commit (and only then) the outcome is written to Redis and
    Caffeine.

Rows remain replayable until physically deleted. `expires_at` is only a
cleanup marker (from `persistence.ttl`, or a per-call `.ttl(...)`
override on acquire); it is not consulted on the request path.

### Cost on the hot path

No extra connection and no nested transaction. Persistence writes join
the caller's already-open PostgreSQL transaction.

| Path | What hits the database |
|---|---|
| First request | One `INSERT` to acquire, one `UPDATE` to store `COMPLETED` / `REJECTED` |
| Duplicate, warm L1/L2 cache | Nothing. The stored outcome is returned from Caffeine or Redis |
| Duplicate, cold cache | `INSERT ... ON CONFLICT DO NOTHING` (0 rows), then `SELECT` of the committed row. The action is not executed |

Caffeine and Redis are optional. Without them every duplicate still
replays from PostgreSQL; it is just a bit slower.

## 🧩 Modules

The project is split into small modules. Add only the parts you need.

| Module | Purpose |
|---|---|
| `idempotency-core` | Domain model, SPI, `DefaultIdempotencyService` (no Jackson) |
| `idempotency-core-reactive` | `ReactiveIdempotencyService` (`Mono<ExecutionResult>`), reactive SPI |
| `idempotency-jackson3` | Jackson 3 `IdempotencySerializer` + fingerprint strategy (Boot 4) |
| `idempotency-jackson2` | Jackson 2 `IdempotencySerializer` + fingerprint strategy (Boot 3) |
| `idempotency-persistence-jdbc` | `PersistenceStore` for PostgreSQL (`JdbcClient`), schema management |
| `idempotency-persistence-r2dbc` | `ReactivePersistenceStore` for PostgreSQL (`DatabaseClient`), same table/schema |
| `idempotency-local-cache-caffeine` | L1 cache (Caffeine) — fast replays, hot-key protection |
| `idempotency-distributed-cache-redis` | L2 cache (Redis, fail-open) — shared across application instances |
| `idempotency-distributed-cache-redis-reactive` | L2 cache (`ReactiveStringRedisTemplate`, fail-open) |
| `spring-boot-idempotency-starter` | Boot 4 servlet/JDBC auto-configuration, Micrometer metrics |
| `spring-boot-idempotency-starter-reactive` | Boot 4 WebFlux/R2DBC auto-configuration, same `idempotency.*` prefix |
| `spring-boot-idempotency-starter-boot3` | Boot 3.2+ servlet/JDBC auto-configuration (Jackson 2) |
| `spring-boot-idempotency-starter-reactive-boot3` | Boot 3.2+ WebFlux/R2DBC auto-configuration (Jackson 2) |
| `idempotency-demo` | Runnable servlet demo (Boot 4): REST API, docker-compose, all scenarios |
| `idempotency-demo-boot3` | Runnable servlet demo (Boot 3.2+, Jackson 2): same payment API; compose on ports 5434/6381 |
| `idempotency-demo-reactive` | Runnable WebFlux demo (Boot 4; own compose ports) |
| `idempotency-demo-reactive-boot3` | Runnable WebFlux demo (Boot 3.2+, Jackson 2; local Postgres or compose on `5435` / `6382`) |

## ⚙ Configuration

```yaml
idempotency:
  enabled: true                        # master switch

  fingerprint:
    algorithm: SHA-256                 # digest algorithm of the canonical JSON fingerprint

  local-cache:                         # requires idempotency-local-cache-caffeine
    enabled: true
    ttl: 10m
    max-size: 10000
    statistics: false

  distributed-cache:                   # JDBC: redis + RedisConnectionFactory
                                       # WebFlux: redis-reactive + ReactiveRedisConnectionFactory
    enabled: true
    ttl: 1h
    key-prefix: "idempotency:"
    failure-policy: fail-open          # fail-open | fail-fast

  persistence:
    enabled: true
    table-name: idempotency_records    # may be schema-qualified: billing.idempotency_records
    ttl: 365d                          # default expires_at marker; override per call with .ttl(...)
    lookup-before-acquire: false       # true = DB find before INSERT (better cold-duplicate latency)
    schema:
      mode: validate                   # create | validate | none
    cleanup:
      enabled: false                   # recommended true in production
      cron: "0 0 3 * * SAT,SUN"
      batch-size: 1000
```

### Schema management

- `create` — the starter executes the canonical DDL at startup
  (convenient for dev/demo);
- `validate` — recommended for production: the application fails
  fast at startup if the table is missing or incompatible, while you
  run the migration yourself (Flyway/Liquibase);
- `none` — the starter does nothing.

The canonical DDL lives at
`idempotency-persistence-jdbc/src/main/resources/com/kholodilin/idempotency/jdbc/idempotency-records.sql`
(R2DBC ships the same file under
`idempotency-persistence-r2dbc/.../r2dbc/idempotency-records.sql`) —
copy it into your migrations:

```sql
CREATE TABLE IF NOT EXISTS idempotency_records (
    operation        VARCHAR(128)  NOT NULL,
    idempotency_key  VARCHAR(255)  NOT NULL,
    request_hash     VARCHAR(128)  NOT NULL,
    status           VARCHAR(32)   NOT NULL,   -- PROCESSING | COMPLETED | REJECTED
    result_type      VARCHAR(255),
    result_payload   JSONB,
    error_code       VARCHAR(128),
    created_at       TIMESTAMPTZ   NOT NULL,
    completed_at     TIMESTAMPTZ,
    expires_at       TIMESTAMPTZ,
    PRIMARY KEY (operation, idempotency_key)
);

CREATE INDEX IF NOT EXISTS idx_idempotency_records_expires_at ON idempotency_records (expires_at);
```

### Overriding components

Any SPI bean replaces the default one (every auto-configured bean is
`@ConditionalOnMissingBean`):

```java
@Bean
FingerprintStrategy fingerprintStrategy() { ... }      // custom fingerprint strategy

@Bean
PersistenceStore persistenceStore() { ... }            // JDBC persistence

@Bean
ReactivePersistenceStore reactivePersistenceStore() { ... }  // R2DBC persistence

@Bean
LocalCache localCache() { ... }

@Bean
DistributedCache distributedCache() { ... }            // JDBC Redis

@Bean
ReactiveDistributedCache reactiveDistributedCache() { ... }  // WebFlux Redis

@Bean
IdempotencySerializer idempotencySerializer() { ... }

@Bean
TransactionContext transactionContext() { ... }        // JDBC: SpringTransactionContext

@Bean
ReactiveTransactionContext reactiveTransactionContext() { ... }  // WebFlux: SpringReactiveTransactionContext

@Bean
IdempotencyMetrics idempotencyMetrics() { ... }         // default: Micrometer when MeterRegistry present
```

### 📊 Metrics (Micrometer)

When a `MeterRegistry` is present, these meters are registered
automatically:

| Meter | What it tells you |
|---|---|
| `idempotency.lookup.hits{level}` | Cache / persistence hits (`local`, `distributed`, `persistence`). A drop in `local` with a rise in `persistence` means the L1 TTL is too short or the key space does not fit `max-size` |
| `idempotency.replays{status}` | Duplicate traffic being served from a stored `COMPLETED` or `REJECTED` outcome |
| `idempotency.conflicts` | Same key reused with a different payload — usually a client bug |
| `idempotency.acquired` | First-seen keys that actually ran the business action |
| `idempotency.acquire.conflicts` | Concurrent duplicates that lost the `INSERT` race |
| `idempotency.acquire.wait` | How long those losers waited on the unique index |
| `idempotency.persisted{status}` | Outcomes written this process (`COMPLETED` / `REJECTED`) |

## 🧪 Testing

Unit tests do not need a database. Turn off the transaction check and
give the service an in-memory `PersistenceStore` — the tests in this
repository do exactly that:

```java
IdempotencyService service = new DefaultIdempotencyServiceBuilder(new InMemoryStore())
        .fingerprintStrategy(fingerprintStrategy)
        .serializer(serializer)
        .requireActiveTransaction(false)
        .build();

ExecutionResult<PaymentResult> result = service
        .operation("CREATE_PAYMENT")
        .key("abc-123")
        .request(request)
        .execute(PaymentResult.class, () -> ExecutionResult.success(new PaymentResult("pay-42")));
```

`InMemoryStore` / `InMemoryCache` live in
`idempotency-core/src/test/java/.../testsupport/` (not published to
Maven Central). Copy them, or implement `PersistenceStore` yourself —
four methods.

For tests that must see real `INSERT ... ON CONFLICT` behaviour, use
Testcontainers PostgreSQL the way `idempotency-persistence-jdbc`,
`idempotency-demo`, and `idempotency-demo-boot3` already do.

## 🧪 Demo

Demos listen on `http://localhost:8080` — run one at a time.
Redis is optional (fail-open). Compose files publish distinct host ports
so the containers can run side by side:

| Module | Stack | Postgres | Redis |
|---|---|---|---|
| `idempotency-demo` | Boot 4 servlet | `5432` | `6379` |
| `idempotency-demo-reactive` | Boot 4 WebFlux | `5433` | `6380` |
| `idempotency-demo-boot3` | Boot 3.2+ servlet | `5434` | `6381` |
| `idempotency-demo-reactive-boot3` | Boot 3.2+ WebFlux | `5435` | `6382` |

Servlet / JDBC (Boot 4):

```bash
cd idempotency-demo
docker compose up -d
mvn spring-boot:run
```

WebFlux / R2DBC (Boot 4):

```bash
cd idempotency-demo-reactive
docker compose up -d
mvn spring-boot:run
```

Servlet / JDBC (Boot 3.2+, Jackson 2). A local Postgres is enough — point
`spring.datasource.*` at it, and `spring.data.redis.*` if you use Redis.
Defaults match the optional compose file (`5434` / `6381`):

```bash
cd idempotency-demo-boot3
docker compose up -d   # optional
mvn spring-boot:run
```

```bash
mvn -pl idempotency-demo-boot3 -am verify
```

WebFlux / R2DBC (Boot 3.2+, Jackson 2), `spring-boot-idempotency-starter-reactive-boot3`.
A local Postgres is enough — point `spring.r2dbc.url`, `spring.r2dbc.username`
and `spring.r2dbc.password` at it (and `spring.data.redis.host` /
`spring.data.redis.port` if you use Redis). Defaults match the optional
compose file (`5435` / `6382`, containers `idempotency-demo-reactive-boot3-postgres`
and `idempotency-demo-reactive-boot3-redis`):

```bash
cd idempotency-demo-reactive-boot3
docker compose up -d   # optional
mvn spring-boot:run
```

```bash
mvn -pl idempotency-demo-reactive-boot3 -am verify
```

`verify` uses Testcontainers for Postgres and needs a Docker daemon.
Manual `spring-boot:run` does not. Each smoke test points Redis at a dead
port to prove fail-open. The curls below hit the same payment API on every demo.

```bash
# first request — payment is created (201)
curl -s -i -X POST localhost:8080/api/payments \
  -H "Content-Type: application/json" -H "Idempotency-Key: demo-1" \
  -d '{"orderId": "o-1", "recipient": "alice", "amount": 100.00}'
```

```json
{"paymentId":"7c9e6679-7425-40de-944b-e07fc1f90ae7","orderId":"o-1","amount":100.00,"status":"CONFIRMED"}
```

A repeat with the same key and body returns that JSON byte-for-byte.
The demo endpoint is annotated `@ResponseStatus(CREATED)`, so the
replay is also HTTP 201 — the action is not executed.

```bash
# same key, different payload → 409
curl -s -i -X POST localhost:8080/api/payments \
  -H "Content-Type: application/json" -H "Idempotency-Key: demo-1" \
  -d '{"orderId": "o-1", "recipient": "alice", "amount": 200.00}'
```

```json
{"code":"IDEMPOTENCY_KEY_CONFLICT","message":"Idempotency key 'demo-1' of operation 'CREATE_PAYMENT' was already used with a different request payload"}
```

```bash
# business rejection → 422; a repeat returns the same body
curl -s -X POST localhost:8080/api/payments \
  -H "Content-Type: application/json" -H "Idempotency-Key: demo-2" \
  -d '{"orderId": "o-2", "recipient": "alice", "amount": 5000.00}'
```

```json
{"code":"INSUFFICIENT_FUNDS","details":{"requestedAmount":5000.00,"availableBalance":1000.00}}
```

```bash
# technical failure → 500 + rollback; retry with the same key executes from scratch
curl -s -i -X POST localhost:8080/api/payments \
  -H "Content-Type: application/json" -H "Idempotency-Key: demo-3" \
  -d '{"orderId": "o-3", "recipient": "FAIL_ONCE", "amount": 100.00}'
```

The first call with `FAIL_ONCE` returns HTTP 500 and writes neither a
payment nor an idempotency row. The retry with the same key is a first
execution again and returns 201 with a new `paymentId`.

## 🏭 See it under load

The modules `idempotency-demo`, `idempotency-demo-boot3`,
`idempotency-demo-reactive`, and `idempotency-demo-reactive-boot3` are minimal. For a production-shaped stack — servlet, WebFlux and virtual
threads, Kafka, crash recovery, Gatling, Grafana / Tempo / OpenSearch —
see
[spring-transactional-outbox-kafka](https://github.com/KHolodilin/spring-transactional-outbox-kafka).

That repository uses this starter on both sides of the pipe: the order
API (`Idempotency-Key` on `POST /api/v1/orders`) and the Kafka consumer
stub (dedup by event id). Same fluent call, not an HTTP-only filter.

The reference currently depends on an earlier 0.x line of this starter;
the API and the guarantees described here are the same.

## ❓ FAQ

**Why is an active transaction required?** The idempotency record and
the business changes must commit atomically. Without a transaction it is
possible to persist an "outcome" without the business effect (or the
other way round). Calling outside a transaction throws
`MissingTransactionException`. On WebFlux `@Transactional` is not enough
— wrap with `TransactionalOperator`.

**How do I clean up expired records?** While a row exists it is replayed
/ conflicts — TTL does not hide it. Enable the built-in job
(`idempotency.persistence.cleanup.enabled=true`) or call `deleteExpired`
yourself on `JdbcIdempotencyPersistenceCleanup` (JDBC, implements the
`IdempotencyPersistenceCleanup` SPI) or on
`R2dbcIdempotencyPersistenceCleanup` (R2DBC). Both delete in batches with
`FOR UPDATE SKIP LOCKED`, so cleanup does not block hot request
transactions.

**When should I enable `lookup-before-acquire`?** Default insert-first
(`false`) avoids a DB round-trip on first-seen keys. Set
`idempotency.persistence.lookup-before-acquire=true` if cold duplicates
are common and you want a persistence find before `INSERT` (replays
without waiting on PK conflict).

**Are result-less operations supported?** Yes:
`resultType = Void.class`, `ExecutionResult.success(null)`.

**Can I use a database other than PostgreSQL?** Out of the box —
PostgreSQL only (`ON CONFLICT DO NOTHING`, `JSONB`). For another
database implement your own `PersistenceStore` /
`ReactivePersistenceStore` — the rest of the library is
dialect-agnostic.

**Can I use the JDBC and reactive starters together?** Yes as two beans
(`IdempotencyService` and `ReactiveIdempotencyService`), but never in
one business transaction: JDBC uses `DataSource` / ThreadLocal TX,
reactive uses `ConnectionFactory` / Reactor Context. Pick the starter
that matches the writes.

## ⚠ Breaking changes (1.2.0) / Boot 3

Staying on **1.x** intentionally. Starter auto-config covers the common path;
manual builders and custom SPI wiring need updates:

- `ExecutionResult.Rejected` / `IdempotencyRejectedException`: `JsonNode` →
  `detailsJson` (`String`); use `detailsAs(Class, IdempotencySerializer)`.
- Builders require explicit `IdempotencySerializer` + `FingerprintStrategy`.
- Jackson lives in `idempotency-jackson3` (Boot 4) or `idempotency-jackson2`
  (Boot 3), not in core.
- Redis caches take an injected `IdempotencySerializer`.

Runnable Boot **3.2+** examples: `idempotency-demo-boot3` (servlet, Jackson 2,
same payment flow as `idempotency-demo`) and `idempotency-demo-reactive-boot3`
(WebFlux, local Postgres or optional compose on host ports `5435` / `6382`).
Raising the Boot 3 minimum later (e.g. 3.2 → 3.4) keeps the same
`*-boot3` artifactIds.

## 📋 Requirements

- Java 21+
- Spring Boot **4.x** (`spring-boot-idempotency-starter` /
  `-reactive`, Jackson 3) **or** Spring Boot **3.2+**
  (`*-boot3` / `*-reactive-boot3`, Jackson 2)
- PostgreSQL 13+

## 🔨 Build

```bash
mvn clean verify     # integration tests require a running Docker daemon (Testcontainers)
# extra Boot 3 compatibility (CI also runs these):
mvn verify -pl idempotency-spring-boot-starter-boot3 -am -P boot3-34
mvn verify -pl idempotency-spring-boot-starter-reactive-boot3 -am -P boot3-34
mvn verify -pl idempotency-spring-boot-starter-boot3 -am -P boot3-latest
mvn verify -pl idempotency-spring-boot-starter-reactive-boot3 -am -P boot3-latest
```

The build enforces code format (Spotless / Palantir Java Format — run
`mvn spotless:apply` to fix), environment constraints (Maven Enforcer),
javadoc validity and a minimum of 80% line coverage per library module
(JaCoCo; the HTML report lands in
`<module>/target/site/jacoco/index.html`).

### Mutation testing (optional)

**Actions → [PIT - 1. Run mutation tests](https://github.com/KHolodilin/spring-boot-idempotency-starter/actions/workflows/nightly-pit.yml) → Run workflow**
uses GitHub's branch selector. Leave all
13 library checkboxes selected (the default) or choose a subset. At least one
module is required. The integer `threshold` (0–100, default 80) applies only to
that run. `0` still requires a complete report for every selected module.
The nightly schedule runs all 13 on `main` at 03:17 Europe/Moscow with 80%.
Both modes only produce reports. PIT is independent of PR checks, JaCoCo and releases.

From a clean checkout, with Java 21, Maven 3.9+, Python 3.10+ and Docker:

```bash
# One library, from the repository root
module=idempotency-persistence-jdbc
mvn -B -ntp -pl "$module" -am clean install -DskipTests -DskipITs -Djacoco.skip=true
mvn -B -ntp -Ppitest -pl "$module" -Djacoco.skip=true -DfailIfNoTests=true \
  test org.pitest:pitest-maven:mutationCoverage

# All 13 libraries, sequentially; prints the temporary report directory
python3 .github/scripts/pit.py local       # 80%
python3 .github/scripts/pit.py local 0     # report only; technical errors still fail
python3 -B -m unittest discover -s .github/scripts
# Optional: replay all 13 local reports and the reactive core subset against a fake GitHub API
PIT_LOCAL_RESULTS=/path/to/pit-directory python3 -B -m unittest discover -s .github/scripts
```

Preparation compiles the core test JAR needed by several modules; Failsafe 3.7
requires `-DskipITs` separately. Only the second command mutates code, without `-am`.
PIT runs every `*Test` class in the module. This includes the Testcontainers
`*IntegrationTest` classes, so the JDBC, R2DBC and Redis modules need Docker.
The demos, the `*IT` smoke tests and the Boot 3 compatibility profiles are
excluded. Single-module reports are in `<module>/target/pit-reports/`.

The Actions summary shows the event, branch, SHA, run ID, attempt, threshold,
selection (N/13), module timings and source links for `SURVIVED` and `NO_COVERAGE`.
Download each module's XML, HTML and logs and the combined `summary.md` and
`report.json` from the run's artifacts (14 days). If the Actions step summary
exceeds 1 MiB, the preview stops between candidates. The `pit-summary-<ID>-<attempt>`
artifact retains the full Markdown report. The gate uses **total detected /
total mutations** across the selected modules only, including uncovered mutations
in the denominator, without rounding. A timed-out mutant counts as detected.
So does a mutant that fails in class-level setup such as `@BeforeAll`, which PIT
records as `KILLED` with zero tests run.
Missing or invalid reports and failed module jobs are technical failures: re-run
**all jobs** together. A low score fails the gate after the complete report is saved.

PIT 1.31.1 writes `partial="true"` even on a full run: its XML factory passes
the line coverage display flag to the listener. Reports are kept unmodified.
For this version the checker verifies normal execution, the local test classes
and counts against PIT discovery, successful completion and agreement between
the XML and PIT's final totals and per-status counts. Recheck this behavior
when upgrading PIT.

Each numbered candidate includes an English test issue draft, for example:

- `Spring Boot Idempotency - [Test]: Check the boundary in IdempotencyPersistenceCleanupJob.deleteExpired()`\
  Suggested labels: `enhancement`, `java`, `spring-boot`, `help wanted`, `up-for-grabs`

The report and the publisher share a [Markdown template for `[Test]` issues](.github/scripts/pit-test-issue.md).
`SURVIVED` means the tests reached the code but did not detect PIT's change.
`NO_COVERAGE` means no test in that run reached the linked code. Neither
result alone proves a production bug. Each draft suggests what to assert, lists
acceptance criteria and includes commands for the affected module. Run them
from the repository root in order: the first runs the tests and installs
dependencies, and the second runs PIT only for that module.

#### Publish reviewed PIT findings

1. Review the draft, source lines and related issues. IDs such as `PIT-01` are
   local to this report. Check for equivalent behavior across the Boot 3 and Boot 4 starters and the two Jackson modules.
2. Each candidate in the Actions summary and archived Markdown links to
   **[PIT - 2. Create issues](https://github.com/KHolodilin/spring-boot-idempotency-starter/actions/workflows/create-pit-issues.yml)**.
   Choose **Run workflow** on **main**, even if PIT ran on a feature branch.
   Expand **Branch, run_id, findings**, then copy the separate
   `run_id` (`ID/attempt`, e.g. `123456789/2`) and `findings` values from the
   candidate. A bare run ID means attempt 1; stale attempts are rejected.
3. To select multiple reviewed findings from the same report, enter their IDs
   together in `findings`, for example `PIT-01, PIT-03`. Spaces around IDs
   and repetitions are ignored. Empty, malformed or unknown IDs reject the whole
   selection before any write. There is no “all” option.

Alternatively, expand **Windows cmd.exe** under a candidate and copy the one-line
GitHub CLI command. **Running it starts issue creation immediately**, without
opening the form. For multiple IDs, replace the last argument with
`"findings=PIT-01, PIT-03"`. The same workflow checks apply.

The end of the report lists each selected module name, then one Windows `cmd.exe`
command with every finding ID from that module.
**Running that command starts issue creation immediately** for the whole module.

Only this manual workflow can write issues. It checks the saved artifact, run,
attempt, matrix and score without re-running PIT. A failure solely at the score
gate is eligible. Trusted `main` code rebuilds drafts from validated data using
the current template. The workflow fields and CLI shortcut stay in the report only.
New issues for every module get `enhancement`, `java`, `spring-boot`, `help wanted`
and `up-for-grabs`. Existing issues are not relabeled. Assess `good first issue`
and the size and difficulty labels manually.

The workflow links new and existing issues, including closed ones. It matches
a hidden marker based on module, class, method signature, mutator, description
and status, independent of line numbers, run and finding ID. Keep the marker
when editing. GitHub creates issues one at a time: if an API error interrupts
publication, retry the same selection to skip issues already created.

## 📦 Releasing

Push a tag — CI publishes signed artifacts to Maven Central and
creates a GitHub Release:

```bash
git tag v1.2.2
git push origin v1.2.2
```

## 🤝 Contributing and support

- [Contributing guide](CONTRIBUTING.md)
- [Changelog](CHANGELOG.md)
- [Issue templates](https://github.com/KHolodilin/spring-boot-idempotency-starter/issues/new/choose)
- [Code of Conduct](CODE_OF_CONDUCT.md)
- [Security policy](SECURITY.md)

## 📄 License

Licensed under the [Apache License, Version 2.0](LICENSE).
