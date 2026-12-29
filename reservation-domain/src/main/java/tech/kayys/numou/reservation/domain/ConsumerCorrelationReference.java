package tech.kayys.numou.reservation.domain;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Opaque consumer-owned workflow reference used to correlate a booking with
 * the consumer's process. It is not a reservation ID, hold ID, or authorization token.
 */
public record ConsumerCorrelationReference(String type, String value) {
    private static final Pattern TYPE = Pattern.compile("[a-z][a-z0-9._-]{0,63}");

    public ConsumerCorrelationReference {
        Objects.requireNonNull(type, "type cannot be null");
        Objects.requireNonNull(value, "value cannot be null");
        type = type.trim().toLowerCase(java.util.Locale.ROOT);
        value = value.trim();
        if (!TYPE.matcher(type).matches()) {
            throw new IllegalArgumentException("type must be a stable lowercase identifier");
        }
        if (value.isBlank() || value.length() > 256) {
            throw new IllegalArgumentException("value must contain between 1 and 256 characters");
        }
    }

    public static ConsumerCorrelationReference of(String type, String value) {
        return new ConsumerCorrelationReference(type, value);
    }
}
