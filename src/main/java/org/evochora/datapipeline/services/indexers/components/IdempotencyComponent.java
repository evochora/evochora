package org.evochora.datapipeline.services.indexers.components;

import org.evochora.datapipeline.api.resources.IIdempotencyTracker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Component that recognises a message an indexer has already processed.
 * <p>
 * Wraps {@link IIdempotencyTracker} with indexer-specific context. With it, an indexer skips a
 * message that is delivered to it again and can report the redelivery. What is recognised is the
 * message, by its id, and not the batch it announces: a batch that is written once more, as a
 * continued run writes the batch it continues from, is announced by a new message and is
 * processed again. The database is right either way: the indexers write with MERGE, so a batch
 * that is processed twice changes nothing.
 * <p>
 * <strong>Thread Safety:</strong> This component is <strong>NOT thread-safe</strong>
 * and must not be accessed concurrently by multiple threads. It is designed for
 * single-threaded use within one service instance.
 * <p>
 * <strong>Competing Consumer Pattern:</strong> Multiple service instances (competing
 * consumers) each have their own {@code IdempotencyComponent} instance. The underlying
 * {@link IIdempotencyTracker} resource IS thread-safe and coordinates duplicate
 * detection across all consumers.
 * <p>
 * <strong>Usage Pattern:</strong> Each {@code AbstractBatchIndexer} instance creates
 * its own {@code IdempotencyComponent} in {@code createComponents()}. Components are
 * never shared between service instances or threads.
 * <p>
 * <strong>Optional:</strong> an indexer without a bound tracker processes a message that is
 * delivered again a second time.
 * <p>
 * <strong>Critical Safety:</strong> {@link #markProcessed(String)} must ONLY be called
 * AFTER successful ACK to prevent data loss with buffering. See implementation in
 * {@code AbstractBatchIndexer.ackCompletedBatches()}.
 */
public class IdempotencyComponent {
    private static final Logger log = LoggerFactory.getLogger(IdempotencyComponent.class);
    
    private final IIdempotencyTracker<String> tracker;
    private final String consumerGroup;
    
    /**
     * Creates idempotency component.
     * <p>
     * The consumer group of the indexer's topic reader scopes the idempotency tracking: the
     * readers of one group compete for the batches, and each batch is processed once for the
     * group. Consumer groups that share the tracker resource track the same message ids
     * independently.
     *
     * @param tracker Database capability for idempotency tracking (must not be null)
     * @param consumerGroup Consumer group of the indexer's topic reader, the tracking scope
     *                      (must not be null/blank)
     * @throws IllegalArgumentException if tracker is null or consumerGroup is null/blank
     */
    public IdempotencyComponent(IIdempotencyTracker<String> tracker, String consumerGroup) {
        if (tracker == null) {
            throw new IllegalArgumentException("Tracker must not be null");
        }
        if (consumerGroup == null || consumerGroup.isBlank()) {
            throw new IllegalArgumentException("Consumer group must not be null or blank");
        }
        this.tracker = tracker;
        this.consumerGroup = consumerGroup;
    }
    
    /**
     * Checks if a message was already processed.
     * <p>
     * This is a performance optimization to skip storage reads for a message delivered again.
     * Even if this returns false, MERGE statements ensure no duplicates in database.
     * <p>
     * If the tracker fails (e.g. database error), returns false as safe default.
     * MERGE will handle duplicates anyway.
     *
     * @param messageId The id of the message (must not be null)
     * @return true if the message was already processed, false otherwise or on error
     * @throws IllegalArgumentException if messageId is null
     */
    public boolean isProcessed(String messageId) {
        if (messageId == null) {
            throw new IllegalArgumentException("messageId must not be null");
        }
        
        try {
            // Scoped by the consumer group, so that consumer groups track independently
            String scopedKey = consumerGroup + ":" + messageId;
            return tracker.isProcessed(scopedKey);
        } catch (Exception e) {
            // If tracker fails, assume NOT processed (safe default)
            // MERGE will handle duplicates anyway
            log.debug("Idempotency check failed for message {}, assuming not processed: {}", 
                     messageId, e.getMessage());
            return false;
        }
    }
    
    /**
     * Marks a message as processed.
     * <p>
     * <strong>CRITICAL:</strong> Should ONLY be called after ticks are flushed to database
     * AND after message is ACKed. This ensures future redeliveries can be skipped
     * (performance optimization).
     * <p>
     * <strong>Correct order:</strong> Read → Buffer → Flush → ACK → markProcessed()
     * <p>
     * <strong>Wrong order:</strong> Read → Buffer → markProcessed() → Crash → Data loss!
     * <p>
     * If marking fails (e.g. database error), logs but continues. This is not critical
     * because MERGE ensures correctness even without tracking.
     *
     * @param messageId The id of the message (must not be null)
     * @throws IllegalArgumentException if messageId is null
     */
    public void markProcessed(String messageId) {
        if (messageId == null) {
            throw new IllegalArgumentException("messageId must not be null");
        }
        
        try {
            // Scoped by the consumer group, so that consumer groups track independently
            String scopedKey = consumerGroup + ":" + messageId;
            tracker.markProcessed(scopedKey);
        } catch (Exception e) {
            // If marking fails, log but continue (not critical)
            // MERGE ensures correctness even without tracking
            log.debug("Failed to mark message {} as processed: {}", messageId, e.getMessage());
        }
    }
}

