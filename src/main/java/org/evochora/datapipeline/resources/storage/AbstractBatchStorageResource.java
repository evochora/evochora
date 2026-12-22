package org.evochora.datapipeline.resources.storage;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.NoSuchFileException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.evochora.datapipeline.api.resources.storage.CheckedConsumer;
import org.evochora.datapipeline.api.contracts.CellDataColumns;
import org.evochora.datapipeline.api.contracts.OrganismState;
import org.evochora.datapipeline.api.contracts.PluginState;
import org.evochora.datapipeline.api.contracts.SimulationMetadata;
import org.evochora.datapipeline.api.contracts.TickData;
import org.evochora.datapipeline.api.contracts.TickDataChunk;
import org.evochora.datapipeline.api.contracts.TickDelta;
import org.evochora.datapipeline.api.resources.IContextualResource;
import org.evochora.datapipeline.api.resources.IRunCleanup;
import org.evochora.datapipeline.api.resources.IWrappedResource;
import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.api.resources.storage.BatchFileListResult;
import java.util.BitSet;

import org.evochora.datapipeline.api.contracts.DeltaType;
import org.evochora.datapipeline.utils.RunIds;
import org.evochora.datapipeline.utils.delta.DeltaCodec;
import org.evochora.datapipeline.utils.paths.FolderLevels;
import org.evochora.datapipeline.api.resources.storage.ChunkFieldFilter;
import org.evochora.datapipeline.api.resources.storage.ITickRelevance;
import org.evochora.datapipeline.api.resources.storage.IBatchStorageRead;
import org.evochora.datapipeline.api.resources.storage.IBatchStorageRun;
import org.evochora.datapipeline.api.resources.storage.RawChunk;
import org.evochora.datapipeline.api.resources.storage.IBatchStorageWrite;
import org.evochora.datapipeline.api.resources.storage.IResourceBatchStorageRead;
import org.evochora.datapipeline.api.resources.storage.StoragePath;
import org.evochora.datapipeline.api.resources.storage.StreamingWriteResult;
import org.evochora.datapipeline.resources.AbstractResource;
import org.evochora.datapipeline.resources.storage.wrappers.MonitoredBatchStorageReader;
import org.evochora.datapipeline.resources.storage.wrappers.MonitoredBatchStorageRun;
import org.evochora.datapipeline.resources.storage.wrappers.MonitoredBatchStorageWriter;
import org.evochora.datapipeline.utils.compression.CompressionCodecFactory;
import org.evochora.datapipeline.utils.compression.ICompressionCodec;
import org.evochora.datapipeline.utils.monitoring.SlidingWindowCounter;
import org.evochora.datapipeline.utils.monitoring.SlidingWindowPercentiles;
import org.evochora.util.ConfigReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.protobuf.CodedInputStream;
import com.google.protobuf.MessageLite;
import com.google.protobuf.Parser;
import com.google.protobuf.WireFormat;

/**
 * Abstract base class for batch storage resources with hierarchical folder organization.
 * <p>
 * This class implements all the high-level logic for batch storage:
 * <ul>
 *   <li>The layout of the storage: where a run and its files lie</li>
 *   <li>Hierarchical folder path calculation based on tick ranges</li>
 *   <li>Atomic batch file writing with compression</li>
 *   <li>The run id entered for a name, and the identifier of the storage</li>
 *   <li>The removal of a run</li>
 *   <li>Base monitoring and metrics tracking</li>
 * </ul>
 * <p>
 * <strong>Layout.</strong> The storage keeps its runs in the folder {@code runs}, one
 * folder per run id, and a run keeps its metadata and its batch files in that folder:
 * <pre>
 * runs/&lt;run id&gt;/metadata.pb[&lt;codec extension&gt;]
 * runs/&lt;run id&gt;/&lt;level folders&gt;/batch_&lt;first tick&gt;_&lt;last tick&gt;.pb[&lt;codec extension&gt;]
 * </pre>
 * The level folders follow from a batch's first tick by {@link FolderLevels}. A {@code superseded}
 * folder among them is not part of the tick order and is passed over, and a file whose name ends in
 * {@code .tmp} is a write that has not been completed. No class outside this package builds or
 * takes apart a key of this layout: every other class names a run by its run id and hands a
 * {@link StoragePath} it received back unchanged. A run id is a name that is not empty and holds no
 * {@code /}; every method that takes a run id as an argument rejects any other value.
 * <p>
 * Beside the runs, the storage keeps the run id entered for a name of a run in an entry of the
 * folder {@code names}, and its identifier in the entry {@code storage-id} at its root:
 * <pre>
 * names/name-&lt;name&gt;
 * storage-id
 * </pre>
 * An entry holds its text in UTF-8, without codec and without extension; the prefix {@code name-}
 * keeps a name such as {@code con} or {@code nul} from naming a device on Windows. An entry is
 * written by {@link #putRawIfAbsent}, which writes it only where it does not exist, and is read by
 * {@link #getRaw}; an entry without content counts as no entry. The identifier is entered when the
 * storage is opened for writing; a storage that is only read gets none and is left as it was found.
 * <p>
 * <strong>Opening.</strong> The first binding for writing ({@code storage-write},
 * {@code storage-run}), or the first write where there is no such binding, opens the storage, once
 * for this resource. Only then are its location, its identifier and the folders {@code runs} and
 * {@code names} created. A storage that is configured not to be created where it is missing gets
 * neither location nor identifier: a location without an identifier holds no storage, and opening it
 * fails.
 * <p>
 * <strong>A location that is lost.</strong> A write creates only what lies below {@code runs} and
 * {@code names}, never one of these folders themselves. Where the drive that holds the storage is gone
 * and an empty directory stands in its place, a write therefore fails and leaves that directory
 * empty, and it succeeds again once the drive is back.
 * <p>
 * Subclasses only need to implement low-level I/O primitives for their specific
 * storage backend. Inherits IMonitorable infrastructure
 * from {@link AbstractResource}, with a hook method {@link #addCustomMetrics(Map)}
 * for implementation-specific metrics.
 */
