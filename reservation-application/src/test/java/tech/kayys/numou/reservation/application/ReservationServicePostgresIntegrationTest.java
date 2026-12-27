package tech.kayys.numou.reservation.application;

import io.quarkus.test.junit.QuarkusTest;
import io.smallrye.mutiny.Uni;
import io.vertx.mutiny.pgclient.PgPool;
import io.vertx.mutiny.sqlclient.Tuple;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tech.kayys.numou.foundation.application.transaction.UnitOfWork;
import tech.kayys.numou.foundation.domain.time.DomainClock;
import tech.kayys.numou.foundation.domain.valueobject.Money;
import tech.kayys.numou.reservation.adapter.memory.InMemoryReservationRepositories;
import tech.kayys.numou.reservation.adapter.postgres.PgReservationOutboxEventSink;
import tech.kayys.numou.reservation.adapter.postgres.PgReservationTransactionRunner;
import tech.kayys.numou.reservation.domain.*;
import tech.kayys.numou.reservation.spi.BookingRulesPort;
import tech.kayys.numou.reservation.spi.DomainEventSink;
import tech.kayys.numou.reservation.spi.LedgerRepository;
import tech.kayys.numou.reservation.spi.ReservationRepository;
import tech.kayys.numou.reservation.spi.ResourceDirectoryPort;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.function.Supplier;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Opt-in application-level contract test. Unlike the adapter tests, this drives the real
 * ReservationService booking path with PostgreSQL transaction-scoped repositories and outbox.
 */
@QuarkusTest
class ReservationServicePostgresIntegrationTest {
    @Inject
    PgPool pool;

    @BeforeEach
    void applyProductionMigration() throws Exception {
        try (InputStream input = getClass().getResourceAsStream(
                "/db/migration/V1__reservation_transactional_persistence.sql")) {
            if (input == null) throw new IllegalStateException("Reservation production migration not found");
            String migration = new String(input.readAllBytes(), StandardCharsets.UTF_8);
            for (String statement : migration.split(";")) {
                if (!statement.isBlank()) pool.query(statement).execute().await().indefinitely();
            }
        }
    }

    @Test
    void serviceCreateAndIdempotentReplayPersistOneReservationAllocationAndOutboxEvent() {
        UUID tenantId = UUID.randomUUID();
        UUID facilityId = UUID.randomUUID();
        Instant now = Instant.parse("2026-10-28T04:00:00Z");
        Instant startsAt = LocalDateTime.of(2026, 10, 30, 14, 0)
                .atZone(ZoneId.of("Asia/Jakarta")).toInstant();
        BookableResource resource = new BookableResource(
                ResourceId.generate(), "Integration resource", 1, 2, Set.of(), Set.of());

        BookingRules rules = new BookingRules(
                ZoneId.of("Asia/Jakarta"), 1, 10, 30,
                Duration.ofMinutes(30), Duration.ofMinutes(60), Duration.ofMinutes(15),
                Map.of(2, Duration.ofMinutes(60)),
                30, Money.of(100_000, "IDR"),
                Duration.ofHours(24), Money.of(50_000, "IDR"),
                Duration.ofMinutes(15), Duration.ofMinutes(15),
                Map.of(DayOfWeek.FRIDAY, List.of(
                        new OperatingWindow("Day", LocalTime.of(8, 0), LocalTime.of(22, 0),
                                LocalTime.of(20, 0)))));
        BookingRulesPort rulesPort = (tenant, facility) -> Uni.createFrom().item(rules);
        ResourceDirectoryPort directory = (tenant, facility) -> Uni.createFrom().item(List.of(resource));
        DomainClock clock = () -> now;
        UnitOfWork legacyUnitOfWork = new UnitOfWork() {
            @Override
            public <R> Uni<R> execute(Supplier<Uni<R>> work) {
                return work.get();
            }
        };
        DomainEventSink legacyEvents = (tenant, events) -> Uni.createFrom().voidItem();
        PgReservationTransactionRunner runner = new PgReservationTransactionRunner(
                pool, connection -> new PgReservationOutboxEventSink(connection));
        ReservationRepository legacyReservations = new InMemoryReservationRepositories.Reservations();
        LedgerRepository legacyLedgers = new InMemoryReservationRepositories.Ledgers();
        ReservationService service = new ReservationService(
                legacyReservations, legacyLedgers, directory, rulesPort,
                legacyUnitOfWork, legacyEvents, clock, runner);

        CustomerContact customer = new CustomerContact(
                "PostgreSQL Integration Guest", "+6281112233", "reservation-integration@example.com");
        String key = "service-integration-" + UUID.randomUUID();

        ReservationView created = service.bookWithConstraints(
                tenantId, facilityId, customer, 2, startsAt, Duration.ofMinutes(60),
                Set.of(), BookingSource.WEB, "integration transaction", Set.of(), key)
                .await().indefinitely();
        long outboxAfterCreate = countOutbox(tenantId);

        ReservationView replay = service.bookWithConstraints(
                tenantId, facilityId, customer, 2, startsAt, Duration.ofMinutes(60),
                Set.of(), BookingSource.WEB, "integration transaction", Set.of(), key)
                .await().indefinitely();

        assertEquals(created.id(), replay.id(), "replay returns the canonical reservation");
        assertEquals(1L, count("reservation_record", tenantId));
        assertEquals(1L, countIdempotency(tenantId, key));
        assertEquals(1L, countLedgerAllocations(tenantId, facilityId,
                startsAt.atZone(rules.zone()).toLocalDate()));
        assertEquals(outboxAfterCreate, countOutbox(tenantId),
                "idempotent replay must not write duplicate outbox events");
        assertEquals(2L, outboxAfterCreate, "confirmed booking persists requested and confirmed domain events");
    }

