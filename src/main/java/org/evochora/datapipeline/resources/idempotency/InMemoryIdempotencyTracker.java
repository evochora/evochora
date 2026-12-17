package org.evochora.datapipeline.resources.idempotency;

import com.typesafe.config.Config;
import org.evochora.datapipeline.api.memory.IMemoryEstimatable;
import org.evochora.datapipeline.api.memory.MemoryEstimate;
import org.evochora.datapipeline.api.memory.SimulationParameters;
import org.evochora.datapipeline.api.resources.IIdempotencyTracker;
import org.evochora.datapipeline.resources.AbstractResource;
import org.evochora.util.ConfigReader;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Idempotency tracker that keeps a fixed number of keys on the heap.
 * <p>
 * This implementation uses a ring buffer (Object array) for FIFO eviction combined with
 * a {@link HashSet} for O(1) duplicate detection. The ring buffer holds the keys in the order
 * they were marked, so that the oldest key is the one evicted and the tracker never holds more
 * than {@code maxKeys} keys.
 * <p>
 * <strong>Characteristics:</strong>
 * <ul>
 *   <li>Thread-safe via synchronization</li>
 *   <li>Automatic FIFO eviction via ring buffer</li>
 *   <li>O(1) operations for all methods</li>
 *   <li>No cleanup threads, no periodic scanning</li>
 *   <li>Memory-optimized: Ring buffer + HashSet</li>
 * </ul>
 * <p>
 * <strong>Window Size:</strong> a duplicate is detected only while its key is still tracked, that
 * is, within the last {@code maxKeys} keys marked; how long that window lasts follows from the rate
 * at which keys are marked.
 * <p>
 * <strong>Memory Usage:</strong> {@link #estimateWorstCaseMemory(SimulationParameters)} reports
 * the memory the tracker takes with {@code maxKeys} keys tracked.
 * <p>
 * <strong>Configuration Options:</strong>
 * <ul>
 *   <li><b>maxKeys</b>: Maximum number of keys to track (required, at least 1)</li>
 *   <li><b>initialCapacity</b>: Initial HashSet capacity (required, at least 1)</li>
 * </ul>
 * <p>
 * <strong>Limitations:</strong>
 * <ul>
 *   <li>Not suitable for distributed/multi-instance deployments</li>
 *   <li>Data lost on process restart</li>
 *   <li>False negatives possible if same key appears after &gt;maxKeys messages</li>
 * </ul>
 *
 * @param <K> The type of the idempotency key.
 */
public class InMemoryIdempotencyTracker<K> extends AbstractResource implements IIdempotencyTracker<K>, IMemoryEstimatable {

    /**
     * Bytes one tracked key takes on the heap, with its ring buffer slot and its {@link HashSet}
     * entry, for keys as the batch indexers form them: the consumer group and the storage path of
     * a batch. Measured with keys that carried the indexer's class name in place of the group,
     * which is no shorter than the shipped consumer groups; other keys take another size.
     */
    private static final long BYTES_PER_KEY = 224;

    // Ring buffer for FIFO eviction (explicit circular array)
    private final Object[] ringBuffer;
    
    // HashSet for O(1) duplicate detection
    private final HashSet<K> seen;
    
    // Current write position in ring buffer (wraps around at maxKeys)
    private int writeIndex = 0;
    
    private final int maxKeys;

    // Metrics - zero overhead counters for monitoring
    private final AtomicLong totalChecks = new AtomicLong(0);
    private final AtomicLong totalDuplicates = new AtomicLong(0);
    private final AtomicLong totalEvictions = new AtomicLong(0);

    /**
     * Constructs an InMemoryIdempotencyTracker from configuration.
     * This constructor is used by ServiceManager for resource instantiation.
     *
     * @param name    The resource name from configuration.
     * @param options The TypeSafe Config object containing tracker options.
     * @throws IllegalArgumentException if {@code maxKeys} or {@code initialCapacity} is missing
     *                                  or smaller than 1
     */
    public InMemoryIdempotencyTracker(String name, Config options) {
        super(name, options);

        String owner = "Idempotency tracker '" + name + "'";
        ConfigReader reader = new ConfigReader(owner, options);
        this.maxKeys = atLeastOne(owner, "maxKeys", reader.requiredInt("maxKeys"));
        int initialCapacity = atLeastOne(owner, "initialCapacity", reader.requiredInt("initialCapacity"));

        // Create ring buffer for FIFO eviction
        this.ringBuffer = new Object[maxKeys];
        
        // Create HashSet for O(1) duplicate detection
        this.seen = new HashSet<>(initialCapacity);
    }

    private static int atLeastOne(String owner, String key, int value) {
        if (value < 1) {
            throw new IllegalArgumentException(owner + ": setting '" + key + "' must be at least 1, but was " + value);
        }
        return value;
    }

    @Override
    public synchronized boolean isProcessed(K key) {
        totalChecks.incrementAndGet();
        boolean processed = seen.contains(key);
        if (processed) {
            totalDuplicates.incrementAndGet();
        }
        return processed;
    }

    @Override
    public synchronized boolean checkAndMarkProcessed(K key) {
        totalChecks.incrementAndGet();

        // Check if already processed
        if (seen.contains(key)) {
            // Key already exists - duplicate detected
            totalDuplicates.incrementAndGet();
            return false;
        }

        // Evict oldest key if ring buffer slot is occupied
        @SuppressWarnings("unchecked")
        K oldKey = (K) ringBuffer[writeIndex];
        if (oldKey != null) {
            seen.remove(oldKey);
            totalEvictions.incrementAndGet();
        }

        // Write new key to ring buffer and mark as seen
        ringBuffer[writeIndex] = key;
        seen.add(key);
        
        // Advance write index (wrap around at maxKeys)
        writeIndex = (writeIndex + 1) % maxKeys;
        
        return true;
    }

    @Override
    public synchronized void markProcessed(K key) {
        // Skip if already tracked
        if (seen.contains(key)) {
            return;
        }
        
        // Evict oldest key if ring buffer slot is occupied
        @SuppressWarnings("unchecked")
        K oldKey = (K) ringBuffer[writeIndex];
        if (oldKey != null) {
            seen.remove(oldKey);
            totalEvictions.incrementAndGet();
        }

        // Write new key to ring buffer and mark as seen
        ringBuffer[writeIndex] = key;
        seen.add(key);
        
        // Advance write index (wrap around at maxKeys)
        writeIndex = (writeIndex + 1) % maxKeys;
    }

    @Override
    public synchronized boolean remove(K key) {
        // Note: This doesn't remove from ring buffer, only from seen set
        // The key will eventually be overwritten by new entries
        return seen.remove(key);
    }

    @Override
    public synchronized void clear() {
        seen.clear();
        // Clear ring buffer references for GC
        for (int i = 0; i < maxKeys; i++) {
            ringBuffer[i] = null;
        }
        writeIndex = 0;
        totalEvictions.set(0);
    }

    @Override
    public synchronized long size() {
        return seen.size();
    }

    @Override
    public void cleanup() {
        // No-op: Cleanup happens automatically via FIFO eviction in ring buffer
    }

    /**
     * Gets the maximum capacity of this tracker.
     *
     * @return The maximum number of keys that can be tracked.
     */
    public int getMaxKeys() {
        return maxKeys;
    }

    /**
     * Gets the total number of evictions that have occurred.
     *
     * @return The total eviction count.
     */
    public long getTotalEvictions() {
        return totalEvictions.get();
    }

    @Override
    protected void addCustomMetrics(Map<String, Number> metrics) {
        metrics.put("total_checks", totalChecks.get());
        metrics.put("total_duplicates_detected", totalDuplicates.get());
        metrics.put("tracked_keys", size());
        metrics.put("max_keys", maxKeys);
        metrics.put("total_evictions", totalEvictions.get());
        
        // Calculate capacity utilization
        double utilization = (size() * 100.0) / maxKeys;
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
     * Estimates memory for the idempotency tracker at full capacity.
     * <p>
     * The estimate multiplies {@code maxKeys} by {@link #BYTES_PER_KEY}, the measured size of a
     * key as the batch indexers form it, with its ring buffer slot and its {@link HashSet} entry.
     * <p>
     * This estimate is independent of simulation parameters since the tracker
     * has a fixed maximum size regardless of environment size.
     */
    @Override
    public List<MemoryEstimate> estimateWorstCaseMemory(SimulationParameters params) {
        long totalBytes = (long) maxKeys * BYTES_PER_KEY;

        String explanation = String.format(
            "%d maxKeys x %d bytes/key (keys of the batch indexers: class name and storage path)",
            maxKeys, BYTES_PER_KEY);
        
        return List.of(new MemoryEstimate(
            getResourceName(),
            totalBytes,
            explanation,
            MemoryEstimate.Category.TRACKER
        ));
    }
}
