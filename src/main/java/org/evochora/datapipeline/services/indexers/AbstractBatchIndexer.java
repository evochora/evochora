package org.evochora.datapipeline.services.indexers;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.evochora.datapipeline.api.contracts.BatchInfo;
import org.evochora.datapipeline.api.contracts.SimulationMetadata;
import org.evochora.datapipeline.api.contracts.TickDataChunk;
import org.evochora.datapipeline.api.resources.IIdempotencyTracker;
import org.evochora.datapipeline.api.resources.IRetryTracker;
import org.evochora.datapipeline.api.resources.database.IResourceSchemaAwareMetadataReader;
import org.evochora.datapipeline.api.resources.queues.IDeadLetterQueueResource;
import org.evochora.datapipeline.api.resources.storage.ChunkFieldFilter;
import org.evochora.datapipeline.api.resources.storage.StoragePath;
import org.evochora.datapipeline.api.resources.topics.TopicMessage;
import org.evochora.datapipeline.api.services.Ports;
import org.evochora.datapipeline.api.services.Ports.Port;
import org.evochora.datapipeline.api.services.ServiceBindings.BoundPorts;
import org.evochora.datapipeline.services.MaxRetries;
import org.evochora.datapipeline.services.indexers.components.DlqComponent;
import org.evochora.datapipeline.services.indexers.components.IdempotencyComponent;
import org.evochora.datapipeline.services.indexers.components.MetadataReadingComponent;
import org.evochora.datapipeline.services.indexers.components.RetryCountComponent;
import org.evochora.datapipeline.utils.BuildRevisionCheck;
import org.evochora.util.CauseChain;
import org.evochora.util.ConfigReader;

/**
 * Abstract base class for batch indexers that process TickDataChunks from batch notifications.
 * <p>
 * Extends {@link AbstractIndexer} with batch-specific functionality:
 * <ul>
 *   <li>Subscribes to batch-topic for BatchInfo notifications</li>
 *   <li>Reads TickDataChunks from storage via streaming ({@code forEachChunk}/{@code forEachRawChunk})</li>
 *   <li>Optional components: metadata reading, retry count, DLQ, idempotency</li>
 *   <li>Template methods {@link #processChunk} and {@link #commitProcessedChunks} for database writes</li>
 * </ul>
 * <p>
 * <strong>Streaming Processing:</strong> Chunks are processed one at a time via
 * {@link #processChunk}. Commits are triggered every {@code insert-batch-size} chunks, or once
 * the oldest uncommitted chunk has waited {@code flush-timeout-ms}. That age is checked before
 * every poll, so a batch that is already being processed finishes first. Each parsed chunk
 * is GC-eligible immediately after {@code processChunk}
 * returns. Peak heap usage is O(chunkSize), not O(n &times; chunkSize).
 * <p>
 * <strong>Pause and Resume:</strong> A pause takes effect after the batch in work, not in the
 * middle of it. Before it fetches the next batch, a paused indexer commits its pending chunks and
 * acknowledges the batches finished with them, so that it holds no unacknowledged batch the topic
 * would hand out again after its claim timeout. It then fetches no batch until it is resumed or
 * stopped.
 * <p>
 * <strong>Component System:</strong> Subclasses declare which components to use via
 * {@link #getRequiredComponents()}. Components are created automatically by the
 * final {@link #createComponents(Settings, BoundPorts)} method.
 * <p>
 * <strong>Thread Safety:</strong> This class is <strong>NOT thread-safe</strong>.
 * Each service instance must run in exactly one thread. Components are also
 * not thread-safe and created per-instance.
 * <p>
 * <strong>Minimal Subclass Implementation:</strong>
 * <pre>
 * public class MyIndexer&lt;ACK&gt; extends AbstractBatchIndexer&lt;ACK&gt; {
 *     // Required: Chunk processing logic
 *     protected void processChunk(TickDataChunk chunk) throws Exception {
 *         // Write to database using MERGE (not INSERT!)
 *     }
 *
 *     // Required: Commit accumulated writes
 *     protected void commitProcessedChunks() throws Exception {
 *         // Execute JDBC batches and commit
 *     }
 * }
 * </pre>
 *
 * @param <ACK> The acknowledgment token type (implementation-specific, e.g., H2's AckToken)
 */
public abstract class AbstractBatchIndexer<ACK> extends AbstractIndexer<BatchInfo, ACK> {

    /** The ports every batch indexer has, with which the ports of an implementation begin. */
    static final Ports PORTS = new Ports(AbstractIndexer.PORTS);
    private static final Port<IResourceSchemaAwareMetadataReader> METADATA =
        PORTS.add("metadata", IResourceSchemaAwareMetadataReader.class);
    private static final Port<IIdempotencyTracker<String>> IDEMPOTENCY_TRACKER =
        PORTS.add("idempotency-tracker", IIdempotencyTracker.class);
    private static final Port<IRetryTracker> RETRY_TRACKER = PORTS.add("retry-tracker", IRetryTracker.class);
    private static final Port<IDeadLetterQueueResource<BatchInfo>> DLQ = PORTS.add("dlq", IDeadLetterQueueResource.class);

    /**
     * The settings every batch indexer has. They are required, except for the run to index and for
     * {@code max-retries}, which belongs to the dead letter queue; the shipped values stand in {@code reference.conf}.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    protected static final class Settings {

        /** The keys of these settings, with which the keys of an implementation begin. */
        static final ConfigReader.Keys KEYS = new ConfigReader.Keys(AbstractIndexer.Settings.KEYS);
        private static final String METADATA_POLL_INTERVAL_MS = KEYS.add("metadata-poll-interval-ms");
        private static final String METADATA_MAX_POLL_DURATION_MS = KEYS.add("metadata-max-poll-duration-ms");
        private static final String INSERT_BATCH_SIZE = KEYS.add("insert-batch-size");
        private static final String FLUSH_TIMEOUT_MS = KEYS.add("flush-timeout-ms");
        private static final String MAX_RETRIES = KEYS.add("max-retries");

        /** The milliseconds between two looks into the database while the indexer waits for the metadata. */
        final int metadataPollIntervalMs;

        /** The milliseconds the indexer waits for the metadata before it fails. */
        final int metadataMaxPollDurationMs;

