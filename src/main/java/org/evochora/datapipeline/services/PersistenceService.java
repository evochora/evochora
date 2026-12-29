package org.evochora.datapipeline.services;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.evochora.datapipeline.api.contracts.BatchInfo;
import org.evochora.datapipeline.api.contracts.TickDataChunk;
import org.evochora.datapipeline.api.memory.IMemoryEstimatable;
import org.evochora.datapipeline.api.memory.MemoryEstimate;
import org.evochora.datapipeline.api.memory.SimulationParameters;
import org.evochora.datapipeline.api.resources.IIdempotencyTracker;
import org.evochora.datapipeline.api.resources.queues.IInputQueueResource;
import org.evochora.datapipeline.api.resources.storage.IBatchStorageWrite;
import org.evochora.datapipeline.api.resources.storage.StreamingWriteResult;
import org.evochora.datapipeline.api.resources.topics.ITopicWriter;
import org.evochora.datapipeline.api.services.Ports;
import org.evochora.datapipeline.api.services.Ports.Port;
import org.evochora.datapipeline.api.services.ServiceBindings;
import org.evochora.datapipeline.api.services.ServiceBindings.BoundPorts;
import org.evochora.util.ConfigReader;

import com.typesafe.config.Config;

/**
 * Service that streams TickDataChunk batches from queues to storage one chunk at a time.
 * <p>
 * PersistenceService uses a streaming architecture where chunks are lazily deserialized
 * from the message broker during the write to storage. This keeps peak heap usage at
 * 1x chunk instead of Nx chunks (where N is batch size).
 * <p>
 * <strong>Receive-Process-Acknowledge pattern:</strong>
 * <ol>
 *   <li>{@code receiveBatch()}: receive N message references from broker (lightweight)</li>
 *   <li>{@code writeChunkBatchStreaming()}: lazily deserialize and write one chunk at a time</li>
 *   <li>{@code commit()}: acknowledge messages — broker deletes them</li>
 * </ol>
 * <p>
 * A batch counts as persisted once it is written to storage and announced on the topic. When
 * either fails, its messages are not committed, and the queue delivers them again: the batch is
 * then written and announced anew. The Artemis queue never gives a message up: a batch that
 * cannot be persisted stays in it, the queue fills, and the producer waits.
 * <p>
 * <strong>Pause after a failure:</strong> After a batch that could not be persisted the service
 * waits before it takes the next one, {@code retry-backoff-ms} at first and twice as long after every
 * further failure, up to {@code max-retry-backoff-ms}. The first batch that is committed again ends
 * that: the wait after a later failure starts over.
 * <p>
 * Multiple instances can run concurrently as competing consumers on the same queue.
 * <p>
 * <strong>Thread Safety:</strong> Each instance runs in its own thread. No synchronization
 * needed between instances - queue handles distribution, idempotency tracker is thread-safe.
 */
public class PersistenceService extends AbstractService implements IMemoryEstimatable {

    /** The ports of this service. */
    private static final Ports PORTS = new Ports();
    private static final Port<IInputQueueResource<TickDataChunk>> INPUT = PORTS.add("input", IInputQueueResource.class);
    private static final Port<IBatchStorageWrite> STORAGE = PORTS.add("storage", IBatchStorageWrite.class);
    private static final Port<ITopicWriter<BatchInfo>> TOPIC = PORTS.add("topic", ITopicWriter.class);
    private static final Port<IIdempotencyTracker<Long>> IDEMPOTENCY_TRACKER =
        PORTS.add("idempotency-tracker", IIdempotencyTracker.class);

    /**
     * The settings of a {@link PersistenceService}, read from its {@code settings} block. Every
     * setting is required; the shipped values stand in {@code reference.conf}.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    private static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys(AbstractService.Settings.KEYS);
        private static final String MAX_BATCH_SIZE = KEYS.add("max-batch-size");
        private static final String BATCH_TIMEOUT_SECONDS = KEYS.add("batch-timeout-seconds");
        private static final String RETRY_BACKOFF_MS = KEYS.add("retry-backoff-ms");
        private static final String MAX_RETRY_BACKOFF_MS = KEYS.add("max-retry-backoff-ms");

        /** The chunks of a batch at most; at least 1. */
        private final int maxBatchSize;

        /** The seconds the service waits for a batch to fill; at least 1. */
        private final int batchTimeoutSeconds;

        /** The milliseconds the service waits after the first failed batch; at least 1. */
        private final int retryBackoffMs;

        /** The milliseconds the wait grows to at most; not below {@code retryBackoffMs}. */
        private final int maxRetryBackoffMs;

        /** The settings every service has. */
        private final AbstractService.Settings base;

