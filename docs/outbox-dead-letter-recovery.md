# Reservation outbox dead-letter recovery

## M16 boundary

Reservation owns the outbox lifecycle and the persistence transition from `DEAD`
to `PENDING`. The host application supplies an authorization decision; the
Reservation capability must not infer authorization from possession of an event ID.

The operator workflow is deliberately separate from the publisher/relay:

1. Authorize the actor for the tenant-scoped inspection or recovery action.
2. Read only dead-letter metadata for that tenant. Payload disclosure is a separate,
   more restrictive concern and is not part of the initial inspection contract.
3. Requeue only an event whose current status is `DEAD`.
4. Preserve the original `event_id`; consumers continue to deduplicate on it.
5. Reject `PUBLISHED`, `PENDING`, and `PROCESSING` events.
6. Commit the status transition and its audit record in one PostgreSQL transaction.

## Durable audit schema

Migration `V2__reservation_outbox_recovery_audit.sql` adds
`reservation_outbox_recovery_audit`. It records tenant, original event ID, actor,
operator reason, prior/new states, previous delivery-attempt count, request ID,
and database timestamp. The unique key
`(tenant_id, event_id, request_id)` provides a durable idempotency boundary for
operator commands.

Migration `V3__reservation_outbox_recovery_audit_integrity.sql` strengthens the
schema contract: the audit row's `(tenant_id, event_id)` pair must reference the
same tenant-owned outbox row, and PostgreSQL rejects updates and deletes to the
audit table. This makes the documented append-only and tenant-association rules
database-enforced rather than conventions left to application code.

The audit row does not duplicate the event payload or create a new event identity.
A successful requeue resets the delivery attempt counter so the configured relay
retry budget can be applied again; the previous count remains in the audit row.

## PostgreSQL adapter

`PgReservationOutboxRecovery` implements the persistence operation without
introducing HTTP, authorization, or broker dependencies. Its `requeue` method:

- Requires tenant ID, event ID, request ID, actor ID, and a nonblank reason.
- Locks the event using both tenant ID and event ID.
- Returns `NOT_FOUND` for an event outside the tenant boundary.
- Returns `ALREADY_REQUEUED` for a repeated request ID without resetting current
  delivery progress or writing a second audit row.
- Returns `NOT_DEAD` for events that are not currently dead-lettered.
- Transitions `DEAD` to `PENDING`, resets attempts and lease/error state, and
  inserts the audit row on the same transaction-bound connection.
- Preserves the original event ID and never copies or modifies the payload.

The event row lock serializes competing recovery requests. The status update and
audit insert commit or roll back together. Authorization must be performed by the
host before calling this adapter; the adapter does not treat an event identifier
as proof of permission.

## Security and operational requirements

- Authorization must be checked before listing or returning event metadata.
- Do not expose payloads or raw SQL errors in the initial operator API.
- Inspection is paginated and ordered deterministically by occurrence time and
  event ID.
- Recovery is an explicit operator action; there is no automatic replay endpoint.
- Audit records are append-only evidence and must not be updated or deleted by
  application code; the V3 database trigger enforces this for ordinary SQL roles.

## Verification

`PgReservationOutboxRecoveryIntegrationTest` exercises:

- Successful dead-letter requeue and persisted audit metadata.
- Same-request idempotency without resetting later delivery progress.
- Cross-tenant attempts returning `NOT_FOUND` without changing the owner event.
- Rejection of a published event.
- Database rejection of audit-row mutation.

The PostgreSQL suite remains opt-in through the `pg-integration` Maven profile.
Further gates remain: concurrent recovery requests, relay/recovery race coverage,
audit-insert rollback injection, authorization mapping in the host, and execution
of the full migration chain in CI against PostgreSQL.
