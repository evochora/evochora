package org.evochora.datapipeline.services;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.evochora.datapipeline.api.contracts.MetadataInfo;
import org.evochora.datapipeline.api.contracts.SimulationMetadata;
import org.evochora.datapipeline.api.contracts.SystemContracts;
import org.evochora.datapipeline.api.resources.IResource;
import org.evochora.datapipeline.api.resources.queues.IDeadLetterQueueResource;
import org.evochora.datapipeline.api.resources.queues.IInputQueueResource;
import org.evochora.datapipeline.api.resources.storage.IBatchStorageWrite;
import org.evochora.datapipeline.api.resources.storage.StoragePath;
import org.evochora.datapipeline.api.resources.topics.ITopicWriter;
import org.evochora.util.CauseChain;
import org.evochora.util.ConfigReader;

import com.google.protobuf.ByteString;
import com.typesafe.config.Config;

/**
 * One-shot service that persists a single SimulationMetadata message to storage
 * and publishes a notification to the metadata topic.
 * <p>
 * MetadataPersistenceService follows the one-shot pattern:
 * <ul>
 *   <li>Starts at simulation initialization</li>
 *   <li>Blocks waiting for the single metadata message from SimulationEngine</li>
 *   <li>Persists message to storage, trying again until it is written or, with a dead letter
 *       queue, given up</li>
 *   <li>Publishes MetadataInfo notification to topic for event-driven indexing</li>
 *   <li>Stops itself after successful processing (thread terminates)</li>
 * </ul>
 * <p>
 * Until the metadata is written, the run cannot be resumed or forked and is not indexed. A write
 * that fails is tried again after a wait that doubles with every attempt, up to
 * {@code maxRetryBackoffMs}. The first failure is logged as WARN and recorded, further ones at
 * DEBUG, and a write that succeeds after failures is logged at INFO.
 * <ul>
 *   <li><strong>Without a dead letter queue</strong> the metadata is never given up: it is tried
 *       until it is written. Metadata without a simulation run ID can never be written; the
 *       service ends in ERROR on it.</li>
 *   <li><strong>With a dead letter queue</strong> (resource {@code dlq}) the metadata is given up
 *       once it has failed more than {@code maxRetries} times, and so is metadata without a
 *       simulation run ID: it is handed to the dead letter queue, the input message is committed
 *       and the service ends. The giving up is a WARN with a recorded error.</li>
 * </ul>
 * <p>
 * <strong>Shutdown:</strong> an attempt to write runs in {@link ShutdownPhase#PROCESSING}, the
 * wait between two attempts in {@link ShutdownPhase#WAITING}, so that a stop ends the wait at
 * once. A stopped service leaves the metadata message in its input queue.
 * <p>
 * <strong>Storage Pattern:</strong> Writes metadata to <code>{simulationRunId}/raw/metadata.pb</code>
 * in the same directory as tick data batches for easy correlation.
 * <p>
 * <strong>Thread Safety:</strong> Runs in its own thread. No synchronization needed.
 * Service terminates after processing the single message.
 * <p>
 * <strong>Configuration Example:</strong>
 * <pre>
 * metadata-persistence-service {
 *   className = "org.evochora.datapipeline.services.MetadataPersistenceService"
 *   resources {
 *     input = "queue-in:context-data"
 *     storage = "storage-write:tick-storage"
 *     topic = "topic-write:metadata-topic"
 *   }
 *   options {
 *     retryBackoffMs = 1000
 *     maxRetryBackoffMs = 60000
 *   }
 * }
 * </pre>
 */
public class MetadataPersistenceService extends AbstractService {

    // Required resources
    private final IInputQueueResource<SimulationMetadata> inputQueue;
    private final IBatchStorageWrite storage;
    private final ITopicWriter<MetadataInfo> topic;

    // Optional resources
    private final IDeadLetterQueueResource<SystemContracts.DeadLetterMessage> dlq;

