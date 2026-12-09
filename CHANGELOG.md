# Changelog

All notable changes to this project are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

## [1.2.2] - 2026-12-09

## [1.2.1] - 2026-12-09

### Added

- `idempotency-demo-boot3`: runnable Boot 3.2+ servlet/JDBC demo (Jackson 2)
  with the same payment flow as `idempotency-demo`. Optional compose uses
  host ports `5434` / `6381`.
- `idempotency-demo-reactive-boot3`: runnable WebFlux / R2DBC demo on Boot 3.2+
  (Jackson 2) consuming `spring-boot-idempotency-starter-reactive-boot3`.
  Local Postgres, or optional compose on host ports `5435` / `6382`.

### Changed

- Jackson 2 `jackson-databind` pin `2.21.4` → `2.23.0` in `idempotency-jackson2`.
- Spotless `3.10.4` → `3.11.0`.
- JaCoCo `0.8.15` → `0.8.16`.
- Maven Enforcer Plugin `3.6.3` → `3.7.0`.

## [1.2.0] - 2026-10-27

### Added

- Spring Boot **3.2+** starters: `spring-boot-idempotency-starter-boot3`
  (servlet/JDBC) and `spring-boot-idempotency-starter-reactive-boot3`
  (WebFlux/R2DBC), with Jackson 2 via `idempotency-jackson2`.
- `idempotency-jackson3` for Boot 4 starters (Jackson 3).
- CI profiles `boot3-34` and `boot3-latest` for both Boot 3 starters.
- Shared Jackson 2 / Jackson 3 fingerprint parity fixture (same SHA-256).

### Changed / Breaking

Staying on the **1.x** line intentionally; these are API breaks for
manual wiring and custom SPI use (starter auto-config covers the common
path).

- `ExecutionResult.Rejected` and `IdempotencyRejectedException`: Jackson
  `JsonNode` details → `detailsJson` (`String`); typed access via
  `detailsAs(Class, IdempotencySerializer)`.
- `DefaultIdempotencyServiceBuilder` /
  `DefaultReactiveIdempotencyServiceBuilder` require an explicit
  `IdempotencySerializer` and `FingerprintStrategy` (no Jackson defaults
  in core).
- Jackson removed from `idempotency-core`: Boot 4 uses
  `idempotency-jackson3`, Boot 3 uses `idempotency-jackson2`.
- Redis cache modules require an injected `IdempotencySerializer`.

## [1.0.1] - 2026-10-27

### Added

- `CHANGELOG.md`.

### Changed

