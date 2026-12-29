package org.evochora.datapipeline.services;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.evochora.datapipeline.api.contracts.SystemContracts;
import org.evochora.datapipeline.api.contracts.SystemContracts.DummyMessage;
import org.evochora.datapipeline.api.resources.IIdempotencyTracker;
import org.evochora.datapipeline.api.resources.queues.IDeadLetterQueueResource;
import org.evochora.datapipeline.api.resources.queues.IInputQueueResource;
import org.evochora.datapipeline.api.services.Ports;
import org.evochora.datapipeline.api.services.Ports.Port;
import org.evochora.datapipeline.api.services.ServiceBindings;
import org.evochora.datapipeline.api.services.ServiceBindings.BoundPorts;
import org.evochora.datapipeline.utils.monitoring.SlidingWindowCounter;
import org.evochora.util.ConfigReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.typesafe.config.Config;

/**
 * A generic dummy consumer service that receives messages from an input queue with
 * optional idempotency guarantees and dead letter queue support.
 * It serves as a test service and a reference implementation for production-ready message processing.
 *
 * <h2>Resources:</h2>
 * <ul>
 *   <li><b>input</b>: IInputQueueResource&lt;T&gt; - Required input queue</li>
 *   <li><b>idempotency-tracker</b>: IIdempotencyTracker&lt;Integer&gt; - Optional idempotency tracker</li>
 *   <li><b>dlq</b>: IDeadLetterQueueResource&lt;T&gt; - Optional dead letter queue</li>
 * </ul>
 *
 * @param <T> The type of messages consumed from the input queue
 */
public class DummyConsumerService<T> extends AbstractService {

    /** The ports of this service. */
    private static final Ports PORTS = new Ports();
    private static final Port<IInputQueueResource<?>> INPUT = PORTS.add("input", IInputQueueResource.class);
    private static final Port<IIdempotencyTracker<Integer>> IDEMPOTENCY_TRACKER =
        PORTS.add("idempotency-tracker", IIdempotencyTracker.class);
    private static final Port<IDeadLetterQueueResource<?>> DLQ = PORTS.add("dlq", IDeadLetterQueueResource.class);

    /**
     * The settings of a {@link DummyConsumerService}, read from its {@code settings} block. Every setting is
     * required; the shipped values stand in {@code reference.conf}.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    private static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys(AbstractService.Settings.KEYS);
        private static final String PROCESSING_DELAY = KEYS.add("processing-delay");
        private static final String LOG_RECEIVED_MESSAGES = KEYS.add("log-received-messages");
        private static final String MAX_MESSAGES = KEYS.add("max-messages");
        private static final String METRICS_WINDOW = KEYS.add("metrics-window");
        private static final String MAX_RETRIES = KEYS.add("max-retries");

        /** The milliseconds the service waits for every message, as if it were working on it. */
        private final long processingDelayMs;

        /** Whether every received message is logged at DEBUG. */
        private final boolean logReceivedMessages;

        /** The messages after which the service stops; -1 for no limit. */
        private final long maxMessages;

        /** The milliseconds over which the throughput metric is averaged; whole seconds, at least one. */
        private final long metricsWindowMs;

        /** The attempts at a message after which it is given up. */
        private final int maxRetries;

        /** The settings every service has. */
        private final AbstractService.Settings base;