    // Configuration
    /** How often the metadata may fail before it is given up; read only with a dead letter queue, 0 without. */
    private final int maxRetries;
    private final int retryBackoffMs;
    /** The longest wait between two attempts, in milliseconds; the doubling does not exceed it. */
    private final int maxRetryBackoffMs;

    // Metrics
    private final AtomicLong metadataWritten = new AtomicLong(0);
    private final AtomicLong metadataFailed = new AtomicLong(0);
    private final AtomicLong bytesWritten = new AtomicLong(0);

    /**
     * Creates a new MetadataPersistenceService.
     *
     * @param name service name for identification
     * @param options configuration options: {@code retryBackoffMs} and {@code maxRetryBackoffMs},
     *                both required and at least 1, the second not smaller than the first, and
     *                {@code maxRetries}, which is required when a dead letter queue is bound and
     *                not read otherwise
     * @param resources resource map containing input queue, storage, and optional topic and DLQ
     * @throws IllegalArgumentException if configuration validation fails
     * @throws IllegalStateException if required resources are missing
     */
    public MetadataPersistenceService(String name, Config options, Map<String, List<IResource>> resources) {
        super(name, options, resources);

        // Required resources
        @SuppressWarnings("unchecked")
        IInputQueueResource<SimulationMetadata> queue = (IInputQueueResource<SimulationMetadata>) getRequiredResource("input", IInputQueueResource.class);
        this.inputQueue = queue;

        this.storage = getRequiredResource("storage", IBatchStorageWrite.class);

        // Optional resources
        @SuppressWarnings("unchecked")
        ITopicWriter<MetadataInfo> topicWriter = (ITopicWriter<MetadataInfo>) getOptionalResource("topic", ITopicWriter.class).orElse(null);
        this.topic = topicWriter;

        @SuppressWarnings("unchecked")
        IDeadLetterQueueResource<SystemContracts.DeadLetterMessage> dlqResource = (IDeadLetterQueueResource<SystemContracts.DeadLetterMessage>) getOptionalResource("dlq", IDeadLetterQueueResource.class).orElse(null);
        this.dlq = dlqResource;

        // Warn if topic is not configured
        if (this.topic == null) {
            log.warn("MetadataPersistenceService initialized WITHOUT topic - event-driven metadata indexing disabled!");
        }

        // Configuration
        this.maxRetries = dlq != null ? requiredMaxRetries(name, options) : 0;
        ConfigReader reader = new ConfigReader("Metadata persistence service '" + name + "'", options);
        this.retryBackoffMs = reader.requiredInt("retryBackoffMs", 1);
        this.maxRetryBackoffMs = reader.requiredInt("maxRetryBackoffMs", 1);

        // Validation
        if (dlq != null && maxRetries < 0) {
            throw new IllegalArgumentException("maxRetries cannot be negative");
        }
        if (maxRetryBackoffMs < retryBackoffMs) {
            throw new IllegalArgumentException("maxRetryBackoffMs cannot be smaller than retryBackoffMs");
        }

        log.debug("MetadataPersistenceService initialized: maxRetries={}, retryBackoff={}ms, maxRetryBackoff={}ms",
            maxRetries, retryBackoffMs, maxRetryBackoffMs);
    }

    /**
     * Reads the option {@code maxRetries}, which a bound dead letter queue requires.
     *
     * @param name the service's name, for the message
     * @param options the service's options
     * @return how often writing the metadata may fail before it is given up
     * @throws IllegalArgumentException if the option is not set
     */
    private static int requiredMaxRetries(String name, Config options) {
        if (!options.hasPath("maxRetries")) {
            throw new IllegalArgumentException(String.format(
                "'maxRetries' is required for service '%s' because a dead letter queue is bound to it", name));
        }
        return options.getInt("maxRetries");
    }

    @Override
    protected void logStarted() {
        log.debug("MetadataPersistenceService started: retry=[max={}, backoff={}ms, maxBackoff={}ms], dlq={}",
            maxRetries, retryBackoffMs, maxRetryBackoffMs, dlq != null ? "configured" : "none");
    }