        /** The chunks after which the indexer commits; at least 1. */
        private final int insertBatchSize;

        /** The milliseconds after which an uncommitted chunk is committed; at least 1. */
        private final long flushTimeoutMs;

        /**
         * How often a batch may fail before it is moved to the dead letter queue, where 0 moves it at
         * its first failure.
         */
        private final MaxRetries maxRetries;

        /** The settings every indexer has. */
        private final AbstractIndexer.Settings base;

        /**
         * Reads these settings from the block of an implementation.
         *
         * @param reader the reader of the block
         * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, of the wrong type or out of
         *                                       its range; the message names the setting
         */
        Settings(ConfigReader reader) {
            metadataPollIntervalMs = reader.requiredInt(METADATA_POLL_INTERVAL_MS);
            metadataMaxPollDurationMs = reader.requiredInt(METADATA_MAX_POLL_DURATION_MS);
            insertBatchSize = reader.requiredInt(INSERT_BATCH_SIZE, 1);
            flushTimeoutMs = reader.requiredLong(FLUSH_TIMEOUT_MS, 1);
            maxRetries = new MaxRetries(reader, MAX_RETRIES);
            base = new AbstractIndexer.Settings(reader);
        }
    }

    private final BatchIndexerComponents components;

    // Metrics (shared by all batch indexers)
    private final AtomicLong batchesProcessed = new AtomicLong(0);
    private final AtomicLong ticksProcessed = new AtomicLong(0);
    private final AtomicLong batchesMovedToDlq = new AtomicLong(0);
    private final AtomicLong batchesSkipped = new AtomicLong(0);
    private final AtomicLong batchesDuplicate = new AtomicLong(0);

    // Streaming processing state
    private final StreamingAckTracker<ACK> streamingTracker;
    private final int streamingInsertBatchSize;
    private final long streamingFlushTimeoutMs;
    private int streamingUncommittedChunks;
    private long streamingOldestPendingSinceNanos;  // System.nanoTime() when the oldest uncommitted chunk was processed

    /**
     * Creates a new batch indexer.
     * <p>
     * Automatically calls {@link #createComponents(Settings, BoundPorts)} to initialize components
     * based on {@link #getRequiredComponents()}.
     *
     * @param name Service name (must not be null/blank)
     * @param settings The settings every batch indexer has
     * @param ports The bound ports; what the components of {@link #getRequiredComponents()} need is required
     * @throws org.evochora.util.InvalidConfigurationException if a required port is not bound, {@code dlq} is and
     *                                       {@code retry-tracker} is not, or one of {@code dlq} and
     *                                       {@code max-retries} is there without the other
     */
    protected AbstractBatchIndexer(String name,
                                   Settings settings,
                                   BoundPorts ports) {
        super(name, settings.base, ports);

        // Template method: Let subclass configure components
        this.components = createComponents(settings, ports);

        // Initialize streaming processing
        this.streamingInsertBatchSize = settings.insertBatchSize;
        this.streamingFlushTimeoutMs = settings.flushTimeoutMs;
        this.streamingTracker = new StreamingAckTracker<>();
    }

    /**
     * Component types available for batch indexers.
     * <p>
     * Used by {@link #getRequiredComponents()} to declare which components to use.
     */
    public enum ComponentType {
        /** Metadata reading component (polls DB for simulation metadata). */
        METADATA,

        /** Idempotency component (skip duplicate storage reads). */
        IDEMPOTENCY,

        /** Retry count component (count the failures of a batch; needs the resource {@code retry-tracker}). */
        RETRY_COUNT,

        /**
         * DLQ component (move a batch to the DLQ after more than {@code max-retries} failures; needs the
         * resources {@code retry-tracker} and {@code dlq}, and brings the retry count component with it).
         */
        DLQ
    }

    /**
     * Template method: Declare which components are REQUIRED for this indexer.
     * <p>
     * Required components MUST have their resources configured. If resources are missing,
     * the service will fail to start with an exception.
     * <p>
     * <strong>Default:</strong> Returns METADATA (standard batch indexer setup).
     * <p>
     * <strong>Examples:</strong>
     * <pre>
     * // Use default (no override needed for standard case!)
     *
     * // No components at all (direct Topic processing)
     * &#64;Override
     * protected Set&lt;ComponentType&gt; getRequiredComponents() {
     *     return EnumSet.noneOf(ComponentType.class);
     * }
     * </pre>
     *
     * <strong>Thread Safety:</strong> Called once during construction from the single service thread.
     *
     * @return set of required component types (never null)
     */
    protected Set<ComponentType> getRequiredComponents() {
        return EnumSet.of(ComponentType.METADATA);
    }

    /**
     * Template method: Declare which components are OPTIONAL for this indexer.
     * <p>
     * Optional components are created only if their resources are configured. If resources
     * are missing, the component is silently skipped (graceful degradation, no error). The one
     * exception is a dead letter queue bound without a retry tracker: the start fails.
     * <p>
     * <strong>Default:</strong> Returns empty set (no optional components).
     * <p>
     * IDEMPOTENCY, RETRY_COUNT and DLQ are available as optional components.
     * <p>
     * <strong>Examples:</strong>
     * <pre>
     * // Use default (no override needed if no optional components!)
     *
     * // With optional DLQ for poison message handling
     * &#64;Override
     * protected Set&lt;ComponentType&gt; getOptionalComponents() {
     *     return EnumSet.of(ComponentType.DLQ);
     * }
     *
     * // With optional idempotency + DLQ
     * &#64;Override
     * protected Set&lt;ComponentType&gt; getOptionalComponents() {
     *     return EnumSet.of(ComponentType.IDEMPOTENCY, ComponentType.DLQ);
     * }
     * </pre>
     *
     * <strong>Thread Safety:</strong> Called once during construction from the single service thread.
     *
     * @return set of optional component types (never null)
     */
    protected Set<ComponentType> getOptionalComponents() {
        return EnumSet.noneOf(ComponentType.class);
    }

    /**
     * Creates components based on {@link #getRequiredComponents()} and {@link #getOptionalComponents()}.
     * <p>
     * <strong>FINAL:</strong> Subclasses must NOT override this method.
     * Instead, override {@link #getRequiredComponents()} and {@link #getOptionalComponents()}.
     * <p>
     * <strong>Required components:</strong> Resources MUST be configured, service fails to start if missing.
     * <p>
     * <strong>Optional components:</strong> Resources MAY be configured, graceful degradation if missing.
     * <p>
     * All components use standardized config parameters:
     * <ul>
     *   <li>Metadata: {@code metadata-poll-interval-ms}, {@code metadata-max-poll-duration-ms}</li>
     *   <li>DLQ: {@code max-retries}, which is there exactly if the port {@code dlq} is bound</li>
     * </ul>
     *
     * @param settings the settings every batch indexer has
     * @param ports the bound ports
     * @return component configuration (may be null if no components requested)
     */
    private BatchIndexerComponents createComponents(Settings settings, BoundPorts ports) {
        OptionalInt maxRetries = settings.maxRetries.boundTogetherWith(ports, DLQ);

        Set<ComponentType> required = getRequiredComponents();
        Set<ComponentType> optional = getOptionalComponents();

        if (required.isEmpty() && optional.isEmpty()) return null;

        var builder = BatchIndexerComponents.builder();

        // Component 1: Metadata Reading
        // REQUIRED component - exception if resource missing
        if (required.contains(ComponentType.METADATA)) {
            IResourceSchemaAwareMetadataReader metadataReader = required(METADATA);
            int pollIntervalMs = settings.metadataPollIntervalMs;
            int maxPollDurationMs = settings.metadataMaxPollDurationMs;
            builder.withMetadata(new MetadataReadingComponent(
                metadataReader, pollIntervalMs, maxPollDurationMs));
        }
        // OPTIONAL metadata component - graceful skip if resource missing
        else if (optional.contains(ComponentType.METADATA)) {
            optional(METADATA).ifPresent(metadataReader -> {
                int pollIntervalMs = settings.metadataPollIntervalMs;
                int maxPollDurationMs = settings.metadataMaxPollDurationMs;
                builder.withMetadata(new MetadataReadingComponent(
                    metadataReader, pollIntervalMs, maxPollDurationMs));
            });
        }

        // Component 2: Idempotency
        // REQUIRED component - exception if resource missing
        if (required.contains(ComponentType.IDEMPOTENCY)) {
            builder.withIdempotency(new IdempotencyComponent(required(IDEMPOTENCY_TRACKER), topic.getConsumerGroup()));
        }
        // OPTIONAL idempotency component - graceful skip if resource missing
        else if (optional.contains(ComponentType.IDEMPOTENCY)) {
            optional(IDEMPOTENCY_TRACKER).ifPresent(tracker ->
                builder.withIdempotency(new IdempotencyComponent(tracker, topic.getConsumerGroup())));
        }

        // Component 3: Retry count
        // Created for RETRY_COUNT and for DLQ, which counts with it
        RetryCountComponent retryCount = null;
        String consumerGroup = topic.getConsumerGroup();
        if (required.contains(ComponentType.RETRY_COUNT) || required.contains(ComponentType.DLQ)) {
            retryCount = new RetryCountComponent(required(RETRY_TRACKER), consumerGroup);
        } else if (optional.contains(ComponentType.RETRY_COUNT) || optional.contains(ComponentType.DLQ)) {
            retryCount = optional(RETRY_TRACKER)
                .map(tracker -> new RetryCountComponent(tracker, consumerGroup))
                .orElse(null);
        }
        builder.withRetryCount(retryCount);

        // Component 4: DLQ
        // DLQ requires BOTH retry-tracker AND dlq resources to be present
        // REQUIRED component - exception if resources missing
        if (required.contains(ComponentType.DLQ)) {
            builder.withDlq(new DlqComponent<>(required(DLQ), maxRetries.getAsInt(), this.serviceName));
        }
        // OPTIONAL DLQ component - graceful skip if the dlq is missing; a dlq without a retry-tracker is a fault
        else if (optional.contains(ComponentType.DLQ)) {
            Optional<IDeadLetterQueueResource<BatchInfo>> dlq = optional(DLQ);
            if (dlq.isPresent()) {
                if (retryCount == null) {
                    throw ports.invalid(DLQ, "needs setting 'resources.retry-tracker', which is missing");
                }
                builder.withDlq(new DlqComponent<>(dlq.get(), maxRetries.getAsInt(), this.serviceName));
            }
        }

        return builder.build();
    }

    @Override
    protected final void indexRun(String runId) throws Exception {
        try {
            // Step 1: Wait for metadata (if component exists)
            if (components != null && components.metadata != null) {
                components.metadata.loadMetadata(runId);
                log.debug("Metadata loaded for run: {}", runId);
                BuildRevisionCheck.warnIfWrittenByAnotherBuild(components.metadata.getMetadata(), log);
            }

            // Step 2: Prepare tables (template method hook for subclasses)
            // Called AFTER metadata is loaded, so subclasses can use getMetadata()
            // for schema-dependent table creation (e.g., dimensions for EnvironmentIndexer).
            // It writes to the database, so a stop must not interrupt it: H2 writes its file
            // through an interruptible channel, which an interrupt closes for every thread
            setShutdownPhase(ShutdownPhase.PROCESSING);
            try {
                prepareTables(runId);
            } finally {
                setShutdownPhase(ShutdownPhase.WAITING);
            }

            // Step 3: Topic loop
            // Check both isStopRequested() (graceful) and isInterrupted() (forced)
            while (!isStopRequested() && !Thread.currentThread().isInterrupted()) {
                // A pause takes effect between two batches. What is pending is committed first, so
                // that the paused indexer holds no unacknowledged batch the topic would hand out
                // again after its claim timeout
                if (getCurrentState() == State.PAUSED) {
                    if (streamingUncommittedChunks > 0) {
                        commitPendingChunks();
                    }
                    checkPause();
                    continue;
                }

                // Without pending chunks the poll only needs to wake up to re-check the stop flag.
                // With pending chunks it may block no longer than the oldest one is allowed to wait.
                long pollTimeoutMs = streamingFlushTimeoutMs;
                if (streamingUncommittedChunks > 0) {
                    long pendingMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - streamingOldestPendingSinceNanos);
                    long remainingMs = streamingFlushTimeoutMs - pendingMs;
                    if (remainingMs <= 0) {
                        commitPendingChunks();
                        continue;
                    }
                    pollTimeoutMs = remainingMs;
                }

                TopicMessage<BatchInfo, ACK> msg = topic.poll(pollTimeoutMs, TimeUnit.MILLISECONDS);
                if (msg != null) {
                    processBatchMessage(msg);
                }
            }
        } finally {
            // Final commit of remaining data (always executed, even on interrupt!)
            if (streamingUncommittedChunks > 0) {
                boolean wasInterrupted = Thread.interrupted();
                try {
                    streamingCommitAndAck();
                } catch (Exception e) {
                    log.warn("Final streaming commit failed during shutdown: {}", e.getMessage());
                } finally {
                    if (wasInterrupted) {
                        Thread.currentThread().interrupt();
                    }
                }
            }

            // Hook for subclass cleanup (called after final commit)
            try {
                onShutdown();
            } catch (Exception e) {
                log.warn("Error during indexer shutdown cleanup: {}", e.getMessage());
                log.debug("Shutdown cleanup error details:", e);
            }
        }
    }

    /**
     * Commits the pending chunks and acknowledges the batches that are finished with them: when
     * the oldest of them has reached {@code flush-timeout-ms}, before a failed batch is released,
     * and when the indexer is paused.
     * <p>
     * A failed commit is logged and recorded here and goes no further; what it leaves behind is
     * described at {@link #streamingCommitAndAck()}.
     */
    private void commitPendingChunks() {
        try {
            streamingCommitAndAck();
        } catch (Exception e) {
            log.warn("Streaming commit failed (uncommitted chunks discarded, will be reprocessed on redelivery): {}", e.getMessage());
            recordError("STREAMING_COMMIT_FAILED", "Streaming commit failed",
                "Error: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    /**
     * Template method hook for cleanup operations when the indexer shuts down.
     * <p>
     * Called automatically in the finally block after final commit completes.
     * Subclasses can override this to perform cleanup (e.g., closing files, flushing buffers).
     * <p>
     * <strong>Error Handling:</strong> Exceptions are caught and logged as warnings.
     * They do not prevent shutdown from completing.
     *
     * @throws Exception if cleanup fails (will be caught and logged)
     */
    protected void onShutdown() throws Exception {
        // Default: no-op (subclasses override)
    }

    /**
     * Decides whether a batch spanning the given tick range holds anything this indexer consumes.
     * <p>
     * A batch answered with {@code false} is acknowledged without being read at all: no storage
     * access, no decompression, no deserialization. This is safe because every chunk carries its
     * own full snapshot and its delta chain ends at the chunk boundary, so skipping a batch cannot
     * leave a later one unable to reconstruct its state.
     * <p>
     * <strong>Default:</strong> every batch is processed. Override in indexers that consume only
     * part of the recorded ticks.
     * <p>
     * The decision must depend on the tick range alone. Batches arrive in arbitrary order and are
     * distributed across competing consumers, so an answer derived from anything else - a counter,
     * a previously seen batch - would differ between instances and between runs.
     *
     * @param tickStart First tick in the batch
     * @param tickEnd   Last tick in the batch
     * @return {@code true} if the batch must be read, {@code false} if it can be acknowledged as-is
     */
    protected boolean batchRequiresProcessing(long tickStart, long tickEnd) {
        return true;
    }

    /**
     * Processes a single batch notification message.
     * <p>
     * Reads TickDataChunks from storage one at a time, processes each via
     * {@link #processChunk}, and acknowledges message after successful processing.
     * <p>
     * <strong>Error Handling:</strong> A batch that fails (storage read failure, database
     * write failure) is NOT acknowledged but released: the topic hands it out again, and the
     * indexer goes on with other batches. With a retry count component, the first
     * failure of a batch is logged as WARN and recorded, a further one only at DEBUG; without
     * one, every failure is logged as WARN and recorded. With a DLQ component, a batch that has
     * failed more than {@code max-retries} times is moved to the DLQ and acknowledged; a move that
     * fails ends the indexer. A failed batch that is not moved is released to the topic, after the
     * pending chunks have been committed and the finished batches acknowledged, so that only
     * failed batches are unacknowledged when the topic hands them out again.
     *
     * @param msg Topic message containing BatchInfo
     * @throws InterruptedException if service is shutting down
     */
    private void processBatchMessage(TopicMessage<BatchInfo, ACK> msg) throws InterruptedException {
        BatchInfo batch = msg.payload();
        String batchId = batch.getStoragePath();

        log.debug("Received BatchInfo: storagePath={}, ticks=[{}-{}]",
            batch.getStoragePath(), batch.getTickStart(), batch.getTickEnd());

        // A message that was processed and acknowledged and is delivered once more is skipped.
        // It is recognised by its id: a new message that announces the same batch again, as a
        // continued run sends one for the batch it writes once more, is no delivery repeated
        if (components != null && components.idempotency != null) {
            if (components.idempotency.isProcessed(msg.messageId())) {
                log.warn("Batch {} was delivered again after it had been processed and is skipped", tickRange(batch));
                recordError("DUPLICATE_BATCH", "Batch delivered again after it had been processed",
                    "BatchId: " + batchId);
                topic.ack(msg);
                batchesProcessed.incrementAndGet();
                batchesDuplicate.incrementAndGet();
                return;
            }
        }

        // Relevance check: a batch holding no tick this indexer consumes is acknowledged without
        // being read. The chunks it contains are self-contained, so nothing later depends on them
        // having been parsed.
        if (!batchRequiresProcessing(batch.getTickStart(), batch.getTickEnd())) {
            log.debug("Skipping batch without relevant ticks: {}, ticks=[{}-{}]",
                batchId, batch.getTickStart(), batch.getTickEnd());
            topic.ack(msg);
            batchesProcessed.incrementAndGet();
            batchesSkipped.incrementAndGet();
            return;
        }

        try {
            StoragePath storagePath = StoragePath.of(batch.getStoragePath());

            // Streaming path: process one chunk at a time via forEachChunk.
            // Retry count clearing and idempotency marking happen in streamingCommitAndAck()
            // after the batch is actually committed.
            processStreamingBatch(batch, storagePath, msg);

        } catch (InterruptedException e) {
            // Normal shutdown - re-throw to stop service
            log.debug("Interrupted while processing batch: {}", batchId);
            throw e;

        } catch (Exception e) {
            if (CauseChain.isInterruptInduced(e)) {
                // A stop broke the handling off, e.g. a read from a channel that an interrupt
                // closes: that is no failure of the batch, which stays unacknowledged
                log.debug("Interrupted while processing batch: {}", batchId);
                throw new InterruptedException("Interrupted while processing batch " + batchId);
            }
            // Transient error - reported, but the indexer goes on with other batches
            int failures = reportBatchFailure(batch, e);

            if (components != null && components.dlq != null && components.dlq.shouldMoveToDlq(failures)) {
                @SuppressWarnings("unchecked")
                DlqComponent<BatchInfo, ACK> dlqComponent = (DlqComponent<BatchInfo, ACK>) components.dlq;
                try {
                    // Any other failure of the move ends the indexer: the batch could be neither
                    // indexed nor given up
                    dlqComponent.moveToDlq(msg, e, failures);
                } catch (InterruptedException ie) {
                    log.debug("Interrupted while moving batch to DLQ: {}", batchId);
                    throw ie;
                }
                topic.ack(msg);  // ACK original - now in DLQ
                batchesProcessed.incrementAndGet();  // Count as processed
                batchesMovedToDlq.incrementAndGet();  // Track DLQ moves
                log.warn("Moved batch {} to the dead letter queue after {} failed attempts: {}",
                    tickRange(batch), failures, e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
                recordError("BATCH_MOVED_TO_DLQ", "Batch moved to the dead letter queue",
                    "BatchId: " + batchId + ", Failures: " + failures + ", Error: " + CauseChain.messages(e));
                try {
                    components.retryCount.clearAfterMoveToDlq(batchId);
                } catch (Exception trackerFailure) {
                    reportRetryTrackingFailure("clear the count of", batch, trackerFailure);
                }
                return;
            }

            // NO ack. What is finished is acknowledged first: the topic may hand out again every
            // unacknowledged message of this reader with the released one. The failed batch is
            // no longer in the streaming tracker; processStreamingBatch removed it.
            if (streamingUncommittedChunks > 0) {
                commitPendingChunks();
            }
            topic.release(msg);
        }
    }

    /**
     * Reports a failed attempt at a batch and returns how often the batch has failed.
     * <p>
     * With a retry count component the first failure is a WARN with a recorded error, and a
     * further one is logged at DEBUG only. Without one the indexer cannot tell a first failure
     * from a repeated one, and every failure is a WARN with a recorded error. A failure the retry
     * tracker cannot count is reported as one without a retry count component, after the
     * tracker's own failure. A failure at which the batch is moved to the dead letter queue is
     * not reported here: the caller reports the move, so that a batch moved at its first failure
     * is not said to be tried again.
     * <p>
     * The lines name the batch by its tick range and the WARN carries only the outermost message
     * of the cause; the recorded error carries the storage path and the whole cause chain, and so
     * does the DEBUG line of a repeated failure, apart from the path.
     *
     * @param batch the batch that failed
     * @param e     the cause of the failure
     * @return the number of failures of the batch, as the retry count component counts them;
     *         0 without a retry count component or when the tracker cannot count the failure,
     *         which never moves the batch to a dead letter queue
     */
    private int reportBatchFailure(BatchInfo batch, Exception e) {
        String batchId = batch.getStoragePath();
        String details = "BatchId: " + batchId + ", Error: " + CauseChain.messages(e);
        if (components == null || components.retryCount == null) {
            reportUncountedBatchFailure(batch, e, details);
            return 0;
        }
        int failures;
        try {
            failures = components.retryCount.recordFailure(batchId);
        } catch (Exception trackerFailure) {
            reportRetryTrackingFailure("count the failure of", batch, trackerFailure);
            reportUncountedBatchFailure(batch, e, details);
            return 0;
        }
        if (components.dlq != null && components.dlq.shouldMoveToDlq(failures)) {
            // Not tried again: the move to the dead letter queue is its report
            return failures;
        }
        if (failures == 1) {
            log.warn("Batch {} could not be processed and is tried again; until then it is missing in the index: {}",
                tickRange(batch), e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
            recordError("BATCH_PROCESSING_FAILED", "Batch processing failed", details);
        } else {
            log.debug("Batch {} failed again ({} failures): {}", tickRange(batch), failures, CauseChain.messages(e));
        }
        return failures;
    }

    /**
     * Reports a failed attempt at a batch whose failures are not counted, as a WARN with a
     * recorded error at every attempt.
     *
     * @param batch   the batch that failed
     * @param e       the cause of the failure
     * @param details the details of the recorded error
     */
    private void reportUncountedBatchFailure(BatchInfo batch, Exception e, String details) {
        log.warn("Batch {} could not be processed and is tried again; until then it is missing in the index: {}",
            tickRange(batch), e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
        recordError("BATCH_PROCESSING_FAILED", "Batch processing failed", details);
    }

    /**
     * Reports that the retry tracker failed, as a WARN with a recorded error. The indexer goes on:
     * what the tracker could not do is left undone, and no count is made up in its place.
     * <p>
     * An interrupt the tracker reports is kept on the thread, so that the indexer stops.
     *
     * @param operation what the tracker was to do, such as {@code "count the failure of"}
     * @param batch     the batch the tracker was asked about
     * @param e         the tracker's failure
     */
    private void reportRetryTrackingFailure(String operation, BatchInfo batch, Exception e) {
        if (e instanceof InterruptedException) {
            Thread.currentThread().interrupt();
        }
        log.warn("The retry tracker could not {} batch {}: {}", operation, tickRange(batch), e.getMessage());
        recordError("RETRY_TRACKING_FAILED", "Retry tracking failed",
            "BatchId: " + batch.getStoragePath() + ", Error: " + CauseChain.messages(e));
    }

    /**
     * Names a batch in the log by the ticks it holds, such as {@code 1700000-1790000}.
     *
     * @param batch the batch
     * @return the first and the last tick of the batch, joined by a hyphen
     */
    private static String tickRange(BatchInfo batch) {
        return batch.getTickStart() + "-" + batch.getTickEnd();
    }

    /**
     * Processes a batch using the streaming path.
     * <p>
     * Reads chunks one at a time via {@code forEachChunk}, calling {@link #processChunk}
     * for each. Commits are triggered every {@code insert-batch-size} chunks. Batch completion
     * and ACK tracking are managed by {@link StreamingAckTracker}.
     *
     * @param batch     The batch info from the topic message
     * @param path      The resolved storage path
     * @param msg       The topic message to ACK after all chunks are committed
     * @throws Exception if reading, processing, or committing fails
     */
    private void processStreamingBatch(BatchInfo batch, StoragePath path,
                                       TopicMessage<BatchInfo, ACK> msg) throws Exception {
        // Tracked by the id of the message: two messages may announce the same batch
        String messageId = msg.messageId();
        streamingTracker.registerBatch(messageId, msg);

        try {
            readAndProcessChunks(path, messageId);

            streamingTracker.completeBatch(messageId);
            ackCompletedBatches();

            log.debug("Streamed batch: {}, ticks=[{}-{}]",
                batch.getStoragePath(), batch.getTickStart(), batch.getTickEnd());
        } catch (Exception e) {
            streamingTracker.removeBatch(messageId);
            throw e;
        }
    }

    /**
     * Reads chunks from storage and processes them one at a time.
     * <p>
     * Default implementation uses {@link org.evochora.datapipeline.api.resources.storage.IBatchStorageRead#forEachChunk} with the configured
     * {@link #getChunkFieldFilter()}, calling {@link #processChunk} per chunk
     * and {@link #onChunkStreamed} for tracker/commit bookkeeping.
     * <p>
     * Subclasses can override to use a different read strategy (e.g., raw-byte
     * streaming via {@code forEachRawChunk} for pass-through storage).
     *
     * @param path    The resolved storage path
     * @param messageId The id of the message that announced the batch, under which the batch is tracked
     * @throws Exception if reading, processing, or committing fails
     */
    protected void readAndProcessChunks(StoragePath path, String messageId) throws Exception {
        storage.forEachChunk(path, getChunkFieldFilter(), chunk -> {
            processChunk(chunk);
            onChunkStreamed(messageId, chunk.getTickCount());
        });
    }

    /**
     * Records a streamed chunk for tracker and commit bookkeeping.
     * <p>
     * Must be called once per chunk in {@link #readAndProcessChunks} after the chunk
     * has been processed. Tracks chunk completion in {@link StreamingAckTracker} and
     * triggers a commit when {@code insert-batch-size} uncommitted chunks have accumulated.
     *
     * @param messageId The id of the message that announced the batch
     * @param tickCount Number of ticks in the processed chunk
     * @throws Exception if commit fails
     */
    protected final void onChunkStreamed(String messageId, int tickCount) throws Exception {
        streamingTracker.onChunkProcessed(messageId, tickCount);
        if (streamingUncommittedChunks == 0) {
            streamingOldestPendingSinceNanos = System.nanoTime();
        }
        streamingUncommittedChunks++;

        if (streamingUncommittedChunks >= streamingInsertBatchSize) {
            streamingCommitAndAck();
        }

        Thread.yield();
    }

    /**
     * Commits processed chunks and acknowledges completed batches.
     * <p>
     * Called when the uncommitted chunk count reaches {@code insert-batch-size}, when the oldest
     * uncommitted chunk has waited {@code flush-timeout-ms}, or during shutdown. After committing,
     * drains all fully completed batches from the tracker and ACKs their topic messages.
     * <p>
     * A failed commit discards every pending chunk and every batch the tracker holds, whichever
     * of the three triggered it: none of those batches is acknowledged, so the topic redelivers
     * them after the claim timeout and they are processed again. A batch kept in the tracker would
     * otherwise be marked committed by the next commit, which does not hold its chunks, and be
     * acknowledged without its data written.
     *
     * @throws Exception if commit or ACK fails
     */
    private void streamingCommitAndAck() throws Exception {
        setShutdownPhase(ShutdownPhase.PROCESSING);
        try {
            commitProcessedChunks();
            streamingTracker.onCommit();
            ackCompletedBatches();

            streamingUncommittedChunks = 0;
        } catch (Exception e) {
            streamingTracker.clear();
            streamingUncommittedChunks = 0;
            throw e;
        } finally {
            setShutdownPhase(ShutdownPhase.WAITING);
        }
    }

    /**
     * Drains and ACKs all fully committed and completed batches from the streaming tracker.
     * <p>
     * A batch is eligible for ACK when all its chunks have been both processed (streamed
     * from storage) and committed (written to database). Called after every commit in
     * {@link #streamingCommitAndAck()}, and also after {@link StreamingAckTracker#completeBatch}
     * to handle the case where all chunks were already committed before the batch finished
     * streaming (chunk count is exact multiple of {@code insert-batch-size}).
     */
    @SuppressWarnings("unchecked")
    private void ackCompletedBatches() {
        for (StreamingAckTracker.CompletedBatch<ACK> completed : streamingTracker.drainCompleted()) {
            TopicMessage<BatchInfo, ACK> batchMsg = (TopicMessage<BatchInfo, ACK>) completed.message();
            topic.ack(batchMsg);
            batchesProcessed.incrementAndGet();
            ticksProcessed.addAndGet(completed.ticksProcessed());

            if (components != null && components.idempotency != null) {
                components.idempotency.markProcessed(completed.messageId());
            }
            if (components != null && components.retryCount != null) {
                clearRetryCount(batchMsg.payload(), batchMsg.payload().getStoragePath());
            }
        }
    }

    /**
     * Forgets the failures of a processed batch and, if it had failed before, reports that it is
     * processed now. A failure of the retry tracker is reported, and what it could not do is left
     * undone: without the count the INFO line is left out, and an uncleared count stays until the
     * tracker evicts it.
     *
     * @param batch   the processed batch
     * @param batchId the batch identifier, its storage path
     */
    private void clearRetryCount(BatchInfo batch, String batchId) {
        int failures;
        try {
            failures = components.retryCount.failureCount(batchId);
        } catch (Exception trackerFailure) {
            reportRetryTrackingFailure("read the count of", batch, trackerFailure);
            return;
        }
        if (failures == 0) {
            return;
        }
        log.info("Batch {} was processed after {} failed attempts", tickRange(batch), failures);
        try {
            components.retryCount.clear(batchId);
        } catch (Exception trackerFailure) {
            reportRetryTrackingFailure("clear the count of", batch, trackerFailure);
        }
    }

    /**
     * Gets the simulation metadata.
     * <p>
     * This method provides access to metadata loaded by the MetadataReadingComponent.
     * Only available after the component has successfully loaded metadata.
     * <p>
     * <strong>Usage:</strong> Typically called in {@link #prepareTables(String)} to extract
     * environment properties, organism configurations, or other metadata needed for indexing.
     *
     * @return The simulation metadata
     * @throws IllegalStateException if metadata component is not configured or metadata not yet loaded
     */
    protected final SimulationMetadata getMetadata() {
        if (components == null || components.metadata == null) {
            throw new IllegalStateException(
                "Metadata component not available. Override getRequiredComponents() to include IndexerComponent.METADATA.");
        }
        return components.metadata.getMetadata();
    }

    /**
     * Template method hook for table preparation before batch processing.
     * <p>
     * Called automatically by {@link #indexRun(String)} after metadata is loaded
     * (if {@link ComponentType#METADATA} is enabled) but before topic processing begins.
     * <p>
     * <strong>Default implementation:</strong> Does nothing (no-op).
     * <p>
     * <strong>Usage:</strong> Override to create tables with metadata-dependent schemas.
     * Use {@link #getMetadata()} to access loaded metadata.
     * <p>
     * <strong>Idempotency:</strong> Must use CREATE TABLE IF NOT EXISTS for safety.
     * Multiple indexer instances may call this concurrently.
     * <p>
     * It runs in the PROCESSING phase: a stop waits for it instead of interrupting it.
     *
     * @param runId The simulation run ID (schema already set by AbstractIndexer)
     * @throws Exception if table preparation fails
     */
    protected void prepareTables(String runId) throws Exception {
        // Default: no-op (subclasses override to create tables)
    }

    /**
     * Returns the field filter for wire-level protobuf field skipping during chunk parsing.
     * <p>
     * Override in subclasses to skip heavy fields that this indexer does not need.
     * Skipped fields are discarded at the {@link com.google.protobuf.CodedInputStream} level
     * without allocating Java objects, saving hundreds of MB per chunk.
     * <p>
     * <strong>Default:</strong> {@link ChunkFieldFilter#ALL} (no fields skipped).
     *
     * <strong>Thread Safety:</strong> Called from the single service thread only.
     *
     * @return The field filter to apply during chunk parsing
     */
    protected ChunkFieldFilter getChunkFieldFilter() {
        return ChunkFieldFilter.ALL;
    }

    /**
     * Returns the configured insert batch size for streaming processing.
     * <p>
     * This controls how many chunks are accumulated before a commit is triggered.
     *
     * <strong>Thread Safety:</strong> Called from the single service thread only.
     *
     * @return The insert batch size (default: 5)
     */
    protected int getInsertBatchSize() {
        return streamingInsertBatchSize;
    }

    /**
     * Processes a single chunk during streaming processing.
     * <p>
     * Called once per chunk during {@code forEachChunk} iteration. Implementations should
     * write the chunk's data to the database without committing — commits are handled by
     * {@link #commitProcessedChunks()} based on {@code insert-batch-size}.
     *
     * <strong>Thread Safety:</strong> Called from the single service thread only.
     *
     * @param chunk The filtered and transformed chunk to process
     * @throws Exception if processing fails
     */
    protected abstract void processChunk(TickDataChunk chunk) throws Exception;

    /**
     * Commits all chunks processed since the last commit.
     * <p>
     * Called when {@code insert-batch-size} chunks have been processed, on timeout, or
     * during shutdown. Implementations should commit all accumulated database writes.
     *
     * <strong>Thread Safety:</strong> Called from the single service thread only.
     *
     * @throws Exception if commit fails
     */
    protected abstract void commitProcessedChunks() throws Exception;

    /**
     * Adds batch indexer metrics to the metrics map.
     * <p>
     * Subclasses can override to add their own metrics, but must call super.
     *
     * @param metrics Metrics map to populate
     */
    @Override
    protected void addCustomMetrics(Map<String, Number> metrics) {
        super.addCustomMetrics(metrics);

        // batches_processed counts every acknowledged batch, including those never read: the ones
        // recognised as duplicates and the ones holding no relevant tick. batches_duplicate is the
        // first group and batches_skipped the second, so neither must be added to it.
        metrics.put("batches_processed", batchesProcessed.get());
        metrics.put("ticks_processed", ticksProcessed.get());
        metrics.put("batches_moved_to_dlq", batchesMovedToDlq.get());
        metrics.put("batches_skipped", batchesSkipped.get());
        metrics.put("batches_duplicate", batchesDuplicate.get());
    }

    /**
     * Tracks batch completion and commit progress for streaming processing.
     * <p>
     * A batch is tracked under the id of the message that announced it, so that two messages
     * announcing the same batch are kept apart.
     * <p>
     * Manages the relationship between chunk processing, commits, and batch ACKs.
     * A batch can only be ACKed when all its chunks are both processed AND committed.
     * <p>
     * <strong>Thread Safety:</strong> Not thread-safe. Used only from the single service thread.
     *
     * @param <ACK> The acknowledgment token type
     */
    static class StreamingAckTracker<ACK> {

        private final List<PendingBatch<ACK>> pending = new ArrayList<>();

        /**
         * Registers a new batch for tracking.
         *
         * @param messageId The id of the message that announced the batch
         * @param msg     The topic message to ACK when the batch is fully committed
         */
        void registerBatch(String messageId, TopicMessage<?, ACK> msg) {
            pending.add(new PendingBatch<>(messageId, msg));
        }

        /**
         * Records that a chunk from the specified batch has been processed.
         *
         * @param messageId The id of the message that announced the batch
         * @param tickCount Number of ticks in the processed chunk
         */
        void onChunkProcessed(String messageId, int tickCount) {
            PendingBatch<ACK> batch = findBatch(messageId);
            batch.chunksProcessed++;
            batch.ticksProcessed += tickCount;
        }

        /**
         * Marks a batch as complete (all chunks have been streamed from storage).
         *
         * @param messageId The id of the message that announced the batch
         */
        void completeBatch(String messageId) {
            findBatch(messageId).complete = true;
        }

        /**
         * Records that a commit has occurred, advancing the committed chunk count
         * for all pending batches to match their processed chunk count.
         * <p>
         * <strong>Invariant:</strong> This assumes a single {@code commitProcessedChunks()} call
         * atomically commits data for all pending batches (single JDBC connection, single commit).
         * If the commit model ever changes to per-batch commits, this method must be revised.
         */
        void onCommit() {
            for (PendingBatch<ACK> b : pending) {
                b.chunksCommitted = b.chunksProcessed;
            }
        }

        /**
         * Removes all pending batches from the tracker.
         * <p>
         * Called after a commit failure to discard stale state. Without this,
         * redelivered messages would create duplicate entries that block
         * {@link #drainCompleted()}.
         */
        void clear() {
            pending.clear();
        }

        /**
         * Removes a batch from tracking (used on processing failure).
         *
         * @param messageId The id of the message whose batch is removed
         */
        void removeBatch(String messageId) {
            Iterator<PendingBatch<ACK>> it = pending.iterator();
            while (it.hasNext()) {
                if (it.next().messageId.equals(messageId)) {
                    it.remove();
                    return;
                }
            }
        }

        /**
         * Drains completed batches from the front of the pending list.
         * <p>
         * A batch is complete when all chunks have been streamed ({@code complete == true})
         * and all processed chunks have been committed ({@code chunksCommitted >= chunksProcessed}).
         * Stops at the first incomplete batch to preserve processing order.
         *
         * @return List of completed batches (removed from pending)
         */
        List<CompletedBatch<ACK>> drainCompleted() {
            List<CompletedBatch<ACK>> completed = new ArrayList<>();
            Iterator<PendingBatch<ACK>> it = pending.iterator();
            while (it.hasNext()) {
                PendingBatch<ACK> b = it.next();
                if (b.complete && b.chunksCommitted >= b.chunksProcessed) {
                    completed.add(new CompletedBatch<>(b.messageId, b.message, b.ticksProcessed));
                    it.remove();
                } else {
                    break;
                }
            }
            return completed;
        }

        /**
         * Completed batch information for ACK processing.
         *
         * @param messageId      The id of the message that announced the batch
         * <strong>Thread Safety:</strong> Immutable record, inherently thread-safe.
         *
         * @param message        The topic message to ACK
         * @param ticksProcessed Total ticks processed in this batch
         * @param <ACK>          The acknowledgment token type
         */
        record CompletedBatch<ACK>(String messageId, TopicMessage<?, ACK> message, int ticksProcessed) {}

        private PendingBatch<ACK> findBatch(String messageId) {
            for (int i = pending.size() - 1; i >= 0; i--) {
                if (pending.get(i).messageId.equals(messageId)) {
                    return pending.get(i);
                }
            }
            throw new IllegalStateException("No batch is tracked for message: " + messageId);
        }

        private static class PendingBatch<ACK> {
            private final String messageId;
            final TopicMessage<?, ACK> message;
            int chunksProcessed;
            int chunksCommitted;
            boolean complete;
            int ticksProcessed;

            PendingBatch(String messageId, TopicMessage<?, ACK> msg) {
                this.messageId = messageId;
                this.message = msg;
            }
        }
    }

    /**
     * Component configuration for batch indexers.
     * <p>
     * <strong>Thread Safety:</strong> Components are <strong>NOT thread-safe</strong>.
     * Each service instance creates its own component instances. Never share
     * components between service instances or threads.
     * <p>
     * Use builder pattern for extensibility:
     * <pre>
     * BatchIndexerComponents.builder()
     *     .withMetadata(...)
     *     .withIdempotency(...)
     *     .withRetryCount(...)
     *     .withDlq(...)
     *     .build()
     * </pre>
     */
    public static class BatchIndexerComponents {
        /** Metadata reading component (optional). */
        public final MetadataReadingComponent metadata;

        /** Idempotency component (optional). */
        public final IdempotencyComponent idempotency;

        /** Retry count component (optional). */
        public final RetryCountComponent retryCount;

        /** DLQ component (optional; present only together with the retry count component). */
        public final DlqComponent<BatchInfo, Object> dlq;

        private BatchIndexerComponents(MetadataReadingComponent metadata,
                                       IdempotencyComponent idempotency,
                                       RetryCountComponent retryCount,
                                       DlqComponent<BatchInfo, Object> dlq) {
            this.metadata = metadata;
            this.idempotency = idempotency;
            this.retryCount = retryCount;
            this.dlq = dlq;
        }

        /**
         * Creates a new builder for BatchIndexerComponents.
         *
         * @return new builder instance
         */
        public static Builder builder() {
            return new Builder();
        }

        /**
         * Builder for BatchIndexerComponents.
         * <p>
         * Enables fluent API for component configuration and ensures
         * {@code final} fields in BatchIndexerComponents.
         */
        public static class Builder {
            private MetadataReadingComponent metadata;
            private IdempotencyComponent idempotency;
            private RetryCountComponent retryCount;
            private DlqComponent<BatchInfo, Object> dlq;

            /**
             * Configures metadata reading component.
             *
             * @param c Metadata reading component (may be null)
             * @return this builder for chaining
             */
            public Builder withMetadata(MetadataReadingComponent c) {
                this.metadata = c;
                return this;
            }

            /**
             * Configures idempotency component.
             *
             * @param c Idempotency component (may be null)
             * @return this builder for chaining
             */
            public Builder withIdempotency(IdempotencyComponent c) {
                this.idempotency = c;
                return this;
            }

            /**
             * Configures retry count component.
             *
             * @param c Retry count component (may be null)
             * @return this builder for chaining
             */
            public Builder withRetryCount(RetryCountComponent c) {
                this.retryCount = c;
                return this;
            }

            /**
             * Configures DLQ component.
             *
             * @param c DLQ component (may be null)
             * @return this builder for chaining
             */
            public Builder withDlq(DlqComponent<BatchInfo, Object> c) {
                this.dlq = c;
                return this;
            }

            /**
             * Builds the component configuration.
             * <p>
             * <strong>Thread Safety:</strong> Not thread-safe. Builder is used during construction only.
             *
             * @return new BatchIndexerComponents instance
             */
            public BatchIndexerComponents build() {
                return new BatchIndexerComponents(metadata, idempotency, retryCount, dlq);
            }
        }
    }
}
