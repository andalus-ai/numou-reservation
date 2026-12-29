package tech.kayys.numou.reservation.domain;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

class GenericBookingValueObjectTest {

    @Test
    void capacityDemandRequiresPositiveQuantityAndNormalizesDimension() {
        assertThat(CapacityDemand.of(2, " Seats "))
                .isEqualTo(new CapacityDemand(2, "seats"));
        assertThatIllegalArgumentException().isThrownBy(() -> CapacityDemand.of(0, "seats"));
        assertThatIllegalArgumentException().isThrownBy(() -> CapacityDemand.of(1, "Seats / People"));
        assertThatNullPointerException().isThrownBy(() -> CapacityDemand.of(1, null));
    }

    @Test
    void requesterReferenceIsOpaqueAndBounded() {
        assertThat(RequesterReference.of(" Organization ", " org-123 "))
                .isEqualTo(new RequesterReference("organization", "org-123"));
        assertThatIllegalArgumentException().isThrownBy(() -> RequesterReference.of("bad type", "123"));
        assertThatIllegalArgumentException().isThrownBy(() -> RequesterReference.of("person", " "));
        assertThatIllegalArgumentException().isThrownBy(() ->
                RequesterReference.of("person", "x".repeat(257)));
    }

    @Test
    void consumerCorrelationReferenceIsOpaqueAndBounded() {
        assertThat(ConsumerCorrelationReference.of(" Rent.Acceptance ", "acceptance-123"))
                .isEqualTo(new ConsumerCorrelationReference("rent.acceptance", "acceptance-123"));
        assertThatIllegalArgumentException().isThrownBy(() ->
                ConsumerCorrelationReference.of("Rent Acceptance", "acceptance-123"));
        assertThatIllegalArgumentException().isThrownBy(() ->
                ConsumerCorrelationReference.of("rent.acceptance", ""));
        assertThatIllegalArgumentException().isThrownBy(() ->
                ConsumerCorrelationReference.of("rent.acceptance", "x".repeat(257)));
    }

    @Test
    void referencesRejectNullFields() {
        assertThatNullPointerException().isThrownBy(() -> RequesterReference.of(null, "id"));
        assertThatNullPointerException().isThrownBy(() -> ConsumerCorrelationReference.of("rent", null));
    }
}