    @Test
    void concurrentCancellationTransitionsReservationAndReleasesAllocationOnlyOnce() {
        UUID tenantId = UUID.randomUUID();
        UUID facilityId = UUID.randomUUID();
        Instant now = Instant.parse("2026-10-28T04:00:00Z");
        Instant startsAt = LocalDateTime.of(2026, 10, 30, 14, 0)
                .atZone(ZoneId.of("Asia/Jakarta")).toInstant();
        BookableResource resource = new BookableResource(
                ResourceId.generate(), "Concurrent cancellation resource", 1, 2, Set.of(), Set.of());
        BookingRules rules = new BookingRules(
                ZoneId.of("Asia/Jakarta"), 1, 10, 30,
                Duration.ofMinutes(30), Duration.ofMinutes(60), Duration.ofMinutes(15),
                Map.of(2, Duration.ofMinutes(60)),
                30, Money.of(100_000, "IDR"),
                Duration.ofHours(24), Money.of(50_000, "IDR"),
                Duration.ofMinutes(15), Duration.ofMinutes(15),
                Map.of(DayOfWeek.FRIDAY, List.of(
                        new OperatingWindow("Day", LocalTime.of(8, 0), LocalTime.of(22, 0),
                                LocalTime.of(20, 0)))));
        BookingRulesPort rulesPort = (tenant, facility) -> Uni.createFrom().item(rules);
        ResourceDirectoryPort directory = (tenant, facility) -> Uni.createFrom().item(List.of(resource));
        DomainClock clock = () -> now;
        UnitOfWork legacyUnitOfWork = new UnitOfWork() {
            @Override
            public <R> Uni<R> execute(Supplier<Uni<R>> work) {
                return work.get();
            }
        };
        DomainEventSink legacyEvents = (tenant, events) -> Uni.createFrom().voidItem();
        PgReservationTransactionRunner runner = new PgReservationTransactionRunner(
                pool, connection -> new PgReservationOutboxEventSink(connection));
        ReservationService service = new ReservationService(
                new InMemoryReservationRepositories.Reservations(),
                new InMemoryReservationRepositories.Ledgers(),
                directory, rulesPort, legacyUnitOfWork, legacyEvents, clock, runner);

        ReservationView created = service.bookWithConstraints(
                tenantId, facilityId,
                new CustomerContact("Concurrent Guest", "+6281112233", "concurrent@example.com"),
                2, startsAt, Duration.ofMinutes(60), Set.of(), BookingSource.WEB,
                "concurrent cancellation", Set.of(), null).await().indefinitely();

        Uni<Boolean> first = service.cancel(tenantId, created.id(), "guest request", false)
                .map(outcome -> true)
                .onFailure().recoverWithItem(false);
        Uni<Boolean> second = service.cancel(tenantId, created.id(), "guest request", false)
                .map(outcome -> true)
                .onFailure().recoverWithItem(false);
        var results = Uni.combine().all().unis(first, second).asTuple().await().indefinitely();

        assertEquals(1, (results.getItem1() ? 1 : 0) + (results.getItem2() ? 1 : 0),
                "exactly one concurrent cancellation should perform the state transition");
        assertEquals(1L, countReservationStatus(tenantId, created.id(), "CANCELLED"));
        assertEquals(0L, countLedgerAllocations(tenantId, facilityId,
                startsAt.atZone(rules.zone()).toLocalDate()));
    }

