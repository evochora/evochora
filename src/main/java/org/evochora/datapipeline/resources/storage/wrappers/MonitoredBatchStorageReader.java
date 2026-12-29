package org.evochora.datapipeline.resources.storage.wrappers;

import java.io.IOException;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.evochora.datapipeline.api.resources.storage.CheckedConsumer;
import org.evochora.datapipeline.api.contracts.TickDataChunk;
import org.evochora.datapipeline.api.resources.IMonitorable;
import org.evochora.datapipeline.api.resources.IResource;
import org.evochora.datapipeline.api.resources.IWrappedResource;
import org.evochora.datapipeline.api.resources.OperationalError;
import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.api.resources.storage.BatchFileListResult;
import org.evochora.datapipeline.api.resources.storage.ChunkFieldFilter;
import org.evochora.datapipeline.api.resources.storage.ITickRelevance;
import org.evochora.datapipeline.api.resources.storage.IResourceBatchStorageRead;
import org.evochora.datapipeline.api.resources.storage.RawChunk;
import org.evochora.datapipeline.api.resources.storage.StoragePath;
import org.evochora.datapipeline.utils.monitoring.SlidingWindowCounter;
import org.evochora.datapipeline.utils.monitoring.SlidingWindowPercentiles;
import org.evochora.util.ConfigReader;

import com.google.protobuf.MessageLite;
import com.google.protobuf.Parser;

/**
 * Monitored wrapper for batch storage read operations.
 * <p>
 * Tracks per-service read metrics: batches and messages read, bytes read, read errors, the
 * rates of reads and bytes, and the average read latency.
 */
public class MonitoredBatchStorageReader implements IResourceBatchStorageRead, IWrappedResource, IMonitorable {

    /**
     * The settings of a reader of a storage, read from the settings of the binding.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    private static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
        private static final String METRICS_WINDOW = KEYS.add("metrics-window");

        /** The milliseconds over which the metrics average, where the binding names them; whole seconds, at least one. */
        private final Optional<Long> metricsWindowMs;

