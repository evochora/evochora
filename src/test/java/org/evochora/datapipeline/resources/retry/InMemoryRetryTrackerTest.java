package org.evochora.datapipeline.resources.retry;

import com.typesafe.config.ConfigFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.evochora.util.InvalidConfigurationException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Unit tests for InMemoryRetryTracker.
 * <p>
 * Tests focus on retry counting, FIFO eviction, thread-safety, and metrics.
 */
@Tag("unit")
class InMemoryRetryTrackerTest {
    
    private InMemoryRetryTracker tracker;
    
    @BeforeEach
    void setup() {
        tracker = tracker(100);  // Small size for testing FIFO
    }
    
    @Test
    void testIncrementAndGetRetryCount_NewMessage() throws Exception {
        // When: Increment retry count for new message
        int count = tracker.incrementAndGetRetryCount("batch-001");
        
        // Then: Returns 1 (first failure)
        assertThat(count).isEqualTo(1);
    }
    
    @Test
    void testIncrementAndGetRetryCount_ExistingMessage() throws Exception {
        // Given: Message with existing retry count
        tracker.incrementAndGetRetryCount("batch-001");
        tracker.incrementAndGetRetryCount("batch-001");
        
        // When: Increment again
        int count = tracker.incrementAndGetRetryCount("batch-001");
        
        // Then: Returns 3 (third failure)
        assertThat(count).isEqualTo(3);
    }
    
    @Test
    void testGetRetryCount_NonExistent() throws Exception {
        // When: Get retry count for non-existent message
        int count = tracker.getRetryCount("batch-999");
        
        // Then: Returns 0
        assertThat(count).isEqualTo(0);
    }
    
    @Test
    void testMarkMovedToDlq() throws Exception {
        // Given: Message with retry count
        tracker.incrementAndGetRetryCount("batch-001");
        assertThat(tracker.getRetryCount("batch-001")).isEqualTo(1);
        
        // When: Mark as moved to DLQ
        tracker.markMovedToDlq("batch-001");
        
        // Then: Retry count should be cleared (active cleanup!)
        assertThat(tracker.getRetryCount("batch-001")).isEqualTo(0);
    }
    
    @Test
    void testResetRetryCount() throws Exception {
        // Given: Message with retry count
        tracker.incrementAndGetRetryCount("batch-001");
        tracker.incrementAndGetRetryCount("batch-001");
        assertThat(tracker.getRetryCount("batch-001")).isEqualTo(2);
        
        // When: Reset retry count (after successful processing)
        tracker.resetRetryCount("batch-001");
        
        // Then: Count should be cleared (active cleanup!)
        assertThat(tracker.getRetryCount("batch-001")).isEqualTo(0);
    }
    
    @Test
    void testFIFO_Eviction_OldestRemoved() throws Exception {
        // Given: Tracker with max-keys=100
        InMemoryRetryTracker smallTracker = tracker(10);
        
        // Fill to capacity: batch-0 to batch-9
        for (int i = 0; i < 10; i++) {
            smallTracker.incrementAndGetRetryCount("batch-" + i);
        }
        
        // Verify oldest (batch-0) still present
        assertThat(smallTracker.getRetryCount("batch-0")).isEqualTo(1);
        
        // When: Add one more (should evict batch-0)
        smallTracker.incrementAndGetRetryCount("batch-10");
        
        // Then: Oldest entry evicted via FIFO (Safety Net!)
        assertThat(smallTracker.getRetryCount("batch-0")).isEqualTo(0);
        assertThat(smallTracker.getRetryCount("batch-10")).isEqualTo(1);
        assertThat(smallTracker.getRetryCount("batch-1")).isEqualTo(1);  // Still present
    }
    
    @Test
    void testConcurrency_MultipleThreads() throws Exception {
        // Given: Tracker and concurrent executors
        InMemoryRetryTracker sharedTracker = tracker(10000);
        ExecutorService executor = Executors.newFixedThreadPool(10);
        CountDownLatch latch = new CountDownLatch(100);
        AtomicInteger errors = new AtomicInteger(0);
        
        try {
            // When: 100 threads increment same counter concurrently
            for (int i = 0; i < 100; i++) {
                executor.submit(() -> {
                    try {
                        sharedTracker.incrementAndGetRetryCount("shared-batch");
                    } catch (Exception e) {
                        errors.incrementAndGet();
                    } finally {
                        latch.countDown();
                    }
                });
            }
            
            // Wait for all threads to complete
            latch.await(5, TimeUnit.SECONDS);
            
            // Then: Counter should be exactly 100 (thread-safe!)
            assertThat(sharedTracker.getRetryCount("shared-batch")).isEqualTo(100);
            assertThat(errors.get()).isEqualTo(0);
            
        } finally {
            executor.shutdownNow();
        }
    }
    
    @Test
    void testMetrics() throws Exception {
        // Given: Some retry activity
        tracker.incrementAndGetRetryCount("batch-001");
        tracker.incrementAndGetRetryCount("batch-001");
        tracker.incrementAndGetRetryCount("batch-002");
        tracker.markMovedToDlq("batch-001");  // Cleanup + mark as DLQ
        tracker.resetRetryCount("batch-002");  // Cleanup after success
        
        // When: Get metrics
        var metrics = tracker.getMetrics();
        
        // Then: Verify metrics are tracked
        assertThat(metrics).containsKey("tracked_messages");
        assertThat(metrics).containsKey("dlq_moved_count");
        assertThat(metrics).containsKey("total_retries");
        assertThat(metrics).containsKey("capacity_utilization_percent");
        
        // Verify cleanup worked (both entries removed)
        assertThat(metrics.get("tracked_messages")).isEqualTo(0);
        assertThat(metrics.get("dlq_moved_count")).isEqualTo(1L);
        assertThat(metrics.get("total_retries")).isEqualTo(3L);  // 2 + 1 increments
    }
    
