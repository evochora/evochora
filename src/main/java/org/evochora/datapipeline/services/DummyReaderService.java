package org.evochora.datapipeline.services;

import com.typesafe.config.Config;
import org.evochora.datapipeline.api.resources.IResource;
import org.evochora.datapipeline.api.resources.storage.BatchFileListResult;
import org.evochora.datapipeline.api.resources.storage.IBatchStorageRead;
import org.evochora.datapipeline.api.resources.storage.StoragePath;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Test service that reads and validates TickDataChunk batches from storage using the chunk batch API.
 * Used for integration testing of storage resources.
 * 
 * <h2>Configuration Settings:</h2>
 * <ul>
 *   <li><b>runIdPrefix</b>: The run read is the one named by this prefix followed by "_run"
 *       (default: "test").</li>
 *   <li><b>intervalMs</b>: Milliseconds between polling cycles (default: 1000).</li>
 *   <li><b>validateData</b>: Enable data validation (default: true).</li>
 *   <li><b>maxFiles</b>: Maximum files to process, -1 for unlimited (default: -1).</li>
 * </ul>
 */
public class DummyReaderService extends AbstractService {
    private final IBatchStorageRead storage;
    private final String runIdPrefix;
    private final int intervalMs;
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
     * Constructs the reader, resolves the storage resource and reads its configuration.
     *
     * @param name      The name of the service instance.
     * @param settings  The configuration for this service; the supported keys and their defaults
     *                  are listed in the class documentation.
     * @param resources A map of resource ports to lists of resources; the {@code storage} port is
     *                  required.
     * @throws IllegalStateException if the {@code storage} port is missing, carries more than one
     *                               resource, or carries a resource of the wrong type.
     */
    public DummyReaderService(String name, Config settings, Map<String, List<IResource>> resources) {
        super(name, settings, resources);
        this.storage = getRequiredResource("storage", IBatchStorageRead.class);
        this.runIdPrefix = settings.hasPath("runIdPrefix") ? settings.getString("runIdPrefix") : "test";
        this.intervalMs = settings.hasPath("intervalMs") ? settings.getInt("intervalMs") : 1000;
        this.validateData = settings.hasPath("validateData") ? settings.getBoolean("validateData") : true;
        this.maxFiles = settings.hasPath("maxFiles") ? settings.getInt("maxFiles") : -1;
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

            Thread.sleep(intervalMs);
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
