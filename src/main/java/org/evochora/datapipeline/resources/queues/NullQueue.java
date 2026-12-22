package org.evochora.datapipeline.resources.queues;

import org.evochora.datapipeline.api.resources.IWrappedResource;
import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.api.resources.queues.IInputQueueResource;
import org.evochora.datapipeline.api.resources.queues.IOutputQueueResource;
import org.evochora.datapipeline.api.resources.queues.StreamingBatch;
import org.evochora.util.ConfigReader;

import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import com.typesafe.config.Config;

/**
 * A /dev/null style queue resource that discards all data immediately without any storage or synchronization.
 * This is useful for performance testing to isolate simulation overhead from queue/consumer overhead.
 *
 * <p>All put operations succeed instantly. All receive operations return empty batches after timeout.</p>
 *
 * @param <T> The type of elements (ignored, never stored)
 */
public class NullQueue<T> extends AbstractQueueResource<T> implements IInputQueueResource<T>, IOutputQueueResource<T> {

    /**
     * The settings of a {@link NullQueue}, read from its {@code settings} block. Every setting is
     * required; the shipped values stand in {@code reference.conf}.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    static final class Settings {

        private static final ConfigReader.Keys KEYS =
            new ConfigReader.Keys(AbstractQueueResource.Settings.KEYS);

        /** The settings every queue resource has. */
        final AbstractQueueResource.Settings base;

        /**
         * Reads the settings from the block of the resource.
         *
         * @param reader the reader of the block
         * @throws IllegalArgumentException if a setting is missing or out of its range; the message
         *                                  names the setting
         * @throws com.typesafe.config.ConfigException.WrongType if a setting has the wrong type
         */
        Settings(ConfigReader reader) {
            base = new AbstractQueueResource.Settings(reader);
        }
    }

    private final AtomicLong messageCount = new AtomicLong(0);

    /**
     * Creates a queue that accepts everything and keeps nothing.
     * <p>
     * No buffer and no synchronisation are allocated; the instance only counts what it discarded.
     *
     * @param name   resource name from the configuration
     * @param config the resource's settings, as {@link Settings} reads them
     * @throws IllegalArgumentException if a setting is missing or out of its range
     * @throws com.typesafe.config.ConfigException.WrongType if a setting has the wrong type
     */
    public NullQueue(String name, Config config) {
        this(name, new Settings(new ConfigReader("Queue resource '" + name + "'", config, Settings.KEYS)));
    }

    private NullQueue(String name, Settings settings) {
        super(name, settings.base);
    }

    /**
     * {@inheritDoc}
     * <p>
     * Always {@code ACTIVE}: there is never anything to read, and a reader is never kept waiting
     * longer than it asks.
     */
    @Override
    protected UsageState getReadUsageState() {
        return UsageState.ACTIVE;
    }

    /**
     * {@inheritDoc}
     * <p>
     * Always {@code ACTIVE}: a write never waits.
     */
    @Override
    protected UsageState getWriteUsageState() {
        return UsageState.ACTIVE;
    }

    /**
     * {@inheritDoc}
     * <p>
     * A {@link MonitoredQueueConsumer} around this queue.
     */
    @Override
    protected IWrappedResource createConsumer(ResourceContext context) {
        return new MonitoredQueueConsumer<>(this, context);
    }

    /**
     * {@inheritDoc}
     * <p>
     * A {@link MonitoredQueueProducer} around this queue.
     */
    @Override
    protected IWrappedResource createProducer(ResourceContext context) {
        return new MonitoredQueueProducer<>(this, context);
    }

    @Override
    protected void addCustomMetrics(Map<String, Number> metrics) {
        super.addCustomMetrics(metrics);  // Include parent metrics
        metrics.put("messages_discarded", messageCount.get());
    }

    @Override
    public boolean isHealthy() {
        return true;  // NullQueue is always healthy (never fails)
    }

    // IOutputQueueResource implementation - discard all data instantly
    @Override
    public boolean offer(T element) {
        discard(1);
        return true;  // Always succeeds
    }

    @Override
    public void put(T element) {
        discard(1);
        // Returns immediately - no blocking
    }

    @Override
    public boolean offer(T element, long timeout, TimeUnit unit) {
        discard(1);
        return true;  // Always succeeds
    }

    @Override
    public void putAll(Collection<T> elements) {
        discard(elements.size());
    }

    @Override
    public int offerAll(Collection<T> elements) {
        discard(elements.size());
        return elements.size();  // All "accepted"
    }

    /**
     * Counts discarded elements for {@code messages_discarded} and {@code throughput_per_sec}.
     *
     * @param count the number of elements discarded
     */
    private void discard(int count) {
        messageCount.addAndGet(count);
        recordThroughput(count);
    }

    /**
     * {@inheritDoc}
     * <p>
     * Always returns an empty batch after sleeping for the requested timeout.
     * No data is ever stored or returned.
     *
     * @param maxSize ignored (no data to return)
     * @param timeout time to sleep before returning
     * @param unit    time unit for the timeout parameter
     * @return an always-empty {@link StreamingBatch}
     * @throws InterruptedException if interrupted while sleeping
     */
    @Override
    public StreamingBatch<T> receiveBatch(int maxSize, long timeout, TimeUnit unit) throws InterruptedException {
        // Block for the requested timeout (simulates waiting for data that never comes)
        Thread.sleep(unit.toMillis(timeout));
        return new EmptyStreamingBatch<>();
    }

    /**
     * A StreamingBatch that is always empty. Used by NullQueue which never has data.
     */
    private static class EmptyStreamingBatch<T> implements StreamingBatch<T> {
        @Override
        public int size() {
            return 0;
        }

        @Override
        public Iterator<T> iterator() {
            return Collections.emptyIterator();
        }

        @Override
        public void commit() {
            // No-op
        }

        @Override
        public void close() {
            // No-op
        }
    }
}
