package org.evochora.datapipeline.services.indexers.components;

import org.evochora.datapipeline.api.resources.IRetryTracker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Counts how often a batch has failed in one indexer.
 * <p>
 * The count lets the indexer tell the first failure of a batch from a further attempt, report a
 * batch that is processed after it had failed, and decide when a batch is moved to a dead letter
 * queue. The counts live in a shared {@link IRetryTracker}, so that the competing consumers of
 * one indexer count together. Its keys are formed from the indexer's class name and the batch,
 * so that indexers which share the tracker resource share no count: the unit counted is a batch
 * for an indexer.
 * <p>
 * A failure of the tracker itself does not stop the indexer: it is logged at DEBUG, and the
 * operation answers as if nothing were known about the batch.
 * <p>
 * <strong>Thread Safety:</strong> This component is <strong>NOT thread-safe</strong>; each
 * indexer instance creates its own. The tracker behind it is thread-safe and shared.
 */
public class RetryCountComponent {
    private static final Logger log = LoggerFactory.getLogger(RetryCountComponent.class);

    private final IRetryTracker tracker;
    private final String indexerClass;

    /**
     * Creates a retry count component.
     *
     * @param tracker      the shared retry tracker (must not be null)
     * @param indexerClass class name of the indexer, the scope of its counts (must not be null/blank)
     * @throws IllegalArgumentException if tracker is null or indexerClass is null/blank
     */
    public RetryCountComponent(IRetryTracker tracker, String indexerClass) {
        if (tracker == null) {
            throw new IllegalArgumentException("Tracker must not be null");
        }
        if (indexerClass == null || indexerClass.isBlank()) {
            throw new IllegalArgumentException("Indexer class must not be null or blank");
        }
        this.tracker = tracker;
        this.indexerClass = indexerClass;
    }

    /**
     * Records a failure of a batch and returns how often it has failed now.
     * <p>
     * If the tracker fails, the answer is 1: the indexer then reports the failure as a first one,
     * as it does without a tracker, and the batch is never moved to a dead letter queue on that
     * answer.
     *
     * @param batchId batch identifier, the storage path (must not be null)
     * @return the number of failures of the batch, 1 at the first
     * @throws IllegalArgumentException if batchId is null
     */
    public int recordFailure(String batchId) {
        String key = scopedKey(batchId);
        try {
            return tracker.incrementAndGetRetryCount(key);
        } catch (Exception e) {
            log.debug("Retry tracking failed for batch {}, counting the failure as the first: {}",
                batchId, e.getMessage());
            return 1;
        }
    }

    /**
     * Returns how often a batch has failed so far.
     * <p>
     * If the tracker fails, the answer is 0.
     *
     * @param batchId batch identifier, the storage path (must not be null)
     * @return the number of failures of the batch, 0 if it has not failed or the tracker fails
     * @throws IllegalArgumentException if batchId is null
     */
    public int failureCount(String batchId) {
        String key = scopedKey(batchId);
        try {
            return tracker.getRetryCount(key);
        } catch (Exception e) {
            log.debug("Reading the retry count failed for batch {}: {}", batchId, e.getMessage());
            return 0;
        }
    }

    /**
     * Forgets the failures of a batch that has been processed.
     * <p>
     * If the tracker fails, the count stays until the tracker evicts it.
     *
     * @param batchId batch identifier, the storage path (must not be null)
     * @throws IllegalArgumentException if batchId is null
     */
    public void clear(String batchId) {
        String key = scopedKey(batchId);
        try {
            tracker.resetRetryCount(key);
        } catch (Exception e) {
            log.debug("Failed to reset retry count for batch {}: {}", batchId, e.getMessage());
        }
    }

    /**
     * Forgets the failures of a batch that has been moved to a dead letter queue, and lets the
     * tracker count it as moved.
     * <p>
     * If the tracker fails, the count stays until the tracker evicts it.
     *
     * @param batchId batch identifier, the storage path (must not be null)
     * @throws IllegalArgumentException if batchId is null
     */
    public void clearAfterMoveToDlq(String batchId) {
        String key = scopedKey(batchId);
        try {
            tracker.markMovedToDlq(key);
        } catch (Exception e) {
            log.debug("Failed to mark batch {} as moved to the dead letter queue: {}", batchId, e.getMessage());
        }
    }

    private String scopedKey(String batchId) {
        if (batchId == null) {
            throw new IllegalArgumentException("batchId must not be null");
        }
        return indexerClass + ":" + batchId;
    }
}
