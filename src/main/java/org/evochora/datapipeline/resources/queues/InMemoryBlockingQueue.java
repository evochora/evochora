package org.evochora.datapipeline.resources.queues;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.evochora.datapipeline.api.memory.IMemoryEstimatable;
import org.evochora.datapipeline.api.memory.MemoryEstimate;
import org.evochora.datapipeline.api.memory.SimulationParameters;
import org.evochora.datapipeline.api.resources.IWrappedResource;
import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.api.resources.queues.IInputQueueResource;
import org.evochora.datapipeline.api.resources.queues.IOutputQueueResource;
import org.evochora.datapipeline.api.resources.queues.StreamingBatch;
import org.evochora.util.ConfigReader;

import com.typesafe.config.Config;

/**
 * A thread-safe, in-memory, bounded queue resource based on {@link ArrayBlockingQueue}.
 * This class serves as the core implementation for a queue that can be shared between
 * different services in the data pipeline. It implements the necessary interfaces to
 * provide contextual wrappers, monitoring, and both input/output queue operations.
 *
 * @param <T> The type of elements held in this queue.
 */
public class InMemoryBlockingQueue<T> extends AbstractQueueResource<T> implements IInputQueueResource<T>, IOutputQueueResource<T>, IMemoryEstimatable {

    /**
     * The settings of an {@link InMemoryBlockingQueue}, read from its {@code settings} block. Every
     * setting is required; the shipped values stand in {@code reference.conf}.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    static final class Settings {

        private static final ConfigReader.Keys KEYS =
            new ConfigReader.Keys(AbstractQueueResource.Settings.KEYS);
        private static final String CAPACITY = KEYS.add("capacity");
        private static final String COALESCING_DELAY_MS = KEYS.add("coalescing-delay-ms");
        private static final String DISABLE_TIMESTAMPS = KEYS.add("disable-timestamps");
        private static final String ESTIMATED_BYTES_PER_ITEM = KEYS.add("estimated-bytes-per-item");

        /** The number of elements the queue holds before a producer has to wait. */
        final int capacity;

        /**
         * The milliseconds a consumer waits for further elements after the first one of a batch, when
         * no other element waits; 0 for no wait.
         */
        final int coalescingDelayMs;

        /** Whether the queue leaves its throughput uncounted. */
        final boolean disableTimestamps;

