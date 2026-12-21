package org.evochora.datapipeline.api.resources;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Tests that {@link ResourceContext} reads a parameter of a binding that must be a positive whole
 * number: it answers the number, nothing where the binding does not name the parameter, and
 * rejects any other value with a message that names the parameter, the service, the resource and
 * the value.
 */
@Tag("unit")
class ResourceContextTest {

    private static ResourceContext binding(Map<String, String> parameters) {
        return new ResourceContext("test-service", "port", "storage-read", "test-resource", parameters);
    }

    @Test
    void aParameterTheBindingDoesNotNameIsEmpty() {
        assertThat(binding(Map.of("other", "5")).positiveIntParameter("metricsWindowSeconds")).isEmpty();
    }

    @Test
    void aPositiveWholeNumberIsAnswered() {
        assertThat(binding(Map.of("metricsWindowSeconds", "10")).positiveIntParameter("metricsWindowSeconds"))
            .hasValue(10);
        assertThat(binding(Map.of("metricsWindowSeconds", "1")).positiveIntParameter("metricsWindowSeconds"))
            .hasValue(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "soon", "1.5", ""})
    void anyOtherValueIsRejected(String value) {
        assertThatThrownBy(() -> binding(Map.of("metricsWindowSeconds", value)).positiveIntParameter("metricsWindowSeconds"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("metricsWindowSeconds must be a positive whole number in the binding of service "
                + "'test-service' to resource 'test-resource', but is '" + value + "'.");
    }
}
