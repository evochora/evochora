package org.evochora.datapipeline.resources.storage.wrappers;

import java.io.IOException;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.evochora.datapipeline.api.contracts.SimulationMetadata;
import org.evochora.datapipeline.api.contracts.TickDataChunk;
import org.evochora.datapipeline.api.resources.IMonitorable;
import org.evochora.datapipeline.api.resources.IResource;
import org.evochora.datapipeline.api.resources.IWrappedResource;
import org.evochora.datapipeline.api.resources.OperationalError;
import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.api.resources.storage.IBatchStorageWrite;
import org.evochora.datapipeline.api.resources.storage.StoragePath;
import org.evochora.datapipeline.api.resources.storage.StreamingWriteResult;
import org.evochora.datapipeline.utils.monitoring.SlidingWindowCounter;
import org.evochora.datapipeline.utils.monitoring.SlidingWindowPercentiles;
import org.evochora.util.ConfigReader;

/**
 * Monitored wrapper for batch storage write operations.
 * <p>
 * Tracks per-service write metrics: batches written, bytes written, write errors.
 * Used by services that write batches (e.g., PersistenceService).
 */
public class MonitoredBatchStorageWriter implements IBatchStorageWrite, IWrappedResource, IMonitorable {

    /**
     * The settings of a writer of a storage, read from the settings of the binding.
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

    private final IBatchStorageWrite delegate;

    // Write metrics (cumulative)
    private final AtomicLong batchesWritten = new AtomicLong(0);
    private final AtomicLong bytesWritten = new AtomicLong(0);
    private final AtomicLong writeErrors = new AtomicLong(0);
    private final AtomicLong messagesWritten = new AtomicLong(0);
    private final AtomicLong chunksWritten = new AtomicLong(0);

    // Performance metrics (sliding window using unified utils)
    private final SlidingWindowCounter batchesCounter;
    private final SlidingWindowCounter chunksCounter;
    private final SlidingWindowCounter bytesCounter;
    private final SlidingWindowPercentiles latencyTracker;

    /**
     * Wraps a batch storage writer for one service binding.
     * <p>
     * The wrapper counts and times the calls it forwards; it holds no I/O resources and never
     * closes the delegate.
     *
     * @param delegate      the writer every call is forwarded to
     * @param context       the binding, whose settings may name the window of the metrics
     * @param windowMs the milliseconds over which the sliding metric windows average where the
     *                      binding names none
     * @throws org.evochora.util.InvalidConfigurationException if the settings of the binding are rejected
     */
    public MonitoredBatchStorageWriter(IBatchStorageWrite delegate, ResourceContext context, long windowMs) {
        this.delegate = delegate;

        Settings settings = new Settings(ConfigReader.ofEntry(context.settings(), Settings.KEYS));
        long bindingWindowMs = settings.metricsWindowMs.orElse(windowMs);
        this.batchesCounter = new SlidingWindowCounter(bindingWindowMs);
        this.chunksCounter = new SlidingWindowCounter(bindingWindowMs);
        this.bytesCounter = new SlidingWindowCounter(bindingWindowMs);
        this.latencyTracker = new SlidingWindowPercentiles(bindingWindowMs);
    }

    /**
     * Records a write operation for performance tracking.
     * This is an O(1) operation using unified monitoring utils.
     *
     * @param chunkCount   chunks contained in this write, zero when metadata was written
     * @param bytes        compressed bytes written
     * @param latencyNanos duration of the write
     */
    private void recordWrite(int chunkCount, long bytes, long latencyNanos) {
        batchesCounter.recordCount();
        chunksWritten.addAndGet(chunkCount);
        chunksCounter.recordSum(chunkCount);
        bytesCounter.recordSum(bytes);
        latencyTracker.record(latencyNanos);
    }

    /**
     * {@inheritDoc}
     * <p>
     * Counted as one message written, with the serialized size of the metadata as its bytes.
     */
    @Override
    public StoragePath writeMetadata(SimulationMetadata metadata) throws IOException {
        long startNanos = System.nanoTime();
        try {
            StoragePath path = delegate.writeMetadata(metadata);

            // Update cumulative metrics
            messagesWritten.incrementAndGet();
            long bytes = metadata.getSerializedSize();
            bytesWritten.addAndGet(bytes);

            // One write operation, but no chunks: this path writes a single message
            long latencyNanos = System.nanoTime() - startNanos;
            recordWrite(0, bytes, latencyNanos);

            return path;
        } catch (IOException e) {
            writeErrors.incrementAndGet();
            throw e;
        }
    }

    @Override
    public StreamingWriteResult writeChunkBatchStreaming(Iterator<TickDataChunk> chunks) throws IOException {
        long startNanos = System.nanoTime();
        try {
            StreamingWriteResult result = delegate.writeChunkBatchStreaming(chunks);

            // Update cumulative metrics
            batchesWritten.incrementAndGet();
            bytesWritten.addAndGet(result.bytesWritten());

            // Record performance metrics
            long latencyNanos = System.nanoTime() - startNanos;
            recordWrite(result.chunkCount(), result.bytesWritten(), latencyNanos);

            return result;
        } catch (IOException e) {
            writeErrors.incrementAndGet();
            throw e;
        }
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

    /**
     * {@inheritDoc}
     * <p>
     * Metric definitions:
     * <ul>
     *   <li>{@code batches_written}: cumulative batch write count</li>
     *   <li>{@code messages_written}: cumulative count of metadata writes</li>
     *   <li>{@code bytes_written}: cumulative compressed bytes written to storage</li>
     *   <li>{@code write_errors}: cumulative write error count</li>
     *   <li>{@code chunks_written}: cumulative chunks written, counting the chunks inside each
     *       batch rather than the batches themselves</li>
     *   <li>{@code batches_per_sec}: sliding window batch write rate</li>
     *   <li>{@code chunks_per_sec}: sliding window chunk write rate</li>
     *   <li>{@code bytes_per_sec}: sliding window compressed byte throughput</li>
     *   <li>{@code avg_write_latency_ms}: sliding window average write latency in milliseconds</li>
     * </ul>
     */
    @Override
    public Map<String, Number> getMetrics() {
        return Map.of(
            "batches_written", batchesWritten.get(),
            "messages_written", messagesWritten.get(),
            "bytes_written", bytesWritten.get(),
            "write_errors", writeErrors.get(),
            "chunks_written", chunksWritten.get(),
            "batches_per_sec", batchesCounter.getRate(),
            "chunks_per_sec", chunksCounter.getRate(),
            "bytes_per_sec", bytesCounter.getRate(),
            "avg_write_latency_ms", latencyTracker.getAverage() / 1_000_000.0  // Convert nanos to ms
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