    /**
     * Main service loop - processes single metadata message then exits.
     * <p>
     * One-shot pattern:
     * <ol>
     *   <li>Polls for metadata message with timeout (checks isStopRequested periodically)</li>
     *   <li>Validates the message and writes it, trying again until it is written or, with a
     *       dead letter queue, given up</li>
     *   <li>Commits the message and exits run(), causing service to stop naturally</li>
     * </ol>
     *
     * @throws InterruptedException if interrupted during queue poll, an attempt to write or the
     *                              wait between two attempts; the message is then not committed
     * @throws IllegalStateException if the metadata carries no simulation run ID and no dead
     *                               letter queue is bound
     */
    @Override
    protected void run() throws InterruptedException {
        // Poll until metadata message arrives or stop requested (one-shot pattern)
        // Uses receiveBatch(1) with timeout to allow graceful shutdown via isStopRequested()
        while (!isStopRequested()) {
            try (var batch = inputQueue.receiveBatch(1, 500, TimeUnit.MILLISECONDS)) {
                if (batch.size() == 0) {
                    continue;
                }

                SimulationMetadata metadata = batch.iterator().next();
                log.debug("Received metadata message for simulation {}", metadata.getSimulationRunId());

                if (metadata.getSimulationRunId() == null || metadata.getSimulationRunId().isEmpty()) {
                    if (dlq == null) {
                        throw new IllegalStateException(
                            "The metadata carries no simulation run ID and can never be written");
                    }
                    log.warn("Metadata contains empty or null simulationRunId, sending to DLQ");
                    recordError(
                        "INVALID_SIMULATION_RUN_ID",
                        "Metadata contains empty or null simulationRunId",
                        "Cannot persist metadata without valid simulation run ID"
                    );
                    sendToDLQ(metadata, "Empty or null simulationRunId",
                        new IllegalStateException("Empty or null simulationRunId"));
                    metadataFailed.incrementAndGet();
                    batch.commit();
                    return;
                }

                // Generate storage key: {simulationRunId}/raw/metadata.pb
                String simulationRunId = metadata.getSimulationRunId();
                String key = simulationRunId + "/raw/metadata.pb";

                // Write metadata with retry logic, then commit
                setShutdownPhase(ShutdownPhase.PROCESSING);
                try {
                    writeMetadataWithRetry(key, metadata);
                    batch.commit();
                } finally {
                    setShutdownPhase(ShutdownPhase.WAITING);
                }

                log.debug("Metadata persisted successfully for simulation {}, service stopping", simulationRunId);
                return;
            }
        }

        log.debug("MetadataPersistenceService stopped before receiving metadata");
    }

