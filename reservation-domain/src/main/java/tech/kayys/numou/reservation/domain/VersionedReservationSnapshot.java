package tech.kayys.numou.reservation.domain;

import java.util.Objects;

/**
 * Explicit persistence envelope for reservation aggregate snapshots.
 *
 * <p>The first envelope version deliberately carries the unchanged legacy
 * reservation payload. This establishes a versioned boundary before generic
 * booking fields are introduced, while allowing readers to continue accepting
 * pre-envelope JSONB snapshots.</p>
 */
public record VersionedReservationSnapshot(
        int schemaVersion,
        Reservation.Snapshot reservation
) {
    public static final int CURRENT_SCHEMA_VERSION = 1;

    public VersionedReservationSnapshot {
        if (schemaVersion != CURRENT_SCHEMA_VERSION) {
            throw new IllegalArgumentException("Unsupported reservation snapshot schema version: " + schemaVersion);
        }
        Objects.requireNonNull(reservation, "reservation cannot be null");
    }

    public static VersionedReservationSnapshot current(Reservation.Snapshot reservation) {
        return new VersionedReservationSnapshot(CURRENT_SCHEMA_VERSION, reservation);
    }
}
