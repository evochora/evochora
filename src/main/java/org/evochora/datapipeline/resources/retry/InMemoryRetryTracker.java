package org.evochora.datapipeline.resources.retry;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import org.evochora.datapipeline.api.memory.IMemoryEstimatable;
import org.evochora.datapipeline.api.memory.MemoryEstimate;
import org.evochora.datapipeline.api.memory.SimulationParameters;
import org.evochora.datapipeline.api.resources.IRetryTracker;
import org.evochora.datapipeline.resources.AbstractResource;
import org.evochora.util.ConfigReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.typesafe.config.Config;

/**
 * Retry tracker that keeps its counts on the heap. The services of the process that are bound to
 * the same tracker share its counts.
 * <p>
 * <strong>Memory Management:</strong>
 * <ul>
 *   <li><strong>One slot per message:</strong> a message takes a slot in a ring buffer of
 *       {@code max-keys} slots at its first failure; a further failure raises its count and takes
 *       no slot</li>
 *   <li><strong>Active Cleanup:</strong> {@code resetRetryCount()} and {@code markMovedToDlq()}
 *       remove the count of a message at once, so that a message that succeeds after a retry
 *       leaves no count behind. Its slot stays in the ring buffer as a stale one: it belongs to no
 *       count any more, and a later count of the same message takes a slot of its own</li>
 *   <li><strong>FIFO Eviction:</strong> once the buffer is full, the slot a new message takes is
 *       the oldest one; if it is still the slot of a counted message, that message is dropped
 *       from the map of counts, even if its cleanup never happened. A stale slot drops nothing</li>
 * </ul>
 * {@link #estimateWorstCaseMemory(SimulationParameters)} reports the memory the tracker takes
 * when every slot of the ring buffer holds a different counted message.
 * <p>
 * <strong>Thread Safety:</strong> All methods are synchronized for thread-safe access
 * from multiple competing consumers.
 * <p>
 * <strong>Limitation:</strong> Retry counts are lost on restart.
 */
public class InMemoryRetryTracker extends AbstractResource implements IRetryTracker, IMemoryEstimatable {

    /**
     * The settings of an {@link InMemoryRetryTracker}, read from its {@code settings} block. Every setting
     * is required; the shipped values stand in {@code reference.conf}.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    private static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
        private static final String MAX_KEYS = KEYS.add("max-keys");
        private static final String INITIAL_CAPACITY = KEYS.add("initial-capacity");

        /** The number of slots of the ring buffer, the most distinct messages tracked; at least 1. */
        private final int maxKeys;

        /** The number of keys the map of counts has room for from the start; at least 1. */
        private final int initialCapacity;