abstract class AbstractBatchStorageResource extends AbstractResource
    implements IBatchStorageWrite, IResourceBatchStorageRead, IBatchStorageRun, IRunCleanup, IContextualResource {

    /**
     * The settings every batch storage has. They are required; the shipped values stand in
     * {@code reference.conf}.
     */
    static final class Settings {

        /** The keys of these settings, with which the keys of an implementation begin. */
        static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
        private static final String COMPRESSION = KEYS.add("compression");
        private static final String FOLDER_STRUCTURE = KEYS.add("folder-structure");
        private static final String METRICS_WINDOW_SECONDS = KEYS.add("metrics-window-seconds");
        private static final String NAME_ENTRY_TIMEOUT_MS = KEYS.add("name-entry-timeout-ms");
        private static final String CREATE_IF_MISSING = KEYS.add("create-if-missing");

        private static final ConfigReader.Keys FOLDER_STRUCTURE_KEYS = new ConfigReader.Keys();
        private static final String FOLDER_STRUCTURE_LEVELS = FOLDER_STRUCTURE_KEYS.add("levels");

        /**
         * The codec a file is compressed with when it is written; the codec that leaves the bytes as
         * they are where compression is switched off.
         */
        final ICompressionCodec compression;

        /** The ticks per folder on each level below a run, outermost first. */
        final FolderLevels folderLevels;

        /**
         * The seconds over which the throughput and latency metrics are averaged, where a binding names
         * no window of its own; at least 1.
         */
        final int metricsWindowSeconds;

        /**
         * The milliseconds an entry found without content is waited for before it counts as abandoned,
         * and the milliseconds for which the entry of a name that is gone or without content when it is
         * read back is entered again; at least 1.
         */
        final int nameEntryTimeoutMs;

        /** Whether a binding for writing creates the storage where the root directory does not hold one. */
        final boolean createIfMissing;

        /**
         * Reads these settings from the block of an implementation.
         *
         * @param reader the reader of the block
         * @throws IllegalArgumentException if a setting is missing, the folder levels break a rule of
         *                                  {@link FolderLevels#FolderLevels(String, java.util.List)}, the
         *                                  metrics window or the wait for an entry is below 1, or the
         *                                  codec or its level is not one a codec has; the message names
         *                                  the setting
         * @throws com.typesafe.config.ConfigException.WrongType if a setting has the wrong type
         */
        Settings(ConfigReader reader) {
            compression = CompressionCodecFactory.read(reader, COMPRESSION);
            folderLevels = readFolderLevels(reader);
            metricsWindowSeconds = reader.requiredInt(METRICS_WINDOW_SECONDS, 1);
            nameEntryTimeoutMs = reader.requiredInt(NAME_ENTRY_TIMEOUT_MS, 1);
            createIfMissing = reader.requiredBoolean(CREATE_IF_MISSING);
        }

        private static FolderLevels readFolderLevels(ConfigReader reader) {
            ConfigReader folderStructure = reader.block(FOLDER_STRUCTURE, FOLDER_STRUCTURE_KEYS);
            return new FolderLevels(FOLDER_STRUCTURE + "." + FOLDER_STRUCTURE_LEVELS,
                folderStructure.requiredLongList(FOLDER_STRUCTURE_LEVELS));
        }
    }

    private static final Logger log = LoggerFactory.getLogger(AbstractBatchStorageResource.class);

    /** The folder of the storage that holds one folder per run. */
    private static final String RUNS_FOLDER = "runs";

    /** Name of the file in the folder of a run that holds its metadata, before the codec extension. */
    private static final String METADATA_FILE = "metadata.pb";

    /** The folder of the storage that holds the entry of each name of a run. */
    private static final String NAMES_FOLDER = "names";

    /** What the key of the entry of a name begins with, before the name, in {@link #NAMES_FOLDER}. */
    private static final String NAME_ENTRY_PREFIX = "name-";

    /** The key of the entry that holds the identifier of the storage. */
    private static final String STORAGE_ID_KEY = "storage-id";

    /** Digits of a folder name; why the width is fixed, {@link FolderLevels} says. */
    private static final int FOLDER_NAME_DIGITS = FolderLevels.FOLDER_NAME_DIGITS;

    /** Folders a level can hold and still order them by name. */
    private static final int FOLDERS_PER_LEVEL = FolderLevels.FOLDERS_PER_LEVEL;

    /**
     * File names per page where a listing is read to its end. The pages are followed until the
     * listing is exhausted, so the size only trades listing calls against the names held at once.
     */
    private static final int LISTING_PAGE_SIZE = 1000;


    // Configuration
    /**
     * Tick counts per directory level, outermost first. The folder of a batch is derived from its
     * first tick by dividing by each level in turn and formatting every quotient as three digits.
     * Never empty and all entries positive.
     */
    protected final List<Long> folderLevels;
    /** The folder hierarchy of {@link #folderLevels}, which maps a tick to its folder. */
    private final FolderLevels folderStructure;
    /**
     * Compression applied to every batch file this resource writes and expected on every file it
     * reads; it also supplies the file extension. Created and validated during construction, so an
     * unusable codec fails the resource rather than the first write.
     */
    protected final ICompressionCodec codec;
    /**
     * Length in seconds of the sliding window behind the throughput and latency metrics, which a
     * binding takes where it names no window of its own.
     */
    protected final int metricsWindowSeconds;
    /**
     * Milliseconds for which {@link #enterRunId} enters the run id of a name again, from the first
     * time it reads the entry back gone or without content. A technology that waits for the content
     * of an entry another caller has created waits as long.
     */
    protected final int nameEntryTimeoutMs;
    /**
     * Whether a binding for writing creates the storage where none lies at its location; if not,
     * handing out such a binding fails there and creates nothing.
     */
    private final boolean createIfMissing;
    /** Held while the storage is opened, so that one caller opens it. */
    private final Object openLock = new Object();
    /** Whether the storage has been opened for writing. */
    private volatile boolean open;

    // Base metrics tracking (all storage implementations)
    /** Completed write operations since construction, reported as the {@code write_operations} metric. */
    protected final java.util.concurrent.atomic.AtomicLong writeOperations = new java.util.concurrent.atomic.AtomicLong(0);
    /** Completed read operations since construction, reported as the {@code read_operations} metric. */
    protected final java.util.concurrent.atomic.AtomicLong readOperations = new java.util.concurrent.atomic.AtomicLong(0);
    /** Compressed bytes handed to the storage backend, reported as the {@code bytes_written} metric. */
    protected final java.util.concurrent.atomic.AtomicLong bytesWritten = new java.util.concurrent.atomic.AtomicLong(0);
    /** Compressed bytes taken from the storage backend, reported as the {@code bytes_read} metric. */
    protected final java.util.concurrent.atomic.AtomicLong bytesRead = new java.util.concurrent.atomic.AtomicLong(0);
    /** Counter reported as the {@code write_errors} metric and reset by {@link #clearErrors()}; incrementing it is left to subclasses. */
    protected final java.util.concurrent.atomic.AtomicLong writeErrors = new java.util.concurrent.atomic.AtomicLong(0);
    /** Counter reported as the {@code read_errors} metric and reset by {@link #clearErrors()}; incrementing it is left to subclasses. */
    protected final java.util.concurrent.atomic.AtomicLong readErrors = new java.util.concurrent.atomic.AtomicLong(0);

    // Batch size tracking metrics (O(1) operations only, helps diagnose memory issues)
    /**
     * Compressed size in whole megabytes of the batch read most recently, reported as the
     * {@code last_read_batch_size_mb} metric. Anything below one megabyte truncates to zero.
     */
    protected final java.util.concurrent.atomic.AtomicLong lastReadBatchSizeMB = new java.util.concurrent.atomic.AtomicLong(0);
    /**
     * Largest compressed batch size in whole megabytes observed since construction, reported as the
     * {@code max_read_batch_size_mb} metric. It never decreases.
     */
    protected final java.util.concurrent.atomic.AtomicLong maxReadBatchSizeMB = new java.util.concurrent.atomic.AtomicLong(0);

    // Performance metrics (sliding window using unified utils)
    private final SlidingWindowCounter writeOpsCounter;
    private final SlidingWindowCounter writeBytesCounter;
    private final SlidingWindowPercentiles writeLatencyTracker;
    private final SlidingWindowCounter readOpsCounter;
    private final SlidingWindowCounter readBytesCounter;
    private final SlidingWindowPercentiles readLatencyTracker;

    /**
     * Creates the part every batch storage backend shares, and prepares the metric trackers.
     * <p>
     * The compression codec is validated here, so a codec that cannot run in this environment
     * fails construction instead of the first write. No storage is opened or touched; that is
     * left to the subclass.
     *
     * @param name     resource name from the configuration
     * @param settings the settings every batch storage has
     * @throws IllegalStateException if the compression codec cannot run in this environment
     */
    protected AbstractBatchStorageResource(String name, Settings settings) {
        super(name);

        // Fail-fast if the codec cannot run in this environment
        this.codec = settings.compression;
        try {
            codec.validateEnvironment();
            if (!"none".equals(codec.getName())) {
                log.debug("Storage '{}' using compression: codec={}, level={}",
                    name, codec.getName(), codec.getLevel());
            }
        } catch (org.evochora.datapipeline.utils.compression.CompressionException e) {
            throw new IllegalStateException("Failed to initialize compression codec for storage '" + name + "'", e);
        }

        this.folderStructure = settings.folderLevels;
        this.folderLevels = folderStructure.levels();
        this.metricsWindowSeconds = settings.metricsWindowSeconds;
        this.nameEntryTimeoutMs = settings.nameEntryTimeoutMs;
        this.createIfMissing = settings.createIfMissing;

        // Initialize performance metrics trackers
        this.writeOpsCounter = new SlidingWindowCounter(metricsWindowSeconds);
        this.writeBytesCounter = new SlidingWindowCounter(metricsWindowSeconds);
        this.writeLatencyTracker = new SlidingWindowPercentiles(metricsWindowSeconds);
        this.readOpsCounter = new SlidingWindowCounter(metricsWindowSeconds);
        this.readBytesCounter = new SlidingWindowCounter(metricsWindowSeconds);
        this.readLatencyTracker = new SlidingWindowPercentiles(metricsWindowSeconds);

        log.debug("Storage '{}' initialized: codec={}, level={}, folders={}, metricsWindow={}s",
            name, codec.getName(), codec.getLevel(), folderLevels, metricsWindowSeconds);
    }

    /**
     * {@inheritDoc}
     * <p>
     * Peeks the first chunk for metadata (simulationRunId, firstTick), writes all chunks
     * to a temp file via {@link #writeChunksToTempFile}, then atomically renames to the
     * final path via {@link #finalizeStreamingWrite}. The {@link TrackingIterable} validates
     * that all chunks share the same simulationRunId.
     *
     * @param chunks iterator of chunks to write (must contain at least one element)
     * @return streaming write result with path, tick range, chunk count, and byte count
     * @throws IOException              if the streaming write or finalization fails, or the storage is
     *                                  not at its location or cannot be opened
     * @throws IllegalArgumentException if the iterator is null or empty, or the run id the first
     *                                  chunk names is empty or holds a {@code /}
     * @throws IllegalStateException    if chunks have mismatched simulationRunIds
     */
    @Override
    public StreamingWriteResult writeChunkBatchStreaming(Iterator<TickDataChunk> chunks) throws IOException {
        if (chunks == null || !chunks.hasNext()) {
            throw new IllegalArgumentException("chunks iterator cannot be null or empty");
        }

        // 1. Peek first chunk for metadata (simulationId, firstTick)
        TickDataChunk firstChunk = chunks.next();
        String simulationId = firstChunk.getSimulationRunId();
        requireRunId(simulationId);
        long firstTick = firstChunk.getFirstTick();

        // 2. Compute folder path from firstTick
        String folderPath = runFolder(simulationId) + calculateFolderPath(firstTick);

        // 3. Write to temp file, tracking lastTick as we go
        openForWrite();
        TrackingIterable trackingIterable = new TrackingIterable(firstChunk, chunks);
        long writeStart = System.nanoTime();
        TempWriteResult tempResult = writeChunksToTempFile(folderPath, trackingIterable, codec);
        long writeLatency = System.nanoTime() - writeStart;

        long lastTick = trackingIterable.getLastTick();
        int chunkCount = trackingIterable.getChunkCount();

        // 4. Compute final path from actual tick range
        String logicalFilename = String.format("batch_%019d_%019d.pb", firstTick, lastTick);
        String physicalPath = folderPath + "/" + logicalFilename + codec.getFileExtension();

        // 5. Atomic rename: temp → final
        finalizeStreamingWrite(tempResult.tempHandle(), physicalPath);

        // 6. Record metrics
        recordWrite(tempResult.bytesWritten(), writeLatency);
        log.debug("Wrote streaming batch {} with {} chunks (ticks {}-{})",
            physicalPath, chunkCount, firstTick, lastTick);

        return new StreamingWriteResult(StoragePath.of(physicalPath), simulationId, firstTick, lastTick,
            chunkCount, trackingIterable.getTotalTickCount(), tempResult.bytesWritten());
    }

    /**
     * {@inheritDoc}
     * <p>
     * Efficient implementation that reads raw protobuf bytes without full parsing.
     * For each chunk in the batch file, reads the raw message bytes and extracts only
     * the four metadata fields (firstTick, lastTick, tickCount, samplingInterval) via
     * partial parse. Peak heap: one raw chunk.
     * <p>
     * <strong>Thread Safety:</strong> Thread-safe. Multiple callers can read concurrently.
     */
    @Override
    public void forEachRawChunk(StoragePath path,
                                CheckedConsumer<RawChunk> consumer) throws Exception {
        if (path == null) {
            throw new IllegalArgumentException("path cannot be null");
        }
        if (consumer == null) {
            throw new IllegalArgumentException("consumer cannot be null");
        }

        long startNanos = System.nanoTime();

        ICompressionCodec detectedCodec = org.evochora.datapipeline.utils.compression.CompressionCodecFactory
            .detectFromExtension(path.asString());

        long bytesRead;
        try (InputStream rawStream = openRawStream(path.asString());
             CountingInputStream countingStream = new CountingInputStream(rawStream);
             InputStream decompressedStream = detectedCodec.wrapInputStream(countingStream)) {

            CodedInputStream cis = CodedInputStream.newInstance(decompressedStream);
            cis.setSizeLimit(Integer.MAX_VALUE);

            int chunkCount = 0;
            while (!cis.isAtEnd()) {
                int messageSize = cis.readRawVarint32();
                byte[] rawBytes = cis.readRawBytes(messageSize);
                RawChunk rawChunk = partialParseRawChunk(rawBytes);
                consumer.accept(rawChunk);
                chunkCount++;
            }
            requireAChunk(chunkCount, path);

            bytesRead = countingStream.getBytesRead();
        }

        long batchSizeMB = bytesRead / 1_048_576;
        lastReadBatchSizeMB.set(batchSizeMB);
        maxReadBatchSizeMB.updateAndGet(current -> Math.max(current, batchSizeMB));
        recordRead(bytesRead, System.nanoTime() - startNanos);
    }

    /**
     * Fails for a batch file that held no chunk. The writer never stores an empty batch, so such a
     * file was cut off before its data reached the storage.
     *
     * @param chunkCount the chunks read from the file
     * @param path the file that was read
     * @throws IOException if no chunk was read
     */
    private static void requireAChunk(int chunkCount, StoragePath path) throws IOException {
        if (chunkCount == 0) {
            throw new IOException("Batch file holds no chunk: " + path.asString());
        }
    }

    /**
     * Extracts firstTick, lastTick, tickCount and the sampling interval from raw protobuf bytes
     * via partial parse.
     * <p>
     * The four carry the lowest field numbers of the chunk and therefore arrive before its delta
     * directory and its deltas, so the scan ends as soon as it has them; of the payload it steps
     * over only the snapshot, as one block.
     *
     * @param rawBytes raw protobuf bytes of a single TickDataChunk message
     * @return RawChunk with metadata and the original raw bytes
     * @throws IOException if parsing fails
     */
    private static RawChunk partialParseRawChunk(byte[] rawBytes) throws IOException {
        CodedInputStream cis = CodedInputStream.newInstance(rawBytes);
        long firstTick = 0;
        long lastTick = 0;
        int tickCount = 0;
        int samplingInterval = 0;
        int fieldsFound = 0;

        while (fieldsFound < 4) {
            int tag = cis.readTag();
            if (tag == 0) break;

            switch (WireFormat.getTagFieldNumber(tag)) {
                case TickDataChunk.FIRST_TICK_FIELD_NUMBER:
                    firstTick = cis.readInt64();
                    fieldsFound++;
                    break;
                case TickDataChunk.LAST_TICK_FIELD_NUMBER:
                    lastTick = cis.readInt64();
                    fieldsFound++;
                    break;
                case TickDataChunk.TICK_COUNT_FIELD_NUMBER:
                    tickCount = cis.readInt32();
                    fieldsFound++;
                    break;
                case TickDataChunk.SAMPLING_INTERVAL_FIELD_NUMBER:
                    samplingInterval = cis.readInt32();
                    fieldsFound++;
                    break;
                default:
                    cis.skipField(tag);
                    break;
            }
        }

        return new RawChunk(firstTick, lastTick, tickCount, samplingInterval, rawBytes);
    }

    /**
     * {@inheritDoc}
     * <p>
     * Streaming implementation that parses one chunk at a time from the compressed protobuf
     * stream, applies the filter and transformer, and passes each chunk to the consumer before
     * parsing the next. Only one parsed chunk is held in memory at any time.
     * <p>
     * <strong>Thread Safety:</strong> Thread-safe. Multiple callers can read concurrently.
     */
    @Override
    public void forEachChunk(StoragePath path, ChunkFieldFilter filter,
                             CheckedConsumer<TickDataChunk> consumer) throws Exception {
        forEachChunk(path, filter, ITickRelevance.EVERYTHING, consumer);
    }

    /**
     * {@inheritDoc}
     * <p>
     * A narrowing relevance forces the wire-level path even for {@link ChunkFieldFilter#ALL},
     * because the per-tick decision can only be made while the fields are being read.
     */
    @Override
    public void forEachChunk(StoragePath path, ChunkFieldFilter filter, ITickRelevance relevance,
                             CheckedConsumer<TickDataChunk> consumer) throws Exception {
        if (relevance == null) {
            throw new IllegalArgumentException("relevance cannot be null");
        }
        if (path == null) {
            throw new IllegalArgumentException("path cannot be null");
        }
        if (filter == null) {
            throw new IllegalArgumentException("filter cannot be null");
        }
        if (consumer == null) {
            throw new IllegalArgumentException("consumer cannot be null");
        }

        long startNanos = System.nanoTime();

        ICompressionCodec detectedCodec = org.evochora.datapipeline.utils.compression.CompressionCodecFactory
            .detectFromExtension(path.asString());

        long bytesRead;
        try (InputStream rawStream = openRawStream(path.asString());
             CountingInputStream countingStream = new CountingInputStream(rawStream);
             InputStream decompressedStream = detectedCodec.wrapInputStream(countingStream)) {

            int chunkCount = 0;
            if (filter == ChunkFieldFilter.ALL && relevance == ITickRelevance.EVERYTHING) {
                while (true) {
                    TickDataChunk chunk = TickDataChunk.parseDelimitedFrom(decompressedStream);
                    if (chunk == null) break;
                    verifyChunkIsComplete(chunk, path);
                    consumer.accept(chunk);
                    chunkCount++;
                }
            } else {
                CodedInputStream cis = CodedInputStream.newInstance(decompressedStream);
                cis.setSizeLimit(Integer.MAX_VALUE);

                while (!cis.isAtEnd()) {
                    int messageSize = cis.readRawVarint32();
                    int limit = cis.pushLimit(messageSize);
                    TickDataChunk chunk = parseChunkWithFilter(cis, filter, relevance);
                    if (filter != ChunkFieldFilter.SNAPSHOT_ONLY) {
                        verifyChunkIsComplete(chunk, path);
                    }
                    consumer.accept(chunk);
                    cis.skipRawBytes(cis.getBytesUntilLimit());
                    cis.popLimit(limit);
                    chunkCount++;
                }
            }
            requireAChunk(chunkCount, path);

            bytesRead = countingStream.getBytesRead();
        }

        long batchSizeMB = bytesRead / 1_048_576;
        lastReadBatchSizeMB.set(batchSizeMB);
        maxReadBatchSizeMB.updateAndGet(current -> Math.max(current, batchSizeMB));
        recordRead(bytesRead, System.nanoTime() - startNanos);
    }

    /**
     * Parses a TickDataChunk from a CodedInputStream, applying the given field filter to
     * the snapshot and each delta.
     *
     * @param input  CodedInputStream positioned at the start of a TickDataChunk message
     * @param filter Controls which fields to skip in nested TickData/TickDelta messages
     * @return Parsed TickDataChunk with filtered fields omitted
     * @throws IOException if parsing fails
     */
    private static TickDataChunk parseChunkWithFilter(CodedInputStream input, ChunkFieldFilter filter,
                                                      ITickRelevance relevance) throws IOException {
        TickDataChunk.Builder builder = TickDataChunk.newBuilder();
        // Derived from the directory once the first delta arrives; null while everything is kept
        BitSet cellsNeeded = null;
        int deltaPosition = 0;

        while (true) {
            int tag = input.readTag();
            if (tag == 0) break;

            switch (WireFormat.getTagFieldNumber(tag)) {
                case TickDataChunk.SIMULATION_RUN_ID_FIELD_NUMBER:
                    builder.setSimulationRunId(input.readString());
                    break;
                case TickDataChunk.FIRST_TICK_FIELD_NUMBER:
                    builder.setFirstTick(input.readInt64());
                    break;
                case TickDataChunk.LAST_TICK_FIELD_NUMBER:
                    builder.setLastTick(input.readInt64());
                    break;
                case TickDataChunk.TICK_COUNT_FIELD_NUMBER:
                    builder.setTickCount(input.readInt32());
                    break;
                case TickDataChunk.SAMPLING_INTERVAL_FIELD_NUMBER:
                    builder.setSamplingInterval(input.readInt32());
                    break;
                case TickDataChunk.SNAPSHOT_FIELD_NUMBER: {
                    int length = input.readRawVarint32();
                    int oldLimit = input.pushLimit(length);
                    builder.setSnapshot(parseTickDataWithFilter(input, filter, relevance));
                    input.skipRawBytes(input.getBytesUntilLimit());
                    input.popLimit(oldLimit);
                    break;
                }
                case TickDataChunk.DELTA_TICKS_FIELD_NUMBER: {
                    // Packed on the wire, but a writer may emit either form
                    if (WireFormat.getTagWireType(tag) == WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                        int length = input.readRawVarint32();
                        int oldLimit = input.pushLimit(length);
                        while (input.getBytesUntilLimit() > 0) {
                            builder.addDeltaTicks(input.readInt64());
                        }
                        input.popLimit(oldLimit);
                    } else {
                        builder.addDeltaTicks(input.readInt64());
                    }
                    break;
                }
                case TickDataChunk.DELTA_TYPES_FIELD_NUMBER: {
                    if (WireFormat.getTagWireType(tag) == WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                        int length = input.readRawVarint32();
                        int oldLimit = input.pushLimit(length);
                        while (input.getBytesUntilLimit() > 0) {
                            builder.addDeltaTypes(DeltaType.forNumber(input.readEnum()));
                        }
                        input.popLimit(oldLimit);
                    } else {
                        builder.addDeltaTypes(DeltaType.forNumber(input.readEnum()));
                    }
                    break;
                }
                case TickDataChunk.DELTAS_FIELD_NUMBER: {
                    if (filter == ChunkFieldFilter.SNAPSHOT_ONLY) {
                        input.skipField(tag);
                        break;
                    }
                    if (cellsNeeded == null) {
                        cellsNeeded = deltasCarryingCells(builder, relevance);
                    }
                    int length = input.readRawVarint32();
                    int oldLimit = input.pushLimit(length);
                    builder.addDeltas(parseTickDeltaWithFilter(input, filter, relevance,
                        cellsNeeded.get(deltaPosition), builder, deltaPosition));
                    deltaPosition++;
                    input.skipRawBytes(input.getBytesUntilLimit());
                    input.popLimit(oldLimit);
                    break;
                }
                default:
                    input.skipField(tag);
                    break;
            }
        }

        return builder.build();
    }

    /**
     * Rejects a chunk whose content contradicts its own header.
     * <p>
     * A chunk states how many ticks it holds, and it holds one snapshot and one delta per further
     * tick. If fewer deltas arrive than the header announces, part of the chunk did not reach the
     * reader - and reconstructing from what did would yield the state at the chunk's first tick
     * for every tick in it, a plausible picture and a wrong one. Why they are missing is not
     * knowable here, so the message states what was found rather than a cause.
     * <p>
     * The delta directory is not checked here but where it is used: a delta beyond its end, or one
     * that contradicts it, fails the parse.
     *
     * @param chunk the parsed chunk
     * @param path  the path it came from, for the error message
     * @throws IOException if the chunk carries fewer deltas than it announces
     */
    private static void verifyChunkIsComplete(TickDataChunk chunk, StoragePath path) throws IOException {
        int expectedDeltas = chunk.getTickCount() - 1;
        if (chunk.getDeltasCount() != expectedDeltas) {
            throw new IOException("Chunk " + path.asString() + " announces " + chunk.getTickCount()
                + " ticks but carries " + chunk.getDeltasCount() + " deltas");
        }
    }

    /**
     * Checks a delta against what the chunk's directory announced for its position.
     * <p>
     * The directory decides which payloads are built, so a directory that does not describe the
     * deltas would silently produce a wrong environment. Comparing both makes that a parse failure
     * instead. One of the two values is passed per call, whichever has just been read.
     * <p>
     * This is also where a chunk whose fields arrive in an unsupported order ends up. Reading the
     * directory before the deltas is what lets a payload be skipped before it is built, and the
     * field numbers are chosen so that a writer emitting them in ascending order - as protobuf
     * does - delivers it first. Bytes ordered otherwise are refused rather than read with an empty
     * directory.
     *
     * @param chunk    the chunk parsed so far, holding the directory
     * @param position the delta's position in the chunk
     * @param tick     the delta's tick number, or {@code null} if not the value being checked
     * @param type     the delta's type, or {@code null} if not the value being checked
     * @throws IOException if the delta contradicts the directory
     */
    private static void verifyAgainstDirectory(TickDataChunk.Builder chunk, int position,
                                               Long tick, DeltaType type) throws IOException {
        if (position >= chunk.getDeltaTicksCount()) {
            // An empty directory at the first delta means it has not been read yet: the format
            // permits any field order, this reader needs the directory first, and the writer puts
            // it there by giving it the lower field numbers
            String cause = chunk.getDeltaTicksCount() == 0
                ? " - the directory is empty here, so either the chunk carries none or its fields"
                  + " arrive in an order this reader does not support, deltas before directory"
                : "";
            throw new IOException("Chunk holds more deltas than its directory announces: position "
                + position + ", directory has " + chunk.getDeltaTicksCount() + cause);
        }
        if (tick != null && chunk.getDeltaTicks(position) != tick) {
            throw new IOException("Delta at position " + position + " states tick " + tick
                + ", directory states " + chunk.getDeltaTicks(position));
        }
        if (type != null && chunk.getDeltaTypes(position) != type) {
            throw new IOException("Delta at position " + position + " states type " + type
                + ", directory states " + chunk.getDeltaTypes(position));
        }
    }

    /**
     * Works out which deltas of a chunk carry cells a reader will use.
     * <p>
     * The chunk's directory states tick and type of every delta before the deltas themselves
     * arrive, which is what makes the decision possible in a single pass. Which of them an
     * environment reconstruction walks through is decided by the codec, so this class does not
     * carry a second copy of that rule.
     *
     * @param builder   the chunk parsed so far, holding the directory
     * @param relevance what the reader looks at
     * @return positions of the deltas whose cells must be materialized
     */
    private static BitSet deltasCarryingCells(TickDataChunk.Builder builder, ITickRelevance relevance) {
        if (relevance == ITickRelevance.EVERYTHING) {
            BitSet all = new BitSet();
            all.set(0, Math.max(1, builder.getDeltaTicksCount()));
            return all;
        }
        return DeltaCodec.cellsNeededFor(
            builder.getDeltaTicksList(),
            builder.getDeltaTypesList(),
            relevance::readsCellsAt);
    }

    /**
     * Parses a TickData message from a CodedInputStream, skipping fields based on the filter.
     * <p>
     * Field mapping for TickData:
     * <ul>
     *   <li>{@code SKIP_ORGANISMS}: skips field 4 (organisms)</li>
     *   <li>{@code SKIP_CELLS}: skips field 5 (cell_columns)</li>
     * </ul>
     *
     * @param input  CodedInputStream positioned at the start of a TickData message
     * @param filter Controls which fields to skip
     * @return Parsed TickData with filtered fields omitted
     * @throws IOException if parsing fails
     */
    private static TickData parseTickDataWithFilter(CodedInputStream input, ChunkFieldFilter filter,
                                                    ITickRelevance relevance) throws IOException {
        TickData.Builder builder = TickData.newBuilder();
        // Protobuf writes fields in ascending field number, so once a field beyond tick_number
        // (field 2) has arrived, the tick number is settled: either it was read, or it was left
        // out for holding its default of zero, which is what the builder reports either way.
        // Until then no per-tick decision is possible and everything is materialized.
        boolean tickKnown = false;

        while (true) {
            int tag = input.readTag();
            if (tag == 0) break;

            int fieldNumber = WireFormat.getTagFieldNumber(tag);
            // A field above the tick number means the tick number is behind us - read, or absent
            // because it holds the default. Which tick this is decides below whether its payload
            // is built, and the format allows fields in any order: without this, bytes that carry
            // the organisms first would have that decision made about tick 0.
            if (fieldNumber > TickData.TICK_NUMBER_FIELD_NUMBER) {
                tickKnown = true;
            }

            // Skip organisms when filter is SKIP_ORGANISMS
            if (filter == ChunkFieldFilter.SKIP_ORGANISMS && fieldNumber == TickData.ORGANISMS_FIELD_NUMBER) {
                input.skipField(tag);
                continue;
            }
            // Skip cell_columns when filter is SKIP_CELLS
            if (filter == ChunkFieldFilter.SKIP_CELLS && fieldNumber == TickData.CELL_COLUMNS_FIELD_NUMBER) {
                input.skipField(tag);
                continue;
            }
            // Nobody reads this tick's organisms. The snapshot's cells are never skipped this way:
            // every reconstruction in the chunk starts from them.
            if (fieldNumber == TickData.ORGANISMS_FIELD_NUMBER
                    && tickKnown && !relevance.readsOrganismsAt(builder.getTickNumber())) {
                input.skipField(tag);
                continue;
            }

            switch (fieldNumber) {
                case TickData.SIMULATION_RUN_ID_FIELD_NUMBER:
                    builder.setSimulationRunId(input.readString());
                    break;
                case TickData.TICK_NUMBER_FIELD_NUMBER:
                    builder.setTickNumber(input.readInt64());
                    tickKnown = true;
                    break;
                case TickData.CAPTURE_TIME_MS_FIELD_NUMBER:
                    builder.setCaptureTimeMs(input.readInt64());
                    break;
                case TickData.ORGANISMS_FIELD_NUMBER: {
                    int length = input.readRawVarint32();
                    int oldLimit = input.pushLimit(length);
                    builder.addOrganisms(OrganismState.parseFrom(input));
                    input.popLimit(oldLimit);
                    break;
                }
                case TickData.CELL_COLUMNS_FIELD_NUMBER: {
                    int length = input.readRawVarint32();
                    int oldLimit = input.pushLimit(length);
                    builder.setCellColumns(CellDataColumns.parseFrom(input));
                    input.popLimit(oldLimit);
                    break;
                }
                case TickData.RNG_STATE_FIELD_NUMBER:
                    builder.setRngState(input.readBytes());
                    break;
                case TickData.PLUGIN_STATES_FIELD_NUMBER: {
                    int length = input.readRawVarint32();
                    int oldLimit = input.pushLimit(length);
                    builder.addPluginStates(PluginState.parseFrom(input));
                    input.popLimit(oldLimit);
                    break;
                }
                case TickData.TOTAL_ORGANISMS_CREATED_FIELD_NUMBER:
                    builder.setTotalOrganismsCreated(input.readInt64());
                    break;
                case TickData.TOTAL_UNIQUE_GENOMES_FIELD_NUMBER:
                    builder.setTotalUniqueGenomes(input.readInt64());
                    break;
                case TickData.ALL_GENOME_HASHES_EVER_SEEN_FIELD_NUMBER: {
                    // Handle both packed (LENGTH_DELIMITED) and unpacked (VARINT) encoding
                    if (WireFormat.getTagWireType(tag) == WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                        int length = input.readRawVarint32();
                        int oldLimit = input.pushLimit(length);
                        while (input.getBytesUntilLimit() > 0) {
                            builder.addAllGenomeHashesEverSeen(input.readInt64());
                        }
                        input.popLimit(oldLimit);
                    } else {
                        builder.addAllGenomeHashesEverSeen(input.readInt64());
                    }
                    break;
                }
                default:
                    input.skipField(tag);
                    break;
            }
        }

        return builder.build();
    }

    /**
     * Parses a TickDelta message from a CodedInputStream, skipping fields based on the filter.
     * <p>
     * Field mapping for TickDelta (note: field numbers differ from TickData):
     * <ul>
     *   <li>{@code SKIP_ORGANISMS}: skips field 5 (organisms)</li>
     *   <li>{@code SKIP_CELLS}: skips field 4 (changed_cells)</li>
     * </ul>
     *
     * @param input  CodedInputStream positioned at the start of a TickDelta message
     * @param filter Controls which fields to skip
     * @return Parsed TickDelta with filtered fields omitted
     * @throws IOException if parsing fails
     */
    private static TickDelta parseTickDeltaWithFilter(CodedInputStream input, ChunkFieldFilter filter,
                                                      ITickRelevance relevance, boolean cellsNeeded,
                                                      TickDataChunk.Builder chunk, int position)
            throws IOException {
        TickDelta.Builder builder = TickDelta.newBuilder();
        // As in the snapshot: once a field beyond tick_number (field 1) has arrived, the tick
        // number is settled, whether it was written or left out for being zero.
        boolean tickKnown = false;

        while (true) {
            int tag = input.readTag();
            if (tag == 0) break;

            int fieldNumber = WireFormat.getTagFieldNumber(tag);
            // A field above the tick number means the tick number is behind us - read, or absent
            // because it holds the default. Which tick this is decides below whether its payload
            // is built, and the format allows fields in any order: without this, bytes that carry
            // the organisms first would have that decision made about tick 0.
            if (fieldNumber > TickDelta.TICK_NUMBER_FIELD_NUMBER) {
                tickKnown = true;
            }

            // Skip organisms when filter is SKIP_ORGANISMS
            if (filter == ChunkFieldFilter.SKIP_ORGANISMS && fieldNumber == TickDelta.ORGANISMS_FIELD_NUMBER) {
                input.skipField(tag);
                continue;
            }
            // Skip changed_cells when filter is SKIP_CELLS
            if (filter == ChunkFieldFilter.SKIP_CELLS && fieldNumber == TickDelta.CHANGED_CELLS_FIELD_NUMBER) {
                input.skipField(tag);
                continue;
            }
            // Nobody reads this tick's organisms
            if (fieldNumber == TickDelta.ORGANISMS_FIELD_NUMBER
                    && tickKnown && !relevance.readsOrganismsAt(builder.getTickNumber())) {
                input.skipField(tag);
                continue;
            }
            // No reconstruction walks through this delta's cells
            if (fieldNumber == TickDelta.CHANGED_CELLS_FIELD_NUMBER && !cellsNeeded) {
                input.skipField(tag);
                continue;
            }

            switch (fieldNumber) {
                case TickDelta.TICK_NUMBER_FIELD_NUMBER:
                    builder.setTickNumber(input.readInt64());
                    tickKnown = true;
                    verifyAgainstDirectory(chunk, position, builder.getTickNumber(), null);
                    break;
                case TickDelta.DELTA_TYPE_FIELD_NUMBER:
                    builder.setDeltaTypeValue(input.readEnum());
                    verifyAgainstDirectory(chunk, position, null, builder.getDeltaType());
                    break;
                case TickDelta.CAPTURE_TIME_MS_FIELD_NUMBER:
                    builder.setCaptureTimeMs(input.readInt64());
                    break;
                case TickDelta.CHANGED_CELLS_FIELD_NUMBER: {
                    int length = input.readRawVarint32();
                    int oldLimit = input.pushLimit(length);
                    builder.setChangedCells(CellDataColumns.parseFrom(input));
                    input.popLimit(oldLimit);
                    break;
                }
                case TickDelta.ORGANISMS_FIELD_NUMBER: {
                    int length = input.readRawVarint32();
                    int oldLimit = input.pushLimit(length);
                    builder.addOrganisms(OrganismState.parseFrom(input));
                    input.popLimit(oldLimit);
                    break;
                }
                case TickDelta.TOTAL_ORGANISMS_CREATED_FIELD_NUMBER:
                    builder.setTotalOrganismsCreated(input.readInt64());
                    break;
                case TickDelta.RNG_STATE_FIELD_NUMBER:
                    builder.setRngState(input.readBytes());
                    break;
                case TickDelta.PLUGIN_STATES_FIELD_NUMBER: {
                    int length = input.readRawVarint32();
                    int oldLimit = input.pushLimit(length);
                    builder.addPluginStates(PluginState.parseFrom(input));
                    input.popLimit(oldLimit);
                    break;
                }
                case TickDelta.TOTAL_UNIQUE_GENOMES_FIELD_NUMBER:
                    builder.setTotalUniqueGenomes(input.readInt64());
                    break;
                default:
                    input.skipField(tag);
                    break;
            }
        }

        return builder.build();
    }

    /**
     * {@inheritDoc}
     * <p>
     * The metadata is written to {@code metadata.pb} in the folder of the run, with the
     * extension of the configured codec.
     *
     * @throws IOException if the write fails, or the storage is not at its location or cannot be
     *                     opened
     */
    @Override
    public StoragePath writeMetadata(SimulationMetadata metadata) throws IOException {
        if (metadata == null) {
            throw new IllegalArgumentException("metadata cannot be null");
        }
        String runId = metadata.getSimulationRunId();
        requireRunId(runId);

        // Serialize single delimited protobuf message
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        metadata.writeDelimitedTo(bos);
        byte[] data = bos.toByteArray();

        // Convert to physical path (adds compression extension)
        String physicalPath = toPhysicalPath(runFolder(runId) + METADATA_FILE);

        // Compress message
        byte[] compressed = compressBatch(data);

        // Write directly to physical path (atomic write with temp file)
        openForWrite();
        long writeStart = System.nanoTime();
        putRaw(physicalPath, compressed);
        long writeLatency = System.nanoTime() - writeStart;

        // Record metrics
        recordWrite(compressed.length, writeLatency);

        return StoragePath.of(physicalPath);
    }

    @Override
    public <T extends MessageLite> T readMessage(StoragePath path, Parser<T> parser) throws IOException {
        if (path == null) {
            throw new IllegalArgumentException("path cannot be null");
        }
        if (parser == null) {
            throw new IllegalArgumentException("parser cannot be null");
        }

        // Read compressed bytes
        long readStart = System.nanoTime();
        byte[] compressed = getRaw(path.asString());
        long readLatency = System.nanoTime() - readStart;

        // Detect compression codec from file extension
        ICompressionCodec detectedCodec = org.evochora.datapipeline.utils.compression.CompressionCodecFactory.detectFromExtension(path.asString());

        // Stream directly: decompress → parse in one pass (no intermediate byte array!)
        T message;
        try (InputStream decompressedStream = detectedCodec.wrapInputStream(new ByteArrayInputStream(compressed))) {
            message = parser.parseDelimitedFrom(decompressedStream);

            if (message == null) {
                throw new IOException("File is empty: " + path.asString());
            }

            // Verify exactly one message
            if (decompressedStream.available() > 0) {
                T secondMessage = parser.parseDelimitedFrom(decompressedStream);
                if (secondMessage != null) {
                    throw new IOException("File contains multiple messages: " + path.asString());
                }
            }
        } catch (Exception e) {
            throw new IOException("Failed to decompress and parse message: " + path.asString(), e);
        }

        // Record metrics
        recordRead(compressed.length, readLatency);

        return message;
    }

    /**
     * Parses the start tick from a batch filename.
     * <p>
     * Batch filenames follow the pattern: batch_STARTICK_ENDTICK.pb[.compression]
     * Example: "batch_0000000000_0000000999.pb.zst" → startTick = 0
     * <p>
     * This method is protected so subclasses can use it for tick-based filtering
     * in their {@link #listRaw} implementations.
     *
     * @param filename The batch filename (with or without path, with or without compression extension)
     * @return The start tick, or -1 if filename doesn't match the batch pattern
     */
    protected long parseBatchStartTick(String filename) {
        // Extract just the filename if a path is provided
        String name = filename.substring(filename.lastIndexOf('/') + 1);
        
        // Check if it matches the batch pattern
        if (!name.startsWith("batch_") || !name.contains(".pb")) {
            return -1;
        }
        
        try {
            // Extract the part between "batch_" and the first underscore after it
            // Pattern: batch_0000000000_0000000999.pb...
            int startIdx = 6; // Length of "batch_"
            int endIdx = name.indexOf('_', startIdx);
            if (endIdx == -1) {
                return -1;
            }
            
            String tickStr = name.substring(startIdx, endIdx);
            return Long.parseLong(tickStr);
        } catch (NumberFormatException e) {
            log.trace("Failed to parse start tick from filename: {}", filename, e);
            return -1;
        }
    }

    /**
     * Parses the end tick from a batch filename.
     * <p>
     * Batch filenames follow the pattern: batch_STARTICK_ENDTICK.pb[.compression]
     * Example: "batch_0000000000_0000000999.pb.zst" → endTick = 999
     * <p>
     * This method is protected so subclasses can use it for tick-based filtering
     * in their {@link #listRaw} implementations.
     *
     * @param filename The batch filename (with or without path, with or without compression extension)
     * @return The end tick, or -1 if filename doesn't match the batch pattern
     */
    protected long parseBatchEndTick(String filename) {
        // Extract just the filename if a path is provided
        String name = filename.substring(filename.lastIndexOf('/') + 1);
        
        // Check if it matches the batch pattern
        if (!name.startsWith("batch_") || !name.contains(".pb")) {
            return -1;
        }
        
        try {
            // Extract the part between the second underscore and ".pb"
            // Pattern: batch_0000000000_0000000999.pb...
            int startIdx = 6; // Length of "batch_"
            int firstUnderscore = name.indexOf('_', startIdx);
            if (firstUnderscore == -1) {
                return -1;
            }
            
            int secondUnderscore = firstUnderscore + 1;
            int dotPbIdx = name.indexOf(".pb");
            if (dotPbIdx == -1) {
                return -1;
            }
            
            String tickStr = name.substring(secondUnderscore, dotPbIdx);
            return Long.parseLong(tickStr);
        } catch (NumberFormatException e) {
            log.trace("Failed to parse end tick from filename: {}", filename, e);
            return -1;
        }
    }

    /**
     * Calculates folder path for a given tick using configured folder levels.
     * <p>
     * Example with levels=[100000000, 100000]:
     * <ul>
     *   <li>Tick 123,456,789 → "001/234/"</li>
     *   <li>Tick 5,000,000,000 → "050/000/"</li>
     * </ul>
     *
     * @param tick The tick the folder holds
     * @return The folder path below the run, levels separated by a slash
     * @throws IllegalStateException If the tick lies beyond the ticks the configured levels cover
     */
    private String calculateFolderPath(long tick) {
        return folderStructure.folderPath(tick);
    }

    /**
     * Compresses data using the configured compression codec.
     * <p>
     * This method is implemented generically in the abstract class to avoid
     * code duplication across storage backends. NoneCodec is treated like any
     * other codec - it simply returns the stream unchanged.
     *
     * @param data uncompressed data
     * @return compressed data (or original data if NoneCodec is used)
     * @throws IOException if compression fails
     */
    private byte[] compressBatch(byte[] data) throws IOException {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            try (OutputStream compressedStream = codec.wrapOutputStream(bos)) {
                compressedStream.write(data);
            }
            return bos.toByteArray();
        } catch (Exception e) {
            throw new IOException("Failed to compress batch", e);
        }
    }


    @Override
    public BatchFileListResult listBatchFiles(String runId, String continuationToken, int maxResults,
                                               long startTick, long endTick,
                                               IBatchStorageRead.SortOrder sortOrder) throws IOException {
        requireRunId(runId);
        if (sortOrder == null) {
            throw new IllegalArgumentException("sortOrder cannot be null");
        }
        if (startTick < 0) {
            throw new IllegalArgumentException("startTick must be >= 0");
        }
        if (endTick < startTick) {
            throw new IllegalArgumentException("endTick must be >= startTick");
        }
        Long startTickNullable = (startTick == 0) ? null : startTick;
        Long endTickNullable = (endTick == Long.MAX_VALUE) ? null : endTick;
        return listBatchFilesInternal(runFolder(runId), continuationToken, maxResults, startTickNullable,
            endTickNullable, sortOrder);
    }

    /**
     * Internal implementation for listing batch files with optional tick filtering and sort order.
     * <p>
     * This method delegates to {@link #listRaw} with nullable tick parameters and performs
     * the common logic of filtering to batch files, deduplication, and wrapping as StoragePath.
     * <p>
     * <strong>Deduplication:</strong> If multiple batch files have the same firstTick (which can
     * happen after a crash during write), only the file with the smallest lastTick is kept.
     * This ensures we use the complete file written before the crash, not a potentially partial
     * file that was being written when the crash occurred.
     * <p>
     * <strong>Sort Order:</strong> Results can be sorted in ascending (oldest first) or descending
     * (newest first) order. Ascending reads one page of the listing primitive per call. Descending
     * reads every batch file name of the run before it returns, because the primitive
     * delivers ascending only and the last names are known only once all of them have been seen;
     * its cost therefore grows with the run. For the last batch file use
     * {@link #findLastBatchFile}, which descends the folder tree instead.
     *
     * @param prefix The folder of the run, ending with a slash
     * @param continuationToken Token from previous call, or null for first page
     * @param maxResults Maximum files to return per page
     * @param startTick Minimum start tick (nullable - null means no lower bound)
     * @param endTick Maximum start tick (nullable - null means no upper bound)
     * @param sortOrder Sort order for results (ASCENDING or DESCENDING)
     * @return Paginated result with matching batch physical paths
     * @throws IOException If storage access fails
     */
    private BatchFileListResult listBatchFilesInternal(String prefix, String continuationToken, int maxResults,
                                                        Long startTick, Long endTick,
                                                        IBatchStorageRead.SortOrder sortOrder) throws IOException {
        if (maxResults <= 0) {
            throw new IllegalArgumentException("maxResults must be > 0");
        }

        // Delegate to subclass to get the files with prefix
        // listRaw returns PHYSICAL paths (with compression extensions), ascending
        List<String> allPhysicalFiles;
        if (sortOrder == IBatchStorageRead.SortOrder.DESCENDING) {
            // The last names are the ones asked for, and they stand at the end of the ascending listing
            allPhysicalFiles = listAllRaw(prefix, startTick, endTick);
        } else {
            allPhysicalFiles = listRaw(prefix, false, continuationToken, (maxResults + 1) * 2, startTick, endTick);
        }

        // Filter to batch files and sort lexicographically (ascending tick order)
        List<String> batchFilePaths = allPhysicalFiles.stream()
            .filter(path -> {
                String filename = path.substring(path.lastIndexOf('/') + 1);
                return filename.startsWith("batch_") && filename.contains(".pb");
            })
            .sorted()  // Lexicographic order = tick order (ascending)
            .collect(Collectors.toCollection(ArrayList::new));

        // Deduplicate: group by firstTick, keep file with smallest lastTick
        // Keyed by first tick; a file whose name cannot be parsed is keyed by its path, a key of
        // another type that meets no first tick and no other file
        Map<Object, String> deduplicatedByFirstTick = new java.util.LinkedHashMap<>();
        for (String path : batchFilePaths) {
            long firstTick = parseBatchStartTick(path);
            long lastTick = parseBatchEndTick(path);

            if (firstTick < 0 || lastTick < 0) {
                // Failed to parse, include it anyway
                deduplicatedByFirstTick.putIfAbsent(path, path);
                continue;
            }

            String existing = deduplicatedByFirstTick.get(firstTick);
            if (existing == null) {
                deduplicatedByFirstTick.put(firstTick, path);
            } else {
                // Duplicate found - keep the one with smaller lastTick
                long existingLastTick = parseBatchEndTick(existing);
                if (lastTick < existingLastTick) {
                    // New file has smaller lastTick, replace
                    log.warn("Duplicate batch files for firstTick {}: keeping {} (lastTick={}) over {} (lastTick={})",
                            firstTick, path, lastTick, existing, existingLastTick);
                    deduplicatedByFirstTick.put(firstTick, path);
                } else {
                    // Existing file has smaller or equal lastTick, keep it
                    log.warn("Duplicate batch files for firstTick {}: keeping {} (lastTick={}) over {} (lastTick={})",
                            firstTick, existing, existingLastTick, path, lastTick);
                }
            }
        }

        // deduplicatedByFirstTick is already in ascending order from LinkedHashMap
        List<String> sortedPaths = new ArrayList<>(deduplicatedByFirstTick.values());

        if (sortOrder == IBatchStorageRead.SortOrder.DESCENDING) {
            Collections.reverse(sortedPaths);
            // The whole listing is at hand, so a page continues behind the token in this order;
            // the ascending listing had the primitive apply the token
            if (continuationToken != null) {
                int behindToken = sortedPaths.indexOf(continuationToken);
                sortedPaths = behindToken < 0
                    ? sortedPaths.stream().filter(path -> path.compareTo(continuationToken) < 0).toList()
                    : sortedPaths.subList(behindToken + 1, sortedPaths.size());
            }
        }

        // Convert to StoragePath list with limit
        List<StoragePath> batchFiles = sortedPaths.stream()
            .limit(maxResults + 1)  // +1 to detect truncation
            .map(StoragePath::of)
            .toList();

        // Check if truncated
        boolean truncated = batchFiles.size() > maxResults;
        List<StoragePath> resultFiles = truncated ? batchFiles.subList(0, maxResults) : batchFiles;
        String nextToken = truncated ? resultFiles.get(resultFiles.size() - 1).asString() : null;

        return new BatchFileListResult(resultFiles, nextToken, truncated);
    }

    /**
     * Reads every page of the listing primitive under a prefix.
     *
     * @param prefix The folder of the run, ending with a slash
     * @param startTick Minimum start tick (nullable - null means no lower bound)
     * @param endTick Maximum start tick (nullable - null means no upper bound)
     * @return All physical paths under the prefix that pass the tick filter, ascending
     * @throws IOException If storage access fails
     */
    private List<String> listAllRaw(String prefix, Long startTick, Long endTick) throws IOException {
        List<String> paths = new ArrayList<>();
        String continuationToken = null;

        while (true) {
            List<String> page = listRaw(prefix, false, continuationToken, LISTING_PAGE_SIZE, startTick, endTick);
            paths.addAll(page);
            if (page.size() < LISTING_PAGE_SIZE) {
                break;
            }
            continuationToken = page.get(page.size() - 1);
        }

        return paths;
    }

    @Override
    public java.util.Optional<StoragePath> findMetadataPath(String runId) throws IOException {
        requireRunId(runId);

        // A prefix that names a file finds it with any codec extension, compressed or not
        String metadataPrefix = runFolder(runId) + METADATA_FILE;
        List<String> files = listRaw(metadataPrefix, false, null, 1, null, null);

        // Return first matching file, if any
        if (files.isEmpty()) {
            return java.util.Optional.empty();
        }

        // listRaw returns physical paths with compression extensions
        return java.util.Optional.of(StoragePath.of(files.get(0)));
    }

    /**
     * {@inheritDoc}
     * <p>
     * Answered by a descent through the folder tree, which carries the tick order in its names:
     * a batch file sits in the folder its first tick maps to, and both the folder names and the
     * file names sort in tick order. The descent takes, on every level, the greatest folder whose
     * name does not exceed the target folder of the tick, and in the leaf the last file whose
     * first tick does not exceed the tick. When the target leaf holds no such file, the file is
     * the last one of the nearest preceding leaf that holds a file, which the descent walks back
     * to.
     * <p>
     * The answer is exact, not an approximation: the tree is sorted, so the file found this way
     * is the one with the greatest first tick at or below the tick, which is the file whose range
     * the tick lies in. The lookup costs one listing per folder level plus the files
     * of one leaf, and the same again for the walk back plus one listing per folder it steps over
     * — independent of how many batch files the run holds.
     * <p>
     * A tick beyond the ticks the configured folder levels cover has no folder to look in and
     * fails with an {@link IllegalStateException}, as does a level holding more folders than their
     * names can order.
     */
    @Override
    public java.util.Optional<StoragePath> findBatchFileContaining(String runId, long tick) throws IOException {
        requireRunId(runId);
        if (tick < 0) {
            throw new IllegalArgumentException("tick must be >= 0");
        }

        String basePrefix = runFolder(runId);
        java.util.Optional<String> candidate = descendToBatchFile(basePrefix, tick);
        if (candidate.isEmpty()) {
            requireFolderStructureReachesRun(runId, tick);
            return java.util.Optional.empty();
        }

        String path = candidate.get();
        log.debug("Batch file covering tick {}: {}", tick, path);
        return java.util.Optional.of(StoragePath.of(path));
    }

    /**
     * {@inheritDoc}
     * <p>
     * Answered by the same descent as {@link #findBatchFileContaining}, with the greatest tick as
     * its target: the last folder on every level and the last file of the leaf. Folders left
     * behind without a file - a folder is created before the file in it is written - are stepped
     * over, down to the nearest preceding leaf that holds one.
     */
    @Override
    public java.util.Optional<StoragePath> findLastBatchFile(String runId) throws IOException {
        requireRunId(runId);

        String basePrefix = runFolder(runId);
        java.util.Optional<String> candidate = descendToBatchFile(basePrefix, null);
        if (candidate.isEmpty()) {
            requireFolderStructureReachesRun(runId, null);
            return java.util.Optional.empty();
        }

        log.debug("Found last batch file: {}", candidate.get());
        return java.util.Optional.of(StoragePath.of(candidate.get()));
    }

    /**
     * Descends the folder tree to the batch file with the greatest first tick at or below the
     * given tick, or to the last batch file of the run when no tick is given.
     *
     * @param basePrefix The folder of the run to descend from, ending with a slash
     * @param tick The tick the file's first tick must not exceed, or null for the last file
     * @return The physical path of the file, empty if the tree holds none
     * @throws IOException If storage access fails
     */
    private java.util.Optional<String> descendToBatchFile(String basePrefix, Long tick) throws IOException {
        String[] targetFolders = (tick == null) ? null : calculateFolderPath(tick).split("/");

        List<String> parentPrefixes = new ArrayList<>();
        List<List<String>> levelFolders = new ArrayList<>();
        List<Integer> chosenIndexes = new ArrayList<>();

        String prefix = basePrefix;
        boolean onTarget = targetFolders != null;

        for (int level = 0; level < folderLevels.size(); level++) {
            List<String> folders = listFolderNames(prefix);
            parentPrefixes.add(prefix);
            levelFolders.add(folders);

            int index;
            if (onTarget) {
                index = lastFolderAtMost(folders, targetFolders[level]);
                if (index >= 0 && !folders.get(index).equals(targetFolders[level])) {
                    // Below the target folder, so every deeper level takes its last folder
                    onTarget = false;
                }
            } else {
                index = folders.size() - 1;
            }

            if (index < 0) {
                return stepBackToPrecedingLeaf(parentPrefixes, levelFolders, chosenIndexes, tick);
            }

            chosenIndexes.add(index);
            prefix = prefix + folders.get(index) + "/";
        }

        java.util.Optional<String> file = selectBatchFile(prefix, tick);
        if (file.isPresent()) {
            return file;
        }
        return stepBackToPrecedingLeaf(parentPrefixes, levelFolders, chosenIndexes, tick);
    }

    /**
     * Walks back to the nearest preceding leaf that holds a file, and returns that file.
     * <p>
     * The walk goes back one folder at a time on the deepest level that still has one before it,
     * and takes the last folder on every level below. A leaf without a file is stepped over: it
     * holds nothing, so the first leaf before it that does hold one carries the greatest first
     * tick below the leaf the descent ended in. The walk stops at that file, or when no leaf
     * precedes the current one.
     *
     * @param parentPrefixes The prefix each level was listed under
     * @param levelFolders The folders found on each level, in ascending order
     * @param chosenIndexes The folder the descent took on each level
     * @param tick The tick the file's first tick must not exceed, or null for the last file
     * @return The physical path of the file, empty if no preceding leaf holds one
     * @throws IOException If storage access fails
     */
    private java.util.Optional<String> stepBackToPrecedingLeaf(List<String> parentPrefixes,
                                                               List<List<String>> levelFolders,
                                                               List<Integer> chosenIndexes,
                                                               Long tick) throws IOException {
        for (int level = chosenIndexes.size() - 1; level >= 0; level--) {
            List<String> folders = levelFolders.get(level);
            for (int index = chosenIndexes.get(level) - 1; index >= 0; index--) {
                java.util.Optional<String> file = lastBatchFileInSubtree(
                    parentPrefixes.get(level) + folders.get(index) + "/", level + 1, tick);
                if (file.isPresent()) {
                    return file;
                }
            }
        }

        return java.util.Optional.empty();
    }

    /**
     * Returns the last matching batch file of a subtree, taking the last folder of every level and
     * stepping over folders that hold nothing.
     *
     * @param prefix The folder the subtree starts at, ending with a slash
     * @param level The folder level the prefix stands on; the leaf is reached at the level count
     * @param tick The tick the file's first tick must not exceed, or null for the last file
     * @return The physical path of the file, empty if the subtree holds none
     * @throws IOException If storage access fails
     */
    private java.util.Optional<String> lastBatchFileInSubtree(String prefix, int level, Long tick) throws IOException {
        if (level >= folderLevels.size()) {
            return selectBatchFile(prefix, tick);
        }

        List<String> folders = listFolderNames(prefix);
        for (int index = folders.size() - 1; index >= 0; index--) {
            java.util.Optional<String> file = lastBatchFileInSubtree(
                prefix + folders.get(index) + "/", level + 1, tick);
            if (file.isPresent()) {
                return file;
            }
        }

        return java.util.Optional.empty();
    }

    /**
     * Returns the last batch file of a folder whose first tick does not exceed the given tick, or
     * the last batch file of the folder when no tick is given.
     * <p>
     * Batch files that share a first tick are a crash during a write: the file with the smallest
     * last tick is the complete one and wins, as it does in every listing.
     *
     * @param folderPrefix The folder to read, ending with a slash
     * @param tick The tick the file's first tick must not exceed, or null for the last file
     * @return The physical path of the file, empty if the folder holds no matching file
     * @throws IOException If storage access fails
     */
    private java.util.Optional<String> selectBatchFile(String folderPrefix, Long tick) throws IOException {
        List<String> paths = listBatchFilePaths(folderPrefix);

        String selected = null;
        for (String path : paths) {
            long firstTick = parseBatchStartTick(path);
            if (tick != null && (firstTick < 0 || firstTick > tick)) {
                continue;
            }
            // Ascending order, so the last file that qualifies is the one with the greatest first tick
            selected = path;
        }

        if (selected == null) {
            return java.util.Optional.empty();
        }

        long selectedFirstTick = parseBatchStartTick(selected);
        if (selectedFirstTick >= 0) {
            long bestLastTick = parseBatchEndTick(selected);
            for (String path : paths) {
                if (parseBatchStartTick(path) != selectedFirstTick) {
                    continue;
                }
                long lastTick = parseBatchEndTick(path);
                if (lastTick < bestLastTick) {
                    log.warn("Duplicate batch files for firstTick {}: keeping {} (lastTick={}) over {} (lastTick={})",
                            selectedFirstTick, path, lastTick, selected, bestLastTick);
                    selected = path;
                    bestLastTick = lastTick;
                }
            }
        }

        return java.util.Optional.of(selected);
    }

    /**
     * Lists the names of the folders directly under a prefix, in ascending order.
     * <p>
     * A {@code superseded} folder is not part of the tick order and is left out. A level holds at
     * most {@link #FOLDERS_PER_LEVEL} folders, {@code 000} to {@code 999}, and the listing runs
     * page by page until one folder beyond that limit has been seen or the level ends - so a
     * level that is within the limit is read out completely, and one that is not is recognised as
     * such however many {@code superseded} folders lie among its entries.
     *
     * @param prefix The folder to list, ending with a slash
     * @return The folder names without their path, ascending
     * @throws IllegalStateException If the level holds more folders than their names can order
     * @throws IOException If storage access fails
     */
    private List<String> listFolderNames(String prefix) throws IOException {
        List<String> names = new ArrayList<>();
        String continuationToken = null;

        while (names.size() <= FOLDERS_PER_LEVEL) {
            List<String> page = listRaw(prefix, true, continuationToken, LISTING_PAGE_SIZE, null, null);
            for (String entry : page) {
                String path = entry.endsWith("/") ? entry.substring(0, entry.length() - 1) : entry;
                String name = path.substring(path.lastIndexOf('/') + 1);
                if (!"superseded".equals(name)) {
                    names.add(name);
                }
            }
            if (page.size() < LISTING_PAGE_SIZE) {
                break;
            }
            continuationToken = page.get(page.size() - 1);
        }

        if (names.size() > FOLDERS_PER_LEVEL) {
            throw new IllegalStateException(String.format(
                "Folder '%s' holds more than %d folders, and a level carries at most that many: "
                    + "folder names hold %d digits and a wider name would break their tick order",
                prefix, FOLDERS_PER_LEVEL, FOLDER_NAME_DIGITS));
        }

        Collections.sort(names);
        return names;
    }

    /**
     * Lists the physical paths of the batch files under a prefix, in ascending order.
     *
     * @param prefix The folder to list, ending with a slash
     * @return The batch file paths, ascending
     * @throws IOException If storage access fails
     */
    private List<String> listBatchFilePaths(String prefix) throws IOException {
        List<String> paths = new ArrayList<>();
        String continuationToken = null;

        while (true) {
            List<String> page = listRaw(prefix, false, continuationToken, LISTING_PAGE_SIZE, null, null);
            for (String path : page) {
                String filename = path.substring(path.lastIndexOf('/') + 1);
                if (filename.startsWith("batch_") && filename.contains(".pb")) {
                    paths.add(path);
                }
            }
            if (page.size() < LISTING_PAGE_SIZE) {
                break;
            }
            continuationToken = page.get(page.size() - 1);
        }

        Collections.sort(paths);
        return paths;
    }

    /**
     * Returns the index of the last folder whose name does not exceed the target name, or -1 if
     * every folder lies behind it.
     *
     * @param folders Folder names in ascending order
     * @param targetFolder The name the result must not exceed
     * @return The index in {@code folders}, or -1
     */
    private static int lastFolderAtMost(List<String> folders, String targetFolder) {
        for (int i = folders.size() - 1; i >= 0; i--) {
            if (folders.get(i).compareTo(targetFolder) <= 0) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Rejects a run whose batch files lie outside the folder structure this resource is
     * configured with.
     * <p>
     * The folder levels come from the configuration of the reading resource, not from the run, so
     * a run written under different levels is unreachable for the descent. Batch files of the run
     * that the descent does not reach are exactly that case, and reporting the run as empty
     * would hide it. A tick before the run's first batch file is not that case: a run that was
     * forked from another begins where its window begins, and nothing precedes it.
     *
     * @param runId The run that was searched
     * @param tick The tick that was searched for, or null if the search was for the last file
     * @throws IllegalStateException If the run holds batch files the descent does not reach
     * @throws IOException If storage access fails
     */
    private void requireFolderStructureReachesRun(String runId, Long tick) throws IOException {
        List<StoragePath> first = listBatchFilesInternal(runFolder(runId), null, 1, null, null,
            IBatchStorageRead.SortOrder.ASCENDING).getFilenames();
        if (first.isEmpty()) {
            return;
        }
        if (tick != null && tick < parseBatchStartTick(first.get(0).asString())) {
            return;
        }

        throw new IllegalStateException(String.format(
            "Run '%s' holds batch files outside the configured folder levels %s "
                + "(searched for %s); the run was written with a different folder structure",
            runId, folderLevels, tick == null ? "its last batch file" : "tick " + tick));
    }

    /**
     * Returns the folder of a run, ending with a slash.
     *
     * @param runId The run id, already checked by {@link #requireRunId}
     * @return The folder of the run under {@code runs}
     */
    private static String runFolder(String runId) {
        return RUNS_FOLDER + "/" + runId + "/";
    }

    /**
     * Rejects anything but a run id: a value that is null, empty or holds a slash would name no
     * folder of a run, or the folder of another, so a call with it fails instead of finding nothing.
     *
     * @param runId The value to check
     * @throws IllegalArgumentException If the value is null, empty or holds a slash
     */
    private static void requireRunId(String runId) {
        if (runId == null || runId.isEmpty() || runId.indexOf('/') >= 0) {
            throw new IllegalArgumentException(
                "Not a run id: '" + runId + "'; a run id is not empty and holds no '/'");
        }
    }

    // ===== Names of runs and the identifier of the storage =====

    /**
     * {@inheritDoc}
     * <p>
     * Reads the entry of the name; an entry without content is no entry.
     */
    @Override
    public Optional<String> findRunId(String name) throws IOException {
        RunIds.requireValidName(name);
        return readEntry(nameEntry(name));
    }

    /**
     * {@inheritDoc}
     * <p>
     * Writes the entry of the name unless it exists, then reads it and returns what stands there.
     * Where the entry is gone or without content at that read, it is entered again, at least once
     * and until {@code nameEntryTimeoutMs} has passed since the first such read, with a pause before
     * each new attempt.
     * <p>
     * Three events are reported with one warning and a recorded error, each once per call and only
     * when the call returns a run id; a call that fails reports none of them:
     * <ul>
     *   <li>another start entered the name at the same moment: it completed the entry while this
     *       call waited, or its run id stands in the entry this call wrote</li>
     *   <li>the entry this call wrote is gone or without content when it is read back</li>
     *   <li>an entry another caller wrote is gone or without content when it is read back</li>
     * </ul>
     * An entry that was complete when this call first looked at it and still is when it is read back
     * is not reported.
     *
     * @throws InterruptedIOException if the thread is interrupted during a pause; the interrupt flag
     *                     is set again
     * @throws IOException if storage access fails, if the storage is not at its location or cannot
     *                     be opened, or if the entry is still gone or without content
     *                     when the time is over; the message then names the storage and the name
     */
    @Override
    public String enterRunId(String name, String runId) throws IOException {
        RunIds.requireValidName(name);
        if (runId == null) {
            throw new IllegalArgumentException("Not a run id: 'null'");
        }
        Optional<String> nameOfRun = RunIds.nameOf(runId);
        if (nameOfRun.isEmpty()) {
            throw new IllegalArgumentException("Not a run id: '" + runId + "'");
        }
        if (!nameOfRun.get().equals(name)) {
            throw new IllegalArgumentException(
                "Run id '" + runId + "' states the name '" + nameOfRun.get() + "', not '" + name + "'");
        }

        String key = nameEntry(name);
        byte[] content = runId.getBytes(StandardCharsets.UTF_8);
        openForWrite();
        boolean ownEntryMissing = false;
        boolean existingEntryMissing = false;
        long missingSince = 0;
        while (true) {
            PutOutcome outcome = putRawIfAbsent(key, content);
            Optional<String> entered = readEntry(key);
            if (entered.isPresent()) {
                if (ownEntryMissing) {
                    reportOwnEntryMissing(name);
                }
                if (existingEntryMissing) {
                    reportExistingEntryMissing(name);
                }
                if (outcome == PutOutcome.APPEARED || outcome == PutOutcome.WROTE && !entered.get().equals(runId)) {
                    reportEnteredTwice(name, entered.get());
                }
                return entered.get();
            }
            log.debug("Storage '{}': the entry of name '{}' was gone or without content when read back",
                getResourceName(), name);
            long now = System.nanoTime();
            if (!ownEntryMissing && !existingEntryMissing) {
                missingSince = now;
            } else if (now - missingSince >= nameEntryTimeoutMs * 1_000_000L) {
                throw new IOException("Storage '" + getResourceName() + "' could not enter the run id of name '" + name
                    + "': its entry was gone or without content each time it was read back");
            }
            if (outcome == PutOutcome.WROTE) {
                ownEntryMissing = true;
            } else {
                existingEntryMissing = true;
            }
            waitForEntry(key);
        }
    }

    /**
     * Reports that another start entered the same name while the caller entered it. An entry that
     * was complete when the caller first looked at it is not such a case: a run that is continued
     * looks exactly like that.
     *
     * @param name  The name
     * @param runId The run id read back, with which both starts continue
     */
    private void reportEnteredTwice(String name, String runId) {
        log.warn("Another process is starting run '{}' in storage '{}' at the same time; continuing with run '{}'",
            name, getResourceName(), runId);
        recordError("NAME_ENTERED_TWICE", "Another process is starting the same run at the same time",
            "Storage: " + getResourceName() + ", name: " + name + ", continuing with run: " + runId);
    }

    /**
     * Reports that the entry the caller wrote for a name was gone or without content when it was
     * read back, and that the name has an entry again.
     *
     * @param name The name
     */
    private void reportOwnEntryMissing(String name) {
        log.warn("Name entry of run '{}' was temporarily missing in storage '{}'", name, getResourceName());
        recordError("NAME_ENTRY_DISAPPEARED", "The name entry of a run was temporarily missing",
            "Storage: " + getResourceName() + ", name: " + name);
    }

    /**
     * Reports that an entry of a name the caller did not write was gone or without content when it
     * was read back, and that the name has an entry again.
     *
     * @param name The name
     */
    private void reportExistingEntryMissing(String name) {
        log.warn("Name entry of run '{}' was temporarily missing in storage '{}'; the name may now refer to a new run",
            name, getResourceName());
        recordError("EXISTING_NAME_ENTRY_DISAPPEARED", "The name entry of a run was temporarily missing",
            "Storage: " + getResourceName() + ", name: " + name + ", the name may now refer to a new run");
    }

    /**
     * Waits before an entry that is gone or without content is looked at or entered again: a
     * twentieth of {@code nameEntryTimeoutMs}, at least a millisecond.
     *
     * @param key The key of the entry
     * @throws InterruptedIOException If the thread is interrupted while it waits; the interrupt flag
     *                                is set again
     */
    protected final void waitForEntry(String key) throws InterruptedIOException {
        try {
            Thread.sleep(Math.max(1, nameEntryTimeoutMs / 20));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.debug("Storage '{}' interrupted while waiting for the entry '{}'", getResourceName(), key);
            throw new InterruptedIOException(
                "Storage '" + getResourceName() + "' was interrupted while waiting for the entry '" + key + "'");
        }
    }

    /**
     * {@inheritDoc}
     * <p>
     * Reads the entry {@code storage-id}.
     */
    @Override
    public String identifier() throws IOException {
        return readEntry(STORAGE_ID_KEY).orElseThrow(() -> new IllegalStateException("Storage '"
            + getResourceName() + "' has no identifier"));
    }

    /**
     * Makes the storage ready for a binding for writing: opens it where nothing has opened it yet,
     * and otherwise makes sure that it is still there and can be written, without creating anything.
     *
     * @throws IllegalArgumentException if the storage cannot be opened, is no longer at its location
     *                                  or cannot be written
     */
    private void prepareBindingForWriting() {
        if (openUnlessOpen()) {
            return;
        }
        if (readIdentifier().isEmpty()) {
            throw new IllegalArgumentException(notFoundMessage());
        }
        requireWritable();
    }

    /**
     * Opens the storage before a write where no binding has opened it yet.
     *
     * @throws IOException if the storage cannot be opened; it carries the message of the failure a
     *                     binding has, and that failure as its cause
     */
    private void openForWrite() throws IOException {
        if (open) {
            return;
        }
        try {
            openUnlessOpen();
        } catch (IllegalArgumentException e) {
            throw new IOException(e.getMessage(), e);
        }
    }

    /**
     * Opens the storage for writing unless it is open: creates it where it is missing, or, where it
     * may not be created, makes sure that it is there, and then creates its folders. Of several
     * callers at the same moment one opens it, and the others wait for that. An opening that fails
     * does not count: the next caller opens the storage.
     *
     * @return whether this call opened the storage
     * @throws IllegalArgumentException if the storage cannot be written, cannot take its identifier
     *                                  or its folders, or is missing and may not be created
     */
    private boolean openUnlessOpen() {
        synchronized (openLock) {
            if (open) {
                return false;
            }
            if (createIfMissing) {
                createLocation();
                requireWritable();
                enterIdentifier();
            } else {
                if (readIdentifier().isEmpty()) {
                    throw new IllegalArgumentException(notFoundMessage()
                        + "; not created because create-if-missing is false");
                }
                requireWritable();
            }
            createTopFolder(RUNS_FOLDER);
            createTopFolder(NAMES_FOLDER);
            open = true;
            return true;
        }
    }

    /**
     * Reads the identifier of the storage for a binding.
     *
     * @return the identifier; empty where the location holds none
     * @throws IllegalArgumentException if it cannot be read
     */
    private Optional<String> readIdentifier() {
        try {
            return readEntry(STORAGE_ID_KEY);
        } catch (IOException e) {
            throw new IllegalArgumentException(
                "Storage '" + getResourceName() + "' cannot read its identifier: " + e.getMessage());
        }
    }

    /**
     * States that the storage is not at its location any more, as when the drive that holds it is
     * gone.
     *
     * @return the message of the failure
     */
    protected final String notFoundMessage() {
        return "Storage '" + getResourceName() + "' not found at " + getLocation();
    }

    /**
     * Enters the identifier of the storage unless it has one: a random UUID, entered with
     * {@link #putRawIfAbsent} and read back.
     *
     * @throws IllegalArgumentException if the identifier cannot be entered or read back, as for a
     *                                  storage that cannot be written
     */
    private void enterIdentifier() {
        try {
            putRawIfAbsent(STORAGE_ID_KEY, UUID.randomUUID().toString().getBytes(StandardCharsets.UTF_8));
            if (readEntry(STORAGE_ID_KEY).isEmpty()) {
                throw new IllegalArgumentException(
                    "Storage '" + getResourceName() + "' cannot enter its identifier: its entry is gone or without content");
            }
        } catch (IOException e) {
            throw new IllegalArgumentException(
                "Storage '" + getResourceName() + "' cannot enter its identifier: " + e.getMessage());
        }
    }

    /**
     * Reads an entry.
     *
     * @param key The key of the entry
     * @return Its content as text; empty where the key does not exist or holds no content
     * @throws IOException If storage access fails
     */
    private Optional<String> readEntry(String key) throws IOException {
        byte[] content;
        try {
            content = getRaw(key);
        } catch (NoSuchFileException e) {
            return Optional.empty();
        }
        return content.length == 0 ? Optional.empty() : Optional.of(new String(content, StandardCharsets.UTF_8));
    }

    /**
     * Returns the key of the entry of a name.
     *
     * @param name The name, already checked by {@link RunIds#requireValidName}
     * @return The key in the folder {@code names}
     */
    private static String nameEntry(String name) {
        return NAMES_FOLDER + "/" + NAME_ENTRY_PREFIX + name;
    }

    // ===== IResource implementation =====


    /**
     * Returns the current operational state for the specified usage type.
     * <p>
     * All batch storage implementations return ACTIVE for the usage types "storage-read",
     * "storage-write" and "storage-run", as batch storage is stateless and always available.
     * <p>
     * This method is final to ensure consistent behavior across all storage implementations.
     *
     * @param usageType The usage type (must be "storage-read", "storage-write" or "storage-run")
     * @return UsageState.ACTIVE for valid usage types
     * @throws IllegalArgumentException if usageType is null or not recognized
     */
    @Override
    public final UsageState getUsageState(String usageType) {
        if (usageType == null) {
            throw new IllegalArgumentException("Storage requires non-null usageType");
        }

        return switch (usageType) {
            case "storage-read", "storage-write", "storage-run" -> UsageState.ACTIVE;
            default -> throw new IllegalArgumentException("Unknown usageType: " + usageType);
        };
    }

    /**
     * Adds storage-specific metrics to the provided map.
     * <p>
     * This override adds counters and performance metrics tracked by all storage resources.
     * Subclasses should call {@code super.addCustomMetrics(metrics)} to include these.
     * <p>
     * Added metrics:
     * <ul>
     *   <li>write_operations - cumulative write count</li>
     *   <li>read_operations - cumulative read count</li>
     *   <li>bytes_written - cumulative bytes written</li>
     *   <li>bytes_read - cumulative bytes read</li>
     *   <li>write_errors - cumulative write errors</li>
     *   <li>read_errors - cumulative read errors</li>
     *   <li>writes_per_sec - sliding window write rate (O(1))</li>
     *   <li>reads_per_sec - sliding window read rate (O(1))</li>
     *   <li>write_bytes_per_sec - sliding window write throughput (O(1))</li>
     *   <li>read_bytes_per_sec - sliding window read throughput (O(1))</li>
     *   <li>write_latency_ms - sliding window average write latency (O(1))</li>
     *   <li>read_latency_ms - sliding window average read latency (O(1))</li>
     *   <li>last_read_batch_size_mb - most recent batch read size in MB (O(1))</li>
     *   <li>max_read_batch_size_mb - maximum observed batch read size in MB (O(1))</li>
     * </ul>
     *
     * @param metrics Mutable map to add metrics to (already contains base error_count from AbstractResource)
     */
    @Override
    protected void addCustomMetrics(Map<String, Number> metrics) {
        super.addCustomMetrics(metrics);  // Include parent metrics

        // Cumulative metrics
        metrics.put("write_operations", writeOperations.get());
        metrics.put("read_operations", readOperations.get());
        metrics.put("bytes_written", bytesWritten.get());
        metrics.put("bytes_read", bytesRead.get());
        metrics.put("write_errors", writeErrors.get());
        metrics.put("read_errors", readErrors.get());

        // Performance metrics (sliding window using unified utils - O(1))
        metrics.put("writes_per_sec", writeOpsCounter.getRate());
        metrics.put("reads_per_sec", readOpsCounter.getRate());
        metrics.put("write_bytes_per_sec", writeBytesCounter.getRate());
        metrics.put("read_bytes_per_sec", readBytesCounter.getRate());
        metrics.put("write_latency_ms", writeLatencyTracker.getAverage() / 1_000_000.0);
        metrics.put("read_latency_ms", readLatencyTracker.getAverage() / 1_000_000.0);

        // Batch size tracking metrics (O(1) operations, helps diagnose memory issues)
        metrics.put("last_read_batch_size_mb", lastReadBatchSizeMB.get());
        metrics.put("max_read_batch_size_mb", maxReadBatchSizeMB.get());
    }

    /**
     * Clears operational errors and resets error counters.
     * <p>
     * Extends AbstractResource's clearErrors() to also reset storage-specific error counters.
     */
    @Override
    public void clearErrors() {
        super.clearErrors();  // Clear errors collection in AbstractResource
        writeErrors.set(0);
        readErrors.set(0);
    }

    // ===== IContextualResource implementation =====

    /**
     * Returns a contextual wrapper for this storage resource based on usage type.
     * <p>
     * All batch storage implementations support the same usage types and use the same
     * monitoring wrappers, as the wrappers operate on the standard {@link IBatchStorageRead}
     * and {@link IBatchStorageWrite} interfaces.
     * <p>
     * Supported usage types:
     * <ul>
     *   <li>storage-write - Returns a {@link MonitoredBatchStorageWriter} that tracks write metrics</li>
     *   <li>storage-read - Returns a {@link MonitoredBatchStorageReader} that tracks read metrics</li>
     *   <li>storage-run - Returns a {@link MonitoredBatchStorageRun} that tracks read metrics and
     *       enters the run id of a name</li>
     * </ul>
     * <p>
     * The first binding for writing, {@code storage-write} or {@code storage-run}, opens the storage,
     * as the class describes. A further one creates nothing: it makes sure that the storage is still
     * at its location, which its identifier shows, and can be written. The window of the binding's
     * metrics is resolved before.
     *
     * @param context The resource context containing usage type and service information
     * @return The wrapped resource with monitoring capabilities
     * @throws IllegalArgumentException if usageType is null or not supported, if the binding's
     *                                  URI parameter {@code metricsWindowSeconds} is no positive
     *                                  whole number, or if a binding for writing finds a storage
     *                                  that cannot be written or cannot take its identifier or its
     *                                  folders, no storage where none may be created, or a storage
     *                                  that was opened and is no longer at its location
     */
    @Override
    public final IWrappedResource getWrappedResource(ResourceContext context) {
        if (context.usageType() == null) {
            throw new IllegalArgumentException(String.format(
                "Storage resource '%s' requires a usageType in the binding URI. " +
                "Expected format: 'usageType:%s' where usageType is one of: " +
                "storage-write, storage-read, storage-run",
                getResourceName(), getResourceName()
            ));
        }

        return switch (context.usageType()) {
            case "storage-write" -> {
                int windowSeconds = bindingWindowSeconds(context);
                prepareBindingForWriting();
                yield new MonitoredBatchStorageWriter(this, context, windowSeconds);
            }
            case "storage-read" -> new MonitoredBatchStorageReader(this, context, bindingWindowSeconds(context));
            case "storage-run" -> {
                int windowSeconds = bindingWindowSeconds(context);
                prepareBindingForWriting();
                yield new MonitoredBatchStorageRun(this, context, windowSeconds);
            }
            default -> throw new IllegalArgumentException(String.format(
                "Unsupported usage type '%s' for storage resource '%s'. " +
                "Supported types: storage-write, storage-read, storage-run",
                context.usageType(), getResourceName()
            ));
        };
    }

    /**
     * The window over which a binding averages its metrics: the binding's URI parameter
     * {@code metricsWindowSeconds}, or the window of this storage where the binding names none.
     *
     * @param context the binding
     * @return the window in seconds
     * @throws IllegalArgumentException if the binding's parameter is no positive whole number
     */
    private int bindingWindowSeconds(ResourceContext context) {
        return context.positiveIntParameter("metricsWindowSeconds").orElse(metricsWindowSeconds);
    }

    /**
     * Creates the location of the storage where it is missing. Called when the storage is opened
     * for writing and may be created; a storage that is only read, or that is open already, never
     * creates it. The default does nothing.
     *
     * @throws IllegalArgumentException if the location cannot be created
     */
    protected void createLocation() {
        // nothing to create by default
    }

    /**
     * Makes sure that the location of the storage can be written, and changes nothing. Called for
     * every binding for writing. The default does nothing.
     *
     * @throws IllegalArgumentException if the location cannot be written
     */
    protected void requireWritable() {
        // nothing to check by default
    }

    /**
     * Creates a folder directly at the root of the storage where it is missing. Called when the
     * storage is opened for writing, for every folder its keys begin with, and never at a write. An
     * implementation without folders does nothing, as the default does.
     *
     * @param folder the name of the folder, without a slash
     * @throws IllegalArgumentException if the folder cannot be created
     */
    protected void createTopFolder(String folder) {
        // nothing to create by default
    }

    // ===== Abstract I/O primitives (subclasses implement) =====

    // ===== Resolution & High-Level Operations (non-abstract) =====

    /**
     * Converts logical key to physical path for writing.
     * Adds compression extension based on configured codec.
     */
    private String toPhysicalPath(String logicalKey) {
        return logicalKey + codec.getFileExtension();
    }

    // ===== Abstract I/O primitives (subclasses implement) =====

    /**
     * Writes raw bytes to physical path.
     * <p>
     * Implementation must:
     * <ul>
     *   <li>Create the folders of the path that are missing, except the first, which exists since the
     *       storage was opened; where that one is missing, create nothing and fail with
     *       {@link #notFoundMessage()}</li>
     *   <li>Ensure atomic writes (temp-then-move pattern or backend-native atomics)</li>
     *   <li>Only perform I/O - metrics are tracked by caller (put() method)</li>
     * </ul>
     *
     * @param physicalPath physical path including compression extension
     * @param data raw bytes (already compressed by caller)
     * @throws IOException if write fails
     */
    protected abstract void putRaw(String physicalPath, byte[] data) throws IOException;

    /**
     * Writes chunks to a temporary file in the given folder.
     * <p>
     * Implementations must:
     * <ul>
     *   <li>Create the folder and those above it where they are missing, except the first, which
     *       exists since the storage was opened; where that one is missing, create nothing and fail
     *       with {@link #notFoundMessage()}</li>
     *   <li>Write each chunk using {@code chunk.writeDelimitedTo(compressedStream)}</li>
     *   <li>Clean up the temp file on failure</li>
     * </ul>
     *
     * @param folderPath relative folder path within the storage root
     * @param chunks     iterable of chunks to write
     * @param codec      compression codec to wrap the output stream
     * @return result containing the temp file handle and bytes written
     * @throws IOException if the write fails
     */
    protected abstract TempWriteResult writeChunksToTempFile(
        String folderPath, Iterable<TickDataChunk> chunks, ICompressionCodec codec) throws IOException;

    /**
     * Atomically moves a temp file to its final path.
     * <p>
     * Implementations must ensure the move is atomic (e.g., {@code Files.move(ATOMIC_MOVE)})
     * so that concurrent readers never see partial data. The folder of the final path exists: it is
     * the one the temp file lies in. No folder is created; where the first folder of the path is
     * missing, the move fails with {@link #notFoundMessage()}.
     *
     * @param tempHandle        backend-specific handle to the temp file
     * @param finalPhysicalPath relative physical path within the storage root
     * @throws IOException if the move fails
     */
    protected abstract void finalizeStreamingWrite(String tempHandle, String finalPhysicalPath) throws IOException;

    /**
     * Opens a streaming read handle for the raw (still compressed) bytes at the given path.
     * <p>
     * This is the read-side counterpart to the streaming write methods
     * ({@link #writeChunksToTempFile}, {@link #finalizeStreamingWrite}).
     * <p>
     * Implementation must:
     * <ul>
     *   <li>Throw {@link java.nio.file.NoSuchFileException} if no file exists at the path</li>
     *   <li>Return a buffered InputStream (callers should not need to wrap)</li>
     *   <li>Only perform I/O - metrics are tracked by caller</li>
     * </ul>
     *
     * @param physicalPath physical path including compression extension
     * @return InputStream of raw compressed bytes (caller closes)
     * @throws java.nio.file.NoSuchFileException if no file exists at the path
     * @throws IOException if the read fails for another reason
     */
    protected abstract InputStream openRawStream(String physicalPath) throws IOException;

    /**
     * Reads all raw bytes from the given physical path into memory.
     * <p>
     * Delegates to {@link #openRawStream(String)} and reads the full content.
     * Used by methods that need the complete byte array (e.g., {@link #readMessage}).
     * For streaming chunk processing, prefer
     * {@link #openRawStream(String)} directly.
     *
     * @param physicalPath physical path including compression extension
     * @return raw bytes (still compressed, caller handles decompression)
     * @throws java.nio.file.NoSuchFileException if no file exists at the path
     * @throws IOException if the read fails for another reason
     */
    protected byte[] getRaw(String physicalPath) throws IOException {
        try (InputStream stream = openRawStream(physicalPath)) {
            return stream.readAllBytes();
        }
    }

    /**
     * Lists physical paths or directory prefixes matching a prefix, with optional tick filtering.
     * <p>
     * This method works for three use cases:
     * <ul>
     *   <li>Finding file variants: listRaw("runs/runId/metadata.pb", false, null, 1, null, null)</li>
     *   <li>Listing batches: listRaw("runs/runId/", false, token, 1000, null, null)</li>
     *   <li>Listing batches from tick: listRaw("runs/runId/", false, token, 1000, 5000L, null)</li>
     *   <li>Listing batches in range: listRaw("runs/runId/", false, token, 1000, 1000L, 5000L)</li>
     *   <li>Listing run IDs: listRaw("runs/", true, null, 1000, null, null)</li>
     * </ul>
     * <p>
     * Performance: O(1) for directories or single file, O(n) for recursive file listing.
     * <p>
     * Implementation must:
     * <ul>
     *   <li>If listDirectories=false and the prefix is empty or ends with "/": Return the files
     *       under the prefix at every depth</li>
     *   <li>If listDirectories=false and the prefix names a file: Return the files directly in that
     *       file's folder whose name is the prefix's last segment or begins with it followed by
     *       ".", reading only that folder</li>
     *   <li>If listDirectories=true: Return the immediate subdirectory prefixes only</li>
     *   <li>Return physical paths with compression extensions (files) or directory prefixes ending with "/"</li>
     *   <li>Filter out .tmp files to avoid race conditions</li>
     *   <li>Apply tick filtering if startTick/endTick are non-null (only relevant for batch files)</li>
     *   <li>Support pagination via continuationToken</li>
     *   <li>Enforce maxResults limit (prevent runaway queries)</li>
     *   <li>Return results in lexicographic order</li>
     * </ul>
     *
     * @param prefix prefix to match (e.g., "runs/runId/metadata.pb", "runs/runId/", or "runs/")
     * @param listDirectories if true, return directory prefixes; if false, return files
     * @param continuationToken pagination token from previous call, or null
     * @param maxResults hard limit on results
     * @param startTick minimum batch start tick (nullable, ignored if listDirectories=true or null)
     * @param endTick maximum batch start tick (nullable, ignored if listDirectories=true or null)
     * @return physical paths (files) or directory prefixes, max maxResults items
     * @throws IOException if storage access fails
     */
    protected abstract List<String> listRaw(String prefix, boolean listDirectories, String continuationToken, 
                                             int maxResults, Long startTick, Long endTick) throws IOException;

    /**
     * Writes bytes under a key unless the key exists.
     * <p>
     * <strong>Contract:</strong> when the method returns, the key holds a complete content, the
     * caller's or another's: a reader of the key never takes a content that is still being written
     * for one that is complete. Where the key exists without content, the implementation decides
     * when the entry counts as abandoned and replaces it. The bytes are written as they are, without
     * codec and without extension.
     * <p>
     * The answer tells a content that was there when this call first looked at the key from one that
     * came there while the call was under way, see {@link PutOutcome}. An implementation whose step
     * is indivisible never answers with {@link PutOutcome#APPEARED}.
     * <p>
     * The key lies at the root of the storage or directly in a folder there, which exists since the
     * storage was opened. No folder is created; where that one is missing, the write fails with
     * {@link #notFoundMessage()}.
     * <p>
     * <strong>Thread Safety:</strong> Of all callers that write the same key at the same moment, in
     * this process or another, one writes.
     *
     * @param key  the key, relative to the root of the storage
     * @param data the bytes to write
     * @return whether this call wrote the bytes, and if not, when the key came to hold its content
     * @throws IOException if the storage cannot be read or written
     */
    protected abstract PutOutcome putRawIfAbsent(String key, byte[] data) throws IOException;

    /**
     * Removes one key. A key that does not exist is no error.
     *
     * @param key the key, relative to the root of the storage
     * @throws IOException if the key exists and cannot be removed
     */
    protected abstract void deleteRaw(String key) throws IOException;

    /**
     * Removes everything under a folder, the folder included. A folder that does not exist is no
     * error; one whose name is spelled otherwise, if only in case, is another folder and stays.
     *
     * @param prefix the folder, relative to the root of the storage, ending with {@code /}
     * @throws IOException if something under the folder cannot be removed
     */
    protected abstract void deleteRawFolder(String prefix) throws IOException;

    /**
     * {@inheritDoc}
     * <p>
     * A run is a folder in {@code runs}; nothing else in the storage is taken for one.
     */
    @Override
    public List<String> listRunIds(Instant afterTimestamp) throws IOException {
        // The runs that started after the timestamp; a directory that is no run id states no start
        return listRunFolders().stream()
            .filter(runId -> {
                Optional<Instant> start = RunIds.startTime(runId);
                if (start.isEmpty()) {
                    log.trace("Ignoring non-runId directory: {}", runId);
                    return false;
                }
                return start.get().isAfter(afterTimestamp);
            })
            .sorted()
            .toList();
    }

    // ===== IRunCleanup implementation =====

    /**
     * {@inheritDoc}
     * <p>
     * A run is a folder in {@code runs}, or a run id that stands in the entry of a name and has no
     * folder; each is listed once.
     */
    @Override
    public List<String> listRunIds() throws IOException {
        Set<String> runIds = new LinkedHashSet<>(listRunFolders());
        for (String key : listAllRaw(NAMES_FOLDER + "/", null, null)) {
            if (key.substring(key.lastIndexOf('/') + 1).startsWith(NAME_ENTRY_PREFIX)) {
                readEntry(key).ifPresent(runIds::add);
            }
        }
        return new ArrayList<>(runIds);
    }

    /**
     * Lists the names of the folders in {@code runs}, read page by page to the end.
     *
     * @return The names of all folders of runs, in the order of the listing
     * @throws IOException If storage access fails
     */
    private List<String> listRunFolders() throws IOException {
        List<String> names = new ArrayList<>();
        String continuationToken = null;
        while (true) {
            List<String> page = listRaw(RUNS_FOLDER + "/", true, continuationToken, LISTING_PAGE_SIZE, null, null);
            for (String entry : page) {
                String path = entry.endsWith("/") ? entry.substring(0, entry.length() - 1) : entry;
                names.add(path.substring(path.lastIndexOf('/') + 1));
            }
            if (page.size() < LISTING_PAGE_SIZE) {
                return names;
            }
            continuationToken = page.get(page.size() - 1);
        }
    }

    /**
     * {@inheritDoc}
     * <p>
     * First the entry of the run's name, and only where that entry holds exactly this run id, so
     * that the entry of another run of the same name stays; then the folder of the run.
     *
     * @throws IllegalArgumentException if the run id is null, empty or holds a {@code /}
     */
    @Override
    public void deleteRun(String runId) throws IOException {
        requireRunId(runId);
        Optional<String> name = RunIds.nameOf(runId);
        if (name.isPresent()) {
            String key = nameEntry(name.get());
            if (readEntry(key).filter(runId::equals).isPresent()) {
                deleteRaw(key);
            }
        }
        deleteRawFolder(runFolder(runId));
        log.debug("Storage '{}' removed run '{}'", getResourceName(), runId);
    }

    // ===== Performance tracking helpers =====

    /**
     * Records a write operation for performance tracking.
     * This is an O(1) operation using unified monitoring utils.
     * Updates the cumulative write counters and the sliding-window metrics.
     *
     * @param bytes Number of bytes written
     * @param latencyNanos Write latency in nanoseconds
     */
    private void recordWrite(long bytes, long latencyNanos) {
        // Cumulative counters
        writeOperations.incrementAndGet();
        bytesWritten.addAndGet(bytes);
        
        // Sliding-window metrics
        writeOpsCounter.recordCount();
        writeBytesCounter.recordSum(bytes);
        writeLatencyTracker.record(latencyNanos);
    }

    /**
     * Records a read operation for performance tracking.
     * This is an O(1) operation using unified monitoring utils.
     * Updates the cumulative read counters and the sliding-window metrics.
     *
     * @param bytes Number of bytes read
     * @param latencyNanos Read latency in nanoseconds
     */
    private void recordRead(long bytes, long latencyNanos) {
        // Cumulative counters
        readOperations.incrementAndGet();
        bytesRead.addAndGet(bytes);
        
        // Sliding-window metrics
        readOpsCounter.recordCount();
        readBytesCounter.recordSum(bytes);
        readLatencyTracker.record(latencyNanos);
    }

    // ===== Helper classes =====

    /**
     * An input stream wrapper that counts compressed bytes read.
     * <p>
     * Used for metrics tracking during streaming reads without requiring
     * the compressed data to be buffered in memory.
     */
    private static class CountingInputStream extends FilterInputStream {
        private long bytesRead;

        CountingInputStream(InputStream in) {
            super(in);
        }

        @Override
        public int read() throws IOException {
            int b = super.read();
            if (b != -1) bytesRead++;
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = super.read(b, off, len);
            if (n > 0) bytesRead += n;
            return n;
        }

        @Override
        public long skip(long n) throws IOException {
            long skipped = super.skip(n);
            if (skipped > 0) bytesRead += skipped;
            return skipped;
        }

        long getBytesRead() {
            return bytesRead;
        }
    }

    /**
     * An output stream wrapper that counts bytes written.
     * <p>
     * Used for metrics tracking during streaming writes without requiring
     * the compressed data to be buffered in memory. Subclasses should use
     * this in their {@link #writeChunksToTempFile(String, Iterable, ICompressionCodec)}
     * implementations.
     * <p>
     * <strong>Usage Example:</strong>
     * <pre>
     * try (OutputStream fileOut = createFileStream(path);
     *      CountingOutputStream counting = new CountingOutputStream(fileOut);
     *      OutputStream compressed = codec.wrapOutputStream(counting)) {
     *     for (TickData tick : batch) {
     *         tick.writeDelimitedTo(compressed);
     *     }
     * }
     * return counting.getBytesWritten();
     * </pre>
     */
    protected static class CountingOutputStream extends OutputStream {
        private final OutputStream delegate;
        private long bytesWritten = 0;

        /**
         * Creates a counting wrapper around the given output stream.
         *
         * @param delegate the underlying output stream to write to
         */
        public CountingOutputStream(OutputStream delegate) {
            this.delegate = delegate;
        }

        @Override
        public void write(int b) throws IOException {
            delegate.write(b);
            bytesWritten++;
        }

        @Override
        public void write(byte[] b) throws IOException {
            delegate.write(b);
            bytesWritten += b.length;
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            delegate.write(b, off, len);
            bytesWritten += len;
        }

        @Override
        public void flush() throws IOException {
            delegate.flush();
        }

        @Override
        public void close() throws IOException {
            delegate.close();
        }

        /**
         * Returns the total number of bytes written through this stream.
         *
         * @return bytes written count
         */
        public long getBytesWritten() {
            return bytesWritten;
        }
    }

    /**
     * An iterable that wraps a peeked first chunk and remaining iterator,
     * tracking the last tick and chunk count during iteration.
     * <p>
     * Used by {@link #writeChunkBatchStreaming} to derive metadata (lastTick, chunkCount)
     * during the streaming write without requiring a second pass.
     */
    private static class TrackingIterable implements Iterable<TickDataChunk> {
        private final TickDataChunk firstChunk;
        private final Iterator<TickDataChunk> remaining;
        private final String expectedSimulationRunId;
        private long lastTick;
        private int chunkCount;
        private int totalTickCount;

        TrackingIterable(TickDataChunk firstChunk, Iterator<TickDataChunk> remaining) {
            this.firstChunk = firstChunk;
            this.remaining = remaining;
            this.expectedSimulationRunId = firstChunk.getSimulationRunId();
            this.lastTick = firstChunk.getLastTick();
            this.chunkCount = 0;
            this.totalTickCount = 0;
        }

        @Override
        public Iterator<TickDataChunk> iterator() {
            return new Iterator<>() {
                private boolean firstReturned = false;

                @Override
                public boolean hasNext() {
                    return !firstReturned || remaining.hasNext();
                }

                @Override
                public TickDataChunk next() {
                    TickDataChunk chunk;
                    if (!firstReturned) {
                        chunk = firstChunk;
                        firstReturned = true;
                    } else {
                        chunk = remaining.next();
                        if (!expectedSimulationRunId.equals(chunk.getSimulationRunId())) {
                            throw new IllegalStateException(String.format(
                                "simulationRunId mismatch in batch: expected '%s' (from first chunk) but chunk at tick %d has '%s'",
                                expectedSimulationRunId, chunk.getFirstTick(), chunk.getSimulationRunId()));
                        }
                    }
                    if (chunkCount > 0 && chunk.getFirstTick() < lastTick) {
                        throw new IllegalStateException(String.format(
                            "chunks not in ascending tick order: previous lastTick=%d but chunk has firstTick=%d",
                            lastTick, chunk.getFirstTick()));
                    }
                    lastTick = chunk.getLastTick();
                    chunkCount++;
                    totalTickCount += chunk.getTickCount();
                    return chunk;
                }
            };
        }

        /**
         * Returns the last tick seen during iteration.
         *
         * @return the last tick from the most recently iterated chunk
         */
        long getLastTick() {
            return lastTick;
        }

        /**
         * Returns the number of chunks iterated so far.
         *
         * @return chunk count
         */
        int getChunkCount() {
            return chunkCount;
        }

        /**
         * Returns the sum of tick counts across all iterated chunks.
         *
         * @return total tick count
         */
        int getTotalTickCount() {
            return totalTickCount;
        }
    }

    /**
     * What {@link #putRawIfAbsent} did, and where it did not write, when the key came to hold the
     * content it holds.
     */
    protected enum PutOutcome {

        /** This call wrote the bytes. */
        WROTE,

        /** The key held its content when this call first looked at it. */
        HELD,

        /**
         * The key came to hold a content this call did not write only while the call waited for one,
         * or after the call had found the key gone.
         */
        APPEARED
    }

    /**
     * Result of writing chunks to a temporary file.
     *
     * @param tempHandle   backend-specific handle to the temp file (e.g., absolute file path)
     * @param bytesWritten number of compressed bytes written
     */
    protected record TempWriteResult(String tempHandle, long bytesWritten) {}

}
