package tech.kayys.numou.reservation.domain;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class VersionedReservationSnapshotTest {

    @Test
    void wrapsTheUnchangedLegacySnapshotInCurrentSchemaVersion() {
        Reservation.Snapshot legacy = new Reservation.Snapshot(
                UUID.randomUUID(), UUID.randomUUID(),
                "Renter", "+628123456789", "renter@example.com", 2,
                Instant.parse("2027-01-10T10:00:00Z"), 3600,
                "CONFIRMED", "API", "", Set.of("quiet"),
                Set.of(), null, null, false, null,
                null, null, null,
                Instant.parse("2026-12-29T10:00:00Z"),
                Instant.parse("2026-12-29T10:00:00Z"), 0
        );

        VersionedReservationSnapshot envelope = VersionedReservationSnapshot.current(legacy);

        assertThat(envelope.schemaVersion()).isEqualTo(VersionedReservationSnapshot.CURRENT_SCHEMA_VERSION);
        assertThat(envelope.reservation()).isSameAs(legacy);
    }

    @Test
    void rejectsUnknownSchemaVersionsAndMissingPayloads() {
        assertThatThrownBy(() -> new VersionedReservationSnapshot(99, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unsupported reservation snapshot schema version");

        assertThatThrownBy(() -> new VersionedReservationSnapshot(1, null))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("reservation");
    }
}
