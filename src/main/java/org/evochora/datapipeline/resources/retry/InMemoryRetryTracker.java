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
 *       {@code maxKeys} slots at its first failure; a further failure raises its count and takes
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
 * <strong>Configuration Options:</strong>
 * <ul>
 *   <li><b>maxKeys</b>: Number of ring buffer slots, the most distinct messages tracked (required, at least 1)</li>
 *   <li><b>initialCapacity</b>: Initial capacity of the map of counts (required, at least 1)</li>
 * </ul>
 * <p>
 * <strong>Thread Safety:</strong> All methods are synchronized for thread-safe access
 * from multiple competing consumers.
 * <p>
 * <strong>Limitation:</strong> Retry counts are lost on restart.
 */
public class InMemoryRetryTracker extends AbstractResource implements IRetryTracker, IMemoryEstimatable {
    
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
     * @param options The TypeSafe Config object containing tracker options: {@code maxKeys}, the
     *                number of ring buffer slots, and {@code initialCapacity}, the initial
     *                capacity of the map of counts; both required and at least 1.
     * @throws IllegalArgumentException if {@code maxKeys} or {@code initialCapacity} is missing
     *                                  or smaller than 1
     */
    public InMemoryRetryTracker(String name, Config options) {
        super(name, options);

        String owner = "Retry tracker '" + name + "'";
        ConfigReader reader = new ConfigReader(owner, options);
        this.maxKeys = atLeastOne(owner, "maxKeys", reader.requiredInt("maxKeys"));
        int initialCapacity = atLeastOne(owner, "initialCapacity", reader.requiredInt("initialCapacity"));
        
        // Create ring buffer for FIFO eviction
        this.ringBuffer = new Object[maxKeys];
        
        // Create the map with configured capacity
        // Note: ConcurrentHashMap capacity is approximate (load factor applies)
        this.retryCounts = new ConcurrentHashMap<>(initialCapacity);
    }
    
    private static int atLeastOne(String owner, String key, int value) {
        if (value < 1) {
            throw new IllegalArgumentException(owner + ": setting '" + key + "' must be at least 1, but was " + value);
        }
        return value;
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
                log.debug("Evicting oldest key '{}' to make space for new key '{}' (maxKeys={})", oldKey, messageId, maxKeys);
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
    public UsageState getUsageState(String usageType) {
        // Always active (no state transitions)
        return UsageState.ACTIVE;
    }
    
    // ==================== IMemoryEstimatable ====================
    
    /**
     * {@inheritDoc}
     * <p>
     * Estimates memory for the retry tracker at full capacity.
     * <p>
     * The estimate multiplies {@code maxKeys} by {@link #BYTES_PER_ENTRY}, one ring buffer
     * reference and one entry in {@code retryCounts}: the worst case, in which every slot belongs
     * to a counted message.
     * <p>
     * This estimate is independent of simulation parameters since the tracker
     * has a fixed maximum size regardless of environment size.
     */
    @Override
    public List<MemoryEstimate> estimateWorstCaseMemory(SimulationParameters params) {
        long totalBytes = (long) maxKeys * BYTES_PER_ENTRY;

        String explanation = String.format("%d maxKeys x %d bytes/entry (ring buffer + 1 ConcurrentHashMap)",
            maxKeys, BYTES_PER_ENTRY);
        
        return List.of(new MemoryEstimate(
            getResourceName(),
            totalBytes,
            explanation,
            MemoryEstimate.Category.TRACKER
        ));
    }
}
