package org.evochora.datapipeline.api.resources.topics;

import com.google.protobuf.Message;
import org.evochora.datapipeline.api.resources.IResource;

import java.util.concurrent.TimeUnit;

/**
 * Interface for reading messages from a topic with consumer group semantics.
 * <p>
 * <strong>Consumer Groups:</strong>
 * Multiple readers with the same consumer group share the workload (competing consumers).
 * Multiple readers with different consumer groups each receive all messages (pub/sub).
 * <p>
 * <strong>Acknowledgment:</strong>
 * Messages must be explicitly acknowledged via {@link #ack(TopicMessage)} after processing.
 * Unacknowledged messages may be redelivered (at-least-once semantics).
 * <p>
 * <strong>Thread Safety:</strong> Implementations MUST be thread-safe for concurrent operations
 * within the same consumer group.
 * <p>
 * <strong>Simulation Run Awareness:</strong> Extends {@link ISimulationRunAwareTopic} to support
 * run-specific isolation. Call {@link #setSimulationRun(String)} before reading messages.
 * <p>
 * <strong>Resource Management:</strong> Implements {@link AutoCloseable} to support both:
 * <ul>
 *   <li>Long-lived pattern: Create once, use many times, close manually (best performance)</li>
 *   <li>Try-with-resources pattern: Auto-cleanup per operation (best safety)</li>
 * </ul>
 * <p>
 * <strong>Implements:</strong> {@link IResource}, {@link ISimulationRunAwareTopic}, {@link AutoCloseable}
 *
 * @param <T> The message type (must be a Protobuf {@link Message}).
 * @param <ACK> The acknowledgment token type (implementation-specific).
 */
public interface ITopicReader<T extends Message, ACK> extends ISimulationRunAwareTopic, AutoCloseable {
    
    /**
     * Receives the next message from the topic (blocking).
     * <p>
     * This method blocks indefinitely until a message is available or the thread is interrupted.
     * A disturbance of what lies behind the topic is waited through like the absence of a message
     * (see {@link #poll(long, TimeUnit)}).
     * <p>
     * <strong>Consumer Group Semantics:</strong>
     * Only messages not yet acknowledged by this consumer group are returned.
     * Messages acknowledged by other consumer groups are still visible to this group.
     *
     * @return The next message (never null in this method).
     * @throws InterruptedException if interrupted while waiting.
     */
    TopicMessage<T, ACK> receive() throws InterruptedException;
    
    /**
     * Polls for the next message from the topic with timeout (non-blocking).
     * <p>
     * This method waits up to the specified timeout for a message to become available.
     * Returns {@code null} if no message is available within the timeout.
     * <p>
     * <strong>Disturbance:</strong> a disturbance of what lies behind the topic, such as a broker
     * that cannot be reached, is not handed to the caller. The topic keeps trying for the time of
     * the timeout and returns {@code null} then, as when no message came; it does not return
     * earlier than that, so that a caller that polls in a loop does not spin, and it may take
     * longer. The topic reports the disturbance in the log itself. A message received before a
     * disturbance may be delivered again although it was acknowledged.
     * <p>
     * <strong>Consumer Group Semantics:</strong>
     * Only messages not yet acknowledged by this consumer group are returned.
     *
     * @param timeout The maximum time to wait.
     * @param unit The time unit of the timeout.
     * @return The next message, or {@code null} if timeout expires.
     * @throws InterruptedException if interrupted while waiting.
     */
    TopicMessage<T, ACK> poll(long timeout, TimeUnit unit) throws InterruptedException;
    
    /**
     * Acknowledges that a message has been successfully processed.
     * <p>
     * After acknowledgment, the message will not be redelivered to this consumer group
     * (but remains available for other consumer groups and historical replay).
     * <p>
     * <strong>Idempotency:</strong>
     * Acknowledging the same message multiple times is safe (idempotent operation).
     *
     * @param message The message to acknowledge (must not be null).
     * @throws NullPointerException if message is null.
     */
    void ack(TopicMessage<T, ACK> message);

    /**
     * Returns the consumer group this reader reads for, as its binding names it.
     * <p>
     * The readers of one consumer group compete for the messages of the topic: each message is
     * handed to one of them. What these readers share about a message, such as how often it
     * failed or whether it was processed, belongs to the group.
     *
     * @return the consumer group, never null or blank
     */
    String getConsumerGroup();

    /**
     * Tells the topic that the caller did not process a message it received.
     * <p>
     * The topic may hand the message out again sooner than its claim timeout. This is a hint:
     * a topic that does nothing with it hands the message out again when its claim expires.
     * Other messages this reader holds unacknowledged may be handed out again with it. The
     * message must not be acknowledged afterwards.
     * <p>
     * The default does nothing.
     *
     * @param message The message that was not processed (must not be null).
     * @throws NullPointerException if message is null.
     */
    default void release(TopicMessage<T, ACK> message) {
        // A hint: the message is handed out again when its claim expires
    }
}

