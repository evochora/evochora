package org.evochora.datapipeline.services.indexers.components;

import org.evochora.datapipeline.api.resources.IRetryTracker;

/**
 * Counts how often a batch has failed in one consumer group of indexers.
 * <p>
 * The count lets the indexer tell the first failure of a batch from a further attempt, report a
 * batch that is processed after it had failed, and decide when a batch is moved to a dead letter
 * queue. The counts live in a shared {@link IRetryTracker}, so that the competing consumers of
 * one consumer group count together. Its keys are formed from the consumer group and the batch,
 * so that consumer groups which share the tracker resource share no count: the unit counted is a
 * batch for a consumer group.
 * <p>
 * A failure of the tracker itself is not handled here: every operation lets the tracker's
 * exception out, and the indexer decides what it means for the batch.
 * <p>
 * <strong>Thread Safety:</strong> This component is <strong>NOT thread-safe</strong>; each
 * indexer instance creates its own. The tracker behind it is thread-safe and shared.
 */
public class RetryCountComponent {

    private final IRetryTracker tracker;
    private final String consumerGroup;

    /**
     * Creates a retry count component.
     *
     * @param tracker       the shared retry tracker (must not be null)
     * @param consumerGroup the consumer group of the indexer's topic reader, the scope of its
     *                      counts (must not be null/blank)
     * @throws IllegalArgumentException if tracker is null or consumerGroup is null/blank
     */
    public RetryCountComponent(IRetryTracker tracker, String consumerGroup) {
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
     * Records a failure of a batch and returns how often it has failed now.
     *
     * @param batchId batch identifier, the storage path (must not be null)
     * @return the number of failures of the batch, 1 at the first
     * @throws IllegalArgumentException if batchId is null
     * @throws Exception if the tracker fails; the failure is then not counted
     */
    public int recordFailure(String batchId) throws Exception {
        return tracker.incrementAndGetRetryCount(scopedKey(batchId));
    }

    /**
     * Returns how often a batch has failed so far.
     *
     * @param batchId batch identifier, the storage path (must not be null)
     * @return the number of failures of the batch, 0 if it has not failed
     * @throws IllegalArgumentException if batchId is null
     * @throws Exception if the tracker fails
     */
    public int failureCount(String batchId) throws Exception {
        return tracker.getRetryCount(scopedKey(batchId));
    }

    /**
     * Forgets the failures of a batch that has been processed.
     *
     * @param batchId batch identifier, the storage path (must not be null)
     * @throws IllegalArgumentException if batchId is null
     * @throws Exception if the tracker fails; the count then stays until the tracker evicts it
     */
    public void clear(String batchId) throws Exception {
        tracker.resetRetryCount(scopedKey(batchId));
    }

    /**
     * Forgets the failures of a batch that has been moved to a dead letter queue, and lets the
     * tracker count it as moved.
     *
     * @param batchId batch identifier, the storage path (must not be null)
     * @throws IllegalArgumentException if batchId is null
     * @throws Exception if the tracker fails; the count then stays until the tracker evicts it
     */
    public void clearAfterMoveToDlq(String batchId) throws Exception {
        tracker.markMovedToDlq(scopedKey(batchId));
    }

    private String scopedKey(String batchId) {
        if (batchId == null) {
            throw new IllegalArgumentException("batchId must not be null");
        }
        return consumerGroup + ":" + batchId;
    }
}