    /**
     * Writes metadata to storage, trying again until it is written, and sends the topic
     * notification. With a dead letter queue, metadata that has failed more than
     * {@code maxRetries} times is handed to it instead.
     * <p>
     * Called in {@link ShutdownPhase#PROCESSING}. The wait between two attempts runs in
     * {@link ShutdownPhase#WAITING}; the method returns in PROCESSING.
     *
     * @param key storage key for the metadata file
     * @param metadata the simulation metadata to persist
     * @throws InterruptedException if interrupted during an attempt, the wait between two attempts,
     *                              or while sending the topic notification
     */
    private void writeMetadataWithRetry(String key, SimulationMetadata metadata) throws InterruptedException {
        String runId = metadata.getSimulationRunId();
        int failures = 0;
        int backoff = retryBackoffMs;

        while (true) {
            StoragePath storagePath;
            try {
                storagePath = writeMetadata(key, metadata);
            } catch (IOException e) {
                if (CauseChain.isInterruptInduced(e)) {
                    log.debug("Interrupted while writing metadata of run {}", runId);
                    throw new InterruptedException("Interrupted while writing metadata of run " + runId);
                }
                failures++;
                if (failures == 1) {
                    log.warn("Metadata of run {} could not be written and is tried again; until then the run cannot be resumed or forked and is not indexed: {}",
                        runId, e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
                    recordError("METADATA_WRITE_FAILED", "Metadata could not be written, trying again",
                        "Key: " + key + ", Error: " + CauseChain.messages(e));
                } else {
                    log.debug("Failed to write metadata {} (failure {}): {}, retrying in {}ms",
                        key, failures, CauseChain.messages(e), backoff);
                }
                if (dlq != null && failures > maxRetries) {
                    giveUp(key, metadata, e);
                    return;
                }
                waitBeforeNextAttempt(backoff, runId);
                backoff = (int) Math.min(2L * backoff, maxRetryBackoffMs);
                continue;
            }

            metadataWritten.incrementAndGet();
            bytesWritten.addAndGet(metadata.getSerializedSize());
            if (failures > 0) {
                log.info("Metadata of run {} was written after {} failed attempts", runId, failures);
            }
            log.debug("Successfully wrote metadata to {}", storagePath);

            // Send topic notification if topic is configured
            if (topic != null) {
                topic.setSimulationRun(runId);
                try {
                    sendTopicNotification(storagePath.asString(), metadata);
                } catch (InterruptedException ie) {
                    log.debug("Interrupted while sending topic notification");
                    throw ie;
                }
            }
            return;
        }
    }

    /**
     * Gives the metadata up after more than {@code maxRetries} failed attempts: hands it to the
     * dead letter queue and, once the queue has accepted it, reports and records the move. Called
     * only with a dead letter queue.
     *
     * @param key storage key for the metadata file
     * @param metadata the metadata that could not be written
     * @param lastException the failure of the last attempt
     */
    private void giveUp(String key, SimulationMetadata metadata, Exception lastException) {
        if (sendToDLQ(metadata, lastException.getMessage(), lastException)) {
            log.warn("Metadata of run {} given up after {} retries and moved to the dead letter queue",
                metadata.getSimulationRunId(), maxRetries);
            recordError(
                "METADATA_MOVED_TO_DLQ",
                "Metadata given up and moved to the dead letter queue",
                String.format("Key: %s, Retries: %d, Exception: %s", key, maxRetries, lastException.getMessage())
            );
        }
        metadataFailed.incrementAndGet();
    }

    /**
     * Sends failed metadata to the dead letter queue for manual recovery. Called only with a
     * dead letter queue. A queue that refuses the metadata, or cannot be reached, is logged and
     * recorded here.
     *
     * @param metadata the metadata that failed to persist
     * @param errorMessage description of the failure
     * @param exception the exception that caused the failure
     * @return whether the dead letter queue accepted the metadata
     */
    private boolean sendToDLQ(SimulationMetadata metadata, String errorMessage, Exception exception) {
        try {
            String simulationRunId = metadata.getSimulationRunId() != null ?
                metadata.getSimulationRunId() : "UNKNOWN";
            String storageKey = simulationRunId + "/raw/metadata.pb";

            // Build stack trace
            List<String> stackTraceLines = new ArrayList<>();
            if (exception != null) {
                for (StackTraceElement element : exception.getStackTrace()) {
                    stackTraceLines.add(element.toString());
                    if (stackTraceLines.size() >= 10) break; // Limit stack trace size
                }
            }

            // Get source queue name from IResource interface
            String sourceQueue = inputQueue.getResourceName();

            SystemContracts.DeadLetterMessage dlqMessage = SystemContracts.DeadLetterMessage.newBuilder()
                .setOriginalMessage(ByteString.copyFrom(metadata.toByteArray()))
                .setMessageType("SimulationMetadata")
                .setFirstFailureTimeMs(System.currentTimeMillis())
                .setLastFailureTimeMs(System.currentTimeMillis())
                .setRetryCount(maxRetries)
                .setFailureReason(errorMessage)
                .setSourceService(serviceName)
                .setSourceQueue(sourceQueue)
                .addAllStackTraceLines(stackTraceLines)
                .putMetadata("simulationRunId", simulationRunId)
                .putMetadata("initialSeed", String.valueOf(metadata.getInitialSeed()))
                .putMetadata("startTimeMs", String.valueOf(metadata.getStartTimeMs()))
                .putMetadata("storageKey", storageKey)
                .putMetadata("exceptionType", exception != null ? exception.getClass().getName() : "Unknown")
                .build();

            if (dlq.offer(dlqMessage)) {
                log.info("Sent failed metadata to DLQ for simulation {}", simulationRunId);
                return true;
            } else {
                log.warn("DLQ is full, failed metadata lost for simulation {}", simulationRunId);
                recordError(
                    "DLQ_FULL",
                    "Dead letter queue is full, failed metadata lost",
                    String.format("SimulationRunId: %s", simulationRunId)
                );
            }

        } catch (Exception e) {
            log.warn("Failed to send metadata to DLQ");
            recordError(
                "DLQ_SEND_FAILED",
                "Failed to send metadata to dead letter queue",
                String.format("SimulationRunId: %s, Exception: %s",
                    metadata.getSimulationRunId(), e.getMessage())
            );
        }
        return false;
    }

    /**
     * Waits between two attempts to write, in {@link ShutdownPhase#WAITING}, so that a stop ends
     * the wait at once; returns in {@link ShutdownPhase#PROCESSING}.
     *
     * @param backoffMs how long to wait
     * @param runId the run whose metadata is written, for the log
     * @throws InterruptedException if the service is stopped during the wait
     */
    private void waitBeforeNextAttempt(int backoffMs, String runId) throws InterruptedException {
        setShutdownPhase(ShutdownPhase.WAITING);
        try {
            Thread.sleep(backoffMs);
        } catch (InterruptedException ie) {
            log.debug("Interrupted while waiting to write metadata of run {} again", runId);
            throw ie;
        } finally {
            setShutdownPhase(ShutdownPhase.PROCESSING);
        }
    }

    /**
     * Performs a single attempt to write metadata to storage.
     * <p>
     * Uses the storage abstraction's writeMessage() method, which:
     * <ul>
     *   <li>Works with any storage backend (local filesystem, cloud storage, etc.)</li>
     *   <li>Handles compression automatically based on storage configuration</li>
     *   <li>Writes in length-delimited protobuf format for compatibility</li>
     *   <li>Performs atomic write (temp file → final file)</li>
     * </ul>
     *
     * @param key storage key for the metadata file (logical path without compression)
     * @param metadata the simulation metadata to persist
     * @return the physical storage path where metadata was written (includes compression extension)
     * @throws IOException if write operation fails
     */
    private StoragePath writeMetadata(String key, SimulationMetadata metadata) throws IOException {
        return storage.writeMessage(key, metadata);
    }

    /**
     * Sends a metadata notification to the topic after successful storage write.
     * <p>
     * This notification enables event-driven metadata indexing - MetadataIndexer
     * subscribes to the topic and reads from storage only when notified.
     *
     * @param storagePath physical storage path where metadata was written (includes compression extension)
     * @param metadata the simulation metadata that was persisted
     * @throws InterruptedException if interrupted while sending notification
     */
    private void sendTopicNotification(String storagePath, SimulationMetadata metadata) throws InterruptedException {
        MetadataInfo info = MetadataInfo.newBuilder()
            .setSimulationRunId(metadata.getSimulationRunId())
            .setStoragePath(storagePath)
            .setWrittenAtMs(System.currentTimeMillis())
            .build();
        
        topic.send(info);
        log.debug("Sent metadata notification for {}", storagePath);
    }

    @Override
    protected void addCustomMetrics(Map<String, Number> metrics) {
        super.addCustomMetrics(metrics);
        
        metrics.put("metadata_written", metadataWritten.get());
        metrics.put("metadata_failed", metadataFailed.get());
        metrics.put("bytes_written", bytesWritten.get());
    }
}