    @Test
    void oppositeDirectionCrossDayReschedulesAcquireLedgersInStableOrder() {
        UUID tenantId = UUID.randomUUID();
        UUID facilityId = UUID.randomUUID();
        Instant now = Instant.parse("2026-10-28T04:00:00Z");
        ZoneId zone = ZoneId.of("Asia/Jakarta");
        Instant fridayFourteen = LocalDateTime.of(2026, 10, 30, 14, 0).atZone(zone).toInstant();
        Instant fridaySixteen = LocalDateTime.of(2026, 10, 30, 16, 0).atZone(zone).toInstant();
        Instant saturdayFourteen = LocalDateTime.of(2026, 10, 31, 14, 0).atZone(zone).toInstant();
        Instant saturdaySixteen = LocalDateTime.of(2026, 10, 31, 16, 0).atZone(zone).toInstant();
        LocalDate friday = fridayFourteen.atZone(zone).toLocalDate();
        LocalDate saturday = saturdayFourteen.atZone(zone).toLocalDate();
        BookableResource resource = new BookableResource(
                ResourceId.generate(), "Cross-day reschedule resource", 1, 2, Set.of(), Set.of());
        OperatingWindow serviceWindow = new OperatingWindow(
                "Day", LocalTime.of(8, 0), LocalTime.of(22, 0), LocalTime.of(20, 0));
        BookingRules rules = new BookingRules(
                zone, 1, 10, 30,
                Duration.ofMinutes(30), Duration.ofMinutes(60), Duration.ofMinutes(15),
                Map.of(2, Duration.ofMinutes(60)),
                30, Money.of(100_000, "IDR"),
                Duration.ofHours(24), Money.of(50_000, "IDR"),
                Duration.ofMinutes(15), Duration.ofMinutes(15),
                Map.of(DayOfWeek.FRIDAY, List.of(serviceWindow),
                        DayOfWeek.SATURDAY, List.of(serviceWindow)));
        BookingRulesPort rulesPort = (tenant, facility) -> Uni.createFrom().item(rules);
        ResourceDirectoryPort directory = (tenant, facility) -> Uni.createFrom().item(List.of(resource));
        DomainClock clock = () -> now;
        UnitOfWork legacyUnitOfWork = new UnitOfWork() {
            @Override
            public <R> Uni<R> execute(Supplier<Uni<R>> work) {
                return work.get();
            }
        };
        DomainEventSink legacyEvents = (tenant, events) -> Uni.createFrom().voidItem();
        PgReservationTransactionRunner runner = new PgReservationTransactionRunner(
                pool, connection -> new PgReservationOutboxEventSink(connection));
        ReservationService service = new ReservationService(
                new InMemoryReservationRepositories.Reservations(),
                new InMemoryReservationRepositories.Ledgers(),
                directory, rulesPort, legacyUnitOfWork, legacyEvents, clock, runner);

        ReservationView fridayReservation = service.bookWithConstraints(
                tenantId, facilityId,
                new CustomerContact("Friday Guest", "+6281112233", "friday@example.com"),
                2, fridayFourteen, Duration.ofMinutes(60), Set.of(), BookingSource.WEB,
                "cross-day lock ordering", Set.of()).await().indefinitely();
        ReservationView saturdayReservation = service.bookWithConstraints(
                tenantId, facilityId,
                new CustomerContact("Saturday Guest", "+6281112244", "saturday@example.com"),
                2, saturdaySixteen, Duration.ofMinutes(60), Set.of(), BookingSource.WEB,
                "cross-day lock ordering", Set.of()).await().indefinitely();

        // Both transactions need Friday and Saturday. Starting in opposite directions
        // exercises the deterministic chronological lock order in rescheduleWithinTransaction.
        Uni<Void> fridayToSaturday = service.reschedule(tenantId, fridayReservation.id(), saturdayFourteen, 2);
        Uni<Void> saturdayToFriday = service.reschedule(tenantId, saturdayReservation.id(), fridaySixteen, 2);
        Uni.combine().all().unis(fridayToSaturday, saturdayToFriday).discardItems()
                .await().indefinitely();

        assertEquals(0L, countLedgerReservationAllocation(tenantId, facilityId, friday, fridayReservation.id()),
                "the Friday reservation must be removed from its original ledger");
        assertEquals(1L, countLedgerReservationAllocation(tenantId, facilityId, saturday, fridayReservation.id()),
                "the Friday reservation must be allocated on Saturday");
        assertEquals(0L, countLedgerReservationAllocation(tenantId, facilityId, saturday, saturdayReservation.id()),
                "the Saturday reservation must be removed from its original ledger");
        assertEquals(1L, countLedgerReservationAllocation(tenantId, facilityId, friday, saturdayReservation.id()),
                "the Saturday reservation must be allocated on Friday");
        assertEquals(1L, countLedgerAllocations(tenantId, facilityId, friday));
        assertEquals(1L, countLedgerAllocations(tenantId, facilityId, saturday));
    }

