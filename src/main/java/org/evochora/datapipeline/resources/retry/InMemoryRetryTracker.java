package org.evochora.datapipeline.resources.retry;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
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
 *   <li><strong>Active Cleanup:</strong> {@code resetRetryCount()} and {@code markMovedToDlq()}
 *       remove the count of a message at once, so that a message that succeeds after a retry
 *       leaves no count behind</li>
 *   <li><strong>FIFO Eviction:</strong> every count takes a slot in a ring buffer of
 *       {@code maxKeys} slots; once the buffer is full, the message in the oldest slot is dropped
 *       from all maps, even if its cleanup never happened</li>
 * </ul>
 * {@link #estimateWorstCaseMemory(SimulationParameters)} reports the memory the tracker takes
 * when every slot of the ring buffer holds a different message.
 * <p>
 * <strong>Configuration Options:</strong>
 * <ul>
 *   <li><b>maxKeys</b>: Number of ring buffer slots, the most messages tracked (required, at least 1)</li>
 *   <li><b>initialCapacity</b>: Initial capacity of the maps (required, at least 1)</li>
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
     * Bytes one tracked message takes on the heap: its ring buffer slot and its entry in each of
     * {@code retryCounts}, {@code lastRetryAt} and {@code movedToDlq}. Measured.
     */
    private static final long BYTES_PER_ENTRY = 330;

    // Ring buffer for FIFO eviction
    private final Object[] ringBuffer;
    private int writeIndex = 0;
    private final int maxKeys;
    
    // Counts and marks per message, removed by active cleanup or by FIFO eviction
    private final ConcurrentHashMap<String, AtomicInteger> retryCounts;
    private final ConcurrentHashMap<String, Long> lastRetryAt;
    private final ConcurrentHashMap<String, Boolean> movedToDlq;
    
    // Metrics - zero overhead counters for monitoring
    private final AtomicLong totalRetries = new AtomicLong(0);
    private final AtomicLong totalEvictions = new AtomicLong(0);
    
    /**
     * Constructs an InMemoryRetryTracker from configuration.
     * This constructor is used by ServiceManager for resource instantiation.
     *
     * @param name    The resource name from configuration.
     * @param options The TypeSafe Config object containing tracker options: {@code maxKeys}, the
     *                number of ring buffer slots, and {@code initialCapacity}, the initial
     *                capacity of the maps; both required and at least 1.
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
        
        // Create HashMaps with configured capacity
        // Note: ConcurrentHashMap capacity is approximate (load factor applies)
        this.retryCounts = new ConcurrentHashMap<>(initialCapacity);
        this.lastRetryAt = new ConcurrentHashMap<>(initialCapacity);
        this.movedToDlq = new ConcurrentHashMap<>(initialCapacity);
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
        
        // Update timestamp
        lastRetryAt.put(messageId, System.currentTimeMillis());
        
        // Increment retry count
        int newCount = retryCounts.computeIfAbsent(messageId, k -> new AtomicInteger(0))
            .incrementAndGet();
        
        // Track in ring buffer for FIFO eviction
        evictOldestIfNeeded(messageId);
        
        totalRetries.incrementAndGet();
        return newCount;
    }
    
    @Override
    public synchronized int getRetryCount(String messageId) throws Exception {
        if (messageId == null) {
            throw new IllegalArgumentException("messageId must not be null");
        }
        
        AtomicInteger count = retryCounts.get(messageId);
        return count != null ? count.get() : 0;
    }
    
    @Override
    public synchronized void markMovedToDlq(String messageId) throws Exception {
        if (messageId == null) {
            throw new IllegalArgumentException("messageId must not be null");
        }
        
        // Mark as moved (useful for monitoring)
        movedToDlq.put(messageId, true);
        
        // Active cleanup, so that the count does not wait for FIFO eviction
        retryCounts.remove(messageId);
        lastRetryAt.remove(messageId);
    }
    
    @Override
    public synchronized void resetRetryCount(String messageId) throws Exception {
        if (messageId == null) {
            throw new IllegalArgumentException("messageId must not be null");
        }
        
        // Active cleanup
        retryCounts.remove(messageId);
        lastRetryAt.remove(messageId);
    }
    
    /**
     * FIFO eviction helper.
     * <p>
     * Called by incrementAndGetRetryCount to ensure bounded memory.
     * Evicts oldest entry if ring buffer is full.
     *
     * @param messageId Message being added to ring buffer
     */
    private void evictOldestIfNeeded(String messageId) {
        // Check if ring buffer slot is occupied
        String oldKey = (String) ringBuffer[writeIndex];
        if (oldKey != null) {
            // Evict oldest entry from all maps
            log.debug("Evicting oldest key '{}' to make space for new key '{}' (maxKeys={})", oldKey, messageId, maxKeys);
            retryCounts.remove(oldKey);
            lastRetryAt.remove(oldKey);
            movedToDlq.remove(oldKey);
            totalEvictions.incrementAndGet();
        }
        
        // Write new key to ring buffer
        ringBuffer[writeIndex] = messageId;
        
        // Advance write index (wrap around at maxKeys)
        writeIndex = (writeIndex + 1) % maxKeys;
    }
    
    
    @Override
    protected void addCustomMetrics(Map<String, Number> metrics) {
        metrics.put("tracked_messages", retryCounts.size());
        metrics.put("max_keys", maxKeys);
        metrics.put("dlq_moved_count", movedToDlq.size());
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
     * reference and one entry in each of {@code retryCounts}, {@code lastRetryAt} and
     * {@code movedToDlq}: the worst case, in which all three maps hold the same keys.
     * <p>
     * This estimate is independent of simulation parameters since the tracker
     * has a fixed maximum size regardless of environment size.
     */
    @Override
    public List<MemoryEstimate> estimateWorstCaseMemory(SimulationParameters params) {
        long totalBytes = (long) maxKeys * BYTES_PER_ENTRY;

        String explanation = String.format("%d maxKeys x %d bytes/entry (ring buffer + 3 ConcurrentHashMaps)",
            maxKeys, BYTES_PER_ENTRY);
        
        return List.of(new MemoryEstimate(
            getResourceName(),
            totalBytes,
            explanation,
            MemoryEstimate.Category.TRACKER
        ));
    }
}