        /**
         * The bytes of one element the memory estimate assumes; 0 takes the size of a chunk as the
         * simulation's parameters give it.
         */
        final long estimatedBytesPerItem;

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
            capacity = reader.requiredInt(CAPACITY, 1);
            coalescingDelayMs = reader.requiredInt(COALESCING_DELAY_MS, 0);
            disableTimestamps = reader.requiredBoolean(DISABLE_TIMESTAMPS);
            estimatedBytesPerItem = reader.requiredLong(ESTIMATED_BYTES_PER_ITEM, 0);
            base = new AbstractQueueResource.Settings(reader);
        }
    }

    private final ArrayBlockingQueue<TimestampedObject<T>> queue;
    private final int capacity;
    private final boolean disableTimestamps;

    // Lock to ensure receiveBatch is atomic across competing consumers
    // This GUARANTEES non-overlapping consecutive batch ranges
    private final Object drainLock = new Object();
    private final int coalescingDelayMs;

    // Bytes per element for the memory estimate; 0 takes SimulationParameters.estimateBytesPerChunk().
    // Set for queues that hold no chunks, such as one that holds SimulationMetadata.
    private final long estimatedBytesPerItem;

    /**
     * Constructs an InMemoryBlockingQueue with the specified name and configuration.
     *
     * @param name   The name of the resource.
     * @param config the resource's settings, as {@link Settings} reads them
     * @throws IllegalArgumentException if a setting is missing or out of its range
     * @throws com.typesafe.config.ConfigException.WrongType if a setting has the wrong type
     */
    public InMemoryBlockingQueue(String name, Config config) {
        this(name, new Settings(new ConfigReader("Queue resource '" + name + "'", config, Settings.KEYS)));
    }

    private InMemoryBlockingQueue(String name, Settings settings) {
        super(name, settings.base);
        this.capacity = settings.capacity;
        this.coalescingDelayMs = settings.coalescingDelayMs;
        this.disableTimestamps = settings.disableTimestamps;
        this.estimatedBytesPerItem = settings.estimatedBytesPerItem;
        this.queue = new ArrayBlockingQueue<>(capacity);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public int offerAll(Collection<T> elements) {
        if (elements == null) {
            throw new NullPointerException("elements collection cannot be null");
        }
        int count = 0;
        for (T element : elements) {
            if (element == null) {
                throw new NullPointerException("collection cannot contain null elements");
            }
            // Directly use the underlying non-blocking queue's offer method.
            if (this.queue.offer(new TimestampedObject<>(element))) {
                if (!disableTimestamps) {
                    recordThroughput();
                }
                count++;
            } else {
                // Queue is full, stop trying to add more.
                break;
            }
        }
        return count;
    }

    /**
     * {@inheritDoc}
     * <p>
     * {@code WAITING} while the queue holds no element, else {@code ACTIVE}.
     */
    @Override
    protected UsageState getReadUsageState() {
        return queue.isEmpty() ? UsageState.WAITING : UsageState.ACTIVE;
    }

    /**
     * {@inheritDoc}
     * <p>
     * {@code WAITING} while the queue is full, else {@code ACTIVE}.
     */
    @Override
    protected UsageState getWriteUsageState() {
        return queue.remainingCapacity() == 0 ? UsageState.WAITING : UsageState.ACTIVE;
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
        metrics.put("capacity", capacity);
        metrics.put("current_size", queue.size());
    }

    // ==================== IInputQueueResource ====================

    /**
     * {@inheritDoc}
     * <p>
     * Eagerly drains items from the internal queue into a list and returns them
     * as an {@link InMemoryStreamingBatch}. The drain is synchronized via
     * {@link #drainLock} to guarantee non-overlapping consecutive batch ranges
     * across competing consumers.
     * <p>
     * <strong>Note:</strong> InMemoryBlockingQueue holds all items on heap regardless,
     * so no streaming heap benefit applies here. The streaming benefit is specific to
     * off-heap brokers like Artemis.
     * <p>
     * An interrupt during the coalescing delay ends only the delay: the elements already taken
     * are returned, since this queue cannot deliver them again, and the interrupt flag is set
     * again for the caller.
     *
     * @param maxSize maximum number of elements to receive
     * @param timeout maximum time to wait for at least one element
     * @param unit    time unit for the timeout parameter
     * @return a {@link StreamingBatch} containing 0 to {@code maxSize} elements (never null)
     * @throws InterruptedException if interrupted while waiting for the first element
     */
    @Override
    public StreamingBatch<T> receiveBatch(int maxSize, long timeout, TimeUnit unit) throws InterruptedException {
        synchronized (drainLock) {
            // First, attempt a non-blocking drain
            List<T> items = new ArrayList<>();
            drainAvailableItems(items, maxSize);

            if (!items.isEmpty() || timeout == 0) {
                return new InMemoryStreamingBatch<>(items);
            }

            // Queue was empty — wait for at least ONE element to arrive
            TimestampedObject<T> tsObject = queue.poll(timeout, unit);
            if (tsObject == null) {
                return new InMemoryStreamingBatch<>(Collections.emptyList());
            }
            items.add(tsObject.object);
            if (!disableTimestamps && tsObject.timestamp != null) {
                recordThroughput();
            }

            // ADAPTIVE COALESCING: Only wait if the batch has room and the queue is STILL empty (producer is slow)
            boolean queueStillEmpty = queue.isEmpty();
            if (items.size() < maxSize && coalescingDelayMs > 0 && queueStillEmpty) {
                try {
                    Thread.sleep(coalescingDelayMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }

            // Drain remaining available items
            drainAvailableItems(items, maxSize - 1);

            return new InMemoryStreamingBatch<>(items);
        }
    }

    /**
     * Drains up to {@code maxElements} immediately available items from the internal queue.
     */
    private void drainAvailableItems(List<T> target, int maxElements) {
        ArrayList<TimestampedObject<T>> drained = new ArrayList<>();
        queue.drainTo(drained, maxElements);
        for (TimestampedObject<T> tsObject : drained) {
            target.add(tsObject.object);
            if (!disableTimestamps && tsObject.timestamp != null) {
                recordThroughput();
            }
        }
    }

    // ==================== IOutputQueueResource ====================

    /**
     * {@inheritDoc}
     * This implementation adds an element and records its timestamp for throughput calculation.
     */
    @Override
    public boolean offer(T element) {
        boolean success = queue.offer(new TimestampedObject<>(element));
        if (success && !disableTimestamps) {
            recordThroughput();
        }
        return success;
    }

    /**
     * {@inheritDoc}
     * This implementation adds an element and records its timestamp for throughput calculation.
     */
    @Override
    public void put(T element) throws InterruptedException {
        queue.put(new TimestampedObject<>(element, disableTimestamps));
        if (!disableTimestamps) {
            recordThroughput();
        }
    }

    /**
     * {@inheritDoc}
     * This implementation adds an element and records its timestamp for throughput calculation.
     */
    @Override
    public boolean offer(T element, long timeout, TimeUnit unit) throws InterruptedException {
        boolean success = queue.offer(new TimestampedObject<>(element), timeout, unit);
        if (success && !disableTimestamps) {
            recordThroughput();
        }
        return success;
    }

    /**
     * {@inheritDoc}
     * This implementation iterates through the collection and calls {@link #put(Object)} for each element,
     * ensuring each addition is timestamped for accurate throughput metrics.
     */
    @Override
    public void putAll(Collection<T> elements) throws InterruptedException {
        for (T element : elements) {
            put(element);
        }
    }

    /**
     * An internal wrapper class to associate a timestamp with each object in the queue.
     * This is used for calculating throughput.
     * @param <T> The type of the object being timestamped.
     */
    private static class TimestampedObject<T> {
        final T object;
        final Instant timestamp;

        TimestampedObject(T object) {
            this.object = object;
            this.timestamp = Instant.now();
        }

        TimestampedObject(T object, boolean skipTimestamp) {
            this.object = object;
            this.timestamp = skipTimestamp ? null : Instant.now();
        }
    }

    /**
     * A StreamingBatch backed by an eagerly-drained list.
     * <p>
     * For in-memory queues, commit/close are no-ops since there is no broker
     * to acknowledge or roll back to. Items are removed from the internal
     * {@link ArrayBlockingQueue} during the drain and cannot be "returned".
     */
    private static class InMemoryStreamingBatch<T> implements StreamingBatch<T> {
        private final List<T> items;

        InMemoryStreamingBatch(List<T> items) {
            this.items = items;
        }

        @Override
        public int size() {
            return items.size();
        }

        @Override
        public Iterator<T> iterator() {
            return items.iterator();
        }

        @Override
        public void commit() {
            // No-op: in-memory queue has no crash recovery mechanism
        }

        @Override
        public void close() {
            // No-op: items are already removed from the queue during drain
        }
    }

    // ==================== IMemoryEstimatable ====================

    /**
     * {@inheritDoc}
     * <p>
     * Estimates memory for a queue at full capacity with worst-case item sizes.
     * <p>
     * <strong>Calculation:</strong> capacity × bytesPerItem (100% occupancy)
     * <p>
     * If {@code estimated-bytes-per-item} is configured, uses that value for item size estimation.
     * Otherwise, assumes each item is a TickDataChunk and uses {@link SimulationParameters#estimateBytesPerChunk()}.
     * <p>
     * This is a worst-case estimate assuming:
     * <ul>
     *   <li>Queue is completely full</li>
     *   <li>Each item has the estimated size (TickData default, or custom override)</li>
     * </ul>
     */
    @Override
    public List<MemoryEstimate> estimateWorstCaseMemory(SimulationParameters params) {
        // Use custom estimation if configured, otherwise assume TickDataChunk
        // (After delta compression, main queue holds chunks, not individual ticks)
        long bytesPerItem = estimatedBytesPerItem > 0
                ? estimatedBytesPerItem
                : params.estimateBytesPerChunk();
        long totalBytes = (long) capacity * bytesPerItem;

        // Add overhead for TimestampedObject wrapper (~32 bytes per entry)
        long wrapperOverhead = (long) capacity * 32;
        totalBytes += wrapperOverhead;

        String itemType = estimatedBytesPerItem > 0 ? "item (custom)" : "chunk";
        String explanation = String.format("%d capacity x %s/%s + %s wrapper overhead",
            capacity,
            SimulationParameters.formatBytes(bytesPerItem),
            itemType,
            SimulationParameters.formatBytes(wrapperOverhead));

        return List.of(new MemoryEstimate(
            getResourceName(),
            totalBytes,
            explanation,
            MemoryEstimate.Category.QUEUE
        ));
    }

    /**
     * Returns the configured capacity of this queue.
     * <p>
     * Exposed for memory estimation and monitoring purposes.
     *
     * @return The maximum number of elements this queue can hold.
     */
    public int getCapacity() {
        return capacity;
    }
}