    @Test
    void anotherTenantCannotCancelCompleteOrRescheduleReservationThroughService() {
        UUID ownerTenantId = UUID.randomUUID();
        UUID otherTenantId = UUID.randomUUID();
        UUID facilityId = UUID.randomUUID();
        Instant now = Instant.parse("2026-10-28T04:00:00Z");
        ZoneId zone = ZoneId.of("Asia/Jakarta");
        Instant startsAt = LocalDateTime.of(2026, 10, 30, 14, 0).atZone(zone).toInstant();
        LocalDate ownerDay = startsAt.atZone(zone).toLocalDate();
        LocalDate attemptedDestinationDay = ownerDay.plusDays(1);
        BookableResource resource = new BookableResource(
                ResourceId.generate(), "Tenant isolation resource", 1, 2, Set.of(), Set.of());
        BookingRules rules = new BookingRules(
                zone, 1, 10, 30,
                Duration.ofMinutes(30), Duration.ofMinutes(60), Duration.ofMinutes(15),
                Map.of(2, Duration.ofMinutes(60)),
                30, Money.of(100_000, "IDR"),
                Duration.ofHours(24), Money.of(50_000, "IDR"),
                Duration.ofMinutes(15), Duration.ofMinutes(15),
                Map.of(DayOfWeek.FRIDAY, List.of(
                        new OperatingWindow("Day", LocalTime.of(8, 0), LocalTime.of(22, 0),
                                LocalTime.of(20, 0)))));
        BookingRulesPort rulesPort = (tenant, facility) -> Uni.createFrom().item(rules);
        ResourceDirectoryPort directory = (tenant, facility) -> Uni.createFrom().item(List.of(resource));
        DomainClock clock = () -> now;
        UnitOfWork legacyUnitOfWork = new UnitOfWork() {
            @Override
            public <R> Uni<R> execute(Supplier<Uni<R>> work) {
                return work.get();
            }
        };
        DomainEventSink legacyEvents = (tenant, events) -> Uni.createFrom().voidItem();
        PgReservationTransactionRunner runner = new PgReservationTransactionRunner(
                pool, connection -> new PgReservationOutboxEventSink(connection));
        ReservationService service = new ReservationService(
                new InMemoryReservationRepositories.Reservations(),
                new InMemoryReservationRepositories.Ledgers(),
                directory, rulesPort, legacyUnitOfWork, legacyEvents, clock, runner);

        ReservationView created = service.bookWithConstraints(
                ownerTenantId, facilityId,
                new CustomerContact("Tenant Owner Guest", "+6281112233", "tenant-owner@example.com"),
                2, startsAt, Duration.ofMinutes(60), Set.of(), BookingSource.WEB,
                "application tenant isolation", Set.of()).await().indefinitely();
        long ownerOutboxBefore = countOutbox(ownerTenantId);

        assertThrows(NoSuchElementException.class,
                () -> service.cancel(otherTenantId, created.id(), "unauthorized", false)
                        .await().indefinitely(),
                "a foreign tenant must not cancel a reservation by guessing its UUID");
        assertThrows(NoSuchElementException.class,
                () -> service.complete(otherTenantId, created.id()).await().indefinitely(),
                "a foreign tenant must not complete a reservation by guessing its UUID");
        assertThrows(NoSuchElementException.class,
                () -> service.reschedule(otherTenantId, created.id(),
                        startsAt.plus(Duration.ofDays(1)), 2).await().indefinitely(),
                "a foreign tenant must not reschedule a reservation by guessing its UUID");

        ReservationView ownerAfter = service.booking(ownerTenantId, created.id()).await().indefinitely();
        assertEquals(created.status(), ownerAfter.status(),
                "failed foreign-tenant lifecycle commands must leave the owner reservation unchanged");
        assertEquals(created.startsAt(), ownerAfter.startsAt(),
                "a foreign reschedule must not change the owner reservation start time");
        assertEquals(1L, countLedgerAllocations(ownerTenantId, facilityId, ownerDay),
                "the owner's original allocation must remain present");
        assertEquals(0L, countLedgerAllocations(ownerTenantId, facilityId, attemptedDestinationDay),
                "a foreign reschedule must not create or populate the destination ledger");
        assertEquals(ownerOutboxBefore, countOutbox(ownerTenantId),
                "foreign-tenant lifecycle attempts must not emit owner outbox events");
        assertEquals(0L, countOutbox(otherTenantId),
                "foreign-tenant lifecycle attempts must not emit events in the caller tenant");
        assertEquals(0L, count("reservation_record", otherTenantId),
                "the foreign tenant must not gain a reservation record");
    }

