# ADR: Generic resource-booking application contract

- Status: Accepted; generic value objects and snapshot envelope v1 implemented, generic aggregate/application integration pending
- Date: 2026-12-28
- Scope: Reservation public application contract and domain compatibility
- Consumers: Rent and future appointment, mobility, equipment, venue, and other resource-booking capabilities

## Context

Reservation already owns the authoritative reservation identity, lifecycle, allocation ledger, resource assignment, tenant-scoped idempotency, and transactional outbox. Its resource model is intentionally generic: a `BookableResource` has an identifier, capacity bounds, combinability, and capability tags. `ReservationService.bookWithConstraints` already accepts a caller-defined duration and required resource tags and supports an idempotency key.

The public contract and aggregate are not yet fully generic:

- `ReservationService.CreateCommand` requires `venueId`, guest name/phone/email, party size, restaurant-oriented source, notes, and dietary requirements.
- `Reservation` requires `CustomerContact` and `PartySize`; the contact requires a name and phone or email.
- `ReservationView` exposes customer contact and party size as mandatory fields.
- `ReservationConfirmed` contains event ID, occurrence time, reservation ID, facility ID, and start time. It does not contain an external consumer correlation reference or hold ID.
- Tenant identity is carried by the outbox envelope/record, not by the domain event itself.

Consequently, Rent cannot safely invoke the current command without fabricating hospitality data, and cannot correlate a confirmation to its accepted quote/hold using the current event alone.

## Decision

Evolve Reservation additively around a generic resource-booking contract. Reservation remains the sole owner of allocation and booking lifecycle. Consumer domains retain ownership of resource master data, eligibility, pricing, and their own workflows.

### Generic booking request

The new application contract must express only scheduling/allocation facts:

- trusted tenant context (resolved by the application boundary, not trusted from a body field);
- facility/scheduling-scope reference;
- requested start instant and positive service duration;
- generic capacity demand (not a guest-count concept);
- required resource capability tags;
- optional opaque requester reference (not a required customer profile/contact);
- optional opaque consumer correlation reference, including reference type and value;
- idempotency key;
- optional consumer metadata only where a documented, bounded, versioned extension contract requires it.

The request must not accept arbitrary unbounded JSON as a substitute for a domain model. Consumer correlation data is opaque to Reservation: validate size/format, persist it as part of the reservation snapshot, and expose it in the relevant view/event so consumers can correlate without Reservation understanding their domain.

A booking with no requester contact is valid. Identity/contact collection belongs to the consumer and Identity capabilities, not Reservation's allocation engine.

### Generic allocation demand

Introduce a neutral capacity-demand value object with a positive quantity and explicit semantics. Resource capacity matching must remain deterministic and must not assume that every demand is a count of human guests.

Keep the existing `PartySize` API as a deprecated compatibility facade during migration. Existing hospitality methods and adapters must preserve their behavior. Do not silently reinterpret old party-size values.

### Event correlation

Add a versioned confirmation event contract that includes:

- stable event ID and occurrence time;
- tenant identity in the published envelope (not duplicated inconsistently in domain payload);
- reservation ID and facility ID;
- confirmed booking window (start and end/duration);
- opaque consumer correlation reference, when supplied;
- event schema version.

The event must not include personal contact data. The current `reservation.confirmed` payload remains readable by existing consumers; introduce a new version/type or an explicit schema-versioned envelope rather than changing its serialized shape in place.

A consumer correlation reference is not an allocation token. If a workflow needs a temporary hold, implement an explicit hold lifecycle with expiry, confirmation, release, and idempotency semantics. Do not represent an ordinary confirmed reservation as a hold.

### Persistence and compatibility

- Add explicit snapshot schema versioning before changing the serialized aggregate shape.
- Preserve old snapshots through a tested migration/restore compatibility path.
- Use expand/migrate/contract migrations; never rewrite an applied migration.
- Keep tenant predicates and tenant-consistent foreign keys on all new persistence paths.
- Preserve existing idempotency fingerprint semantics for existing APIs. The generic API must canonicalize every allocation-affecting field and the consumer correlation reference; same key with a different fingerprint is a conflict.
- Persist outbox intent in the same transaction as reservation and ledger changes.

## Implementation sequence

1. Introduce generic value objects and request/view contracts without changing legacy behavior.
2. Add generic requester/correlation references to the aggregate and version the persisted snapshot.
3. Add a generic application use case using the existing transaction runner, authoritative ledger, resource directory, and idempotency repository.
4. Add a versioned confirmation event and tenant-aware outbox envelope mapping.
5. Add PostgreSQL migration and compatibility tests for old snapshots, tenant isolation, idempotency replay/conflict, and outbox atomicity.
6. Add explicit hold lifecycle only as a separate, justified capability; do not conflate it with normal booking.
7. Migrate consumers incrementally; retain the legacy hospitality command until actual consumers have moved.

## Required invariants

- Reservation remains the only allocation ledger and booking authority.
- Consumer services never write Reservation tables or share its database transaction.
- A generic booking never requires fabricated customer name, phone, email, or guest count.
- A successful response is not returned until reservation, allocation, idempotency result, and outbox intent commit together.
- Consumer correlation is tenant-scoped and cannot be used to read another tenant's booking.
- Confirmation delivery is at-least-once; consumers deduplicate by stable event ID and reconcile by reservation/correlation references.
- No consumer may infer a hold ID from a reservation ID.

## Consequences

The generic contract can serve Rent and other domains without embedding their concepts in Reservation. The change is intentionally staged because the aggregate snapshot and published event shape are compatibility-sensitive. Rent integration remains blocked until the generic request and correlation-capable confirmation contract are implemented and verified.


## Implementation progress

### Completed

- Added `CapacityDemand` with a positive quantity and normalized, bounded dimension identifier.
- Added optional opaque `RequesterReference`; no customer contact or identity profile is embedded.
- Added opaque `ConsumerCorrelationReference` for consumer workflow correlation. It is explicitly not a reservation ID, hold ID, or authorization token.
- Added domain unit tests for normalization, bounds, invalid values, and null handling.
- Added `VersionedReservationSnapshot` schema envelope (v1) and changed PostgreSQL writes to persist the envelope.
- PostgreSQL restore accepts both the new envelope and pre-envelope legacy JSONB snapshots; existing legacy `Reservation.Snapshot` shape and migrations remain unchanged.
- Added unit coverage for envelope version/payload validation.

### Deliberately not yet wired

The generic value objects are still not fields on `Reservation` and the current allocator still consumes the legacy `PartySize` model. The new envelope establishes schema versioning but currently carries the unchanged legacy payload only; it does not yet represent generic reservations.

The next step is to extend the envelope with an additive v2 payload and implement a distinct generic aggregate state/factory without fabricating a `CustomerContact`. Legacy accessors and snapshot restore must remain safe for existing consumers. Only after those changes and round-trip tests should the generic application command and allocation path be enabled.