        /**
         * Reads the settings from the settings of the binding.
         *
         * @param reader the reader of the block
         * @throws org.evochora.util.InvalidConfigurationException if a setting is of the wrong type or out of its
         *                                       range; the message names the setting
         */
        private Settings(ConfigReader reader) {
            metricsWindowMs = reader.optional(METRICS_WINDOW,
                key -> reader.requiredDuration(key, TimeUnit.SECONDS, 1000, SlidingWindowCounter.MAX_WINDOW_MS));
        }
    }

    private final IResourceBatchStorageRead delegate;

    // Read metrics (cumulative)
    private final AtomicLong batchesRead = new AtomicLong(0);
    private final AtomicLong bytesRead = new AtomicLong(0);
    private final AtomicLong readErrors = new AtomicLong(0);
    private final AtomicLong messagesRead = new AtomicLong(0);

    // Performance metrics (sliding window using unified utils)
    private final SlidingWindowCounter readsCounter;
    private final SlidingWindowCounter bytesCounter;
    private final SlidingWindowPercentiles latencyTracker;

    /**
     * Wraps a batch storage reader for one service binding.
     * <p>
     * The wrapper counts and times the calls it forwards; it holds no I/O resources and never
     * closes the delegate.
     *
     * @param delegate      the reader every call is forwarded to
     * @param context       the binding, whose settings may name the window of the metrics
     * @param windowMs the milliseconds over which the sliding metric windows average where the
     *                      binding names none
     * @throws org.evochora.util.InvalidConfigurationException if the settings of the binding are rejected
     */
    public MonitoredBatchStorageReader(IResourceBatchStorageRead delegate, ResourceContext context, long windowMs) {
        this.delegate = delegate;

        Settings settings = new Settings(ConfigReader.ofEntry(context.settings(), Settings.KEYS));
        long bindingWindowMs = settings.metricsWindowMs.orElse(windowMs);
        this.readsCounter = new SlidingWindowCounter(bindingWindowMs);
        this.bytesCounter = new SlidingWindowCounter(bindingWindowMs);
        this.latencyTracker = new SlidingWindowPercentiles(bindingWindowMs);
    }

    /**
     * Records a read operation for performance tracking.
     * This is an O(1) operation using unified monitoring utils.
     */
    private void recordRead(long bytes, long latencyNanos) {
        readsCounter.recordCount();
        bytesCounter.recordSum(bytes);
        latencyTracker.record(latencyNanos);
    }

    @Override
    public BatchFileListResult listBatchFiles(String runId, String continuationToken, int maxResults,
                                               long startTick, long endTick, SortOrder sortOrder) throws IOException {
        return delegate.listBatchFiles(runId, continuationToken, maxResults, startTick, endTick, sortOrder);
    }

    @Override
    public java.util.Optional<StoragePath> findLastBatchFile(String runId) throws IOException {
        return delegate.findLastBatchFile(runId);
    }

    @Override
    public java.util.Optional<StoragePath> findBatchFileContaining(String runId, long tick) throws IOException {
        return delegate.findBatchFileContaining(runId, tick);
    }

    /**
     * {@inheritDoc}
     * <p>
     * Delegates to the underlying storage with per-service read metrics (batch count, latency).
     * <p>
     * <strong>Thread Safety:</strong> Thread-safe. Metrics use atomic counters; delegates to thread-safe storage.
     */
    @Override
    public void forEachRawChunk(StoragePath path,
                                CheckedConsumer<RawChunk> consumer) throws Exception {
        long startNanos = System.nanoTime();
        try {
            AtomicLong chunkBytes = new AtomicLong(0);
            delegate.forEachRawChunk(path, rawChunk -> {
                chunkBytes.addAndGet(rawChunk.data().length);
                consumer.accept(rawChunk);
            });

            batchesRead.incrementAndGet();
            long totalBytes = chunkBytes.get();
            bytesRead.addAndGet(totalBytes);
            long latencyNanos = System.nanoTime() - startNanos;
            recordRead(totalBytes, latencyNanos);
        } catch (Exception e) {
            readErrors.incrementAndGet();
            throw e;
        }
    }

    /**
     * {@inheritDoc}
     * <p>
     * Delegates to the underlying storage with per-service read metrics (batch count, latency).
     * <p>
     * <strong>Thread Safety:</strong> Thread-safe. Metrics use atomic counters; delegates to thread-safe storage.
     */
    @Override
    public void forEachChunk(StoragePath path, ChunkFieldFilter filter,
                             CheckedConsumer<TickDataChunk> consumer) throws Exception {
        long startNanos = System.nanoTime();
        try {
            AtomicLong chunkBytes = new AtomicLong(0);
            delegate.forEachChunk(path, filter, chunk -> {
                chunkBytes.addAndGet(chunk.getSerializedSize());
                consumer.accept(chunk);
            });

            batchesRead.incrementAndGet();
            long totalBytes = chunkBytes.get();
            bytesRead.addAndGet(totalBytes);
            long latencyNanos = System.nanoTime() - startNanos;
            recordRead(totalBytes, latencyNanos);
        } catch (Exception e) {
            readErrors.incrementAndGet();
            throw e;
        }
    }

    /**
     * {@inheritDoc}
     * <p>
     * Passes the relevance on to the underlying storage. Without this the interface default would
     * apply, which refuses a narrowing relevance rather than answering it with unfiltered chunks -
     * so a reader asking for one would fail against every wrapped resource.
     * <p>
     * <strong>Thread Safety:</strong> Thread-safe. Metrics use atomic counters; delegates to thread-safe storage.
     */
    @Override
    public void forEachChunk(StoragePath path, ChunkFieldFilter filter, ITickRelevance relevance,
                             CheckedConsumer<TickDataChunk> consumer) throws Exception {
        long startNanos = System.nanoTime();
        try {
            AtomicLong chunkBytes = new AtomicLong(0);
            delegate.forEachChunk(path, filter, relevance, chunk -> {
                chunkBytes.addAndGet(chunk.getSerializedSize());
                consumer.accept(chunk);
            });

            batchesRead.incrementAndGet();
            long totalBytes = chunkBytes.get();
            bytesRead.addAndGet(totalBytes);
            long latencyNanos = System.nanoTime() - startNanos;
            recordRead(totalBytes, latencyNanos);
        } catch (Exception e) {
            readErrors.incrementAndGet();
            throw e;
        }
    }

    // Default methods (forEachChunkUntil, listBatchFiles overloads) delegate to the monitored methods above.

    @Override
    public <T extends MessageLite> T readMessage(StoragePath path, Parser<T> parser) throws IOException {
        long startNanos = System.nanoTime();
        try {
            T message = delegate.readMessage(path, parser);

            // Update cumulative metrics
            messagesRead.incrementAndGet();
            long bytes = message.getSerializedSize();
            bytesRead.addAndGet(bytes);

            // Record performance metrics
            long latencyNanos = System.nanoTime() - startNanos;
            recordRead(bytes, latencyNanos);

            return message;
        } catch (IOException e) {
            readErrors.incrementAndGet();
            throw e;
        }
    }

    @Override
    public List<String> listRunIds(Instant afterTimestamp) throws IOException {
        // Simple delegation, like listBatchFiles.
        return delegate.listRunIds(afterTimestamp);
    }

    @Override
    public Optional<StoragePath> findMetadataPath(String runId) throws IOException {
        // Simple delegation - no metrics for now (can be added later if needed)
        return delegate.findMetadataPath(runId);
    }

    @Override
    public Optional<String> findRunId(String name) throws IOException {
        return delegate.findRunId(name);
    }

    @Override
    public String getResourceName() {
        return delegate.getResourceName();
    }

    @Override
    public IResource.UsageState getUsageState() {
        // Delegate to the underlying storage resource
        return delegate.getUsageState();
    }

    @Override
    public Map<String, Number> getMetrics() {
        return Map.of(
            "batches_read", batchesRead.get(),
            "messages_read", messagesRead.get(),
            "bytes_read", bytesRead.get(),
            "read_errors", readErrors.get(),
            "reads_per_sec", readsCounter.getRate(),
            "bytes_per_sec", bytesCounter.getRate(),
            "avg_read_latency_ms", latencyTracker.getAverage() / 1_000_000.0  // Convert nanos to ms
        );
    }

    @Override
    public boolean isHealthy() {
        return true;
    }

    @Override
    public List<OperationalError> getErrors() {
        return Collections.emptyList();
    }

    @Override
    public void clearErrors() {
        // No-op
    }
}
