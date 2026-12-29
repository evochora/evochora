package org.evochora.datapipeline.services;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalInt;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.evochora.datapipeline.api.contracts.MetadataInfo;
import org.evochora.datapipeline.api.contracts.SimulationMetadata;
import org.evochora.datapipeline.api.contracts.SystemContracts;
import org.evochora.datapipeline.api.resources.queues.IDeadLetterQueueResource;
import org.evochora.datapipeline.api.resources.queues.IInputQueueResource;
import org.evochora.datapipeline.api.resources.storage.IBatchStorageWrite;
import org.evochora.datapipeline.api.resources.storage.StoragePath;
import org.evochora.datapipeline.api.resources.topics.ITopicWriter;
import org.evochora.datapipeline.api.services.Ports;
import org.evochora.datapipeline.api.services.Ports.Port;
import org.evochora.datapipeline.api.services.ServiceBindings;
import org.evochora.datapipeline.api.services.ServiceBindings.BoundPorts;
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
 * {@code max-retry-backoff}. The first failure is logged as WARN and recorded, further ones at
 * DEBUG, and a write that succeeds after failures is logged at INFO.
 * <ul>
 *   <li><strong>Without a dead letter queue</strong> the metadata is never given up: it is tried
 *       until it is written. Metadata without a simulation run ID can never be written; the
 *       service ends in ERROR on it.</li>
 *   <li><strong>With a dead letter queue</strong> (resource {@code dlq}) the metadata is given up
 *       once it has failed more than {@code max-retries} times, and so is metadata without a
 *       simulation run ID: it is handed to the dead letter queue, the input message is committed
 *       and the service ends. The giving up is a WARN with a recorded error.</li>
 * </ul>
 * <p>
 * <strong>Shutdown:</strong> an attempt to write runs in {@link ShutdownPhase#PROCESSING}, the
 * wait between two attempts in {@link ShutdownPhase#WAITING}, so that a stop ends the wait at
 * once. A stopped service leaves the metadata message in its input queue.
 * <p>
 * <strong>Storage:</strong> The metadata is written with {@link IBatchStorageWrite#writeMetadata}, which
 * keeps it with the run it names; the path the storage answers with is the one the topic
 * notification carries.
 * <p>
 * <strong>Thread Safety:</strong> Runs in its own thread. No synchronization needed.
 * Service terminates after processing the single message.
 * <p>
 * <strong>Configuration Example:</strong>
 * <pre>
 * metadata-persistence-service {
 *   class-name = "org.evochora.datapipeline.services.MetadataPersistenceService"
 *   resources {
 *     input { resource = metadata-queue }
 *     storage { resource = tick-storage }
 *     topic { resource = metadata-topic }
 *   }
 *   settings {
 *     retry-backoff = 1000ms
 *     max-retry-backoff = 60000ms
 *     shutdown-timeout = 5s
 *   }
 * }
 * </pre>
 */
public class MetadataPersistenceService extends AbstractService {

    /** The ports of this service. */
    private static final Ports PORTS = new Ports();
    private static final Port<IInputQueueResource<SimulationMetadata>> INPUT = PORTS.add("input", IInputQueueResource.class);
    private static final Port<IBatchStorageWrite> STORAGE = PORTS.add("storage", IBatchStorageWrite.class);
    private static final Port<ITopicWriter<MetadataInfo>> TOPIC = PORTS.add("topic", ITopicWriter.class);
    private static final Port<IDeadLetterQueueResource<SystemContracts.DeadLetterMessage>> DLQ =
        PORTS.add("dlq", IDeadLetterQueueResource.class);

    /**
     * The settings of a {@link MetadataPersistenceService}, read from its {@code settings} block.
     * Every setting is required, except for {@code max-retries}, which belongs to the dead letter
     * queue; the shipped values stand in {@code reference.conf}.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    private static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys(AbstractService.Settings.KEYS);
        private static final String RETRY_BACKOFF = KEYS.add("retry-backoff");
        private static final String MAX_RETRY_BACKOFF = KEYS.add("max-retry-backoff");
        private static final String MAX_RETRIES = KEYS.add("max-retries");

        /** The milliseconds the service waits after the first failed attempt; at least 1. */
        private final long retryBackoffMs;

        /** The milliseconds the wait grows to at most; not below {@code retryBackoffMs}. */
        private final long maxRetryBackoffMs;

        /** How often the metadata may fail before it is handed to the dead letter queue. */
        private final MaxRetries maxRetries;

        /** The settings every service has. */
        private final AbstractService.Settings base;

        /**
         * Reads the settings from the block of the service.
         *
         * @param reader the reader of the block
         * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, of the wrong type or out of
         *                                       its range, or the longest wait between two attempts is
         *                                       smaller than the first; the message names the setting
         */
        private Settings(ConfigReader reader) {
            retryBackoffMs = reader.requiredDuration(RETRY_BACKOFF, 1);
            maxRetryBackoffMs = reader.requiredDuration(MAX_RETRY_BACKOFF, 1);
            maxRetries = new MaxRetries(reader, MAX_RETRIES);
            base = new AbstractService.Settings(reader);

            if (maxRetryBackoffMs < retryBackoffMs) {
                throw reader.invalid(MAX_RETRY_BACKOFF, "must not be smaller than '" + RETRY_BACKOFF
                    + "', but was " + reader.requiredString(MAX_RETRY_BACKOFF) + " and "
                    + reader.requiredString(RETRY_BACKOFF));
            }
        }
    }

    // Required resources
    private final IInputQueueResource<SimulationMetadata> inputQueue;
    private final IBatchStorageWrite storage;
    private final ITopicWriter<MetadataInfo> topic;

    // Optional resources
    private final IDeadLetterQueueResource<SystemContracts.DeadLetterMessage> dlq;

    // Configuration
    /** How often the metadata may fail before it is given up; present exactly with a dead letter queue. */
    private final OptionalInt maxRetries;
    private final long retryBackoffMs;
    /** The longest wait between two attempts, in milliseconds; the doubling does not exceed it. */
    private final long maxRetryBackoffMs;

    // Metrics
    private final AtomicLong metadataWritten = new AtomicLong(0);
    private final AtomicLong metadataFailed = new AtomicLong(0);
    private final AtomicLong bytesWritten = new AtomicLong(0);

    /**
     * Creates a new MetadataPersistenceService.
     *
     * @param name service name for identification
     * @param settings the service's settings, as {@link Settings} reads them
     * @param bindings the bindings of the service, which this constructor binds to its ports
     * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, unknown or out of its range,
     *                                       a port the service needs is not bound, or one of {@code
     *                                       max-retries} and {@code dlq} is there without the other
     */
    public MetadataPersistenceService(String name, Config settings, ServiceBindings bindings) {
        this(name, new Settings(ConfigReader.ofEntry(settings, Settings.KEYS)), bindings.bind(PORTS));
    }

    private MetadataPersistenceService(String name, Settings settings, BoundPorts ports) {
        super(name, settings.base, ports);

        this.inputQueue = required(INPUT);
        this.storage = required(STORAGE);
        this.topic = optional(TOPIC).orElse(null);
        this.dlq = optional(DLQ).orElse(null);

        // Warn if topic is not configured
        if (this.topic == null) {
            log.warn("MetadataPersistenceService initialized WITHOUT topic - event-driven metadata indexing disabled!");
        }

        // Configuration
        this.maxRetries = settings.maxRetries.boundTogetherWith(ports, DLQ);
        this.retryBackoffMs = settings.retryBackoffMs;
        this.maxRetryBackoffMs = settings.maxRetryBackoffMs;

        log.debug("MetadataPersistenceService initialized: maxRetries={}, retryBackoff={}ms, maxRetryBackoff={}ms",
            shownMaxRetries(), retryBackoffMs, maxRetryBackoffMs);
    }

    @Override
    protected void logStarted() {
        log.debug("MetadataPersistenceService started: retry=[max={}, backoff={}ms, maxBackoff={}ms], dlq={}",
            shownMaxRetries(), retryBackoffMs, maxRetryBackoffMs, dlq != null ? "configured" : "none");
    }

    /** The limit of the retries for a log line. */
    private String shownMaxRetries() {
        return maxRetries.isPresent() ? String.valueOf(maxRetries.getAsInt()) : "unlimited";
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
                    sendToDLQ(metadata, "Empty or null simulationRunId",
                        new IllegalStateException("Empty or null simulationRunId"));
                    log.warn("Metadata without a simulation run ID handed to the dead letter queue");
                    recordError(
                        "INVALID_SIMULATION_RUN_ID",
                        "Metadata contains empty or null simulationRunId",
                        "Cannot persist metadata without valid simulation run ID"
                    );
                    metadataFailed.incrementAndGet();
                    batch.commit();
                    return;
                }

                String simulationRunId = metadata.getSimulationRunId();

                // Write metadata with retry logic, then commit
                setShutdownPhase(ShutdownPhase.PROCESSING);
                try {
                    writeMetadataWithRetry(metadata);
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
     * {@code max-retries} times is handed to it instead.
     * <p>
     * Called in {@link ShutdownPhase#PROCESSING}. The wait between two attempts runs in
     * {@link ShutdownPhase#WAITING}; the method returns in PROCESSING.
     *
     * @param metadata the simulation metadata to persist
     * @throws InterruptedException if interrupted during an attempt, the wait between two attempts,
     *                              or while sending the topic notification
     */
    private void writeMetadataWithRetry(SimulationMetadata metadata) throws InterruptedException {
        String runId = metadata.getSimulationRunId();
        int failures = 0;
        long backoff = retryBackoffMs;

        while (true) {
            StoragePath storagePath;
            try {
                storagePath = writeMetadata(metadata);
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
                        "Run: " + runId + ", Error: " + CauseChain.messages(e));
                } else {
                    log.debug("Failed to write metadata of run {} (failure {}): {}, retrying in {}ms",
                        runId, failures, CauseChain.messages(e), backoff);
                }
                if (maxRetries.isPresent() && failures > maxRetries.getAsInt()) {
                    giveUp(metadata, e);
                    return;
                }
                waitBeforeNextAttempt(backoff, runId);
                backoff = Math.min(2 * backoff, maxRetryBackoffMs);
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
     * Gives the metadata up after more than {@code max-retries} failed attempts: hands it to the
     * dead letter queue and, once the queue has accepted it, reports and records the move. Called
     * only with a dead letter queue.
     *
     * @throws InterruptedException if the service is stopped while the dead letter queue is waited for
     *
     * @param metadata the metadata that could not be written
     * @param lastException the failure of the last attempt
     */
    private void giveUp(SimulationMetadata metadata, Exception lastException) throws InterruptedException {
        sendToDLQ(metadata, lastException.getMessage(), lastException);
        log.warn("Metadata of run {} given up after {} retries and moved to the dead letter queue",
            metadata.getSimulationRunId(), maxRetries.getAsInt());
        recordError(
            "METADATA_MOVED_TO_DLQ",
            "Metadata given up and moved to the dead letter queue",
            String.format("Run: %s, Retries: %d, Exception: %s", metadata.getSimulationRunId(), maxRetries.getAsInt(),
                lastException.getMessage())
        );
        metadataFailed.incrementAndGet();
    }

    /**
     * Hands failed metadata to the dead letter queue and returns once the queue has accepted it:
     * a queue that is full or disturbed is waited for. Called only with a dead letter queue.
     *
     * @param metadata the metadata that failed to persist
     * @param errorMessage description of the failure
     * @param exception the exception that caused the failure
     * @throws InterruptedException if the service is stopped while the queue is waited for
     */
    private void sendToDLQ(SimulationMetadata metadata, String errorMessage, Exception exception)
            throws InterruptedException {
        String simulationRunId = metadata.getSimulationRunId() != null ?
            metadata.getSimulationRunId() : "UNKNOWN";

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
            .setRetryCount(maxRetries.getAsInt())
            .setFailureReason(errorMessage)
            .setSourceService(serviceName)
            .setSourceQueue(sourceQueue)
            .addAllStackTraceLines(stackTraceLines)
            .putMetadata("simulationRunId", simulationRunId)
            .putMetadata("initialSeed", String.valueOf(metadata.getInitialSeed()))
            .putMetadata("startTimeMs", String.valueOf(metadata.getStartTimeMs()))
            .putMetadata("exceptionType", exception != null ? exception.getClass().getName() : "Unknown")
            .build();

        dlq.put(dlqMessage);
    }

    /**
     * Waits between two attempts to write, in {@link ShutdownPhase#WAITING}, so that a stop ends
     * the wait at once; returns in {@link ShutdownPhase#PROCESSING}.
     *
     * @param backoffMs how long to wait
     * @param runId the run whose metadata is written, for the log
     * @throws InterruptedException if the service is stopped during the wait
     */
    private void waitBeforeNextAttempt(long backoffMs, String runId) throws InterruptedException {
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
     * Uses the storage abstraction's writeMetadata() method, which:
     * <ul>
     *   <li>Works with any storage backend (local filesystem, cloud storage, etc.)</li>
     *   <li>Handles compression automatically based on storage configuration</li>
     *   <li>Writes in length-delimited protobuf format for compatibility</li>
     *   <li>Performs atomic write (temp file → final file)</li>
     * </ul>
     *
     * @param metadata the simulation metadata to persist
     * @return the physical storage path where metadata was written (includes compression extension)
     * @throws IOException if write operation fails
     */
    private StoragePath writeMetadata(SimulationMetadata metadata) throws IOException {
        return storage.writeMetadata(metadata);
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
