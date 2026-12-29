# Numou Reservation

Numou Reservation is a domain-neutral capability for reserving finite resources over time. It provides booking lifecycle, capacity allocation, availability ledgers, waitlists, and reservation-domain events. It is intended to be composed into products such as hospitality, appointments, transport, and equipment booking—not copied into each product.

**Reservation owns the booking and allocation lifecycle.** A consumer owns its domain-specific resource facts, policies, customer experience, and integration workflows.

## Module map

| Module | Responsibility | Must not own |
| --- | --- | --- |
| `reservation-domain` | Reservation, resource, party-size, time-window, booking-rule and waitlist models; domain events | Persistence, HTTP, messaging, framework APIs |
| `reservation-spi` | Repository and transaction ports; resource-directory and booking-rule contracts | Provider implementations or product workflows |
| `reservation-application` | Booking and waitlist use cases, orchestration, request fingerprints and views | SQL, transport DTOs, product-specific policy |
| `reservation-adapter` | In-memory and PostgreSQL persistence, migrations, transaction-bound repositories and outbox storage/relay | Public API or domain policy |
| `reservation-runtime-quarkus` | Optional Quarkus scheduler and Kafka outbox publisher composition | Mandatory runtime dependencies in core modules |
| `bom` | Dependency version alignment for consumers | Runtime behavior |

See [Architecture and ownership](docs/architecture.md) for dependency direction, invariants, and integration rules. See [Generic resource-booking contract ADR](docs/adr-generic-resource-booking-contract.md) for the staged path from the current hospitality-shaped command to a consumer-neutral API and correlation-capable confirmation event. See [PostgreSQL integration verification](docs/postgres-integration-verification.md) for the opt-in database-backed contract suite and its remaining gates.

## Core concepts

- **Facility** is the scheduling boundary used by the current model. A consumer maps its venue, clinic, depot, vehicle pool, or other scheduling scope to a facility.
- **Bookable resource** is a capacity-bearing or assignable resource supplied through `ResourceDirectoryPort`; Reservation does not become the master data owner for tables, rooms, vehicles, or staff.
- **Availability ledger** serializes allocation decisions for a facility and service day.
- **Reservation** is the canonical booking aggregate and lifecycle.
- **Waitlist** records demand when immediate allocation is unavailable; it does not silently promise a slot.
- **Idempotency key** is tenant-scoped and binds a stable request fingerprint to the canonical reservation.
- **Outbox** persists domain-event publication intent in the booking transaction; external delivery is at-least-once.

## Integration shape

Consumers should call the application contract and provide their own resource directory and booking rules through SPI ports. A modular monolith may compose the application and adapters in one process. A separately deployed consumer should use a versioned API/event contract; it must not share Reservation's database tables or transaction.

Do not add restaurant-, clinic-, transport-, or equipment-specific concepts to the generic domain. Put such policies in the owning capability and adapt them through the public ports.

## Build and verification

This repository is a module in the Numou Maven workspace: the root POM references the shared framework parent at `../core/framework/pom.xml`. Build it from the matching Numou workspace checkout, using the workspace's Maven wrapper/toolchain and dependency management.

At minimum, verify the affected module and its downstream dependents, run unit tests, and run PostgreSQL integration tests against a real PostgreSQL instance. An in-memory test is not evidence of transaction, locking, migration, or tenant-isolation correctness.

## Current maturity

The repository contains domain, SPI, application, in-memory and PostgreSQL adapter code, migrations, PostgreSQL integration tests, and an optional Quarkus/Kafka outbox runtime. Presence of these components alone does **not** certify a production deployment. Production readiness still requires the full workspace build, CI evidence for the current commit, database-backed concurrency/rollback tests, and a host composition that uses one transaction-bound connection for reservation, ledger, idempotency, and outbox writes.

## Engineering guidance

Start with [`AGENTS.md`](AGENTS.md). Keep it as the concise policy index; detailed architecture belongs in `docs/`.