        /**
         * Reads the settings from the block of the service.
         *
         * @param reader the reader of the block
         * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, of the wrong type or out of
         *                                       its range, or the longest wait after a failure is
         *                                       smaller than the first; the message names the setting
         */
        private Settings(ConfigReader reader) {
            maxBatchSize = reader.requiredInt(MAX_BATCH_SIZE, 1);
            batchTimeoutSeconds = reader.requiredInt(BATCH_TIMEOUT_SECONDS, 1);
            retryBackoffMs = reader.requiredInt(RETRY_BACKOFF_MS, 1);
            maxRetryBackoffMs = reader.requiredInt(MAX_RETRY_BACKOFF_MS, 1);
            base = new AbstractService.Settings(reader);

            if (maxRetryBackoffMs < retryBackoffMs) {
                throw reader.invalid(MAX_RETRY_BACKOFF_MS, "must not be smaller than '" + RETRY_BACKOFF_MS
                    + "', but was " + maxRetryBackoffMs + " and " + retryBackoffMs);
            }
        }
    }

    // Required resources
    private final IInputQueueResource<TickDataChunk> inputQueue;
    private final IBatchStorageWrite storage;
    private final ITopicWriter<BatchInfo> batchTopic;

    // Optional resources
    private final IIdempotencyTracker<Long> idempotencyTracker;

    // Configuration
    private final int maxBatchSize;
    private final int batchTimeoutSeconds;
    private final int retryBackoffMs;
    /** The longest wait after a failed batch, in milliseconds; the doubling does not exceed it. */
    private final int maxRetryBackoffMs;

    // Metrics
    private final AtomicLong batchesWritten = new AtomicLong(0);
    private final AtomicLong ticksWritten = new AtomicLong(0);
    private final AtomicLong bytesWritten = new AtomicLong(0);
    private final AtomicLong batchesFailed = new AtomicLong(0);
    private final AtomicLong duplicateTicksDetected = new AtomicLong(0);
    private final AtomicInteger currentBatchSize = new AtomicInteger(0);
    private final AtomicLong notificationsSent = new AtomicLong(0);

    // State tracking
    private volatile boolean topicInitialized = false;

    /**
     * Constructs a PersistenceService with the given name, settings, and bindings.
     * <p>
     * <strong>Required resources:</strong>
     * <ul>
     *   <li>{@code input}: {@link IInputQueueResource} for TickDataChunk messages</li>
     *   <li>{@code storage}: {@link IBatchStorageWrite} for writing chunk batches</li>
     *   <li>{@code topic}: {@link ITopicWriter} on which every written batch is announced; the
     *       indexers learn of a batch from nowhere else</li>
     * </ul>
     * <strong>Optional resources:</strong>
     * <ul>
     *   <li>{@code idempotency-tracker}: {@link IIdempotencyTracker} for duplicate chunk detection</li>
     * </ul>
     *
     * @param name      the service name
     * @param settings  the service's settings, as {@link Settings} reads them
     * @param bindings the bindings of the service, which this constructor binds to its ports
     * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, unknown or out of its range,
     *                                       or a port the service needs is not bound
     */
    public PersistenceService(String name, Config settings, ServiceBindings bindings) {
        this(name, new Settings(ConfigReader.ofEntry(settings, Settings.KEYS)), bindings.bind(PORTS));
    }

    private PersistenceService(String name, Settings settings, BoundPorts ports) {
        super(name, settings.base, ports);

        this.inputQueue = required(INPUT);
        this.storage = required(STORAGE);
        this.batchTopic = required(TOPIC);
        this.idempotencyTracker = optional(IDEMPOTENCY_TRACKER).orElse(null);

        this.maxBatchSize = settings.maxBatchSize;
        this.batchTimeoutSeconds = settings.batchTimeoutSeconds;
        this.retryBackoffMs = settings.retryBackoffMs;
        this.maxRetryBackoffMs = settings.maxRetryBackoffMs;

        log.debug("PersistenceService initialized: maxBatchSize={}, batchTimeout={}s, idempotency={}",
            maxBatchSize, batchTimeoutSeconds, idempotencyTracker != null ? "enabled" : "disabled");
    }

    @Override
    protected void logStarted() {
        log.debug("PersistenceService started: batch=[size={}, timeout={}s], idempotency={}",
            maxBatchSize, batchTimeoutSeconds, idempotencyTracker != null ? "enabled" : "disabled");
    }

    /**
     * Main service loop: receive → stream-write → notify → commit.
     * <p>
     * Each iteration receives a batch of N serialized messages from the broker,
     * then lazily deserializes one chunk at a time during the streaming write.
     * Peak heap: N × serialized chunk + 1 × deserialized chunk. On write failure,
     * the batch is not committed and the broker redelivers messages on the next
     * {@code receiveBatch()}, before which the service waits. The wait begins once the batch is
     * handed back, so that another consumer can take it meanwhile.
     *
     * @throws InterruptedException if the thread is interrupted (triggers graceful shutdown)
     */
    @Override
    protected void run() throws InterruptedException {
        int backoffMs = retryBackoffMs;
        while (!isStopRequested() && !Thread.currentThread().isInterrupted()) {
            checkPause();

            boolean failed = false;

            try (var batch = inputQueue.receiveBatch(maxBatchSize, batchTimeoutSeconds, TimeUnit.SECONDS)) {
                if (batch.size() == 0) {
                    currentBatchSize.set(0);
                    continue;
                }

                currentBatchSize.set(batch.size());
                log.debug("Received batch of {} chunks", batch.size());

                try {
                    // Optional: filter duplicates during iteration.
                    // On write failure, close() rolls back and the broker redelivers all N messages.
                    // Chunks are only checked (not marked) during filtering — marking happens
                    // after successful commit to ensure redelivery retries on failure.
                    List<Long> processedKeys = new ArrayList<>();
                    Iterator<TickDataChunk> chunks = maybeFilterDuplicates(batch.iterator(), processedKeys);

                    // If all chunks were filtered as duplicates, commit and move on
                    if (!chunks.hasNext()) {
                        log.debug("All chunks in batch were duplicates, skipping");
                        currentBatchSize.set(0);
                        batch.commit();
                        backoffMs = retryBackoffMs;
                        continue;
                    }

                    // The protected section reaches from the write to the commit, the announcement
                    // included, although only the write must not be interrupted. A run is
                    // resumed from the last batch file in the storage, whether it was announced
                    // or not: a batch that is written and not announced would be indexed only as
                    // far as the resume records it again. So a stop lets the batch be announced.
                    // TODO: End the protected section after the write, once a resume starts from
                    //  what was announced (SnapshotLoader.loadLatestCheckpoint).
                    setShutdownPhase(ShutdownPhase.PROCESSING);

                    // Stream-write to storage (one chunk at a time on heap)
                    StreamingWriteResult result = storage.writeChunkBatchStreaming(chunks);

                    // Announce the batch on the topic
                    sendBatchNotification(result);

                    // ACK: broker deletes messages
                    batch.commit();
                    backoffMs = retryBackoffMs;

                    setShutdownPhase(ShutdownPhase.WAITING);

                    // Mark chunks as processed AFTER successful commit.
                    // This ensures failed batches are fully retried on redelivery.
                    markAllProcessed(processedKeys);

                    // Update metrics
                    batchesWritten.incrementAndGet();
                    ticksWritten.addAndGet(result.totalTickCount());
                    bytesWritten.addAndGet(result.bytesWritten());
                    currentBatchSize.set(result.chunkCount());

                    log.debug("Wrote streaming batch {} with {} chunks ({} ticks)",
                        result.path(), result.chunkCount(), result.totalTickCount());

                } catch (IOException | RuntimeException e) {
                    setShutdownPhase(ShutdownPhase.WAITING);
                    // The write, the deserialization of a chunk in the streaming batch iterator
                    // or the notification failed — don't commit. close() rolls back, and the
                    // queue delivers the messages again.
                    log.warn("{}: failed to persist batch, the queue delivers it again: {}",
                        serviceName, e.getMessage());
                    recordError("BATCH_WRITE_FAILED", "Streaming write failed", e.getMessage());
                    batchesFailed.incrementAndGet();
                    failed = true;
                }
            }

            if (failed) {
                // In phase WAITING, so that a stop interrupts it
                Thread.sleep(backoffMs);
                backoffMs = (int) Math.min(2L * backoffMs, maxRetryBackoffMs);
            }

            Thread.yield();
        }
    }

    /**
     * Wraps the chunk iterator with a filtering iterator that skips duplicates.
     * <p>
     * If no idempotency tracker is configured, returns the original iterator unchanged.
     * The filtering iterator uses a look-ahead pattern to support {@code hasNext()}
     * after filtering. Non-duplicate keys are collected in {@code processedKeys} for
     * deferred marking after successful commit.
     *
     * @param chunks        the original chunk iterator from the streaming batch
     * @param processedKeys collects firstTick keys of non-duplicate chunks (populated during iteration)
     * @return the same iterator (if no tracker) or a filtering iterator that skips duplicates
     */
    private Iterator<TickDataChunk> maybeFilterDuplicates(Iterator<TickDataChunk> chunks, List<Long> processedKeys) {
        if (idempotencyTracker == null) {
            return chunks;
        }

        return new Iterator<>() {
            private TickDataChunk next = advance();

            private TickDataChunk advance() {
                while (chunks.hasNext()) {
                    TickDataChunk chunk = chunks.next();
                    long key = chunk.getFirstTick();
                    if (!idempotencyTracker.isProcessed(key)) {
                        processedKeys.add(key);
                        return chunk;
                    }
                    log.warn("Duplicate chunk detected: firstTick={}", key);
                    recordError("DUPLICATE_CHUNK", "Chunk received a second time", "FirstTick: " + key);
                    duplicateTicksDetected.incrementAndGet();
                }
                return null;
            }

            @Override
            public boolean hasNext() {
                return next != null;
            }

            @Override
            public TickDataChunk next() {
                if (next == null) {
                    throw new NoSuchElementException();
                }
                TickDataChunk current = next;
                next = advance();
                return current;
            }
        };
    }

    /**
     * Marks all collected keys as processed in the idempotency tracker.
     * <p>
     * Called after successful commit to ensure failed batches are fully retried
     * on redelivery (keys are not prematurely marked as processed).
     *
     * @param keys the firstTick keys to mark as processed
     */
    private void markAllProcessed(List<Long> keys) {
        if (idempotencyTracker == null || keys.isEmpty()) {
            return;
        }
        for (long key : keys) {
            idempotencyTracker.markProcessed(key);
        }
    }

    /**
     * Announces a written batch on the topic, from which the indexers learn of it.
     * <p>
     * Initializes the topic with the simulation run ID on the first notification.
     *
     * @param result the streaming write result containing batch metadata
     * @throws InterruptedException if interrupted during topic send
     * @throws RuntimeException if the notification cannot be sent; the batch is then not persisted
     */
    private void sendBatchNotification(StreamingWriteResult result) throws InterruptedException {
        String simulationRunId = result.simulationRunId();
        if (!topicInitialized) {
            log.debug("Initializing topic with runId: {}", simulationRunId);
            batchTopic.setSimulationRun(simulationRunId);
            topicInitialized = true;
        }

        BatchInfo notification = BatchInfo.newBuilder()
            .setSimulationRunId(simulationRunId)
            .setStoragePath(result.path().asString())
            .setTickStart(result.firstTick())
            .setTickEnd(result.lastTick())
            .setWrittenAtMs(System.currentTimeMillis())
            .build();

        log.debug("Sending BatchInfo to topic: ticks {}-{}", result.firstTick(), result.lastTick());
        batchTopic.send(notification);
        log.debug("BatchInfo sent successfully");
        notificationsSent.incrementAndGet();
    }

    @Override
    protected void addCustomMetrics(Map<String, Number> metrics) {
        super.addCustomMetrics(metrics);

        metrics.put("batches_written", batchesWritten.get());
        metrics.put("ticks_written", ticksWritten.get());
        metrics.put("bytes_written", bytesWritten.get());
        metrics.put("batches_failed", batchesFailed.get());
        metrics.put("duplicate_ticks_detected", duplicateTicksDetected.get());
        metrics.put("current_batch_size", currentBatchSize.get());
        metrics.put("notifications_sent", notificationsSent.get());
    }

    // ==================== IMemoryEstimatable ====================

    /**
     * {@inheritDoc}
     * <p>
     * Estimates memory for the PersistenceService streaming write.
     * <p>
     * With streaming, N serialized chunks are held on heap (from Artemis {@code reset()})
     * plus 1 deserialized chunk during iteration. This is a reduction from the previous
     * batch model (maxBatchSize × deserialized bytesPerChunk).
     * <p>
     * <strong>Calculation:</strong> maxBatchSize × serializedBytesPerChunk + 1 × deserializedBytesPerChunk
     *
     * @param params simulation parameters for size estimates
     * @return list containing one worst-case memory estimate for this service
     */
    @Override
    public List<MemoryEstimate> estimateWorstCaseMemory(SimulationParameters params) {
        long serializedBytesPerChunk = params.estimateSerializedBytesPerChunk();
        long deserializedBytesPerChunk = params.estimateBytesPerChunk();

        // N serialized chunks held on heap (from reset() in ArtemisStreamingBatch)
        // + 1 deserialized chunk during iteration/write
        long totalBytes = (long) maxBatchSize * serializedBytesPerChunk + deserializedBytesPerChunk;

        String explanation = String.format("%d x %s/chunk (serialized) + 1 x %s/chunk (deserialized)",
            maxBatchSize,
            SimulationParameters.formatBytes(serializedBytesPerChunk),
            SimulationParameters.formatBytes(deserializedBytesPerChunk));

        return List.of(new MemoryEstimate(
            serviceName,
            totalBytes,
            explanation,
            MemoryEstimate.Category.SERVICE_BATCH
        ));
    }
}