- Spring Boot `4.1.1` → `4.1.2`.
- Spotless `3.10.2` → `3.10.4` (with reformat for new defaults).
- `central-publishing-maven-plugin` `0.11.0` → `0.12.0`.
- README: when-to-use, failure scenarios, hot-path cost, metrics table,
  testing, demo responses, badges, and a link to the production-like
  [spring-transactional-outbox-kafka](https://github.com/KHolodilin/spring-transactional-outbox-kafka)
  reference.

[GitHub release](https://github.com/KHolodilin/spring-boot-idempotency-starter/releases/tag/v1.0.1)

## [1.0.0] - 2026-09-18

First stable release. Same feature set as 0.4.0: servlet/JDBC and
WebFlux/R2DBC starters, PostgreSQL as the source of truth, optional
Caffeine L1 and Redis L2 (`fail-open` by default).

[GitHub release](https://github.com/KHolodilin/spring-boot-idempotency-starter/releases/tag/v1.0.0)

## [0.4.0] - 2026-09-18

### Added

- WebFlux / R2DBC starter (`spring-boot-idempotency-starter-reactive`),
  reactive persistence, reactive Redis cache, and a runnable reactive
  demo ([#36](https://github.com/KHolodilin/spring-boot-idempotency-starter/pull/36)).

## [0.3.6] - 2026-09-18

### Changed

- Spotless 3.10.2.

## [0.3.5] - 2026-09-10

### Changed

- Surefire 3.6.0, Lombok 1.18.48, Maven Compiler Plugin 3.16.0.

## [0.3.4] - 2026-09-02

### Fixed

- Explicit Project URL on every published module
  ([#30](https://github.com/KHolodilin/spring-boot-idempotency-starter/pull/30)).

## [0.3.3] - 2026-09-02

### Fixed

- Maven Central project URL
  ([#29](https://github.com/KHolodilin/spring-boot-idempotency-starter/pull/29)).

## [0.3.2] - 2026-08-31

### Changed

- Spotless 3.10.1, `actions/setup-java` v6.

## [0.3.1] - 2026-08-24

### Changed

- Spring Boot 4.1.1, JSpecify 1.0.1, Maven Jar Plugin 3.5.1, Spotless
  3.10.0.

## [0.3.0] - 2026-08-13

### Added

- Fluent `IdempotencyCall` API with a per-call `.ttl(...)`
  ([#22](https://github.com/KHolodilin/spring-boot-idempotency-starter/pull/22)).
- Publish artifacts to GitHub Packages
  ([#18](https://github.com/KHolodilin/spring-boot-idempotency-starter/pull/18)).

## [0.2.0] - 2026-08-10

### Changed

- Lombok on the starter modules
  ([#16](https://github.com/KHolodilin/spring-boot-idempotency-starter/pull/16)).
- Testcontainers 2.0.5
  ([#17](https://github.com/KHolodilin/spring-boot-idempotency-starter/pull/17)).

## [0.1.1] - 2026-08-09

### Added

- CI, Maven Central publishing, quality gates, and community files
  ([#1](https://github.com/KHolodilin/spring-boot-idempotency-starter/pull/1)).

## [0.1.0] - 2026-08-09

### Added

- Initial public release: JDBC starter, PostgreSQL persistence,
  Caffeine L1, Redis L2, servlet demo.

[Unreleased]: https://github.com/KHolodilin/spring-boot-idempotency-starter/compare/v1.2.2...HEAD
[1.2.2]: https://github.com/KHolodilin/spring-boot-idempotency-starter/compare/v1.2.1...v1.2.2
[1.2.1]: https://github.com/KHolodilin/spring-boot-idempotency-starter/compare/v1.2.0...v1.2.1
[1.2.0]: https://github.com/KHolodilin/spring-boot-idempotency-starter/compare/v1.0.1...v1.2.0
[1.0.1]: https://github.com/KHolodilin/spring-boot-idempotency-starter/compare/v1.0.0...v1.0.1
[1.0.0]: https://github.com/KHolodilin/spring-boot-idempotency-starter/compare/v0.4.0...v1.0.0
[0.4.0]: https://github.com/KHolodilin/spring-boot-idempotency-starter/compare/v0.3.6...v0.4.0
[0.3.6]: https://github.com/KHolodilin/spring-boot-idempotency-starter/compare/v0.3.5...v0.3.6
[0.3.5]: https://github.com/KHolodilin/spring-boot-idempotency-starter/compare/v0.3.4...v0.3.5
[0.3.4]: https://github.com/KHolodilin/spring-boot-idempotency-starter/compare/v0.3.3...v0.3.4
[0.3.3]: https://github.com/KHolodilin/spring-boot-idempotency-starter/compare/v0.3.2...v0.3.3
[0.3.2]: https://github.com/KHolodilin/spring-boot-idempotency-starter/compare/v0.3.1...v0.3.2
[0.3.1]: https://github.com/KHolodilin/spring-boot-idempotency-starter/compare/v0.3.0...v0.3.1
[0.3.0]: https://github.com/KHolodilin/spring-boot-idempotency-starter/compare/v0.2.0...v0.3.0
[0.2.0]: https://github.com/KHolodilin/spring-boot-idempotency-starter/compare/v0.1.1...v0.2.0
[0.1.1]: https://github.com/KHolodilin/spring-boot-idempotency-starter/compare/v0.1.0...v0.1.1
[0.1.0]: https://github.com/KHolodilin/spring-boot-idempotency-starter/releases/tag/v0.1.0
