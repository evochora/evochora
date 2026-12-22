package org.evochora.datapipeline.resources.queues;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.evochora.datapipeline.api.resources.IWrappedResource;
import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.api.resources.queues.StreamingBatch;
import org.evochora.junit.extensions.logging.ExpectLog;
import org.evochora.junit.extensions.logging.LogLevel;
import org.evochora.util.ConfigReader;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests what {@link AbstractQueueResource} checks for every queue resource: the usage type of a
 * binding and of a usage state, and the metrics window. {@link NullQueue} stands in for the
 * implementations, since it opens nothing. A queue whose bindings count their releases stands in
 * where the closing of bindings is tested.
 */
@Tag("unit")
class AbstractQueueResourceTest {

    private static final Config SETTINGS = ConfigFactory.parseString("metrics-window-seconds = 30");

    private final NullQueue<String> queue = new NullQueue<>("test-queue", SETTINGS);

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
    @ValueSource(strings = {"0", "-1", "soon"})
    void theMetricsWindowOfABindingHasToBeAPositiveWholeNumber(String window) {
        NullQueue<String> queue = new NullQueue<>("test-queue", ConfigFactory.parseString("metrics-window-seconds = 30"));
        ResourceContext binding = new ResourceContext("test-service", "port", "queue-out", "test-queue",
            Map.of("metricsWindowSeconds", window));

        assertThatThrownBy(() -> queue.getWrappedResource(binding))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("metricsWindowSeconds must be a positive whole number in the binding of service "
                + "'test-service' to resource 'test-queue', but is '" + window + "'.");
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void theMetricsWindowHasToBePositive(int seconds) {
        Config settings = ConfigFactory.parseString("metrics-window-seconds = " + seconds);

        assertThatThrownBy(() -> new NullQueue<String>("test-queue", settings))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Queue resource 'test-queue': setting 'metrics-window-seconds' must be at least 1, but was "
                + seconds);
    }

    @Test
    void theThroughputIsReportedBesideTheImplementationsMetrics() {
        queue.put("discarded");

        Map<String, Number> metrics = queue.getMetrics();

        assertThat(metrics).containsKeys("throughput_per_sec", "messages_discarded");
        assertThat(metrics.get("throughput_per_sec").doubleValue()).isPositive();
    }

    /** A binding that counts how often it releases, and fails to release if the test says so. */
    private static final class CountingBinding extends AbstractQueueConsumer<String> {
        private final boolean failsToRelease;
        private int releases;

        CountingBinding(BindingQueue queue, ResourceContext context, boolean failsToRelease) {
            super(queue, context);
            this.failsToRelease = failsToRelease;
        }

        @Override
        protected StreamingBatch<String> takeBatch(int maxSize, long timeout, TimeUnit unit) {
            throw new UnsupportedOperationException("not read in these tests");
        }

        @Override
        protected void release() {
            releases++;
            if (failsToRelease) {
                throw new IllegalStateException("release failed");
            }
        }

        @Override
        public UsageState getUsageState(String usageType) {
            return UsageState.ACTIVE;
        }
    }

    /** A queue that hands out counting bindings; a binding for writing fails to release. */
    private static final class BindingQueue extends AbstractQueueResource<String> {
        BindingQueue() {
            super("binding-queue", new Settings(new ConfigReader("Queue resource 'binding-queue'", SETTINGS, Settings.KEYS)));
        }

        @Override
        protected IWrappedResource createConsumer(ResourceContext context) {
            return new CountingBinding(this, context, false);
        }

        @Override
        protected IWrappedResource createProducer(ResourceContext context) {
            return new CountingBinding(this, context, true);
        }

        @Override
        protected UsageState getReadUsageState() {
            return UsageState.ACTIVE;
        }

        @Override
        protected UsageState getWriteUsageState() {
            return UsageState.ACTIVE;
        }

        CountingBinding bind(String usageType) {
            return (CountingBinding) getWrappedResource(context(usageType));
        }
    }

    @Test
    void aBindingStillOpenIsClosedWithTheBindings() {
        BindingQueue bindingQueue = new BindingQueue();
        CountingBinding open = bindingQueue.bind("queue-in");

        bindingQueue.closeBindings();

        assertThat(open.releases).isEqualTo(1);
        assertThat(bindingQueue.getErrors()).isEmpty();
    }

    @Test
    void aClosedBindingIsNotClosedAgainWithTheBindings() throws Exception {
        BindingQueue bindingQueue = new BindingQueue();
        CountingBinding closed = bindingQueue.bind("queue-in");
        closed.close();

        bindingQueue.closeBindings();

        assertThat(closed.releases).isEqualTo(1);
    }

    @Test
    void aSecondCloseOfABindingDoesNothing() throws Exception {
        BindingQueue bindingQueue = new BindingQueue();
        CountingBinding binding = bindingQueue.bind("queue-in");

        binding.close();
        binding.close();

        assertThat(binding.releases).isEqualTo(1);
    }

    @Test
    void aFailedReleaseReachesTheCallerAndTheBindingIsClosedAllTheSame() {
        BindingQueue bindingQueue = new BindingQueue();
        CountingBinding failing = bindingQueue.bind("queue-out");

        assertThatThrownBy(failing::close).isInstanceOf(IllegalStateException.class).hasMessage("release failed");
        bindingQueue.closeBindings();

        assertThat(failing.releases).isEqualTo(1);
        assertThat(bindingQueue.getErrors()).isEmpty();
    }

    @Test
    @ExpectLog(level = LogLevel.WARN,
        messagePattern = "Failed to close a binding of queue 'binding-queue': java.lang.IllegalStateException: release failed")
    void aBindingThatFailsToCloseIsWarnedAndRecordedAndTheOthersAreClosed() {
        BindingQueue bindingQueue = new BindingQueue();
        CountingBinding failing = bindingQueue.bind("queue-out");
        CountingBinding other = bindingQueue.bind("queue-in");

        bindingQueue.closeBindings();
        bindingQueue.closeBindings();

        assertThat(failing.releases).isEqualTo(1);
        assertThat(other.releases).isEqualTo(1);
        assertThat(bindingQueue.getErrors()).singleElement()
            .satisfies(error -> assertThat(error.errorType()).isEqualTo("BINDING_CLOSE_FAILED"));
    }

    private static ResourceContext context(String usageType) {
        return new ResourceContext("test-service", "port", usageType, "test-queue", Map.of());
    }
}
