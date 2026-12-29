package org.evochora.datapipeline.resources.queues;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Collection;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.evochora.datapipeline.api.resources.OperationalError;
import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.api.resources.queues.IOutputQueueResource;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import com.typesafe.config.ConfigFactory;

/**
 * Tests what {@link AbstractQueueProducer} counts and records around the methods of its
 * implementation.
 */
@Tag("unit")
@ExtendWith(LogWatchExtension.class)
class AbstractQueueProducerTest {

    /** A producer whose methods answer or fail as the test sets them. */
    private static final class StubProducer extends AbstractQueueProducer<String> {
        private RuntimeException failure;
        private boolean interrupt;
        private boolean accept = true;
        private int acceptedOfAll;

        StubProducer() {
            this(new NullQueue<>("stub-queue", ConfigFactory.parseString("metrics-window-seconds = 30")));
        }

        StubProducer(AbstractQueueResource<String> queue) {
            super(queue,
                new ResourceContext("service", "output", IOutputQueueResource.class, "stub-queue", ConfigFactory.empty()));
        }

        private void failIfSet() throws InterruptedException {
            if (interrupt) {
                throw new InterruptedException("stopped");
            }
            if (failure != null) {
                throw failure;
            }
        }

        private void failIfSetWithoutInterrupt() {
            if (failure != null) {
                throw failure;
            }
        }

        @Override
        protected int offerElements(Collection<String> elements) {
            failIfSetWithoutInterrupt();
            return acceptedOfAll;
        }

        @Override
        protected boolean offerElement(String element) {
            failIfSetWithoutInterrupt();
            return accept;
        }

        @Override
        protected void putElement(String element) throws InterruptedException {
            failIfSet();
        }

        @Override
        protected boolean offerElement(String element, long timeout, TimeUnit unit) throws InterruptedException {
            failIfSet();
            return accept;
        }

        @Override
        protected void putElements(Collection<String> elements) throws InterruptedException {
            failIfSet();
        }

        @Override
        protected void release() {
            // holds nothing
        }

        @Override
        public UsageState getUsageState() {
            return UsageState.ACTIVE;
        }
    }

    private final StubProducer producer = new StubProducer();

    @AfterEach
    void closeProducer() throws Exception {
        producer.close();
    }

    private static long sent(StubProducer producer) {
        return producer.getMetrics().get("messages_sent").longValue();
    }

    @Test
    void whatTheQueueAcceptsIsCounted() throws InterruptedException {
        producer.acceptedOfAll = 2;

        producer.put("a");
        assertTrue(producer.offer("b"));
        assertTrue(producer.offer("c", 0, TimeUnit.SECONDS));
        producer.putAll(List.of("d", "e", "f"));
        assertEquals(2, producer.offerAll(List.of("g", "h", "i")));

        assertEquals(8L, sent(producer));
        assertTrue(producer.getMetrics().containsKey("throughput_per_sec"));
    }

    @Test
    void anOfferTheQueueRefusesIsNotCounted() throws InterruptedException {
        producer.accept = false;

        assertFalse(producer.offer("a"));
        assertFalse(producer.offer("b", 0, TimeUnit.SECONDS));
        assertEquals(0, producer.offerAll(List.of("c")));

        assertEquals(0L, sent(producer));
        assertTrue(producer.getErrors().isEmpty());
    }

    @Test
    void aFailureIsRecordedWithItsCodeAndPassedOnUnchanged() {
        RuntimeException failure = new IllegalStateException("queue gone");
        producer.failure = failure;

        assertSame(failure, assertThrows(RuntimeException.class, () -> producer.put("a")));
        assertSame(failure, assertThrows(RuntimeException.class, () -> producer.putAll(List.of("a"))));
        assertSame(failure, assertThrows(RuntimeException.class, () -> producer.offer("a")));
        assertSame(failure, assertThrows(RuntimeException.class, () -> producer.offer("a", 0, TimeUnit.SECONDS)));
        assertSame(failure, assertThrows(RuntimeException.class, () -> producer.offerAll(List.of("a"))));

        assertEquals(List.of("PUT_ERROR", "PUT_ALL_ERROR", "OFFER_ERROR", "OFFER_TIMEOUT_ERROR", "OFFER_ALL_ERROR"),
            producer.getErrors().stream().map(OperationalError::errorType).toList());
        assertEquals("Service: service, Queue: stub-queue, Error: queue gone",
            producer.getErrors().get(0).details());
        assertEquals(0L, sent(producer));
    }

    @Test
    void anUnsupportedOperationReachesTheCallerUnchangedAndIsRecorded() {
        UnsupportedOperationException failure = new UnsupportedOperationException("no offer");
        producer.failure = failure;

        assertSame(failure, assertThrows(UnsupportedOperationException.class, () -> producer.offer("a")));

        assertEquals("OFFER_ERROR", producer.getErrors().get(0).errorType());
    }

    @Test
    void anInterruptIsPassedOnWithoutARecord() {
        producer.interrupt = true;

        assertThrows(InterruptedException.class, () -> producer.put("a"));
        assertThrows(InterruptedException.class, () -> producer.putAll(List.of("a")));
        assertThrows(InterruptedException.class, () -> producer.offer("a", 0, TimeUnit.SECONDS));

        assertTrue(producer.getErrors().isEmpty());
        assertEquals(0L, sent(producer));
    }

    @Test
    void aBindingOfAnUnhealthyQueueIsUnhealthy() throws Exception {
        NullQueue<String> unhealthyQueue =
            new NullQueue<>("stub-queue", ConfigFactory.parseString("metrics-window-seconds = 30")) {
                @Override
                public boolean isHealthy() {
                    return false;
                }
            };

        try (StubProducer healthy = new StubProducer(); StubProducer unhealthy = new StubProducer(unhealthyQueue)) {
            assertTrue(healthy.isHealthy());
            assertFalse(unhealthy.isHealthy());
        }
    }
}
