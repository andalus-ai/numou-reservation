# PostgreSQL integration verification

## Scope

The PostgreSQL integration tests are opt-in contract tests. They exercise the real PostgreSQL adapter and, where applicable, the application service with the transaction-bound repositories. They are intentionally excluded from the default fast unit-test run.

Enable them with the `pg-integration` Maven profile from the matching Numou workspace, where the shared framework parent at `../core/framework/pom.xml` is available:

```bash
./mvnw -pl numou-reservation/reservation-adapter,numou-reservation/reservation-application -am -Ppg-integration test
```

If the workspace uses a different relative checkout layout or Maven wrapper, adjust the project selectors and use the workspace's canonical wrapper/toolchain. Quarkus Dev Services must be available to start PostgreSQL (normally through Docker); alternatively configure a dedicated test PostgreSQL endpoint. Do not point these tests at a developer or production database.

## Current test coverage

| Test | Contract exercised |
| --- | --- |
| `PgReservationTransactionRunnerIntegrationTest.failureAfterReservationLedgerIdempotencyAndOutboxWritesRollsBackEverything` | A deliberate failure after all four persistence writes leaves no reservation, ledger, idempotency key, or outbox row. |
| `PgReservationTransactionRunnerIntegrationTest.concurrentSameKeyAndFingerprintConvergeOnOneCanonicalReservation` | Concurrent retries for the same tenant/key/fingerprint converge on one canonical reservation. |
| `PgReservationTransactionRunnerIntegrationTest.concurrentSameKeyWithDifferentFingerprintsAllowsOnlyOneRequest` | A conflicting fingerprint cannot claim an already-used tenant/key. |
| `PgReservationTransactionRunnerIntegrationTest.identicalIdempotencyKeysAreIsolatedAcrossTenants` | The same key can be independently used by different tenants; a third tenant cannot read either result. |
| `PgReservationTransactionRunnerIntegrationTest.reservationAndLedgerIdsAreIsolatedAcrossTenants` | Knowing another tenant's reservation or ledger UUID does not permit reads or optimistic updates; foreign-tenant updates affect no owner row. |
| `PgReservationTransactionRunnerIntegrationTest.concurrentOverlappingBookingsCannotAllocateTheSameResourceTwice` | Competing allocations against one facility/day ledger cannot both win for the same capacity-one resource. |
| `PgReservationTransactionRunnerIntegrationTest.staleReservationAggregateVersionCannotOverwriteConcurrentUpdate` | Two independently loaded snapshots cannot both write; the stale snapshot is rejected and the committed version remains intact. |
| `ReservationServicePostgresIntegrationTest.serviceCreateAndIdempotentReplayPersistOneReservationAllocationAndOutboxEvent` | The application booking path persists allocation and outbox events and does not duplicate them on replay. |
| `ReservationServicePostgresIntegrationTest.concurrentCancellationTransitionsReservationAndReleasesAllocationOnlyOnce` | Competing cancellation commands produce one successful state transition, a single cancelled reservation, and no remaining ledger allocation. |
| `ReservationServicePostgresIntegrationTest.oppositeDirectionCrossDayReschedulesAcquireLedgersInStableOrder` | Concurrent moves in opposite directions acquire both facility/day ledgers in chronological order and transfer each reservation allocation exactly once. |
| `ReservationServicePostgresIntegrationTest.concurrentCompletionTransitionsCheckedInReservationOnlyOnce` | Competing completion commands produce one completed transition, one completion event, and one allocation release. |
| `ReservationServicePostgresIntegrationTest.concurrentCheckInAndCancellationHaveOneValidLifecycleWinner` | Competing check-in and cancellation commands serialize to exactly one valid transition; ledger allocation matches the winning state. |
| `ReservationServicePostgresIntegrationTest.concurrentRescheduleAndCancellationLeaveNoOrphanedAllocation` | Rescheduling either commits before cancellation or is rejected after cancellation; the final cancelled reservation has no allocation on either service day. |
| `ReservationServicePostgresIntegrationTest.anotherTenantCannotCancelCompleteOrRescheduleReservationThroughService` | A foreign tenant receives the same not-found behavior for cancel, complete, and reschedule; the owner reservation, ledger allocations, and outbox remain unchanged. |

The tests apply the production V1 migration to the test database. They use isolated random tenant identifiers and keys; nevertheless, test execution should use a disposable database.

## Important interpretation

A test being present is not evidence that it has passed. Record the exact Maven command, toolchain versions, PostgreSQL version, and CI run for the commit under review. The default Surefire configuration excludes `*IntegrationTest.java`; omitting `-Ppg-integration` does not run this contract suite.

The concurrency tests exercise same-key idempotency, same-day allocation contention, stale aggregate-version rejection, duplicate cancellation, duplicate completion, check-in-versus-cancellation, reschedule-versus-cancellation, and opposite-direction cross-day rescheduling. The cross-day test verifies allocation transfer for both reservations; it is a regression test for the chronological lock-order implementation, not a substitute for repeated stress testing under production-like contention. The outbox relay suite separately covers retry delay, expired lease recovery, stable event-ID redelivery after a publish/ack gap, dead-letter transition, and concurrent pollers. Cancellation and completion are intentionally not tested as a direct race from one starting state: the domain permits cancellation only for upcoming reservations and completion only after admission/check-in. The check-in-versus-cancellation test covers mutually exclusive transitions from CONFIRMED; the duplicate-completion test starts from CHECKED_IN. These are regression scenarios, not substitutes for repeated stress testing under production-like contention.
The PostgreSQL tests cover tenant isolation for idempotency keys, direct reservation/ledger UUID lookups and updates, and application-service lifecycle commands. The service-level test verifies that a tenant cannot cancel, complete, or reschedule another tenant's reservation even when it knows the reservation UUID, and that these rejected commands do not mutate the owner's reservation, ledger, or outbox. These integration checks validate tenant propagation through the current service and persistence boundary; they do not replace authorization checks at the API boundary. The outbox relay suite separately covers retry delay, expired lease recovery, stable event-ID redelivery after a publish/ack gap, dead-letter transition, and concurrent pollers. Cross-day lock-order regression coverage is tracked separately in the open cross-day rescheduling PR.

Do not declare production readiness until the workspace reactor build and this PostgreSQL profile pass in CI, the production migration strategy is exercised independently, and the host composition guarantees that reservation, ledger, idempotency, and outbox writes share one transaction-bound connection.
