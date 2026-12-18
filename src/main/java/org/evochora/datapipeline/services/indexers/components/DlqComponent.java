package org.evochora.datapipeline.services.indexers.components;

import com.google.protobuf.Message;
import org.evochora.datapipeline.api.contracts.SystemContracts;
import org.evochora.datapipeline.api.resources.queues.IDeadLetterQueueResource;
import org.evochora.datapipeline.api.resources.topics.TopicMessage;

import java.util.ArrayList;
import java.util.List;

/**
 * Component for moving a batch to a dead letter queue once it has failed more than
 * {@code maxRetries} times.
 * <p>
 * The failures are counted by the indexer's {@link RetryCountComponent}; this component decides
 * on the count the indexer hands it whether the batch is moved, and moves it. A batch that is
 * moved is acknowledged by the indexer and never indexed.
 * <p>
 * <strong>Thread Safety:</strong> This component is <strong>NOT thread-safe</strong>
 * and must not be accessed concurrently by multiple threads. It is designed for
 * single-threaded use within one service instance.
 * <p>
 * <strong>Competing Consumer Pattern:</strong> Multiple service instances (competing
 * consumers) each have their own {@code DlqComponent} instance. The
 * {@link IDeadLetterQueueResource} IS thread-safe and shared by all consumers.
 * <p>
 * <strong>Usage Pattern:</strong> Each {@code AbstractBatchIndexer} instance creates
 * its own {@code DlqComponent} in {@code createComponents()}. Components are never
 * shared between service instances or threads.
 *
 * @param <T> The payload type of the topic messages this component moves to the DLQ
 * @param <ACK> The acknowledgment token type of those topic messages (implementation-specific)
 */
public class DlqComponent<T extends Message, ACK> {
    private final IDeadLetterQueueResource<T> dlq;
    private final int maxRetries;
    private final String indexerName;
    
    /**
     * Creates DLQ component.
     * <p>
     * The indexer name is used for metadata in DeadLetterMessage to identify
     * which service moved the message to DLQ.
     *
     * @param dlq Dead letter queue resource (must not be null)
     * @param maxRetries Number of failures a batch may have before it is moved (must not be
     *                   negative; 0 moves a batch at its first failure)
     * @param indexerName Name of indexer for metadata (must not be null/blank)
     * @throws IllegalArgumentException if any parameter is invalid
     */
    public DlqComponent(IDeadLetterQueueResource<T> dlq,
                        int maxRetries,
                        String indexerName) {
        if (dlq == null) {
            throw new IllegalArgumentException("DLQ must not be null");
        }
        if (maxRetries < 0) {
            throw new IllegalArgumentException("MaxRetries must not be negative");
        }
        if (indexerName == null || indexerName.isBlank()) {
            throw new IllegalArgumentException("Indexer name must not be null or blank");
        }
        
        this.dlq = dlq;
        this.maxRetries = maxRetries;
        this.indexerName = indexerName;
    }
    
    /**
     * Decides whether a batch that has failed the given number of times is moved to the DLQ.
     *
     * @param failureCount how often the batch has failed, as the {@link RetryCountComponent}
     *                     returned it
     * @return true if the count exceeds {@code maxRetries}
     */
    public boolean shouldMoveToDlq(int failureCount) {
        return failureCount > maxRetries;
    }
    
    /**
     * Move message to DLQ with error metadata.
     * <p>
     * Wraps original message in DeadLetterMessage with error details
     * and retry count. Uses existing DLQ resource infrastructure.
     * <p>
     * Neither the move nor the count of the batch is reported or cleared here: the indexer does
     * both once the move is done. A failure of the write is not handled here either: it is the
     * indexer's failure.
     *
     * @param message Original topic message (must not be null)
     * @param error Exception that caused the failure (may be null)
     * @param retries How often the batch has failed, as the {@link RetryCountComponent} counted it
     * @throws InterruptedException if the DLQ write is interrupted
     * @throws IllegalArgumentException if message is null
     * @throws RuntimeException if the DLQ refuses the message
     */
    public void moveToDlq(TopicMessage<T, ACK> message,
                          Exception error,
                          int retries) throws InterruptedException {
        if (message == null) {
            throw new IllegalArgumentException("message must not be null");
        }

        // Build stack trace (limit to 10 lines)
        List<String> stackTraceLines = new ArrayList<>();
        if (error != null) {
            for (StackTraceElement element : error.getStackTrace()) {
                stackTraceLines.add(element.toString());
                if (stackTraceLines.size() >= 10) break;
            }
        }

        // Build DLQ message (reuse existing DeadLetterMessage protocol!)
        SystemContracts.DeadLetterMessage dlqMsg = 
            SystemContracts.DeadLetterMessage.newBuilder()
                .setOriginalMessage(message.payload().toByteString())
                .setMessageType(message.payload().getClass().getName())
                .setFailureReason(error != null 
                    ? error.getClass().getName() + ": " + error.getMessage()
                    : "Unknown error")
                .setRetryCount(retries)
                .setSourceService(indexerName)
                .setFirstFailureTimeMs(System.currentTimeMillis())  // Approximation
                .setLastFailureTimeMs(System.currentTimeMillis())
                .addAllStackTraceLines(stackTraceLines)
                .build();

        dlq.put(dlqMsg);
    }
}