    @Test
    void concurrentCompletionTransitionsCheckedInReservationOnlyOnce() {
        UUID tenantId = UUID.randomUUID();
        UUID facilityId = UUID.randomUUID();
        Instant startsAt = LocalDateTime.of(2026, 10, 30, 14, 0)
                .atZone(ZoneId.of("Asia/Jakarta")).toInstant();
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-10-28T04:00:00Z"));
        BookableResource resource = resource("Concurrent completion resource");
        BookingRules rules = lifecycleRules();
        ReservationService service = lifecycleService(rules, resource, now::get);

        ReservationView created = book(service, tenantId, facilityId, startsAt, "completion");
        now.set(startsAt);
        service.checkIn(tenantId, created.id()).await().indefinitely();

        Uni<Boolean> first = service.complete(tenantId, created.id())
                .map(ignored -> true).onFailure().recoverWithItem(false);
        Uni<Boolean> second = service.complete(tenantId, created.id())
                .map(ignored -> true).onFailure().recoverWithItem(false);
        var results = Uni.combine().all().unis(first, second).asTuple().await().indefinitely();

        assertEquals(1, (results.getItem1() ? 1 : 0) + (results.getItem2() ? 1 : 0),
                "exactly one completion should transition the checked-in reservation");
        assertEquals(1L, countReservationStatus(tenantId, created.id(), "COMPLETED"));
        assertEquals(0L, countLedgerAllocations(tenantId, facilityId,
                startsAt.atZone(rules.zone()).toLocalDate()),
                "completion must release the resource allocation exactly once");
        assertEquals(4L, countOutbox(tenantId),
                "booking, check-in, and the winning completion must each persist their events");
    }