        /**
         * Reads the settings from the block of the resource.
         *
         * @param reader the reader of the block
         * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, of the wrong type or out of
         *                                       its range; the message names the setting
         */
        private Settings(ConfigReader reader) {
            maxKeys = reader.requiredInt(MAX_KEYS, 1);
            initialCapacity = reader.requiredInt(INITIAL_CAPACITY, 1);
        }
    }

    private static final Logger log = LoggerFactory.getLogger(InMemoryRetryTracker.class);
    
    /**
     * Bytes one tracked message takes on the heap: its ring buffer slot and its entry in
     * {@code retryCounts}. Measured.
     */
    private static final long BYTES_PER_ENTRY = 270;

    // Ring buffer for FIFO eviction
    private final Object[] ringBuffer;
    private int writeIndex = 0;
    private final int maxKeys;
    
    // Count and slot per message; removed by active cleanup or by FIFO eviction
    private final ConcurrentHashMap<String, Count> retryCounts;
    
    // Metrics - zero overhead counters for monitoring
    private final AtomicLong totalRetries = new AtomicLong(0);
    private final AtomicLong totalEvictions = new AtomicLong(0);
    private final AtomicLong totalMovedToDlq = new AtomicLong(0);

    /** The failures of a counted message and the ring buffer slot it took at its first one. */
    private static final class Count {
        private final int slot;
        private int failures;

        private Count(int slot) {
            this.slot = slot;
        }
    }
    
    /**
     * Constructs an InMemoryRetryTracker from configuration.
     * This constructor is used by ServiceManager for resource instantiation.
     *
     * @param name    The resource name from configuration.
     * @param settings the resource's settings, as {@link Settings} reads them
     * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, unknown, of the wrong type or out
     *                                       of its range
     */
    public InMemoryRetryTracker(String name, Config settings) {
        this(name, new Settings(ConfigReader.ofEntry(settings, Settings.KEYS)));
    }

    private InMemoryRetryTracker(String name, Settings settings) {
        super(name);
        this.maxKeys = settings.maxKeys;
        
        // Create ring buffer for FIFO eviction
        this.ringBuffer = new Object[maxKeys];
        
        // Create the map with configured capacity
        // Note: ConcurrentHashMap capacity is approximate (load factor applies)
        this.retryCounts = new ConcurrentHashMap<>(settings.initialCapacity);
    }
    
    @Override
    public synchronized int incrementAndGetRetryCount(String messageId) throws Exception {
        if (messageId == null) {
            throw new IllegalArgumentException("messageId must not be null");
        }
        
        // A message takes a slot at its first failure only
        Count count = retryCounts.get(messageId);
        if (count == null) {
            count = new Count(takeSlot(messageId));
            retryCounts.put(messageId, count);
        }
        count.failures++;

        totalRetries.incrementAndGet();
        return count.failures;
    }
    
    @Override
    public synchronized int getRetryCount(String messageId) throws Exception {
        if (messageId == null) {
            throw new IllegalArgumentException("messageId must not be null");
        }
        
        Count count = retryCounts.get(messageId);
        return count != null ? count.failures : 0;
    }
    
    @Override
    public synchronized void markMovedToDlq(String messageId) throws Exception {
        if (messageId == null) {
            throw new IllegalArgumentException("messageId must not be null");
        }
        
        totalMovedToDlq.incrementAndGet();

        // Active cleanup, so that the count does not wait for FIFO eviction; the slot goes stale
        retryCounts.remove(messageId);
    }
    
    @Override
    public synchronized void resetRetryCount(String messageId) throws Exception {
        if (messageId == null) {
            throw new IllegalArgumentException("messageId must not be null");
        }
        
        // Active cleanup; the slot goes stale
        retryCounts.remove(messageId);
    }
    
    /**
     * Takes the next slot of the ring buffer for a message's first failure.
     * <p>
     * Once the buffer is full, the next slot is the oldest one. If it is still the slot of a
     * counted message, that message is evicted; a stale slot, whose message was cleared since,
     * evicts nothing, so that it cannot remove a newer count of the same message.
     *
     * @param messageId Message being added to ring buffer
     * @return the slot the message takes
     */
    private int takeSlot(String messageId) {
        int slot = writeIndex;
        String oldKey = (String) ringBuffer[slot];
        if (oldKey != null) {
            Count oldCount = retryCounts.get(oldKey);
            if (oldCount != null && oldCount.slot == slot) {
                log.debug("Evicting oldest key '{}' to make space for new key '{}' (max-keys={})", oldKey, messageId, maxKeys);
                retryCounts.remove(oldKey);
                totalEvictions.incrementAndGet();
            }
        }

        ringBuffer[slot] = messageId;
        writeIndex = (slot + 1) % maxKeys;
        return slot;
    }
    
    
    /**
     * {@inheritDoc}
     * <p>
     * {@code dlq_moved_count} is how many messages were moved to the dead letter queue since the
     * tracker was created; {@code tracked_messages} is how many messages have a count now.
     */
    @Override
    protected void addCustomMetrics(Map<String, Number> metrics) {
        metrics.put("tracked_messages", retryCounts.size());
        metrics.put("max_keys", maxKeys);
        metrics.put("dlq_moved_count", totalMovedToDlq.get());
        metrics.put("total_retries", totalRetries.get());
        metrics.put("total_evictions", totalEvictions.get());
        
        // Calculate capacity utilization
        double utilization = (retryCounts.size() * 100.0) / maxKeys;
        metrics.put("capacity_utilization_percent", utilization);
    }
    
    @Override
    public UsageState getUsageState() {
        // Always active (no state transitions)
        return UsageState.ACTIVE;
    }
    
    // ==================== IMemoryEstimatable ====================
    
    /**
     * {@inheritDoc}
     * <p>
     * Estimates memory for the retry tracker at full capacity.
     * <p>
     * The estimate multiplies {@code max-keys} by {@link #BYTES_PER_ENTRY}, one ring buffer
     * reference and one entry in {@code retryCounts}: the worst case, in which every slot belongs
     * to a counted message.
     * <p>
     * This estimate is independent of simulation parameters since the tracker
     * has a fixed maximum size regardless of environment size.
     */
    @Override
    public List<MemoryEstimate> estimateWorstCaseMemory(SimulationParameters params) {
        long totalBytes = (long) maxKeys * BYTES_PER_ENTRY;

        String explanation = String.format("%d max-keys x %d bytes/entry (ring buffer + 1 ConcurrentHashMap)",
            maxKeys, BYTES_PER_ENTRY);
        
        return List.of(new MemoryEstimate(
            getResourceName(),
            totalBytes,
            explanation,
            MemoryEstimate.Category.TRACKER
        ));
    }
}
