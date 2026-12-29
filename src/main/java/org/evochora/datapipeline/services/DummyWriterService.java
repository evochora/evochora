package org.evochora.datapipeline.services;

import com.typesafe.config.Config;
import org.evochora.datapipeline.api.resources.storage.IBatchStorageWrite;
import org.evochora.datapipeline.api.resources.storage.StreamingWriteResult;
import org.evochora.datapipeline.api.contracts.TickData;
import org.evochora.datapipeline.api.contracts.CellDataColumns;
import org.evochora.datapipeline.api.contracts.DeltaType;
import org.evochora.datapipeline.api.contracts.TickDataChunk;
import org.evochora.datapipeline.api.contracts.TickDelta;
import org.evochora.datapipeline.api.services.Ports;
import org.evochora.datapipeline.api.services.Ports.Port;
import org.evochora.datapipeline.api.services.ServiceBindings;
import org.evochora.datapipeline.api.services.ServiceBindings.BoundPorts;
import org.evochora.util.ConfigReader;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Test service that writes dummy TickDataChunk batches to storage using the chunk batch API.
 * Used for integration testing of storage resources.
 */
public class DummyWriterService extends AbstractService {

    /** The ports of this service. */
    private static final Ports PORTS = new Ports();
    private static final Port<IBatchStorageWrite> STORAGE = PORTS.add("storage", IBatchStorageWrite.class);

    /**
     * The settings of a {@link DummyWriterService}, read from its {@code settings} block. Every setting is
     * required; the shipped values stand in {@code reference.conf}.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    private static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys(AbstractService.Settings.KEYS);
        private static final String WRITE_INTERVAL = KEYS.add("write-interval");
        private static final String CHUNKS_PER_WRITE = KEYS.add("chunks-per-write");
        private static final String TICKS_PER_CHUNK = KEYS.add("ticks-per-chunk");
        private static final String MAX_WRITES = KEYS.add("max-writes");
        private static final String RUN_ID_PREFIX = KEYS.add("run-id-prefix");

        /** The milliseconds between two write cycles. */
        private final long writeIntervalMs;

        /** The chunks written per cycle. */
        private final int chunksPerWrite;

        /** The ticks one chunk holds. */
        private final int ticksPerChunk;

        /** The write cycles after which the service stops; -1 for no limit. */
        private final int maxWrites;

        /** The run written is the one named by this prefix followed by {@code _run}. */
        private final String runIdPrefix;

        /** The settings every service has. */
        private final AbstractService.Settings base;

