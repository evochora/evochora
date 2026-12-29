package org.evochora.datapipeline.services;

import com.typesafe.config.Config;
import org.evochora.datapipeline.api.resources.storage.BatchFileListResult;
import org.evochora.datapipeline.api.resources.storage.IBatchStorageRead;
import org.evochora.datapipeline.api.resources.storage.StoragePath;
import org.evochora.datapipeline.api.services.Ports;
import org.evochora.datapipeline.api.services.Ports.Port;
import org.evochora.datapipeline.api.services.ServiceBindings;
import org.evochora.datapipeline.api.services.ServiceBindings.BoundPorts;
import org.evochora.util.ConfigReader;
import java.io.IOException;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Test service that reads and validates TickDataChunk batches from storage using the chunk batch API.
 * Used for integration testing of storage resources.
 */
public class DummyReaderService extends AbstractService {

    /** The ports of this service. */
    private static final Ports PORTS = new Ports();
    private static final Port<IBatchStorageRead> STORAGE = PORTS.add("storage", IBatchStorageRead.class);

    /**
     * The settings of a {@link DummyReaderService}, read from its {@code settings} block. Every setting is
     * required; the shipped values stand in {@code reference.conf}.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    private static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys(AbstractService.Settings.KEYS);
        private static final String RUN_ID_PREFIX = KEYS.add("run-id-prefix");
        private static final String POLL_INTERVAL = KEYS.add("poll-interval");
        private static final String VALIDATE_DATA = KEYS.add("validate-data");
        private static final String MAX_FILES = KEYS.add("max-files");

        /** The run read is the one named by this prefix followed by {@code _run}. */
        private final String runIdPrefix;

        /** The milliseconds between two polling cycles. */
        private final long pollIntervalMs;

        /** Whether the order of the chunks in a batch is checked. */
        private final boolean validateData;