    @Test
    void concurrentCheckInAndCancellationHaveOneValidLifecycleWinner() {
        UUID tenantId = UUID.randomUUID();
        UUID facilityId = UUID.randomUUID();
        Instant startsAt = LocalDateTime.of(2026, 10, 30, 14, 0)
                .atZone(ZoneId.of("Asia/Jakarta")).toInstant();
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-10-28T04:00:00Z"));
        BookableResource resource = resource("Check-in cancellation race resource");
        BookingRules rules = lifecycleRules();
        ReservationService service = lifecycleService(rules, resource, now::get);
        ReservationView created = book(service, tenantId, facilityId, startsAt, "check-in cancellation");
        now.set(startsAt);

        Uni<Boolean> checkIn = service.checkIn(tenantId, created.id())
                .map(ignored -> true).onFailure().recoverWithItem(false);
        Uni<Boolean> cancel = service.cancel(tenantId, created.id(), "concurrent guest request", true)
                .map(ignored -> true).onFailure().recoverWithItem(false);
        var results = Uni.combine().all().unis(checkIn, cancel).asTuple().await().indefinitely();

        assertEquals(1, (results.getItem1() ? 1 : 0) + (results.getItem2() ? 1 : 0),
                "check-in and cancellation are mutually exclusive transitions from CONFIRMED");
        ReservationView finalView = service.booking(tenantId, created.id()).await().indefinitely();
        assertTrue(Set.of("CHECKED_IN", "CANCELLED").contains(finalView.status().name()),
                "the final state must be one of the two valid serial outcomes");
        long allocations = countLedgerAllocations(tenantId, facilityId,
                startsAt.atZone(rules.zone()).toLocalDate());
        assertEquals("CHECKED_IN".equals(finalView.status().name()) ? 1L : 0L, allocations,
                "a checked-in reservation retains its allocation; a cancelled one releases it");
        assertEquals(3L, countOutbox(tenantId),
                "only the winning lifecycle transition may append its domain event");
    }

    @Test
    void concurrentRescheduleAndCancellationLeaveNoOrphanedAllocation() {
        UUID tenantId = UUID.randomUUID();
        UUID facilityId = UUID.randomUUID();
        ZoneId zone = ZoneId.of("Asia/Jakarta");
        Instant friday = LocalDateTime.of(2026, 10, 30, 14, 0).atZone(zone).toInstant();
        Instant saturday = LocalDateTime.of(2026, 10, 31, 14, 0).atZone(zone).toInstant();
        Instant now = Instant.parse("2026-10-28T04:00:00Z");
        BookableResource resource = resource("Reschedule cancellation race resource");
        BookingRules rules = lifecycleRules();
        ReservationService service = lifecycleService(rules, resource, () -> now);
        ReservationView created = book(service, tenantId, facilityId, friday, "reschedule cancellation");

        Uni<Boolean> reschedule = service.reschedule(tenantId, created.id(), saturday, 2)
                .map(ignored -> true).onFailure().recoverWithItem(false);
        Uni<Boolean> cancel = service.cancel(tenantId, created.id(), "concurrent guest request", true)
                .map(ignored -> true).onFailure().recoverWithItem(false);
        var results = Uni.combine().all().unis(reschedule, cancel).asTuple().await().indefinitely();

        assertTrue(results.getItem2(),
                "cancellation must win eventually: it is valid both before and after rescheduling");
        ReservationView finalView = service.booking(tenantId, created.id()).await().indefinitely();
        assertEquals("CANCELLED", finalView.status().name());
        assertEquals(0L, countLedgerAllocations(tenantId, facilityId, friday.atZone(zone).toLocalDate()),
                "the original day must not retain a cancelled reservation");
        assertEquals(0L, countLedgerAllocations(tenantId, facilityId, saturday.atZone(zone).toLocalDate()),
                "a successful reschedule followed by cancellation must release the destination allocation too");
        assertEquals(results.getItem1() ? 4L : 3L, countOutbox(tenantId),
                "the outbox includes the reschedule event only when that transaction committed");
    }

    private ReservationService lifecycleService(BookingRules rules, BookableResource resource, DomainClock clock) {
        BookingRulesPort rulesPort = (tenant, facility) -> Uni.createFrom().item(rules);
        ResourceDirectoryPort directory = (tenant, facility) -> Uni.createFrom().item(List.of(resource));
        UnitOfWork legacyUnitOfWork = new UnitOfWork() {
            @Override
            public <R> Uni<R> execute(Supplier<Uni<R>> work) {
                return work.get();
            }
        };
        DomainEventSink legacyEvents = (tenant, events) -> Uni.createFrom().voidItem();
        PgReservationTransactionRunner runner = new PgReservationTransactionRunner(
                pool, connection -> new PgReservationOutboxEventSink(connection));
        return new ReservationService(
                new InMemoryReservationRepositories.Reservations(),
                new InMemoryReservationRepositories.Ledgers(),
                directory, rulesPort, legacyUnitOfWork, legacyEvents, clock, runner);
    }