        /**
         * Reads the settings from the block of the service.
         *
         * @param reader the reader of the block
         * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, of the wrong type or out of
         *                                       its range; the message names the setting
         */
        private Settings(ConfigReader reader) {
            processingDelayMs = reader.requiredDuration(PROCESSING_DELAY, 0);
            logReceivedMessages = reader.requiredBoolean(LOG_RECEIVED_MESSAGES);
            maxMessages = reader.requiredLong(MAX_MESSAGES);
            metricsWindowMs = reader.requiredDuration(METRICS_WINDOW, TimeUnit.SECONDS, 1000,
                SlidingWindowCounter.MAX_WINDOW_MS);
            maxRetries = reader.requiredInt(MAX_RETRIES);
            base = new AbstractService.Settings(reader);
        }
    }

    private static final Logger logger = LoggerFactory.getLogger(DummyConsumerService.class);

    private final IInputQueueResource<T> inputQueue;
    private final IDeadLetterQueueResource<T> deadLetterQueue;
    private final long processingDelayMs;
    private final boolean logReceivedMessages;
    private final long maxMessages;
    private final int maxRetries;

    private final IIdempotencyTracker<Integer> idempotencyTracker;
    private final AtomicLong messagesReceived = new AtomicLong(0);
    private final AtomicLong messagesDuplicate = new AtomicLong(0);
    private final AtomicLong messagesRetried = new AtomicLong(0);
    private final AtomicLong messagesSentToDLQ = new AtomicLong(0);
    private final SlidingWindowCounter throughputCounter;
    private final Map<Integer, RetryInfo> retryTracker = new HashMap<>();

    /**
     * Constructs the consumer from its settings and resolves its queue resources.
     * <p>
     * The idempotency tracker and the dead letter queue are optional. Without a tracker no
     * duplicate detection takes place; without a dead letter queue a message that exhausts its
     * retries is lost and only reported through a warning and a recorded operational error.
     *
     * @param name      The name of the service instance.
     * @param settings  The settings of the service, as {@link Settings} reads them.
     * @param bindings the bindings of the service, which this constructor binds to its ports
     * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, unknown or out of its range,
     *                                       or a port the service needs is not bound
     */
    public DummyConsumerService(String name, Config settings, ServiceBindings bindings) {
        this(name, new Settings(ConfigReader.ofEntry(settings, Settings.KEYS)), bindings.bind(PORTS));
    }

    private DummyConsumerService(String name, Settings settings, BoundPorts ports) {
        super(name, settings.base, ports);
        this.processingDelayMs = settings.processingDelayMs;
        this.logReceivedMessages = settings.logReceivedMessages;
        this.maxMessages = settings.maxMessages;
        this.maxRetries = settings.maxRetries;
        this.throughputCounter = new SlidingWindowCounter(settings.metricsWindowMs);

        // Get required resources
        @SuppressWarnings("unchecked")
        IInputQueueResource<T> queue = (IInputQueueResource<T>) required(INPUT);
        this.inputQueue = queue;

        // Get optional resources
        this.idempotencyTracker = optional(IDEMPOTENCY_TRACKER)
                .map(t -> {
                    logger.debug("Idempotency tracker configured for service '{}'", name);
                    return t;
                })
                .orElseGet(() -> {
                    logger.debug("No idempotency tracker configured for service '{}' - duplicate detection disabled", name);
                    return null;
                });

        @SuppressWarnings("unchecked")
        IDeadLetterQueueResource<T> dlq = (IDeadLetterQueueResource<T>) optional(DLQ)
                .map(d -> {
                    String dlqName = d.getResourceName();
                    logger.debug("Dead Letter Queue configured for service '{}': {}", name, dlqName);
                    return d;
                })
                .orElseGet(() -> {
                    logger.warn("No Dead Letter Queue configured for service '{}' - failed messages will be logged only", name);
                    return null;
                });
        this.deadLetterQueue = dlq;
    }

    /**
     * Tracks retry information for a message.
     */
    private static class RetryInfo {
        final Instant firstAttempt;
        Instant lastAttempt;
        int attemptCount;

        RetryInfo() {
            this.firstAttempt = Instant.now();
            this.lastAttempt = this.firstAttempt;
            this.attemptCount = 1;
        }

        void recordRetry() {
            this.lastAttempt = Instant.now();
            this.attemptCount++;
        }
    }

    @Override
    protected void run() throws InterruptedException {
        long messageCounter = 0;
        while (!isStopRequested() && (maxMessages == -1 || messageCounter < maxMessages)) {
            checkPause();

            T message = null;
            try (var batch = inputQueue.receiveBatch(1, 500, TimeUnit.MILLISECONDS)) {
                if (batch.size() == 0) {
                    continue; // Timeout - loop back to check isStopRequested()
                }
                message = batch.iterator().next();

                messagesReceived.incrementAndGet();
                int messageId = extractMessageId(message);

                // Check for duplicate (idempotency) if tracker is configured
                if (idempotencyTracker != null && idempotencyTracker.isProcessed(messageId)) {
                    messagesDuplicate.incrementAndGet();
                    logger.debug("Skipping duplicate message with ID: {}", messageId);
                    batch.commit();
                    continue;
                }

                // Process the message
                processMessage(message);
                messageCounter++;

                batch.commit();

                // The attempts are forgotten only once the commit has succeeded: a message whose commit
                // fails is delivered again and has to reach the dead letter queue like any other failure
                retryTracker.remove(messageId);

                // Mark as processed AFTER successful commit.
                // This ensures failed messages are fully retried on redelivery.
                if (idempotencyTracker != null) {
                    idempotencyTracker.markProcessed(messageId);
                }

                // Check if we've reached the max message limit
                if (maxMessages != -1 && messageCounter >= maxMessages) {
                    logger.info("Reached max message limit of {}. Stopping service.", maxMessages);
                    break;
                }

            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                logger.debug("Consumer service interrupted while waiting for message");
                break;
            } catch (Exception e) {
                handleProcessingError(message, e);
            }
        }
        if (maxMessages != -1 && messageCounter >= maxMessages) {
            logger.info("Reached max message limit of {}. Stopping service.", maxMessages);
        }
    }

    /**
     * Extracts a unique message ID for tracking purposes.
     * For DummyMessage, uses getId(). For other types, uses hashCode().
     */
    private int extractMessageId(T message) {
        if (message instanceof DummyMessage) {
            return ((DummyMessage) message).getId();
        }
        return message.hashCode();
    }

    /**
     * Processes a message. Override this method to implement actual business logic.
     *
     * @param message The message to process.
     * @throws Exception if processing fails.
     */
    protected void processMessage(T message) throws Exception {
        throughputCounter.recordCount();

        if (logReceivedMessages) {
            int messageId = extractMessageId(message);
            String content = (message instanceof DummyMessage)
                    ? ((DummyMessage) message).getContent()
                    : message.getClass().getSimpleName();
            logger.debug("Processing message ID={}: {}", messageId, content);
        }

        if (processingDelayMs > 0) {
            Thread.sleep(processingDelayMs);
        }

        // Actual processing would go here
        // For the dummy service, we just simulate processing
    }

    /**
     * Handles processing errors with retry logic and DLQ support.
     *
     * @param message The message that failed processing (may be null if error occurred before message retrieval).
     * @param error   The exception that occurred.
     */
    private void handleProcessingError(T message, Exception error) {
        if (message == null) {
            logger.warn("Error receiving message from queue");
            recordError("PROCESSING_ERROR", "Error receiving message from queue", "null message");
            return;
        }

        int messageId = extractMessageId(message);
        logger.warn("Failed to process message ID={}", messageId);
        recordError("PROCESSING_ERROR", "Error processing message", String.format("Message ID: %d", messageId));

        // Track retry attempts
        RetryInfo retryInfo = retryTracker.computeIfAbsent(messageId, k -> new RetryInfo());
        retryInfo.recordRetry();

        if (retryInfo.attemptCount >= maxRetries) {
            // Exceeded retry limit - send to DLQ
            sendToDeadLetterQueue(message, retryInfo, error);
            retryTracker.remove(messageId);
            // Remove from idempotency tracker if configured
            if (idempotencyTracker != null) {
                idempotencyTracker.remove(messageId);
            }
        } else {
            // Will retry on next poll
            messagesRetried.incrementAndGet();
            logger.debug("Message ID={} will be retried (attempt {}/{})",
                    messageId, retryInfo.attemptCount, maxRetries);
        }
    }

    /**
     * Sends a failed message to the Dead Letter Queue.
     * Only supports protobuf Message types for DLQ serialization.
     *
     * @param message   The message that failed processing.
     * @param retryInfo Retry tracking information.
     * @param error     The exception that caused the failure.
     */
    private void sendToDeadLetterQueue(T message, RetryInfo retryInfo, Exception error) {
        if (deadLetterQueue == null) {
            int messageId = extractMessageId(message);
            logger.warn("Message ID={} exceeded retry limit but no DLQ configured, message will be lost", messageId);
            recordError("DLQ_NOT_CONFIGURED", "Message lost - no DLQ configured", String.format("Message ID: %d", messageId));
            return;
        }

        try {
            // Build stack trace from exception
            java.util.List<String> stackTraceLines = new java.util.ArrayList<>();
            for (StackTraceElement element : error.getStackTrace()) {
                stackTraceLines.add(element.toString());
                if (stackTraceLines.size() >= 10) break; // Limit stack trace size
            }

            int messageId = extractMessageId(message);

            // Check if message is a protobuf Message for serialization
            com.google.protobuf.ByteString originalBytes;
            if (message instanceof com.google.protobuf.Message) {
                originalBytes = ((com.google.protobuf.Message) message).toByteString();
            } else {
                // For non-protobuf messages, use empty bytes
                originalBytes = com.google.protobuf.ByteString.EMPTY;
                logger.warn("Message type {} is not a protobuf Message - DLQ will contain empty originalMessage",
                        message.getClass().getName());
            }

            SystemContracts.DeadLetterMessage dlqMessage = SystemContracts.DeadLetterMessage.newBuilder()
                    .setOriginalMessage(originalBytes)
                    .setMessageType(message.getClass().getName())
                    .setFirstFailureTimeMs(retryInfo.firstAttempt.toEpochMilli())
                    .setLastFailureTimeMs(retryInfo.lastAttempt.toEpochMilli())
                    .setRetryCount(retryInfo.attemptCount)
                    .setFailureReason(error.getClass().getName() + ": " + error.getMessage())
                    .setSourceService(serviceName)
                    .setSourceQueue(inputQueue.getResourceName())
                    .addAllStackTraceLines(stackTraceLines)
                    .build();

            deadLetterQueue.offer(dlqMessage);
            messagesSentToDLQ.incrementAndGet();
            logger.warn("Message ID={} sent to Dead Letter Queue after {} attempts", messageId, retryInfo.attemptCount);

        } catch (Exception dlqError) {
            int messageId = extractMessageId(message);
            logger.warn("Failed to send message ID={} to Dead Letter Queue, message may be lost", messageId);
            recordError(
                "DLQ_SEND_FAILED",
                "Failed to send message to Dead Letter Queue",
                String.format("Message ID=%d", messageId)
            );
        }
    }

    @Override
    protected void addCustomMetrics(Map<String, Number> metrics) {
        super.addCustomMetrics(metrics);
        
        metrics.put("messages_received", messagesReceived.get());
        metrics.put("messages_duplicate", messagesDuplicate.get());
        metrics.put("messages_retried", messagesRetried.get());
        metrics.put("messages_sent_to_dlq", messagesSentToDLQ.get());
        metrics.put("messages_in_retry", retryTracker.size());
        metrics.put("idempotency_tracker_size", idempotencyTracker != null ? idempotencyTracker.size() : 0);
        metrics.put("throughput_per_sec", throughputCounter.getRate());
    }
}