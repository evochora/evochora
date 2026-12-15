package org.evochora.datapipeline.resources.queues;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;

import org.evochora.datapipeline.api.resources.ResourceContext;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests what {@link AbstractQueueResource} checks for every queue resource: the usage type of a
 * binding and of a usage state, and the metrics window. {@link NullQueue} stands in for the
 * implementations, since it opens nothing.
 */
@Tag("unit")
class AbstractQueueResourceTest {

    private static final Config OPTIONS = ConfigFactory.parseString("metricsWindowSeconds = 30");

    private final NullQueue<String> queue = new NullQueue<>("test-queue", OPTIONS);

    @Test
    void aBindingWithoutAUsageTypeIsRefused() {
        assertThatThrownBy(() -> queue.getWrappedResource(context(null)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Queue resource 'test-queue' requires a usageType in the binding URI. "
                + "Expected format: 'usageType:test-queue' where usageType is one of: queue-in, queue-out");
    }

    @ParameterizedTest
    @ValueSource(strings = {"queue-in-direct", "queue-out-direct", "topic-read"})
    void aBindingWithAnUnsupportedUsageTypeIsRefused(String usageType) {
        assertThatThrownBy(() -> queue.getWrappedResource(context(usageType)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Unsupported usage type '" + usageType + "' for queue resource 'test-queue'. "
                + "Supported types: queue-in, queue-out");
    }

    @Test
    void aUsageStateWithoutAUsageTypeIsRefused() {
        assertThatThrownBy(() -> queue.getUsageState(null))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Queue resource 'test-queue' requires a non-null usageType");
    }

    @Test
    void aUsageStateForAnUnknownUsageTypeIsRefused() {
        assertThatThrownBy(() -> queue.getUsageState("queue-in-direct"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Unknown usageType 'queue-in-direct' for queue resource 'test-queue'");
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void theMetricsWindowHasToBePositive(int seconds) {
        Config options = ConfigFactory.parseString("metricsWindowSeconds = " + seconds);

        assertThatThrownBy(() -> new NullQueue<String>("test-queue", options))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("metricsWindowSeconds must be positive for resource 'test-queue'.");
    }

    @Test
    void theThroughputIsReportedBesideTheImplementationsMetrics() {
        queue.put("discarded");

        Map<String, Number> metrics = queue.getMetrics();

        assertThat(metrics).containsKeys("throughput_per_sec", "messages_discarded");
        assertThat(metrics.get("throughput_per_sec").doubleValue()).isPositive();
    }

    private static ResourceContext context(String usageType) {
        return new ResourceContext("test-service", "port", usageType, "test-queue", Map.of());
    }
}
