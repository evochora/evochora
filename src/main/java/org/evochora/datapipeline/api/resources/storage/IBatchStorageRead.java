package org.evochora.datapipeline.api.resources.storage;

import com.google.protobuf.MessageLite;
import com.google.protobuf.Parser;
import org.evochora.datapipeline.api.contracts.TickDataChunk;
import org.evochora.datapipeline.api.resources.IResource;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Read-only interface for storage resources that support batch read operations.
 * <p>
 * This interface provides batch read operations for tick data storage:
 * <ul>
 *   <li>Direct batch file reading by filename</li>
 *   <li>Automatic decompression based on file extension</li>
 *   <li>Single message reading for metadata/config files</li>
 * </ul>
 * <p>
 * Storage configuration (folder structure, compression) is transparent to callers.
 * <p>
 * <strong>Runs:</strong> A caller asks for the data of a run by its run id. Where the storage keeps
 * a run is its own concern: a {@link StoragePath} it answers with is handed back unchanged and
 * never built or taken apart by a caller. Every method that takes a run id rejects one that is
 * {@code null}, empty or holds a {@code /} with an {@link IllegalArgumentException} that names the
 * value, so that a call passing anything else than a run id fails instead of finding nothing.
 * <p>
 * <strong>Thread Safety:</strong> All methods are thread-safe. Multiple services can read
 * concurrently without coordination.
 * <p>
 * <strong>Usage Pattern:</strong> This interface is injected into services via usage type
 * "storage-read:resourceName" to ensure type safety and proper metric isolation.
 *
 * <h2>Implementor contract</h2>
 * Implementations must provide these 8 abstract methods:
 * <ol>
 *   <li>{@link #forEachRawChunk} — streaming raw-byte read (the primary read primitive)</li>
 *   <li>{@link #readMessage} — single protobuf message read (metadata, configs)</li>
 *   <li>{@link #listBatchFiles(String, String, int, long, long, SortOrder)} — batch file listing</li>
 *   <li>{@link #listRunIds} — run discovery</li>
 *   <li>{@link #findMetadataPath} — metadata file lookup</li>
 *   <li>{@link #findLastBatchFile} — last batch file lookup for resume</li>
 *   <li>{@link #findBatchFileContaining} — lookup of the batch file covering one tick</li>
 *   <li>{@link #findRunId} — lookup of the run a name was entered for</li>
 * </ol>
 * All other methods are default convenience overloads that delegate to these primitives.
 * <p>
 * {@link #forEachChunk} is a default that delegates to {@link #forEachRawChunk} with full
 * protobuf parsing. Implementations that need wire-level field filtering (e.g.,
 * {@link ChunkFieldFilter#SKIP_ORGANISMS}) must override {@code forEachChunk} as well.
 *
 * <h2>Streaming consumers</h2>
 * Use {@link #forEachRawChunk} or {@link #forEachChunk} for streaming processing,
 * and {@link #forEachChunkUntil} when early exit is needed.
 */
public interface IBatchStorageRead extends IResource {

    /**
     * Specifies the sort order for batch file listing operations.
     * <p>
     * Batch files are named with zero-padded tick numbers (e.g., {@code batch_0000001000_0000001099.pb}),
     * so lexicographic sorting equals tick order.
     */
    enum SortOrder {
        /**
         * Sort batch files by tick number in ascending order (oldest first).
         * This is the default behavior for all existing {@code listBatchFiles} methods.
         */
        ASCENDING,

        /**
         * Sort batch files by tick number in descending order (newest first).
         * <p>
         * A descending listing reads every batch file name of the run before it returns,
         * so its cost grows with the run - see
         * {@link #listBatchFiles(String, String, int, SortOrder)}.
         */
        DESCENDING
    }

    /**
     * Lists simulation run IDs in storage that started after the given timestamp.
     * <p>
     * Used by indexers for run discovery in parallel mode.
     * <p>
     * A run counts as started at the time its run id states, as
     * {@link org.evochora.datapipeline.utils.RunIds#startTime(String)} reads it. The list is empty
     * when no run started after the timestamp; the call does not wait for one.
     *
     * @param afterTimestamp Only return runs that started after this time
     * @return List of simulation run IDs, sorted by timestamp (oldest first)
     * @throws IOException if storage access fails
     */
    List<String> listRunIds(Instant afterTimestamp) throws IOException;

    /**
     * Finds the run id entered for a name of a run.
     * <p>
     * A name has at most one run id, entered through
     * {@link IBatchStorageRun#enterRunId(String, String)}; once entered, it is the answer for that
     * name to every caller.
     *
     * @param name The name of the run, by the rule of
     *             {@link org.evochora.datapipeline.utils.RunIds#requireValidName(String)}
     * @return The run id entered for the name, or empty if none is entered
     * @throws IOException If storage access fails
     * @throws IllegalArgumentException If the name breaks the rule of a name
     */
    Optional<String> findRunId(String name) throws IOException;

    /**
     * Reads a single protobuf message from storage at the specified physical path.
     * <p>
     * This method is designed for reading non-batch data like metadata, configurations,
     * or checkpoint files.
     * <p>
     * The message is:
     * <ul>
     *   <li>Decompressed automatically based on path extension</li>
     *   <li>Parsed as a single length-delimited protobuf message</li>
     *   <li>Expected to contain exactly one message (error if file is empty or has multiple messages)</li>
     * </ul>
     * <p>
     * <strong>Example usage (Analysis Service):</strong>
     * <pre>
     * StoragePath path = StoragePath.of(metadataInfo.getStoragePath());
     * SimulationMetadata metadata = storage.readMessage(path, SimulationMetadata.parser());
     * log.info("Read metadata for simulation {}", metadata.getSimulationRunId());
     * </pre>
     *
     * @param path The physical storage path (includes compression extension)
     * @param parser The protobuf parser for the message type
     * @param <T> The protobuf message type
     * @return The parsed message
     * @throws IOException If file doesn't exist, is empty, contains multiple messages, or read fails
     * @throws IllegalArgumentException If path or parser is null
     */
    <T extends MessageLite> T readMessage(StoragePath path, Parser<T> parser) throws IOException;

    /**
     * Finds the path of the metadata of a given simulation run ID.
     * <p>
     * This method finds the metadata that {@link IBatchStorageWrite#writeMetadata} wrote for the run
     * and returns its physical storage path, including compression extensions if present.
     * The method is compression-transparent and finds the metadata whether it was written
     * compressed or not.
     * <p>
     * This method is designed for cold-path scenarios where metadata needs to be read
     * after the simulation and persistence services have finished running, without requiring
     * the metadata topic.
     * <p>
     * <strong>Example usage (Cold Path - CLI/Rendering):</strong>
     * <pre>
     * Optional&lt;StoragePath&gt; metadataPath = storage.findMetadataPath(runId);
     * if (metadataPath.isPresent()) {
     *     SimulationMetadata metadata = storage.readMessage(metadataPath.get(), SimulationMetadata.parser());
     *     // Process metadata...
     * } else {
     *     // Metadata not found for this run
     * }
     * </pre>
     *
     * @param runId The simulation run ID
     * @return Optional containing the physical storage path if found, empty otherwise
     * @throws IOException If storage access fails
     * @throws IllegalArgumentException If runId is null, empty or holds a {@code /}
     */
    Optional<StoragePath> findMetadataPath(String runId) throws IOException;

    /**
     * Lists batch files within a tick range with pagination and configurable sort order.
     * <p>
     * This is the single primitive listing operation. All convenience overloads delegate here.
     * Returns the batch files of one run where the batch start tick falls within
     * [{@code startTick}, {@code endTick}].
     * <p>
     * Only batch files are returned, those of every folder the run's batches are kept in.
     * <p>
     * <strong>Sentinel values for "no filter":</strong>
     * <ul>
     *   <li>{@code startTick = 0} — no lower bound (ticks are always &ge; 0)</li>
     *   <li>{@code endTick = Long.MAX_VALUE} — no upper bound</li>
     * </ul>
     *
     * @param runId The simulation run ID whose batch files are listed
     * @param continuationToken Token from previous call, or null for first page
     * @param maxResults Maximum files to return per page (must be &gt; 0)
     * @param startTick Minimum start tick (inclusive), 0 for no lower bound
     * @param endTick Maximum start tick (inclusive), {@code Long.MAX_VALUE} for no upper bound
     * @param sortOrder Sort order for results ({@link SortOrder#ASCENDING} or {@link SortOrder#DESCENDING})
     * @return Paginated result with filenames and continuation token
     * @throws IOException If storage access fails
     * @throws IllegalArgumentException If runId is null, empty or holds a {@code /}, sortOrder is
     *         null, startTick &lt; 0, endTick &lt; startTick, or maxResults &le; 0
     */
    BatchFileListResult listBatchFiles(String runId, String continuationToken, int maxResults,
                                       long startTick, long endTick, SortOrder sortOrder) throws IOException;

    /**
     * Convenience overload: lists all batch files of a run with pagination, sorted ascending.
     * <p>
     * Delegates to {@link #listBatchFiles(String, String, int, long, long, SortOrder)}
     * with no tick filtering and ascending sort order.
     *
     * @param runId The simulation run ID whose batch files are listed
     * @param continuationToken Token from previous call, or null for first page
     * @param maxResults Maximum files to return per page (must be &gt; 0)
     * @return Paginated result with filenames and continuation token
     * @throws IOException If storage access fails
     * @throws IllegalArgumentException If runId is null, empty or holds a {@code /}, or
     *         maxResults &le; 0
     */
    default BatchFileListResult listBatchFiles(String runId, String continuationToken, int maxResults) throws IOException {
        return listBatchFiles(runId, continuationToken, maxResults, 0, Long.MAX_VALUE, SortOrder.ASCENDING);
    }

    /**
     * Convenience overload: lists all batch files of a run with pagination and configurable sort
     * order.
     * <p>
     * Delegates to {@link #listBatchFiles(String, String, int, long, long, SortOrder)}
     * with no tick filtering.
     * <p>
     * <strong>The price of {@link SortOrder#DESCENDING}:</strong> it lists every batch file of
     * the run before it returns, because the listing primitive delivers ascending only, so the
     * last files can only be known after all of them were seen. The names are fetched page by
     * page, and a backend that walks the whole run for every page, as the file system does,
     * walks it once per thousand files: hundreds of walks over hundreds of thousands of names for
     * a run of 10^9 ticks, and every page reads the whole listing again. Use it for one-off
     * lookups only; for the last batch
     * file use {@link #findLastBatchFile}, which descends the folder tree instead, and for the
     * file covering one tick {@link #findBatchFileContaining}.
     *
     * @param runId The simulation run ID whose batch files are listed
     * @param continuationToken Token from previous call, or null for first page
     * @param maxResults Maximum files to return per page (must be &gt; 0)
     * @param sortOrder Sort order for results ({@link SortOrder#ASCENDING} or {@link SortOrder#DESCENDING})
     * @return Paginated result with filenames and continuation token
     * @throws IOException If storage access fails
     * @throws IllegalArgumentException If runId is null, empty or holds a {@code /}, sortOrder is
     *         null, or maxResults &le; 0
     */
    default BatchFileListResult listBatchFiles(String runId, String continuationToken, int maxResults,
                                               SortOrder sortOrder) throws IOException {
        return listBatchFiles(runId, continuationToken, maxResults, 0, Long.MAX_VALUE, sortOrder);
    }

    /**
     * Convenience overload: lists the batch files of a run starting from a specific tick, sorted
     * ascending.
     * <p>
     * Delegates to {@link #listBatchFiles(String, String, int, long, long, SortOrder)}
     * with no upper tick bound and ascending sort order.
     *
     * @param runId The simulation run ID whose batch files are listed
     * @param continuationToken Token from previous call, or null for first page
     * @param maxResults Maximum files to return per page (must be &gt; 0)
     * @param startTick Minimum start tick (inclusive)
     * @return Paginated result with matching batch filenames, sorted by start tick
     * @throws IOException If storage access fails
     * @throws IllegalArgumentException If runId is null, empty or holds a {@code /}, startTick
     *         &lt; 0, or maxResults &le; 0
     */
    default BatchFileListResult listBatchFiles(String runId, String continuationToken, int maxResults,
                                               long startTick) throws IOException {
        return listBatchFiles(runId, continuationToken, maxResults, startTick, Long.MAX_VALUE, SortOrder.ASCENDING);
    }

    /**
     * Convenience overload: lists the batch files of a run within a tick range, sorted ascending.
     * <p>
     * Delegates to {@link #listBatchFiles(String, String, int, long, long, SortOrder)}
     * with ascending sort order.
     *
     * @param runId The simulation run ID whose batch files are listed
     * @param continuationToken Token from previous call, or null for first page
     * @param maxResults Maximum files to return per page (must be &gt; 0)
     * @param startTick Minimum start tick (inclusive)
     * @param endTick Maximum start tick (inclusive)
     * @return Paginated result with matching batch filenames, sorted by start tick
     * @throws IOException If storage access fails
     * @throws IllegalArgumentException If runId is null, empty or holds a {@code /}, startTick
     *         &lt; 0, endTick &lt; startTick, or maxResults &le; 0
     */
    default BatchFileListResult listBatchFiles(String runId, String continuationToken, int maxResults,
                                               long startTick, long endTick) throws IOException {
        return listBatchFiles(runId, continuationToken, maxResults, startTick, endTick, SortOrder.ASCENDING);
    }

    /**
     * Finds the last (most recent by tick number) batch file of a given run.
     * <p>
     * An implementation finds it without reading the names of all batch files of the run, so
     * that the cost does not grow with the length of the run.
     * <p>
     * <strong>Primary use case:</strong> Resume operations that need to find the last
     * checkpoint to restore simulation state.
     * <p>
     * <strong>Example usage (SnapshotLoader finding last batch for resume):</strong>
     * <pre>
     * Optional&lt;StoragePath&gt; lastBatch = storage.findLastBatchFile(runId);
     * if (lastBatch.isPresent()) {
     *     TickData[] last = new TickData[1];
     *     storage.forEachChunk(lastBatch.get(), ChunkFieldFilter.SNAPSHOT_ONLY,
     *         chunk -&gt; last[0] = chunk.getSnapshot());
     *     // Resume from last[0]...
     * }
     * </pre>
     *
     * @param runId The simulation run ID whose last batch file is searched
     * @return Optional containing the path to the last batch file, or empty if no batches exist
     * @throws IOException If storage access fails
     * @throws IllegalArgumentException If runId is null, empty or holds a {@code /}
     */
    Optional<StoragePath> findLastBatchFile(String runId) throws IOException;

    /**
     * Finds the batch file of a run whose tick range covers the given tick.
     * <p>
     * A batch file's range begins at its first tick and ends before the first tick of the file
     * that follows it. Not every tick in it is recorded - a run records only the ticks it samples -
     * but every tick in it lies after the file's first snapshot and before the next file's. The
     * result is therefore the file with the greatest first tick at or below the tick, and it is
     * empty only when no file begins at or before the tick. The lookup answers from the file names
     * alone.
     * <p>
     * The last file of a run has no follower to end its range, so it is returned for every tick
     * behind it. Whether such a tick still belongs to the recorded data only the file's chunks
     * can tell: a chunk covers its first tick and the ticks up to its recorded ticks times its
     * sampling interval after it. A reader checks the tick against the chunk it takes from the
     * file, and a reader of one recorded tick checks that the chunk recorded it.
     * <p>
     * The tick-range filter of {@link #listBatchFiles(String, String, int, long, long, SortOrder)}
     * cannot express this lookup: it selects files by their <em>first</em> tick, so a file that
     * starts before the tick and ends after it is not what that filter answers with.
     * <p>
     * <strong>Primary use case:</strong> reading one recorded tick, and loading the chunk
     * snapshot a run is continued from when the continuation starts at a chosen tick.
     *
     * @param runId The simulation run ID whose batch file is searched
     * @param tick The tick the batch file must cover
     * @return Optional containing the path to the covering batch file, empty if no file begins at or
     *         before the tick
     * @throws IOException If storage access fails
     * @throws IllegalArgumentException If runId is null, empty or holds a {@code /}, or tick is
     *         negative
     */
    Optional<StoragePath> findBatchFileContaining(String runId, long tick) throws IOException;

    /**
     * Streams raw chunk bytes from a batch file one at a time.
     * <p>
     * This is the primary read primitive. Each chunk's uncompressed protobuf bytes are read
     * from storage, wrapped in a {@link RawChunk} with metadata extracted via partial parse
     * (firstTick, lastTick, tickCount, samplingInterval), and passed to the consumer. The raw
     * bytes are discarded before the next chunk is read. Peak heap usage is O(rawChunkSize).
     * <p>
     * A chunk has to state the sampling interval it was recorded at; one that does not is read
     * with an interval of 0, which every consumer that needs the run's step rejects.
     * <p>
     * The raw bytes include all protobuf fields (including organisms). Consumers that need
     * parsed objects should use {@link #forEachChunk} instead.
     * <p>
     * A batch file holds at least one chunk, since an empty batch is never written. A file that
     * reads without any chunk was cut off before its data reached the storage, and reading it
     * fails rather than end as a batch without chunks, which a consumer would take as done.
     *
     * @param path     The physical storage path (includes compression extension)
     * @param consumer Callback invoked once per chunk with the raw bytes and metadata
     * @throws Exception              If reading (IOException, also for a file without a chunk) or the
     *                                consumer callback fails (e.g. SQLException)
     * @throws IllegalArgumentException If any parameter is null
     */
    void forEachRawChunk(StoragePath path,
                         CheckedConsumer<RawChunk> consumer) throws Exception;

    /**
     * Streams parsed chunks from a batch file one at a time, with optional wire-level filtering.
     * <p>
     * <strong>Default implementation:</strong> Delegates to {@link #forEachRawChunk}, parsing
     * each chunk's raw bytes via {@code TickDataChunk.parseFrom()}. Only supports
     * {@link ChunkFieldFilter#ALL}; other filters require an implementation override with
     * wire-level protobuf filtering.
     * <p>
     * Implementations that support wire-level field filtering (e.g.,
     * {@link ChunkFieldFilter#SKIP_ORGANISMS}) must override this method. A file without any
     * chunk fails as described at {@link #forEachRawChunk}.
     *
     * @param path     The physical storage path (includes compression extension)
     * @param filter   Controls which fields to skip during parsing
     * @param consumer Callback invoked once per chunk with the filtered chunk
     * @throws Exception              If reading (IOException, also for a file without a chunk),
     *                                parsing, or the consumer callback fails (e.g. SQLException)
     * @throws UnsupportedOperationException If filter is not {@code ALL} and this method is not overridden
     * @throws IllegalArgumentException If any parameter is null
     */
    default void forEachChunk(StoragePath path, ChunkFieldFilter filter,
                              CheckedConsumer<TickDataChunk> consumer) throws Exception {
        if (filter != ChunkFieldFilter.ALL) {
            throw new UnsupportedOperationException(
                "ChunkFieldFilter." + filter + " requires an override of forEachChunk with wire-level filtering");
        }
        forEachRawChunk(path, rawChunk ->
            consumer.accept(TickDataChunk.parseFrom(rawChunk.data())));
    }

    /**
     * Iterates chunks, skipping both whole field categories and the payloads of ticks the reader
     * does not consume.
     * <p>
     * The field filter answers "which categories does this reader never look at", the relevance
     * answers "which ticks does it look at at all". A reader sampling every tenth recording leaves
     * nine out of ten organism lists unread; with a relevance those are never turned into objects.
     *
     * @param path      The physical storage path (includes compression extension)
     * @param filter    Controls which fields to skip during parsing
     * @param relevance Decides per tick whether organisms and cells are materialized
     * @param consumer  Callback invoked once per chunk with the filtered chunk
     * @throws Exception If reading, parsing, or the consumer callback fails
     * @throws UnsupportedOperationException If a narrowing relevance is passed and this method is
     *         not overridden - answering it silently would hand out chunks with missing payloads
     */
    default void forEachChunk(StoragePath path, ChunkFieldFilter filter, ITickRelevance relevance,
                              CheckedConsumer<TickDataChunk> consumer) throws Exception {
        if (relevance != ITickRelevance.EVERYTHING) {
            throw new UnsupportedOperationException(
                "Per-tick relevance requires an override of forEachChunk with wire-level filtering");
        }
        forEachChunk(path, filter, consumer);
    }

    /**
     * Convenience overload: streams all parsed chunks without field filtering.
     * <p>
     * Delegates to {@link #forEachChunk(StoragePath, ChunkFieldFilter, CheckedConsumer)}
     * with {@link ChunkFieldFilter#ALL}.
     *
     * @param path     The physical storage path (includes compression extension)
     * @param consumer Callback invoked once per chunk
     * @throws Exception              If reading, parsing, or the consumer callback fails
     * @throws IllegalArgumentException If any parameter is null
     */
    default void forEachChunk(StoragePath path,
                              CheckedConsumer<TickDataChunk> consumer) throws Exception {
        forEachChunk(path, ChunkFieldFilter.ALL, consumer);
    }

    /**
     * Streams parsed chunks with early exit support.
     * <p>
     * Iterates chunks via {@link #forEachChunk(StoragePath, CheckedConsumer)} until
     * the predicate returns {@code false} or all chunks have been processed.
     * <p>
     * This is a default method — no implementations need to be changed.
     *
     * @param path      The physical storage path (includes compression extension)
     * @param predicate Callback invoked per chunk; return {@code true} to continue, {@code false} to stop
     * @throws Exception              If reading (IOException), parsing, or the predicate fails (e.g. SQLException)
     * @throws IllegalArgumentException If any parameter is null
     */
    default void forEachChunkUntil(StoragePath path,
                                   CheckedPredicate<TickDataChunk> predicate) throws Exception {
        class EarlyExit extends RuntimeException {
            EarlyExit() { super(null, null, true, false); }
        }
        try {
            forEachChunk(path, chunk -> {
                if (!predicate.test(chunk)) {
                    throw new EarlyExit();
                }
            });
        } catch (EarlyExit e) {
            // Early exit requested — normal control flow
        }
    }
}
