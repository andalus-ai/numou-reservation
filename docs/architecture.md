# Reservation architecture and ownership

## Purpose

Reservation is a reusable Numou capability for booking time-bound use of finite resources. Its generic responsibility is to coordinate booking lifecycle, capacity allocation, availability, and waitlist demand. It is not a hospitality module and must not become the owner of tables, rooms, vehicles, clinicians, employees, or other resource master data.

A consumer translates its own concepts into Reservation's generic facility/resource/rule ports. Consumer-specific policies stay in the consumer bounded context.

## Module responsibilities and dependency direction

```text
Consumer capability / product
          |
          v
reservation-application ----> reservation-domain
          |                         ^
          v                         |
      reservation-spi --------------+
          ^
          |
reservation-adapter
          ^
          |
reservation-runtime-quarkus (optional composition)
```

- **Domain:** aggregates, value objects, invariants, and domain events.
- **SPI:** ports for repositories, resource discovery, booking rules, event persistence, and transaction execution.
- **Application:** use-case orchestration, validation at command boundaries, idempotency fingerprinting, retries, and read views.
- **Adapter:** database schema, SQL, serialization, in-memory implementations, outbox relay, and provider integrations.
- **Runtime:** optional framework lifecycle, scheduling, and broker transport.
- **Consumer:** resource directory, policy decisions, API/UX, and any cross-capability workflow.

The dependency arrow points inward: domain must not depend on SPI implementations, adapters, Quarkus, Kafka, or HTTP. The optional runtime may depend on the adapter and transport libraries; core modules must not depend on the runtime.

## Ownership rules

| Concern | Owner |
| --- | --- |
| Reservation identity, status, lifecycle and audit version | Reservation |
| Capacity allocation and facility/day availability ledger | Reservation |
| Generic waitlist entry and lifecycle | Reservation |
| Tenant-scoped reservation idempotency | Reservation |
| Resource master data and resource eligibility facts | Consumer capability |
| Consumer-specific service duration, eligibility and cancellation policy | Consumer capability, supplied through rules/commands |
| Customer identity/profile and contact preferences | Identity/customer capability |
| Payments, deposits, refunds and accounting records | Finance/payment capability; Reservation may retain a booking decision/reference only |
| Notifications and delivery preferences | Notification capability |
| Authentication and authorization | Numou security/identity and host policy |
| API composition and product UX | Consumer/API capability |

A facility is a scheduling scope, not a second copy of the consumer's venue or organization aggregate. Keep identifiers and references rather than importing consumer persistence models.

## Booking transaction invariant

For a new booking, one local database transaction must contain all authoritative writes:

1. Claim the tenant-scoped idempotency key and compare its canonical request fingerprint.
2. Create or lock the facility/day ledger row.
3. Reload the latest ledger state and re-evaluate capacity/resource compatibility.
4. Persist the reservation and resource assignment.
5. Persist the updated ledger.
6. Insert outbox records for emitted domain events.
7. Commit once.

A failure at any point rolls back all writes. The unique constraint on `(tenant_id, idempotency_key)` arbitrates simultaneous first attempts. A matching replay returns the canonical reservation without allocating again or emitting create-only events; a different fingerprint is a conflict.

The in-memory adapter is for tests/local development. It cannot establish PostgreSQL isolation, locking, or rollback behavior.

### Transaction composition

The PostgreSQL repositories are connection-bound. Construct them from the same transaction-scoped SQL connection inside the transaction runner. Do not let them escape that callback, open independent pool connections for individual writes, or publish to Kafka inside the database transaction.

Mutation commands must reload the reservation aggregate from the transaction context before applying lifecycle changes. Commands that also release or change allocations must acquire the ledger lock through that same context before mutating the ledger. A pre-transaction read may be used only to resolve immutable routing information (such as the facility needed to load policy); it is never the object that gets mutated or persisted. Revalidate that routing information against the aggregate reloaded in the transaction.

Rescheduling across two service days must acquire both facility/day ledger locks in a deterministic day order, then update the reservation and both ledgers before commit. This prevents opposite-direction reschedules from acquiring the same pair of locks in reverse order and deadlocking.

A local transaction cannot make remote resource, payment, or notification services atomic. For cross-service work, use explicit workflow/saga steps, outbox/inbox delivery, idempotent commands, and compensations where required.

## Concurrency and availability

An availability response is a snapshot, not a hold or guarantee. A booking command must make the final allocation decision while holding the authoritative facility/day ledger lock. The unique facility/day key handles first-row creation races; row locking serializes allocation only when find/allocate/save share the same transaction and connection.

Retry only known transient transaction conflicts, with a bounded policy. Do not retry validation errors, capacity failures, or idempotency fingerprint conflicts as though they were transient. Recompute from fresh persisted state after a conflict.

## Tenant and security boundary

- Obtain tenant identity from trusted request/application context, never from an untrusted body field alone.
- Scope every reservation, ledger, idempotency, waitlist, and outbox operator query by tenant.
- Composite foreign keys should preserve tenant consistency between related records.
- Do not use tenant IDs as metric labels. Keep metric cardinality bounded and avoid exposing tenant activity.
- Authorization is enforced by the host/application boundary. Possession of a reservation or event identifier is not authorization.
- Keep personal contact details out of logs, metrics, event metadata, and diagnostic errors.

## Events and outbox

The outbox is a durable delivery mechanism, not an exactly-once guarantee. The database transaction persists the event intent; the relay publishes after commit. A crash after broker acceptance but before the published marker can cause redelivery. Events therefore need stable event IDs and consumers must deduplicate idempotently.

Kafka producer idempotence does not make the PostgreSQL-to-Kafka boundary exactly once. Broker transport stays optional and configurable by the host.

## Compatibility and schema evolution

- Treat persisted aggregate snapshots and published event payloads as versioned contracts.
- Add explicit snapshot/event schema versions before evolving serialized shapes.
- Use expand/migrate/contract database changes; never rewrite an already-applied migration.
- Preserve stable event identity during outbox recovery. Recovery actions require authorization and append-only audit evidence.
- Public API and event contracts should be versioned independently from internal Java packages.

## Production readiness gates

Do not label the capability production-ready until the Numou workspace build and CI pass and PostgreSQL tests prove:

- same-key/same-fingerprint replay and different-fingerprint conflict;
- concurrent same-key creation produces one canonical reservation;
- competing bookings cannot over-allocate the same resource/window;
- rollback removes reservation, ledger mutation, idempotency claim, and outbox rows together;
- stale aggregate versions are rejected/reloaded rather than overwritten;
- tenant A cannot read, replay, lock, or mutate tenant B data;
- snapshot serialization round-trips supported domain states;
- migrations apply reproducibly from an empty database and upgrade path;
- relay retry, lease expiry, duplicate delivery, dead-letter recovery, and shutdown behavior are exercised.

The presence of an adapter or a passing in-memory unit test is not a substitute for these gates.