    @Test
    void testActiveCleanup_RemovesEntriesImmediately() throws Exception {
        // Given: Message with retry count
        tracker.incrementAndGetRetryCount("batch-001");
        tracker.incrementAndGetRetryCount("batch-002");
        assertThat(tracker.getRetryCount("batch-001")).isEqualTo(1);
        assertThat(tracker.getRetryCount("batch-002")).isEqualTo(1);
        
        // When: Reset one, move one to DLQ (both should cleanup)
        tracker.resetRetryCount("batch-001");
        tracker.markMovedToDlq("batch-002");
        
        // Then: Both entries should be removed (active cleanup!)
        assertThat(tracker.getRetryCount("batch-001")).isEqualTo(0);
        assertThat(tracker.getRetryCount("batch-002")).isEqualTo(0);
    }
    
    @Test
    void testFIFO_Eviction_MetricsTracked() throws Exception {
        // Given: Tracker with small capacity
        InMemoryRetryTracker smallTracker = tracker(5);
        
        // Fill to capacity + 3 more (should trigger 3 evictions)
        for (int i = 0; i < 8; i++) {
            smallTracker.incrementAndGetRetryCount("batch-" + i);
        }
        
        // When: Get metrics
        var metrics = smallTracker.getMetrics();
        
        // Then: Evictions should be tracked
        assertThat(metrics.get("total_evictions")).isEqualTo(3L);
        assertThat(metrics.get("tracked_messages")).isEqualTo(5);  // Max capacity
        assertThat(metrics.get("capacity_utilization_percent")).isEqualTo(100.0);
    }

    /**
     * A message moved to the dead letter queue leaves its slot behind; when that slot comes up
     * for eviction, it does not take the newer count of the same message with it.
     */
    @Test
    void aMessageMovedToTheDlqCannotEraseANewerCountThroughItsOldSlot() throws Exception {
        InMemoryRetryTracker smallTracker = tracker(3);
        smallTracker.incrementAndGetRetryCount("batch-a");
        smallTracker.markMovedToDlq("batch-a");
        smallTracker.incrementAndGetRetryCount("batch-a");
        smallTracker.incrementAndGetRetryCount("batch-b");

        // The ring wraps to the slot batch-a had before it was moved
        smallTracker.incrementAndGetRetryCount("batch-c");

        assertThat(smallTracker.getRetryCount("batch-a")).isEqualTo(1);
    }

    /**
     * A message whose count was cleared leaves its slot behind; when that slot comes up for
     * eviction, it does not take the newer count of the same message with it.
     */
    @Test
    void aClearedMessageCannotEraseANewerCountThroughItsOldSlot() throws Exception {
        InMemoryRetryTracker smallTracker = tracker(3);
        smallTracker.incrementAndGetRetryCount("batch-a");
        smallTracker.resetRetryCount("batch-a");
        smallTracker.incrementAndGetRetryCount("batch-a");
        smallTracker.incrementAndGetRetryCount("batch-b");

        // The ring wraps to the slot batch-a had before it was cleared
        smallTracker.incrementAndGetRetryCount("batch-c");

        assertThat(smallTracker.getRetryCount("batch-a")).isEqualTo(1);
    }

    /** The estimate is the measured size of an entry, once per key. */
    @Test
    void theEstimateIsMaxKeysTimesTheMeasuredSizeOfAnEntry() {
        InMemoryRetryTracker configured = new InMemoryRetryTracker("indexer-retry",
            ConfigFactory.parseString("max-keys = 1000, initial-capacity = 1000"));

        assertThat(configured.estimateWorstCaseMemory(null).getFirst().estimatedBytes()).isEqualTo(1000L * 270);
    }

    /** A tracker of the given size, built from its configuration as the program builds it. */
    private static InMemoryRetryTracker tracker(int maxKeys) {
        return new InMemoryRetryTracker("test-retry-tracker",
            ConfigFactory.parseString("max-keys = " + maxKeys + ", initial-capacity = " + maxKeys));
    }

    @Test
    void aMissingSettingIsNamed() {
        assertThatThrownBy(() -> new InMemoryRetryTracker("indexer-retry", ConfigFactory.parseString("initial-capacity = 10")))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'max-keys' is missing");
    }

    @Test
    void aSizeBelowOneIsRejected() {
        assertThatThrownBy(() -> new InMemoryRetryTracker("indexer-retry",
                ConfigFactory.parseString("max-keys = 10, initial-capacity = 0")))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'initial-capacity' must be at least 1, but was 0");
    }

    @Test
    void anUnknownSettingIsNamed() {
        assertThatThrownBy(() -> new InMemoryRetryTracker("indexer-retry",
                ConfigFactory.parseString("max-keys = 10, initial-capacity = 10, maxKeys = 10")))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("unknown setting 'maxKeys'. Known settings: initial-capacity, max-keys");
    }
}
