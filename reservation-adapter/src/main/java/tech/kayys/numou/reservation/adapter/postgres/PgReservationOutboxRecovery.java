package tech.kayys.numou.reservation.adapter.postgres;

import io.smallrye.mutiny.Uni;
import io.vertx.mutiny.pgclient.PgPool;
import io.vertx.mutiny.sqlclient.Row;
import io.vertx.mutiny.sqlclient.SqlConnection;
import io.vertx.mutiny.sqlclient.Tuple;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Tenant-scoped PostgreSQL operation for explicitly requeueing dead-letter outbox events.
 *
 * <p>Authorization is intentionally the caller's responsibility. This adapter requires
 * tenant, actor, request ID, and reason, and commits the event transition and immutable
 * audit evidence in one database transaction.</p>
 */
public final class PgReservationOutboxRecovery {
    private static final String LOCK_EVENT_SQL = """
            SELECT status, attempts
              FROM reservation_outbox_event
             WHERE tenant_id = $1 AND event_id = $2
             FOR UPDATE
            """;

    private static final String FIND_REQUEST_SQL = """
            SELECT previous_attempts, created_at
              FROM reservation_outbox_recovery_audit
             WHERE tenant_id = $1 AND event_id = $2 AND request_id = $3
            """;

    private static final String REQUEUE_SQL = """
            UPDATE reservation_outbox_event
               SET status = 'PENDING',
                   attempts = 0,
                   available_at = clock_timestamp(),
                   lease_owner = NULL,
                   lease_until = NULL,
                   last_error = NULL,
                   published_at = NULL
             WHERE tenant_id = $1 AND event_id = $2 AND status = 'DEAD'
            """;

    private static final String INSERT_AUDIT_SQL = """
            INSERT INTO reservation_outbox_recovery_audit
                (audit_id, tenant_id, event_id, request_id, actor_id, action, reason,
                 previous_status, new_status, previous_attempts)
            VALUES ($1, $2, $3, $4, $5, 'REQUEUE', $6, 'DEAD', 'PENDING', $7)
            RETURNING created_at
            """;

    private final PgPool pool;

    public PgReservationOutboxRecovery(PgPool pool) {
        this.pool = Objects.requireNonNull(pool, "pool");
    }

    /**
     * Requeues a DEAD event for one tenant. Repeating the same request ID returns
     * ALREADY_REQUEUED without resetting attempts or creating another audit row.
     */
    public Uni<RecoveryResult> requeue(UUID tenantId, UUID eventId, UUID requestId,
                                       String actorId, String reason) {
        require(tenantId, "tenantId");
        require(eventId, "eventId");
        require(requestId, "requestId");
        String actor = requiredText(actorId, 200, "actorId");
        String rationale = requiredText(reason, 2000, "reason");

        return pool.withTransaction(connection ->
                connection.preparedQuery(LOCK_EVENT_SQL).execute(Tuple.of(tenantId, eventId))
                        .chain(eventRows -> {
                            if (eventRows.rowCount() == 0) {
                                return Uni.createFrom().item(RecoveryResult.notFound());
                            }
                            Row event = eventRows.iterator().next();
                            return existingRequest(connection, tenantId, eventId, requestId)
                                    .chain(existing -> {
                                        if (existing != null) {
                                            return Uni.createFrom().item(RecoveryResult.alreadyRequeued(
                                                    existing.previousAttempts(), existing.createdAt()));
                                        }
                                        String status = event.getString("status");
                                        if (!"DEAD".equals(status)) {
                                            return Uni.createFrom().item(RecoveryResult.notDead(status));
                                        }
                                        int previousAttempts = event.getInteger("attempts");
                                        return connection.preparedQuery(REQUEUE_SQL)
                                                .execute(Tuple.of(tenantId, eventId))
                                                .chain(updated -> {
                                                    if (updated.rowCount() != 1) {
                                                        return Uni.createFrom().item(RecoveryResult.notDead(status));
                                                    }
                                                    return connection.preparedQuery(INSERT_AUDIT_SQL)
                                                            .execute(Tuple.of(UUID.randomUUID(), tenantId, eventId,
                                                                    requestId, actor, rationale, previousAttempts))
                                                            .map(inserted -> RecoveryResult.requeued(previousAttempts,\n                                                                    inserted.iterator().next()\n                                                                            .getOffsetDateTime(\"created_at\").toInstant()));
                                                });
                                    });
                        })
        );
    }

    private Uni<ExistingRequest> existingRequest(SqlConnection connection, UUID tenantId,
                                                  UUID eventId, UUID requestId) {
        return connection.preparedQuery(FIND_REQUEST_SQL)
                .execute(Tuple.of(tenantId, eventId, requestId))
                .map(rows -> {
                    if (rows.rowCount() == 0) return null;
                    Row row = rows.iterator().next();
                    return new ExistingRequest(row.getInteger("previous_attempts"),
                            row.getOffsetDateTime("created_at").toInstant());
                });
    }

    private static void require(UUID value, String name) {
        Objects.requireNonNull(value, name);
    }

    private static String requiredText(String value, int maxLength, String name) {
        Objects.requireNonNull(value, name);
        String normalized = value.trim();
        if (normalized.isEmpty()) throw new IllegalArgumentException(name + " must not be blank");
        if (normalized.length() > maxLength) {
            throw new IllegalArgumentException(name + " must be at most " + maxLength + " characters");
        }
        return normalized;
    }

    private record ExistingRequest(int previousAttempts, Instant createdAt) { }

    public enum Status {
        REQUEUED,
        ALREADY_REQUEUED,
        NOT_FOUND,
        NOT_DEAD
    }

    public record RecoveryResult(Status status, int previousAttempts, Instant auditedAt,
                                 String currentEventStatus) {
        private static RecoveryResult requeued(int attempts, Instant auditedAt) {
            return new RecoveryResult(Status.REQUEUED, attempts, auditedAt, "PENDING");
        }

        private static RecoveryResult alreadyRequeued(int attempts, Instant auditedAt) {
            return new RecoveryResult(Status.ALREADY_REQUEUED, attempts, auditedAt, "PENDING");
        }

        private static RecoveryResult notFound() {
            return new RecoveryResult(Status.NOT_FOUND, 0, null, null);
        }

        private static RecoveryResult notDead(String status) {
            return new RecoveryResult(Status.NOT_DEAD, 0, null, status);
        }
    }
}
