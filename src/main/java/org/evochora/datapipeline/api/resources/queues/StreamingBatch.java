package org.evochora.datapipeline.api.resources.queues;

/**
 * A batch of messages received from a queue, supporting lazy iteration and explicit acknowledgment.
 * <p>
 * A batch passes through three steps:
 * <ol>
 *   <li><strong>Receive:</strong> The queue hands the messages out; no other consumer receives
 *       them while the batch is open</li>
 *   <li><strong>Process:</strong> Caller iterates messages one at a time via {@link #iterator()}</li>
 *   <li><strong>Acknowledge:</strong> {@link #commit()} confirms processing; the queue drops the
 *       messages</li>
 * </ol>
 * <p>
 * <strong>Streaming semantics:</strong> A queue that holds its messages in serialized form
 * deserializes them in {@link #iterator()}, one at a time, so that only one
 * <em>deserialized</em> message resides on the Java heap at any time. How many
 * <em>serialized</em> message bodies are on the heap meanwhile is up to the implementation.
 * <p>
 * <strong>Failure handling:</strong> If {@link #close()} is called without a prior
 * {@link #commit()}, the batch is rolled back: the queue takes its messages back and delivers
 * them again.
 * Using try-with-resources ensures automatic rollback on exceptions:
 * <pre>
 * try (StreamingBatch&lt;T&gt; batch = queue.receiveBatch(10, 30, SECONDS)) {
 *     if (batch.size() == 0) continue;
 *     storage.writeChunkBatchStreaming(batch.iterator());
 *     batch.commit(); // Only reached on success
 * } // close() rolls back if commit() was not called
 * </pre>
 * <p>
 * <strong>Thread safety:</strong> A StreamingBatch instance is NOT thread-safe. It must be
 * consumed by the same thread that received it.
 *
 * @param <T> The type of messages in the batch
 */
public interface StreamingBatch<T> extends Iterable<T>, AutoCloseable {

    /**
     * Returns the number of messages in this batch.
     * <p>
     * This count is known immediately after {@link IInputQueueResource#receiveBatch} returns,
     * before any iteration begins. It reflects the number of messages received from the queue,
     * not the number of messages already iterated.
     *
     * @return the number of messages in this batch (0 if empty)
     */
    int size();

    /**
     * Acknowledges all messages in this batch: the queue drops them and delivers none of them
     * again.
     * <p>
     * This must be called exactly once, after all messages have been successfully processed.
     * After commit, {@link #close()} becomes a no-op.
     *
     * @throws RuntimeException if the acknowledgment does not reach the queue. Callers should let
     *         this propagate: the batch is rolled back on {@link #close()}, and the queue delivers
     *         the messages again.
     */
    void commit();

    /**
     * Releases this batch, rolling back unacknowledged messages for redelivery.
     * <p>
     * If {@link #commit()} was called, this is a no-op. Otherwise the queue takes all messages
     * of this batch back and delivers them again, to this consumer or to another one.
     * <p>
     * Rollback failures are logged but not thrown: a caller cannot recover from them.
     */
    @Override
    void close();
}
