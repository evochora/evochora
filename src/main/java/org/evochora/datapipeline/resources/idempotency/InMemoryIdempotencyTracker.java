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
 * than {@code max-keys} keys.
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
 * is, within the last {@code max-keys} keys marked; how long that window lasts follows from the rate
 * at which keys are marked.
 * <p>
 * <strong>Memory Usage:</strong> {@link #estimateWorstCaseMemory(SimulationParameters)} reports
 * the memory the tracker takes with {@code max-keys} keys tracked.
 * <p>
 * <strong>Limitations:</strong>
 * <ul>
 *   <li>Not suitable for distributed/multi-instance deployments</li>
 *   <li>Data lost on process restart</li>
 *   <li>False negatives possible if same key appears after &gt;max-keys messages</li>
 * </ul>
 *
 * @param <K> The type of the idempotency key.
 */
public class InMemoryIdempotencyTracker<K> extends AbstractResource implements IIdempotencyTracker<K>, IMemoryEstimatable {

    /**
     * The settings of an {@link InMemoryIdempotencyTracker}, read from its {@code settings} block. Every setting
     * is required; the shipped values stand in {@code reference.conf}.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    private static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
        private static final String MAX_KEYS = KEYS.add("max-keys");
        private static final String INITIAL_CAPACITY = KEYS.add("initial-capacity");

        /** The number of keys the tracker holds before it evicts the oldest one; at least 1. */
        private final int maxKeys;

        /** The number of keys the set of keys has room for from the start; at least 1. */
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
     * @param settings the resource's settings, as {@link Settings} reads them
     * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, unknown, of the wrong type or out
     *                                       of its range
     */
    public InMemoryIdempotencyTracker(String name, Config settings) {
        this(name, new Settings(ConfigReader.ofEntry(settings, Settings.KEYS)));
    }

    private InMemoryIdempotencyTracker(String name, Settings settings) {
        super(name);
        this.maxKeys = settings.maxKeys;

        // Create ring buffer for FIFO eviction
        this.ringBuffer = new Object[maxKeys];
        
        // Create HashSet for O(1) duplicate detection
        this.seen = new HashSet<>(settings.initialCapacity);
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
    public UsageState getUsageState() {
        // Always active (no state transitions)
        return UsageState.ACTIVE;
    }
    
    // ==================== IMemoryEstimatable ====================
    
    /**
     * {@inheritDoc}
     * <p>
     * Estimates memory for the idempotency tracker at full capacity.
     * <p>
     * The estimate multiplies {@code max-keys} by {@link #BYTES_PER_KEY}, the measured size of a
     * key as the batch indexers form it, with its ring buffer slot and its {@link HashSet} entry.
     * <p>
     * This estimate is independent of simulation parameters since the tracker
     * has a fixed maximum size regardless of environment size.
     */
    @Override
    public List<MemoryEstimate> estimateWorstCaseMemory(SimulationParameters params) {
        long totalBytes = (long) maxKeys * BYTES_PER_KEY;

        String explanation = String.format(
            "%d max-keys x %d bytes/key (keys of the batch indexers: consumer group and storage path)",
            maxKeys, BYTES_PER_KEY);
        
        return List.of(new MemoryEstimate(
            getResourceName(),
            totalBytes,
            explanation,
            MemoryEstimate.Category.TRACKER
        ));
    }
}
