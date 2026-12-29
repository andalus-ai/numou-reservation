package tech.kayys.numou.reservation.adapter.postgres;

import io.quarkus.test.junit.QuarkusTest;
import io.vertx.mutiny.pgclient.PgPool;
import io.vertx.mutiny.sqlclient.Tuple;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Opt-in PostgreSQL contract tests for tenant-scoped dead-letter recovery. */
@QuarkusTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PgReservationOutboxRecoveryIntegrationTest {
    @Inject
    PgPool pool;

    private PgReservationOutboxRecovery recovery;

    @BeforeAll
    void applyProductionMigrations() throws Exception {
        for (String migration : List.of(
                "V1__reservation_transactional_persistence.sql",
                "V2__reservation_outbox_recovery_audit.sql")) {
            applyMigration(migration);
        }
        if (!migrationConstraintExists("uq_reservation_outbox_event_tenant_event")) {
            applyMigration("V3__reservation_outbox_recovery_audit_integrity.sql");
        }
        if (!migrationTriggerExists("trg_reservation_outbox_recovery_audit_append_only")) {
            throw new IllegalStateException("V3 recovery audit integrity trigger is missing");
        }
        recovery = new PgReservationOutboxRecovery(pool);
    }

    private void applyMigration(String migration) throws Exception {
        try (InputStream input = getClass().getResourceAsStream("/db/migration/" + migration)) {
            if (input == null) throw new IllegalStateException("Migration not found: " + migration);
            executeStatements(new String(input.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    private boolean migrationConstraintExists(String name) {
        return pool.preparedQuery("SELECT count(*) AS total FROM pg_constraint WHERE conname = $1")
                .execute(Tuple.of(name)).await().indefinitely().iterator().next().getLong("total") > 0;
    }

    private boolean migrationTriggerExists(String name) {
        return pool.preparedQuery("SELECT count(*) AS total FROM pg_trigger WHERE tgname = $1 AND NOT tgisinternal")
                .execute(Tuple.of(name)).await().indefinitely().iterator().next().getLong("total") > 0;
    }

    @Test
    void requeuesDeadEventAndPersistsAuditAtomically() {
        UUID tenantId = UUID.randomUUID();
        UUID eventId = insertEvent(tenantId, "DEAD", 4);
        UUID requestId = UUID.randomUUID();

        var result = recovery.requeue(tenantId, eventId, requestId, "operator-17",
                "Broker credentials rotated; retry after repair").await().indefinitely();

        assertEquals(PgReservationOutboxRecovery.Status.REQUEUED, result.status());
        assertNotNull(result.auditedAt());
        assertEquals(4, result.previousAttempts());
        assertEquals(1L, countAudit(tenantId, eventId));
        assertEquals(1L, countEventState(tenantId, eventId, "PENDING", 0));
        assertEquals(0L, countLeaseFields(tenantId, eventId));
        assertEquals(1L, pool.preparedQuery("""
                SELECT count(*) AS total FROM reservation_outbox_recovery_audit
                 WHERE tenant_id = $1 AND event_id = $2 AND request_id = $3
                   AND actor_id = 'operator-17' AND previous_attempts = 4
                """).execute(Tuple.of(tenantId, eventId, requestId)).await().indefinitely()
                .iterator().next().getLong("total"));
    }

    @Test
    void repeatingSameRequestDoesNotResetProgressOrDuplicateAudit() {
        UUID tenantId = UUID.randomUUID();
        UUID eventId = insertEvent(tenantId, "DEAD", 3);
        UUID requestId = UUID.randomUUID();

        var first = recovery.requeue(tenantId, eventId, requestId, "operator-18", "recovered")
                .await().indefinitely();
        pool.preparedQuery("""
                UPDATE reservation_outbox_event SET attempts = 2
                 WHERE tenant_id = $1 AND event_id = $2
                """).execute(Tuple.of(tenantId, eventId)).await().indefinitely();

        var replay = recovery.requeue(tenantId, eventId, requestId, "operator-18", "recovered")
                .await().indefinitely();

        assertEquals(PgReservationOutboxRecovery.Status.REQUEUED, first.status());
        assertEquals(PgReservationOutboxRecovery.Status.ALREADY_REQUEUED, replay.status());
        assertNotNull(replay.auditedAt());
        assertEquals(1L, countAudit(tenantId, eventId));
        assertEquals(1L, countEventState(tenantId, eventId, "PENDING", 2));
    }

    @Test
    void anotherTenantCannotRecoverOrDiscoverEvent() {
        UUID ownerTenant = UUID.randomUUID();
        UUID otherTenant = UUID.randomUUID();
        UUID eventId = insertEvent(ownerTenant, "DEAD", 5);

        var result = recovery.requeue(otherTenant, eventId, UUID.randomUUID(),
                "operator-19", "attempted cross-tenant recovery").await().indefinitely();

        assertEquals(PgReservationOutboxRecovery.Status.NOT_FOUND, result.status());
        assertEquals(1L, countEventState(ownerTenant, eventId, "DEAD", 5));
        assertEquals(0L, countAudit(ownerTenant, eventId));
    }

    @Test
    void publishedEventCannotBeRequeued() {
        UUID tenantId = UUID.randomUUID();
        UUID eventId = insertEvent(tenantId, "PUBLISHED", 2);

        var result = recovery.requeue(tenantId, eventId, UUID.randomUUID(),
                "operator-20", "cannot replay published event").await().indefinitely();

        assertEquals(PgReservationOutboxRecovery.Status.NOT_DEAD, result.status());
        assertEquals("PUBLISHED", result.currentEventStatus());
        assertEquals(0L, countAudit(tenantId, eventId));
    }

    @Test
    void databaseRejectsAuditMutation() {
        UUID tenantId = UUID.randomUUID();
        UUID eventId = insertEvent(tenantId, "DEAD", 1);
        recovery.requeue(tenantId, eventId, UUID.randomUUID(), "operator-21", "audit immutability")
                .await().indefinitely();

        assertThrows(RuntimeException.class, () -> pool.preparedQuery("""
                UPDATE reservation_outbox_recovery_audit
                   SET reason = 'rewritten'
                 WHERE tenant_id = $1 AND event_id = $2
                """).execute(Tuple.of(tenantId, eventId)).await().indefinitely());
    }

    private UUID insertEvent(UUID tenantId, String status, int attempts) {
        UUID eventId = UUID.randomUUID();
        pool.preparedQuery("""
                INSERT INTO reservation_outbox_event
                    (event_id, tenant_id, aggregate_type, aggregate_id, event_type, payload,
                     occurred_at, available_at, status, attempts)
                VALUES ($1, $2, 'Reservation', $3, 'reservation.test', '{}'::jsonb,
                        clock_timestamp(), clock_timestamp(), $4, $5)
                """).execute(Tuple.of(eventId, tenantId, UUID.randomUUID(), status, attempts))
                .await().indefinitely();
        return eventId;
    }

    private long countAudit(UUID tenantId, UUID eventId) {
        return pool.preparedQuery("""
                SELECT count(*) AS total FROM reservation_outbox_recovery_audit
                 WHERE tenant_id = $1 AND event_id = $2
                """).execute(Tuple.of(tenantId, eventId)).await().indefinitely()
                .iterator().next().getLong("total");
    }

    private long countEventState(UUID tenantId, UUID eventId, String status, int attempts) {
        return pool.preparedQuery("""
                SELECT count(*) AS total FROM reservation_outbox_event
                 WHERE tenant_id = $1 AND event_id = $2 AND status = $3 AND attempts = $4
                """).execute(Tuple.of(tenantId, eventId, status, attempts)).await().indefinitely()
                .iterator().next().getLong("total");
    }

    private long countLeaseFields(UUID tenantId, UUID eventId) {
        return pool.preparedQuery("""
                SELECT count(*) AS total FROM reservation_outbox_event
                 WHERE tenant_id = $1 AND event_id = $2
                   AND (lease_owner IS NOT NULL OR lease_until IS NOT NULL OR last_error IS NOT NULL)
                """).execute(Tuple.of(tenantId, eventId)).await().indefinitely()
                .iterator().next().getLong("total");
    }

    /** Splits SQL only on semicolons outside PostgreSQL dollar-quoted function bodies. */
    private void executeStatements(String sql) {
        StringBuilder statement = new StringBuilder();
        boolean dollarQuoted = false;
        for (int i = 0; i < sql.length(); i++) {
            if (sql.startsWith("$$", i)) {
                dollarQuoted = !dollarQuoted;
                statement.append("$$");
                i++;
            } else if (sql.charAt(i) == ';' && !dollarQuoted) {
                if (!statement.toString().isBlank()) {
                    pool.query(statement.toString()).execute().await().indefinitely();
                }
                statement.setLength(0);
            } else {
                statement.append(sql.charAt(i));
            }
        }
        if (!statement.toString().isBlank()) {
            pool.query(statement.toString()).execute().await().indefinitely();
        }
    }
}
