package tech.kayys.numou.reservation.domain;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * A quantity of a named capacity dimension requested from a bookable resource.
 *
 * <p>The dimension is consumer-neutral (for example, "seats", "vehicle_units",
 * or "treatment_slots"). Reservation matches the quantity against resource
 * capacity; consumers define what the dimension means.</p>
 */
public record CapacityDemand(int quantity, String dimension) {
    private static final Pattern DIMENSION = Pattern.compile("[a-z][a-z0-9._-]{0,63}");

    public CapacityDemand {
        if (quantity < 1) {
            throw new IllegalArgumentException("quantity must be positive");
        }
        Objects.requireNonNull(dimension, "dimension cannot be null");
        dimension = dimension.trim().toLowerCase(java.util.Locale.ROOT);
        if (!DIMENSION.matcher(dimension).matches()) {
            throw new IllegalArgumentException("dimension must be a stable lowercase identifier");
        }
    }

    public static CapacityDemand of(int quantity, String dimension) {
        return new CapacityDemand(quantity, dimension);
    }
}
