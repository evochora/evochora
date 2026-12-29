package org.evochora.datapipeline.resources.queues;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Collections;
import java.util.Iterator;
import java.util.concurrent.TimeUnit;

import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.api.resources.queues.IInputQueueResource;
import org.evochora.datapipeline.api.resources.queues.StreamingBatch;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import com.typesafe.config.ConfigFactory;

/**
 * Tests what {@link AbstractQueueConsumer} counts around the receive of its implementation.
 */
@Tag("unit")
@ExtendWith(LogWatchExtension.class)
class AbstractQueueConsumerTest {

    /** A batch of a given size whose elements are not read. */
    private record SizedBatch(int size) implements StreamingBatch<String> {
        @Override
        public Iterator<String> iterator() {
            return Collections.emptyIterator();
        }

        @Override
        public void commit() {
            // nothing to commit
        }

        @Override
        public void close() {
            // nothing to release
        }
    }

    /** A consumer that hands out batches of the size the test sets, or is interrupted. */
    private static final class StubConsumer extends AbstractQueueConsumer<String> {
        private int batchSize;
        private boolean interrupt;

        StubConsumer() {
            this(new NullQueue<>("stub-queue", ConfigFactory.parseString("metrics-window-seconds = 30")));
        }

        StubConsumer(AbstractQueueResource<String> queue) {
            super(queue,
                new ResourceContext("service", "input", IInputQueueResource.class, "stub-queue", ConfigFactory.empty()));
        }

        @Override
        protected StreamingBatch<String> takeBatch(int maxSize, long timeout, TimeUnit unit)
                throws InterruptedException {
            if (interrupt) {
                throw new InterruptedException("stopped");
            }
            return new SizedBatch(batchSize);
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

    private static long consumed(StubConsumer consumer) {
        return consumer.getMetrics().get("messages_consumed").longValue();
    }

    @Test
    void theSizeOfEveryBatchIsCounted() throws InterruptedException {
        StubConsumer consumer = new StubConsumer();

        consumer.batchSize = 3;
        consumer.receiveBatch(10, 0, TimeUnit.SECONDS);
        consumer.batchSize = 0;
        consumer.receiveBatch(10, 0, TimeUnit.SECONDS);
        consumer.batchSize = 2;
        consumer.receiveBatch(10, 0, TimeUnit.SECONDS);

        assertEquals(5L, consumed(consumer));
        assertTrue(consumer.getMetrics().containsKey("throughput_per_sec"));
    }

    @Test
    void anInterruptIsPassedOnWithoutACountOrARecord() {
        StubConsumer consumer = new StubConsumer();
        consumer.interrupt = true;

        assertThrows(InterruptedException.class, () -> consumer.receiveBatch(10, 0, TimeUnit.SECONDS));

        assertEquals(0L, consumed(consumer));
        assertTrue(consumer.getErrors().isEmpty());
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

        try (StubConsumer healthy = new StubConsumer(); StubConsumer unhealthy = new StubConsumer(unhealthyQueue)) {
            assertTrue(healthy.isHealthy());
            assertFalse(unhealthy.isHealthy());
        }
    }
}
