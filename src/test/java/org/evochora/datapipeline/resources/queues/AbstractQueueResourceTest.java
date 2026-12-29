package org.evochora.datapipeline.resources.queues;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.evochora.datapipeline.api.resources.IResource;
import org.evochora.datapipeline.api.resources.IWrappedResource;
import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.api.resources.queues.IDeadLetterQueueResource;
import org.evochora.datapipeline.api.resources.queues.IInputQueueResource;
import org.evochora.datapipeline.api.resources.queues.IOutputQueueResource;
import org.evochora.datapipeline.api.resources.queues.StreamingBatch;
import org.evochora.datapipeline.api.resources.topics.IResourceTopicReader;
import org.evochora.junit.extensions.logging.ExpectLog;
import org.evochora.junit.extensions.logging.LogLevel;
import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests what {@link AbstractQueueResource} checks for every queue resource: the interface a
 * binding requires, the state of the queue, and the metrics window. {@link NullQueue} stands in for the
 * implementations, since it opens nothing. A queue whose bindings count their releases stands in
 * where the closing of bindings is tested.
 */
@Tag("unit")
class AbstractQueueResourceTest {

    private static final Config SETTINGS = ConfigFactory.parseString("metrics-window-seconds = 30");

    private final NullQueue<String> queue = new NullQueue<>("test-queue", SETTINGS);

    @ParameterizedTest
    @ValueSource(classes = {IDeadLetterQueueResource.class, IResourceTopicReader.class, IResource.class})
    void anInterfaceAQueueDoesNotOfferToAServiceGivesNoBinding(Class<?> requiredInterface) {
        assertThat(queue.getWrappedResource(context(requiredInterface))).isEmpty();
    }

    @Test
    void aQueueAnswersForTheWholeOfItWhenItIsAskedForItsState() {
        BindingQueue queue = new BindingQueue();
        assertThat(queue.getUsageState()).isEqualTo(IResource.UsageState.ACTIVE);

        queue.fail();

        assertThat(queue.getUsageState()).isEqualTo(IResource.UsageState.FAILED);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "soon"})
    void theMetricsWindowOfABindingHasToBeAPositiveWholeNumber(String window) {
        NullQueue<String> queue = new NullQueue<>("test-queue", ConfigFactory.parseString("metrics-window-seconds = 30"));
        ResourceContext binding = new ResourceContext("test-service", "port", IOutputQueueResource.class, "test-queue",
            ConfigFactory.parseMap(Map.of("metrics-window-seconds", window)));

        assertThatThrownBy(() -> queue.getWrappedResource(binding).orElseThrow())
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("setting 'metrics-window-seconds' must be ");
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void theMetricsWindowHasToBePositive(int seconds) {
        Config settings = ConfigFactory.parseString("metrics-window-seconds = " + seconds);

        assertThatThrownBy(() -> new NullQueue<String>("test-queue", settings))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'metrics-window-seconds' must be at least 1, but was "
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
        public UsageState getUsageState() {
            return UsageState.ACTIVE;
        }
    }

    /** A queue that hands out counting bindings; a binding for writing fails to release. */
    private static final class BindingQueue extends AbstractQueueResource<String> {
        /** Records an error, as a queue does that has failed. */
        void fail() {
            recordError("TEST", "test-induced", "");
        }

        BindingQueue() {
            super("binding-queue", new Settings(ConfigReader.ofEntry(SETTINGS, Settings.KEYS)));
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

        CountingBinding bind(Class<?> requiredInterface) {
            return (CountingBinding) getWrappedResource(context(requiredInterface)).orElseThrow();
        }
    }

    @Test
    void aBindingStillOpenIsClosedWithTheBindings() {
        BindingQueue bindingQueue = new BindingQueue();
        CountingBinding open = bindingQueue.bind(IInputQueueResource.class);

        bindingQueue.closeBindings();

        assertThat(open.releases).isEqualTo(1);
        assertThat(bindingQueue.getErrors()).isEmpty();
    }

    @Test
    void aClosedBindingIsNotClosedAgainWithTheBindings() throws Exception {
        BindingQueue bindingQueue = new BindingQueue();
        CountingBinding closed = bindingQueue.bind(IInputQueueResource.class);
        closed.close();

        bindingQueue.closeBindings();

        assertThat(closed.releases).isEqualTo(1);
    }

    @Test
    void aSecondCloseOfABindingDoesNothing() throws Exception {
        BindingQueue bindingQueue = new BindingQueue();
        CountingBinding binding = bindingQueue.bind(IInputQueueResource.class);

        binding.close();
        binding.close();

        assertThat(binding.releases).isEqualTo(1);
    }

    @Test
    void aFailedReleaseReachesTheCallerAndTheBindingIsClosedAllTheSame() {
        BindingQueue bindingQueue = new BindingQueue();
        CountingBinding failing = bindingQueue.bind(IOutputQueueResource.class);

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
        CountingBinding failing = bindingQueue.bind(IOutputQueueResource.class);
        CountingBinding other = bindingQueue.bind(IInputQueueResource.class);

        bindingQueue.closeBindings();
        bindingQueue.closeBindings();

        assertThat(failing.releases).isEqualTo(1);
        assertThat(other.releases).isEqualTo(1);
        assertThat(bindingQueue.getErrors()).singleElement()
            .satisfies(error -> assertThat(error.errorType()).isEqualTo("BINDING_CLOSE_FAILED"));
    }

    private static ResourceContext context(Class<?> requiredInterface) {
        return new ResourceContext("test-service", "port", requiredInterface, "test-queue", ConfigFactory.empty());
    }
}