        /**
         * Reads the settings from the block of the service.
         *
         * @param reader the reader of the block
         * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, of the wrong type or out
         *                                       of its range; the message names the setting
         */
        private Settings(ConfigReader reader) {
            writeIntervalMs = reader.requiredDuration(WRITE_INTERVAL, 0);
            chunksPerWrite = reader.requiredInt(CHUNKS_PER_WRITE);
            ticksPerChunk = reader.requiredInt(TICKS_PER_CHUNK);
            maxWrites = reader.requiredInt(MAX_WRITES);
            runIdPrefix = reader.requiredString(RUN_ID_PREFIX);
            base = new AbstractService.Settings(reader);
        }
    }

    private final IBatchStorageWrite storage;
    private final long writeIntervalMs;
    private final int chunksPerWrite;
    private final int ticksPerChunk;
    private final int maxWrites;
    private final String runIdPrefix;

    private final AtomicLong totalChunksWritten = new AtomicLong(0);
    private final AtomicLong totalBytesWritten = new AtomicLong(0);
    private final AtomicLong writeOperations = new AtomicLong(0);
    private final AtomicLong writeErrors = new AtomicLong(0);
    private long currentTick = 0;

    /**
     * Constructs the writer from its settings and resolves the storage resource.
     *
     * @param name      The name of the service instance.
     * @param settings  The settings of the service, as {@link Settings} reads them.
     * @param bindings the bindings of the service, which this constructor binds to its ports
     * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, unknown or of the wrong type,
     *                                       or a port the service needs is not bound
     */
    public DummyWriterService(String name, Config settings, ServiceBindings bindings) {
        this(name, new Settings(ConfigReader.ofEntry(settings, Settings.KEYS)), bindings.bind(PORTS));
    }

    private DummyWriterService(String name, Settings settings, BoundPorts ports) {
        super(name, settings.base, ports);
        this.storage = required(STORAGE);
        this.writeIntervalMs = settings.writeIntervalMs;
        this.chunksPerWrite = settings.chunksPerWrite;
        this.ticksPerChunk = settings.ticksPerChunk;
        this.maxWrites = settings.maxWrites;
        this.runIdPrefix = settings.runIdPrefix;
    }

    @Override
    protected void run() throws InterruptedException {
        int writeCount = 0;

        // Check both isStopRequested() (graceful) and isInterrupted() (forced)
        while (!isStopRequested() && !Thread.currentThread().isInterrupted()) {
            checkPause();

            if (maxWrites != -1 && writeCount >= maxWrites) {
                log.info("Reached maxWrites ({}), stopping", maxWrites);
                break;
            }

            // Collect a batch of chunks
            List<TickDataChunk> batch = new ArrayList<>();
            long firstTick = currentTick;
            
            for (int c = 0; c < chunksPerWrite; c++) {
                TickDataChunk chunk = generateDummyChunk(currentTick, ticksPerChunk);
                batch.add(chunk);
                totalBytesWritten.addAndGet(chunk.getSerializedSize());
                currentTick += ticksPerChunk;
            }
            
            setShutdownPhase(ShutdownPhase.PROCESSING);
            try {
                StreamingWriteResult result = storage.writeChunkBatchStreaming(batch.iterator());
                totalChunksWritten.addAndGet(result.chunkCount());
                writeOperations.incrementAndGet();
                log.debug("Wrote chunk batch {} with {} chunks (ticks {}-{})",
                    result.path(), result.chunkCount(), result.firstTick(), result.lastTick());

            } catch (IOException e) {
                long lastTick = currentTick - 1;
                log.warn("Failed to write chunk batch (ticks {}-{})", firstTick, lastTick);
                writeErrors.incrementAndGet();
                recordError(
                    "WRITE_BATCH_ERROR",
                    "Failed to write chunk batch",
                    String.format("Ticks: %d-%d", firstTick, lastTick)
                );
            } finally {
                setShutdownPhase(ShutdownPhase.WAITING);
            }

            writeCount++;
            Thread.sleep(writeIntervalMs);
        }
    }

    private TickDataChunk generateDummyChunk(long startTick, int tickCount) {
        TickData snapshot = TickData.newBuilder()
            .setSimulationRunId(runIdPrefix + "_run")
            .setTickNumber(startTick)
            .setCaptureTimeMs(System.currentTimeMillis())
            .build();
        
        TickDataChunk.Builder chunk = TickDataChunk.newBuilder()
            .setSimulationRunId(runIdPrefix + "_run")
            .setFirstTick(startTick)
            .setLastTick(startTick + tickCount - 1)
            .setTickCount(tickCount)
            .setSamplingInterval(1)
            .setSnapshot(snapshot);

        // A chunk holds one snapshot and one delta per further tick. Announcing more ticks than
        // that in the header makes the chunk inconsistent, and readers reject it.
        for (long tick = startTick + 1; tick <= startTick + tickCount - 1; tick++) {
            chunk.addDeltaTicks(tick);
            chunk.addDeltaTypes(DeltaType.INCREMENTAL);
            chunk.addDeltas(TickDelta.newBuilder()
                .setTickNumber(tick)
                .setCaptureTimeMs(System.currentTimeMillis())
                .setDeltaType(DeltaType.INCREMENTAL)
                .setChangedCells(CellDataColumns.getDefaultInstance())
                .build());
        }
        return chunk.build();
    }

    @Override
    protected void addCustomMetrics(Map<String, Number> metrics) {
        super.addCustomMetrics(metrics);
        
        metrics.put("chunks_written", totalChunksWritten.get());
        metrics.put("bytes_written", totalBytesWritten.get());
        metrics.put("write_operations", writeOperations.get());
        metrics.put("write_errors", writeErrors.get());
    }
}