        /** The files after which the service stops; -1 for no limit. */
        private final int maxFiles;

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
            runIdPrefix = reader.requiredString(RUN_ID_PREFIX);
            pollIntervalMs = reader.requiredDuration(POLL_INTERVAL, 0);
            validateData = reader.requiredBoolean(VALIDATE_DATA);
            maxFiles = reader.requiredInt(MAX_FILES);
            base = new AbstractService.Settings(reader);
        }
    }

    private final IBatchStorageRead storage;
    private final String runIdPrefix;
    private final long pollIntervalMs;
    private final boolean validateData;
    private final int maxFiles;

    private final AtomicLong totalChunksRead = new AtomicLong(0);
    private final AtomicLong totalBytesRead = new AtomicLong(0);
    private final AtomicLong readOperations = new AtomicLong(0);
    private final AtomicLong validationErrors = new AtomicLong(0);
    private final AtomicLong readErrors = new AtomicLong(0);
    private final Set<StoragePath> processedFiles = ConcurrentHashMap.newKeySet();
    private final Set<StoragePath> failedOnce = ConcurrentHashMap.newKeySet();

    // Track expected tick range for validation
    private long minTickSeen = Long.MAX_VALUE;
    private long maxTickSeen = Long.MIN_VALUE;

    /**
     * Constructs the reader from its settings and resolves the storage resource.
     *
     * @param name      The name of the service instance.
     * @param settings  The settings of the service, as {@link Settings} reads them.
     * @param bindings the bindings of the service, which this constructor binds to its ports
     * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, unknown or of the wrong type,
     *                                       or a port the service needs is not bound
     */
    public DummyReaderService(String name, Config settings, ServiceBindings bindings) {
        this(name, new Settings(ConfigReader.ofEntry(settings, Settings.KEYS)), bindings.bind(PORTS));
    }

    private DummyReaderService(String name, Settings settings, BoundPorts ports) {
        super(name, settings.base, ports);
        this.storage = required(STORAGE);
        this.runIdPrefix = settings.runIdPrefix;
        this.pollIntervalMs = settings.pollIntervalMs;
        this.validateData = settings.validateData;
        this.maxFiles = settings.maxFiles;
    }

    @Override
    protected void run() throws InterruptedException {
        int filesProcessed = 0;
        
        // Check both isStopRequested() (graceful) and isInterrupted() (forced)
        while (!isStopRequested() && !Thread.currentThread().isInterrupted() 
               && (maxFiles == -1 || filesProcessed < maxFiles)) {
            checkPause();

            try {
                // Use paginated API to discover batch files
                // Note: Production indexers will use database coordinator for work distribution.
                // This is a test service that reads all files for validation purposes.

                String continuationToken = null;
                int filesFoundThisIteration = 0;

                do {
                    // The writer names its run runIdPrefix + "_run"
                    BatchFileListResult result = storage.listBatchFiles(runIdPrefix + "_run", continuationToken, 100);

                    for (StoragePath path : result.getFilenames()) {
                        // Check if max files limit reached
                        if (maxFiles != -1 && filesProcessed >= maxFiles) {
                            break;
                        }
                        
                        // Skip already processed files
                        if (processedFiles.contains(path)) {
                            continue;
                        }

                        setShutdownPhase(ShutdownPhase.PROCESSING);
                        try {
                            long[] state = {-1, 0}; // [expectedFirstTick, chunksInBatch]
                            storage.forEachChunk(path, chunk -> {
                                // Filter by simulation run ID
                                if (!chunk.getSimulationRunId().equals(runIdPrefix + "_run")) {
                                    return;
                                }

                                totalChunksRead.incrementAndGet();
                                totalBytesRead.addAndGet(chunk.getSerializedSize());
                                state[1]++;

                                // Validate sequential order within batch (chunk first_tick should increase)
                                if (validateData && state[0] >= 0) {
                                    if (chunk.getFirstTick() < state[0]) {
                                        log.warn("Chunk sequence error in {}: expected first_tick >= {}, got {}",
                                            path, state[0], chunk.getFirstTick());
                                        validationErrors.incrementAndGet();
                                    }
                                }

                                // Track tick range
                                if (chunk.getFirstTick() < minTickSeen) {
                                    minTickSeen = chunk.getFirstTick();
                                }
                                if (chunk.getLastTick() > maxTickSeen) {
                                    maxTickSeen = chunk.getLastTick();
                                }

                                state[0] = chunk.getLastTick() + 1;
                            });

                            readOperations.incrementAndGet();
                            processedFiles.add(path);
                            filesFoundThisIteration++;
                            filesProcessed++;

                            log.debug("Read chunk batch {} with {} chunks", path, state[1]);

                        } catch (Exception e) {
                            if (failedOnce.add(path)) {
                                // The listing can show a file its writer is still moving into place,
                                // and on some file systems it cannot be opened until the move ends;
                                // it stays unprocessed and is read again in the next round
                                log.debug("Chunk batch {} not readable yet, reading it again next round: {}",
                                    path, e.getMessage());
                            } else {
                                log.warn("Failed to read chunk batch {}: {}", path, e.getMessage());
                                readErrors.incrementAndGet();
                                recordError(
                                    "READ_BATCH_ERROR",
                                    "Failed to read chunk batch",
                                    String.format("Path: %s, cause: %s", path, e.getMessage())
                                );
                            }
                        } finally {
                            setShutdownPhase(ShutdownPhase.WAITING);
                        }
                    }
                    
                    // Break pagination if max files limit reached
                    if (maxFiles != -1 && filesProcessed >= maxFiles) {
                        break;
                    }

                    continuationToken = result.getNextContinuationToken();

                } while (continuationToken != null);

                if (filesFoundThisIteration > 0) {
                    log.debug("Processed {} new files this iteration", filesFoundThisIteration);
                }

            } catch (IOException e) {
                log.warn("Failed to list batch files");
                readErrors.incrementAndGet();
                recordError(
                    "LIST_FILES_ERROR",
                    "Failed to list batch files",
                    String.format("Run id prefix: %s", runIdPrefix)
                );
            }

            Thread.sleep(pollIntervalMs);
        }
        
        if (maxFiles != -1 && filesProcessed >= maxFiles) {
            log.info("Reached max file limit of {}. Stopping service.", maxFiles);
        }
    }

    @Override
    protected void addCustomMetrics(Map<String, Number> metrics) {
        super.addCustomMetrics(metrics);
        
        metrics.put("chunks_read", totalChunksRead.get());
        metrics.put("bytes_read", totalBytesRead.get());
        metrics.put("read_operations", readOperations.get());
        metrics.put("validation_errors", validationErrors.get());
        metrics.put("read_errors", readErrors.get());
        metrics.put("files_processed", processedFiles.size());
    }
}