    private BookingRules lifecycleRules() {
        ZoneId zone = ZoneId.of("Asia/Jakarta");
        OperatingWindow window = new OperatingWindow(
                "Day", LocalTime.of(8, 0), LocalTime.of(22, 0), LocalTime.of(20, 0));
        return new BookingRules(
                zone, 1, 10, 30,
                Duration.ofMinutes(30), Duration.ofMinutes(60), Duration.ofMinutes(15),
                Map.of(2, Duration.ofMinutes(60)),
                30, Money.of(100_000, "IDR"),
                Duration.ofHours(24), Money.of(50_000, "IDR"),
                Duration.ofMinutes(15), Duration.ofMinutes(15),
                Map.of(DayOfWeek.FRIDAY, List.of(window), DayOfWeek.SATURDAY, List.of(window)));
    }

    private BookableResource resource(String name) {
        return new BookableResource(ResourceId.generate(), name, 1, 2, Set.of(), Set.of());
    }

    private ReservationView book(ReservationService service, UUID tenantId, UUID facilityId,
                                 Instant startsAt, String scenario) {
        return service.bookWithConstraints(
                tenantId, facilityId,
                new CustomerContact("Lifecycle Race Guest", "+6281112233",
                        scenario.replace(' ', '-') + "@example.com"),
                2, startsAt, Duration.ofMinutes(60), Set.of(), BookingSource.WEB,
                scenario, Set.of()).await().indefinitely();
    }

    private long countLedgerReservationAllocation(UUID tenantId, UUID facilityId, LocalDate day,
                                                   UUID reservationId) {
        return pool.preparedQuery("""
                SELECT count(*) AS total
                  FROM reservation_availability_ledger ledger
                  CROSS JOIN LATERAL jsonb_array_elements(ledger.snapshot->'allocations') allocation
                 WHERE ledger.tenant_id = $1 AND ledger.facility_id = $2 AND ledger.ledger_day = $3
                   AND allocation->>'reservationId' = $4
                """).execute(Tuple.of(tenantId, facilityId, day, reservationId.toString()))
                .await().indefinitely().iterator().next().getLong("total");
    }

    private long countReservationStatus(UUID tenantId, UUID reservationId, String status) {
        return pool.preparedQuery("""
                SELECT count(*) AS total FROM reservation_record
                 WHERE tenant_id = $1 AND reservation_id = $2 AND snapshot->>'status' = $3
                """).execute(Tuple.of(tenantId, reservationId, status)).await().indefinitely()
                .iterator().next().getLong("total");
    }

    private long count(String table, UUID tenantId) {
        // The table name is a constant at the call site, never user input.
        return pool.preparedQuery("SELECT count(*) AS total FROM " + table + " WHERE tenant_id = $1")
                .execute(Tuple.of(tenantId)).await().indefinitely()
                .iterator().next().getLong("total");
    }

    private long countIdempotency(UUID tenantId, String key) {
        return pool.preparedQuery("""
                SELECT count(*) AS total FROM reservation_idempotency_key
                 WHERE tenant_id = $1 AND idempotency_key = $2
                """).execute(Tuple.of(tenantId, key)).await().indefinitely()
                .iterator().next().getLong("total");
    }

    private long countOutbox(UUID tenantId) {
        return pool.preparedQuery("""
                SELECT count(*) AS total FROM reservation_outbox_event WHERE tenant_id = $1
                """).execute(Tuple.of(tenantId)).await().indefinitely()
                .iterator().next().getLong("total");
    }

    private long countLedgerAllocations(UUID tenantId, UUID facilityId, LocalDate day) {
        return pool.preparedQuery("""
                SELECT COALESCE(sum(jsonb_array_length(snapshot->'allocations')), 0) AS total
                  FROM reservation_availability_ledger
                 WHERE tenant_id = $1 AND facility_id = $2 AND ledger_day = $3
                """).execute(Tuple.of(tenantId, facilityId, day)).await().indefinitely()
                .iterator().next().getLong("total");
    }
}
