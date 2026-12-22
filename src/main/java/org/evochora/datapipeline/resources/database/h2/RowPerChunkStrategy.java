package org.evochora.datapipeline.resources.database.h2;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;

import org.evochora.datapipeline.api.contracts.CellDataColumns;
import org.evochora.datapipeline.api.contracts.DeltaType;
import org.evochora.datapipeline.api.contracts.TickData;
import org.evochora.datapipeline.api.contracts.TickDataChunk;
import org.evochora.datapipeline.api.contracts.TickDelta;
import org.evochora.datapipeline.api.resources.database.PendingChunkRead;
import org.evochora.datapipeline.api.resources.database.TickNotFoundException;
import org.evochora.datapipeline.api.resources.database.dto.ChunkIndexSummary;
import org.evochora.datapipeline.api.resources.database.dto.SampledTickRange;
import org.evochora.datapipeline.api.resources.database.dto.TickRangeExtension;
import org.evochora.datapipeline.backends.h2.H2SchemaUtil;
import org.evochora.datapipeline.utils.compression.CompressionCodecFactory;
import org.evochora.datapipeline.utils.compression.ICompressionCodec;
import org.evochora.util.ConfigReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.protobuf.CodedInputStream;
import com.google.protobuf.WireFormat;
import com.typesafe.config.Config;

/**
 * RowPerChunkStrategy: Stores environment chunk data as files on the filesystem,
 * with H2 providing only the tick-range index for fast lookups.
 * <p>
 * Chunk data (compressed Protobuf) is written to individual files under a configurable
 * directory, organized by H2 schema name (one subdirectory per simulation run).
 * H2 stores only {@code first_tick} and {@code last_tick} per chunk — two BIGINTs per row,
 * enabling sub-millisecond index lookups even in very large databases.
 * <p>
 * <strong>Read optimization:</strong> When reading chunks, only fields needed for
 * environment rendering are parsed (CellDataColumns, metadata). Heavy fields like
 * OrganismState lists, RNG state, and plugin states are skipped at the wire level
 * using {@link CodedInputStream}, reducing heap allocation and GC pressure.
 * <p>
 * <strong>File layout:</strong>
 * <pre>
 * {chunk-directory}/{schema}/.chunk_meta                           (metadata)
 * {chunk-directory}/{schema}/{bucket}/chunk_{firstTick}.pb         (uncompressed)
 * {chunk-directory}/{schema}/{bucket}/chunk_{firstTick}.pb.zst     (zstd compressed)
 * </pre>
 * <p>
 * <strong>Schema:</strong>
 * <pre>
 * CREATE TABLE environment_chunks (
 *   first_tick BIGINT PRIMARY KEY,
 *   last_tick BIGINT NOT NULL,
 *   tick_count INT NOT NULL,
 *   step INT NOT NULL
 * )
 * </pre>
 * <p>
 * {@code tick_count} is how many ticks the chunk holds and {@code step} how many simulation ticks
 * lie between two of them, both as the chunk states them. They are what
 * {@link #readTickRanges(Connection, String)} builds the run's tick ranges from.
 * <p>
 * <strong>Write safety:</strong> Files are written via temp file + atomic rename to
 * prevent corrupt partial files on crash. Files are written before the H2 MERGE so
 * that a failed MERGE leaves only a harmless orphan file, never an H2 entry pointing
 * to a missing file.
 *
 * @see IH2EnvStorageStrategy
 * @see org.evochora.datapipeline.utils.delta.DeltaCodec
 */
public class RowPerChunkStrategy implements IH2EnvStorageStrategy {

    /**
     * The settings of a {@link RowPerChunkStrategy}, read from its {@code settings} block. Every
     * setting is required; the shipped values stand in {@code reference.conf}.
     */
    static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
        private static final String CHUNK_DIRECTORY = KEYS.add("chunk-directory");
        private static final String MAX_FILES_PER_DIRECTORY = KEYS.add("max-files-per-directory");
        private static final String COMPRESSION = KEYS.add("compression");

        /** The directory below which the chunk files are stored. */
        final Path chunkDirectory;

        /** The number of chunk files a subdirectory holds at most; at least 1. */
        final int maxFilesPerDirectory;

        /**
         * The codec a chunk file is compressed with when it is written; the codec that leaves the bytes
         * as they are where compression is switched off.
         */
        final ICompressionCodec compression;

        /**
         * Reads the settings from the block of the strategy.
         *
         * @param reader the reader of the block
         * @throws IllegalArgumentException if a setting is missing or out of its range; the message
         *                                  names the setting
         * @throws com.typesafe.config.ConfigException.WrongType if a setting has the wrong type
         */
        Settings(ConfigReader reader) {
            chunkDirectory = Path.of(reader.requiredString(CHUNK_DIRECTORY));
            maxFilesPerDirectory = reader.requiredInt(MAX_FILES_PER_DIRECTORY, 1);
            compression = CompressionCodecFactory.read(reader, COMPRESSION);
        }
    }

    private static final Logger log = LoggerFactory.getLogger(RowPerChunkStrategy.class);

    // Proto field numbers for partial parsing, taken from the generated messages so that a change
    // to tickdata_contracts.proto reaches this parser instead of silently passing it by
    private static final int CHUNK_SIMULATION_RUN_ID = TickDataChunk.SIMULATION_RUN_ID_FIELD_NUMBER;
    private static final int CHUNK_FIRST_TICK = TickDataChunk.FIRST_TICK_FIELD_NUMBER;
    private static final int CHUNK_LAST_TICK = TickDataChunk.LAST_TICK_FIELD_NUMBER;
    private static final int CHUNK_TICK_COUNT = TickDataChunk.TICK_COUNT_FIELD_NUMBER;
    private static final int CHUNK_SAMPLING_INTERVAL = TickDataChunk.SAMPLING_INTERVAL_FIELD_NUMBER;
    private static final int CHUNK_SNAPSHOT = TickDataChunk.SNAPSHOT_FIELD_NUMBER;
    private static final int CHUNK_DELTA_TICKS = TickDataChunk.DELTA_TICKS_FIELD_NUMBER;
    private static final int CHUNK_DELTA_TYPES = TickDataChunk.DELTA_TYPES_FIELD_NUMBER;
    private static final int CHUNK_DELTAS = TickDataChunk.DELTAS_FIELD_NUMBER;

    private static final int TICKDATA_SIMULATION_RUN_ID = TickData.SIMULATION_RUN_ID_FIELD_NUMBER;
    private static final int TICKDATA_TICK_NUMBER = TickData.TICK_NUMBER_FIELD_NUMBER;
    private static final int TICKDATA_CAPTURE_TIME_MS = TickData.CAPTURE_TIME_MS_FIELD_NUMBER;
    private static final int TICKDATA_ORGANISMS = TickData.ORGANISMS_FIELD_NUMBER;
    private static final int TICKDATA_CELL_COLUMNS = TickData.CELL_COLUMNS_FIELD_NUMBER;
    private static final int TICKDATA_RNG_STATE = TickData.RNG_STATE_FIELD_NUMBER;
    private static final int TICKDATA_PLUGIN_STATES = TickData.PLUGIN_STATES_FIELD_NUMBER;
    private static final int TICKDATA_TOTAL_ORGANISMS_CREATED = TickData.TOTAL_ORGANISMS_CREATED_FIELD_NUMBER;
    private static final int TICKDATA_TOTAL_UNIQUE_GENOMES = TickData.TOTAL_UNIQUE_GENOMES_FIELD_NUMBER;
    private static final int TICKDATA_GENOME_HASHES = TickData.ALL_GENOME_HASHES_EVER_SEEN_FIELD_NUMBER;

    private static final int DELTA_TICK_NUMBER = TickDelta.TICK_NUMBER_FIELD_NUMBER;
    private static final int DELTA_CAPTURE_TIME_MS = TickDelta.CAPTURE_TIME_MS_FIELD_NUMBER;
    private static final int DELTA_DELTA_TYPE = TickDelta.DELTA_TYPE_FIELD_NUMBER;
    private static final int DELTA_CHANGED_CELLS = TickDelta.CHANGED_CELLS_FIELD_NUMBER;
    private static final int DELTA_ORGANISMS = TickDelta.ORGANISMS_FIELD_NUMBER;
    private static final int DELTA_TOTAL_ORGANISMS_CREATED = TickDelta.TOTAL_ORGANISMS_CREATED_FIELD_NUMBER;
    private static final int DELTA_RNG_STATE = TickDelta.RNG_STATE_FIELD_NUMBER;
    private static final int DELTA_PLUGIN_STATES = TickDelta.PLUGIN_STATES_FIELD_NUMBER;
    private static final int DELTA_TOTAL_UNIQUE_GENOMES = TickDelta.TOTAL_UNIQUE_GENOMES_FIELD_NUMBER;

    private static final String CHUNK_META_FILENAME = ".chunk_meta";
    private static final String META_KEY_TICKS_PER_SUBDIR = "ticksPerSubdirectory";

    private final ICompressionCodec codec;
    private final Path chunkDirectory;
    private final int maxFilesPerDirectory;
    private String mergeSql;

    /** Cached ticksPerSubdirectory per schema directory (loaded from .chunk_meta). */
    private final ConcurrentHashMap<Path, Long> metadataCache = new ConcurrentHashMap<>();

    /** Per-connection PreparedStatements for raw chunk batching (thread-safe for competing consumers). */
    private final ConcurrentHashMap<Connection, PreparedStatement> rawChunkStmts = new ConcurrentHashMap<>();

    /**
     * Creates RowPerChunkStrategy with file-based chunk storage.
     * <p>
     * {@code max-files-per-directory} controls automatic subdirectory partitioning.
     * On first write, {@code ticksPerSubdirectory} is computed as
     * {@code max-files-per-directory × chunkTickStep} (where chunkTickStep accounts for
     * the sampling interval) and persisted in a {@code .chunk_meta} file per run.
     * Subsequent writes and reads use this persisted value.
     *
     * @param config the strategy's settings, as {@link Settings} reads them
     * @throws IllegalArgumentException if a setting is missing, unknown or out of its range
     * @throws com.typesafe.config.ConfigException.WrongType if a setting has the wrong type
     */
    public RowPerChunkStrategy(Config config) {
        this(new Settings(new ConfigReader("Environment strategy", config, Settings.KEYS)));
    }

    private RowPerChunkStrategy(Settings settings) {
        this.codec = settings.compression;
        this.chunkDirectory = settings.chunkDirectory;
        this.maxFilesPerDirectory = settings.maxFilesPerDirectory;

        log.debug("RowPerChunkStrategy initialized: chunkDirectory={}, maxFilesPerDir={}, compression={}",
                chunkDirectory, maxFilesPerDirectory, codec.getName());
    }

    /**
     * Returns the base directory where chunk files are stored.
     *
     * @return the chunk directory path
     */
    public Path getChunkDirectory() {
        return chunkDirectory;
    }

    @Override
    public void createTables(Connection conn, int dimensions) throws SQLException {
        try (Statement stmt = conn.createStatement()) {
            // H2 stores only the tick-range index; chunk data lives on the filesystem
            H2SchemaUtil.executeDdlIfNotExists(
                stmt,
                "CREATE TABLE IF NOT EXISTS environment_chunks (" +
                "  first_tick BIGINT PRIMARY KEY," +
                "  last_tick BIGINT NOT NULL," +
                "  tick_count INT NOT NULL," +
                "  step INT NOT NULL" +
                ")",
                "environment_chunks"
            );

            H2SchemaUtil.executeDdlIfNotExists(
                stmt,
                "CREATE INDEX IF NOT EXISTS idx_env_chunks_last_tick ON environment_chunks(last_tick)",
                "idx_env_chunks_last_tick"
            );
        }

        this.mergeSql = "MERGE INTO environment_chunks (first_tick, last_tick, tick_count, step) " +
                       "KEY (first_tick) VALUES (?, ?, ?, ?)";

        log.debug("Environment chunk tables created for {} dimensions", dimensions);
    }

    @Override
    public String getMergeSql() {
        return mergeSql;
    }

    /**
     * Returns the chunk filename for the given first tick.
     * <p>
     * Format: {@code chunk_{firstTick}.pb} (uncompressed) or
     * {@code chunk_{firstTick}.pb.zst} (zstd compressed).
     *
     * @param firstTick the first tick of the chunk
     * @return the filename including codec-specific extension
     */
    private String chunkFilename(long firstTick) {
        return "chunk_" + firstTick + ".pb" + codec.getFileExtension();
    }

    /**
     * Writes compressed chunk data to a file using temp file + atomic rename.
     *
     * @param directory the target directory (schema subdirectory)
     * @param firstTick the first tick of the chunk (used in filename)
     * @param chunkData the compressed chunk bytes
     * @throws SQLException if file I/O fails
     */
    private void writeChunkFile(Path directory, long firstTick, byte[] chunkData)
            throws SQLException {
        Path targetFile = directory.resolve(chunkFilename(firstTick));
        Path tempFile = directory.resolve(chunkFilename(firstTick) + ".tmp");

        try {
            Files.write(tempFile, chunkData);
            Files.move(tempFile, targetFile,
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            // Clean up temp file on failure
            try {
                Files.deleteIfExists(tempFile);
            } catch (IOException suppressed) {
                e.addSuppressed(suppressed);
            }
            throw new SQLException("Failed to write chunk file: " + targetFile, e);
        }
    }

    /**
     * Reads the chunk containing the specified tick from the filesystem, using a
     * streaming partial parser that skips fields not needed for environment rendering
     * (organisms, RNG state, plugin states, genome hashes).
     * <p>
     * The H2 database is queried only for the tick-range index (returns a BIGINT,
     * not a BLOB), then the chunk file is read directly from disk.
     */
    @Override
    public PendingChunkRead prepareChunkRead(Connection conn, long tickNumber)
            throws SQLException, TickNotFoundException {
        long firstTick = queryFirstTick(conn, tickNumber);
        Path chunkFile = locateChunkFile(conn, firstTick);
        return () -> parseChunkForEnvironment(readChunkFile(chunkFile));
    }

    /**
     * Queries H2 for the first_tick of the chunk containing the specified tick.
     *
     * @param conn Database connection (schema already set)
     * @param tickNumber Tick number to find
     * @return The first_tick of the containing chunk
     * @throws SQLException if database read fails
     * @throws TickNotFoundException if no chunk contains the requested tick
     */
    private long queryFirstTick(Connection conn, long tickNumber)
            throws SQLException, TickNotFoundException {

        String sql = "SELECT first_tick FROM environment_chunks WHERE first_tick <= ? AND last_tick >= ?";

        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setLong(1, tickNumber);
            stmt.setLong(2, tickNumber);

            try (ResultSet rs = stmt.executeQuery()) {
                if (!rs.next()) {
                    throw new TickNotFoundException("No chunk found containing tick " + tickNumber);
                }
                return rs.getLong("first_tick");
            }
        }
    }

    /**
     * {@inheritDoc}
     * <p>
     * One aggregate over the index table; no chunk file is touched.
     */
    @Override
    public ChunkIndexSummary readChunkIndexSummary(Connection conn) throws SQLException {
        String sql = "SELECT COUNT(*) AS chunk_count, MAX(last_tick) AS max_last_tick,"
                + " SUM(tick_count) AS sample_count FROM environment_chunks";

        try (PreparedStatement stmt = conn.prepareStatement(sql);
             ResultSet rs = stmt.executeQuery()) {
            if (!rs.next()) {
                return new ChunkIndexSummary(0L, 0L, 0L);
            }
            long chunkCount = rs.getLong("chunk_count");
            // MAX and SUM over no rows are NULL, which getLong reports as 0
            long maxLastTick = rs.getLong("max_last_tick");
            maxLastTick = rs.wasNull() ? 0L : maxLastTick;
            long sampleCount = rs.getLong("sample_count");
            sampleCount = rs.wasNull() ? 0L : sampleCount;
            return new ChunkIndexSummary(chunkCount, maxLastTick, sampleCount);
        }
    }

    /**
     * {@inheritDoc}
     * <p>
     * Reads every chunk of the index in one pass and builds the ranges from nothing; no row is
     * held beyond the moment it is folded into a range, so the size of the index does not
     * matter to the heap.
     */
    @Override
    public TickRangeExtension readTickRanges(Connection conn, String runId) throws SQLException {
        RangeAccumulator ranges = new RangeAccumulator(runId, List.of(), Long.MIN_VALUE);
        forEachChunkFrom(conn, Long.MIN_VALUE, chunk -> {
            ranges.add(chunk);
            return true;
        });
        return ranges.finish();
    }

    /**
     * {@inheritDoc}
     * <p>
     * Reads from the last known chunk onwards, so that the chunk the known ranges end on is seen
     * again and can be held against them before anything is appended to it.
     */
    @Override
    public Optional<TickRangeExtension> extendTickRanges(Connection conn, String runId,
                                                         List<SampledTickRange> known, long afterFirstTick)
            throws SQLException {
        if (known.isEmpty()) {
            return Optional.empty();
        }
        SampledTickRange open = known.get(known.size() - 1);
        RangeAccumulator ranges = new RangeAccumulator(runId, known, afterFirstTick);
        boolean[] boundaryHolds = {false};
        boolean[] first = {true};

        forEachChunkFrom(conn, afterFirstTick, chunk -> {
            if (first[0]) {
                // The first row read is the chunk the known ranges end on. Where it is gone, or
                // no longer ends where it did, what is known about the index no longer describes
                // it, and appending to it would carry that on
                first[0] = false;
                boundaryHolds[0] = chunk.firstTick() == afterFirstTick
                        && chunk.lastTick() == open.last()
                        && chunk.step() == open.step();
                return boundaryHolds[0];
            }
            ranges.add(chunk);
            return true;
        });

        return boundaryHolds[0] ? Optional.of(ranges.finish()) : Optional.empty();
    }

    /**
     * Reads the index rows from a given first tick onwards, in the order the ranges are built
     * from, and hands each to the visitor until it declines the next.
     * <p>
     * The bound is inclusive, so a caller that continues from the last chunk it knows sees that
     * chunk again and can hold the index against what it knows before it appends to it.
     *
     * @param conn Database connection (schema already set)
     * @param fromFirstTick Only chunks beginning at or past this tick are read
     * @param visitor Receives each chunk and returns whether the next one is wanted
     * @throws SQLException if the database read fails
     */
    private void forEachChunkFrom(Connection conn, long fromFirstTick, ChunkVisitor visitor) throws SQLException {
        String sql = "SELECT first_tick, last_tick, tick_count, step FROM environment_chunks"
                + " WHERE first_tick >= ? ORDER BY first_tick";

        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setLong(1, fromFirstTick);
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    IndexedChunk chunk = new IndexedChunk(rs.getLong("first_tick"), rs.getLong("last_tick"),
                            rs.getInt("tick_count"), rs.getInt("step"));
                    if (!visitor.visit(chunk)) {
                        return;
                    }
                }
            }
        }
    }

    /** Receives the rows of the chunk index one at a time. */
    @FunctionalInterface
    private interface ChunkVisitor {
        /**
         * @param chunk The row read
         * @return Whether the next row is wanted
         */
        boolean visit(IndexedChunk chunk);
    }

    /**
     * Folds chunks into ranges as they are read.
     * <p>
     * The chunks arrive in order of their first tick, each with the step it states: a chunk
     * continues the open range when it carries the same step and begins exactly one step past it,
     * and opens a new range otherwise. The last of the known ranges is the open one the first new
     * chunk meets, so a run that is still being indexed grows its last range instead of being read
     * again from the start. Only the open range is held between two chunks.
     */
    private final class RangeAccumulator {
        private final String runId;
        private final List<SampledTickRange> ranges;
        private long rangeFirst;
        private long rangeLast;
        private long rangeStep;
        private long previousFirst;
        private boolean inRange;
        private long addedChunks;
        private long addedSamples;
        private long lastFirstTick;

        /**
         * @param runId Simulation run the chunks belong to, named in error messages
         * @param known Ranges an earlier read left behind, ordered by first tick; empty to build anew
         * @param afterFirstTick First tick of the last chunk the known ranges cover, or
         *                       {@link Long#MIN_VALUE} when there are none
         */
        RangeAccumulator(String runId, List<SampledTickRange> known, long afterFirstTick) {
            this.runId = runId;
            this.ranges = new ArrayList<>(known);
            this.previousFirst = afterFirstTick;
            this.lastFirstTick = afterFirstTick;
            this.inRange = !ranges.isEmpty();
            if (inRange) {
                // The last known range is still open: a chunk continuing it lengthens it rather
                // than starting a range of its own
                SampledTickRange open = ranges.remove(ranges.size() - 1);
                rangeFirst = open.first();
                rangeLast = open.last();
                rangeStep = open.step();
            }
        }

        /**
         * Folds one more chunk in.
         *
         * @param chunk The chunk, later than every chunk folded in before it and not yet known
         * @throws IllegalStateException if the chunk overlaps the one before it, or its step does
         *                               not describe it
         */
        void add(IndexedChunk chunk) {
            long chunkStep = checkedStep(runId, chunk);
            addedChunks++;
            addedSamples += chunk.tickCount();

            if (inRange && chunk.firstTick() <= rangeLast) {
                throw new IllegalStateException(String.format(
                        "Run %s: chunk %d..%d overlaps the preceding chunk %d..%d",
                        runId, chunk.firstTick(), chunk.lastTick(), previousFirst, rangeLast));
            }

            if (inRange && chunkStep == rangeStep && chunk.firstTick() == rangeLast + rangeStep) {
                rangeLast = chunk.lastTick();
            } else {
                if (inRange) {
                    ranges.add(new SampledTickRange(rangeFirst, rangeLast, rangeStep));
                }
                rangeFirst = chunk.firstTick();
                rangeLast = chunk.lastTick();
                rangeStep = chunkStep;
                inRange = true;
            }
            previousFirst = chunk.firstTick();
            lastFirstTick = chunk.firstTick();
        }

        /**
         * Closes the open range and returns everything folded in.
         *
         * @return The ranges and what the read took in
         */
        TickRangeExtension finish() {
            if (inRange) {
                ranges.add(new SampledTickRange(rangeFirst, rangeLast, rangeStep));
            }
            return new TickRangeExtension(List.copyOf(ranges), addedChunks, addedSamples, lastFirstTick);
        }
    }

    /**
     * Returns the step a chunk states, having checked that it describes the chunk.
     * <p>
     * A chunk's first tick, its step and the number of ticks it holds determine its last tick.
     * Where they do not agree, one of the three is wrong, and every range built from the chunk
     * would be wrong with it.
     *
     * @param runId Simulation run the chunk belongs to, named in error messages
     * @param chunk The chunk as the index holds it
     * @return The step, at least 1
     * @throws IllegalStateException if the step is less than 1, or the span does not match the
     *                               step and the number of ticks
     */
    private long checkedStep(String runId, IndexedChunk chunk) {
        if (chunk.step() < 1) {
            throw new IllegalStateException(String.format(
                    "Run %s: chunk %d..%d states a step of %d, which is no step at all",
                    runId, chunk.firstTick(), chunk.lastTick(), chunk.step()));
        }
        long expectedSpan = (long) (chunk.tickCount() - 1) * chunk.step();
        if (chunk.lastTick() - chunk.firstTick() != expectedSpan) {
            throw new IllegalStateException(String.format(
                    "Run %s: chunk %d..%d holds %d tick(s) at a step of %d, which would end at %d",
                    runId, chunk.firstTick(), chunk.lastTick(), chunk.tickCount(), chunk.step(),
                    chunk.firstTick() + expectedSpan));
        }
        return chunk.step();
    }

    /**
     * One row of the chunk index: where a chunk begins and ends, how many ticks it holds, and the
     * step it was recorded at.
     *
     * @param firstTick First recorded tick of the chunk
     * @param lastTick Last recorded tick of the chunk
     * @param tickCount Number of ticks the chunk holds
     * @param step Simulation ticks between two of its recorded ticks
     */
    private record IndexedChunk(long firstTick, long lastTick, int tickCount, int step) {}

    /**
     * Works out where the chunk file lies, using the persisted {@code .chunk_meta} to determine
     * the subdirectory.
     * <p>
     * This is everything the connection is needed for; reading and parsing follow without it.
     *
     * @param conn Database connection (used to resolve schema directory)
     * @param firstTick First tick of the chunk
     * @return The path of the chunk file
     * @throws SQLException if the schema directory cannot be resolved
     * @throws TickNotFoundException if the chunk file does not exist
     */
    private Path locateChunkFile(Connection conn, long firstTick)
            throws SQLException, TickNotFoundException {
        Path schemaDir = resolveSchemaDirectory(conn);
        long ticksPerSubdir = loadChunkMetadata(schemaDir);
        Path subdir = resolveSubdirectory(schemaDir, firstTick, ticksPerSubdir);
        Path chunkFile = subdir.resolve(chunkFilename(firstTick));

        if (!Files.exists(chunkFile)) {
            throw new TickNotFoundException(
                    "Chunk file not found for tick " + firstTick + ": " + chunkFile);
        }
        return chunkFile;
    }

    /**
     * Reads the compressed chunk file. Needs no database connection.
     *
     * @param chunkFile The file, as located while the connection was held
     * @return The compressed chunk bytes
     * @throws SQLException if file I/O fails
     */
    private static byte[] readChunkFile(Path chunkFile) throws SQLException {
        byte[] bytes;
        try {
            bytes = Files.readAllBytes(chunkFile);
        } catch (IOException e) {
            throw new SQLException("Failed to read chunk file: " + chunkFile, e);
        }
        // A chunk file always holds one chunk; an empty one was cut off before its data reached
        // the disk and would otherwise parse as a chunk without cells
        if (bytes.length == 0) {
            throw new SQLException("Chunk file is empty: " + chunkFile);
        }
        return bytes;
    }

    /**
     * Resolves the schema-specific subdirectory for chunk files.
     *
     * @param conn Database connection with schema already set
     * @return Path to the schema directory (e.g., {chunk-directory}/SIM_20260216_...)
     * @throws SQLException if schema name cannot be determined
     */
    private Path resolveSchemaDirectory(Connection conn) throws SQLException {
        String schema = conn.getSchema();
        if (schema == null || schema.isEmpty()) {
            throw new SQLException("Connection has no schema set - cannot resolve chunk directory");
        }
        return chunkDirectory.resolve(schema);
    }

    // ========================================================================
    // Subdirectory partitioning and chunk metadata
    // ========================================================================

    /**
     * Resolves the subdirectory path for a given firstTick (no I/O).
     * <p>
     * Subdirectory name is zero-padded bucket index: {@code firstTick / ticksPerSubdirectory}.
     *
     * @param schemaDir the schema-specific base directory
     * @param firstTick the first tick of the chunk
     * @param ticksPerSubdir ticks per subdirectory (from .chunk_meta)
     * @return path to the subdirectory
     */
    private Path resolveSubdirectory(Path schemaDir, long firstTick, long ticksPerSubdir) {
        long bucket = firstTick / ticksPerSubdir;
        return schemaDir.resolve(String.format("%04d", bucket));
    }

    /**
     * Ensures the {@code .chunk_meta} file exists, taking the ticks a chunk spans from the first
     * chunk written: its sample count times the sampling interval it was recorded at.
     *
     * @param schemaDir the schema-specific directory
     * @param tickCount sampled tick count of the first chunk
     * @param samplingInterval simulation ticks between two samples of the first chunk
     * @return the ticksPerSubdirectory value
     * @throws SQLException if metadata cannot be written or read
     */
    private long ensureChunkMetadataFromRaw(Path schemaDir, int tickCount, int samplingInterval) throws SQLException {
        return ensureChunkMetadataWithStep(schemaDir, (long) tickCount * samplingInterval);
    }

    /**
     * Ensures chunk metadata using a pre-computed {@code chunkTickStep}.
     *
     * @param schemaDir the schema-specific directory
     * @param chunkTickStep the pre-computed tick step between consecutive chunks
     * @return the ticksPerSubdirectory value
     * @throws SQLException if metadata cannot be written or read
     */
    private long ensureChunkMetadataWithStep(Path schemaDir, long chunkTickStep) throws SQLException {
        try {
            return metadataCache.computeIfAbsent(schemaDir,
                    dir -> computeOrLoadMetadata(dir, chunkTickStep));
        } catch (UncheckedSQLException e) {
            throw e.getCause();
        }
    }

    /**
     * Computes {@code ticksPerSubdirectory} and writes it atomically to {@code .chunk_meta},
     * or loads the existing file if another process created it first.
     *
     * @param schemaDir the schema-specific directory
     * @param chunkTickStep the tick step between consecutive chunks
     * @return the ticksPerSubdirectory value
     * @throws UncheckedSQLException if I/O fails
     */
    private long computeOrLoadMetadata(Path schemaDir, long chunkTickStep) {
        Path metaFile = schemaDir.resolve(CHUNK_META_FILENAME);

        // Another process may have created it already
        if (Files.exists(metaFile)) {
            return readMetadataFile(metaFile);
        }

        long ticksPerSubdir = (long) maxFilesPerDirectory * chunkTickStep;

        // Atomic write: temp file + rename
        Path tempFile = schemaDir.resolve(CHUNK_META_FILENAME + ".tmp");
        Properties props = new Properties();
        props.setProperty(META_KEY_TICKS_PER_SUBDIR, Long.toString(ticksPerSubdir));

        try (OutputStream out = Files.newOutputStream(tempFile)) {
            props.store(out, "Chunk storage metadata - do not edit");
        } catch (IOException e) {
            throw new UncheckedSQLException(
                    new SQLException("Failed to write chunk metadata: " + metaFile, e));
        }

        try {
            Files.move(tempFile, metaFile, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            // Another process won the race — use their value
            try {
                Files.deleteIfExists(tempFile);
            } catch (IOException suppressed) {
                e.addSuppressed(suppressed);
            }
            if (Files.exists(metaFile)) {
                return readMetadataFile(metaFile);
            }
            throw new UncheckedSQLException(
                    new SQLException("Failed to create chunk metadata: " + metaFile, e));
        }

        log.debug("Created chunk metadata: ticksPerSubdirectory={} (maxFiles={} x chunkTickStep={})",
                ticksPerSubdir, maxFilesPerDirectory, chunkTickStep);
        return ticksPerSubdir;
    }

    /**
     * Reads {@code ticksPerSubdirectory} from a {@code .chunk_meta} Properties file.
     *
     * @param metaFile the metadata file to read
     * @return the ticksPerSubdirectory value
     * @throws UncheckedSQLException if the file is missing required keys or I/O fails
     */
    private long readMetadataFile(Path metaFile) {
        Properties props = new Properties();
        try (InputStream in = Files.newInputStream(metaFile)) {
            props.load(in);
        } catch (IOException e) {
            throw new UncheckedSQLException(
                    new SQLException("Failed to read chunk metadata: " + metaFile, e));
        }

        String value = props.getProperty(META_KEY_TICKS_PER_SUBDIR);
        if (value == null) {
            throw new UncheckedSQLException(new SQLException(
                    "Missing '" + META_KEY_TICKS_PER_SUBDIR + "' in " + metaFile));
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            throw new UncheckedSQLException(new SQLException(
                    "Invalid '" + META_KEY_TICKS_PER_SUBDIR + "' value '" + value + "' in " + metaFile, e));
        }
    }

    /**
     * Loads {@code ticksPerSubdirectory} from the {@code .chunk_meta} file.
     * <p>
     * Thread-safe via {@link ConcurrentHashMap#computeIfAbsent}.
     *
     * @param schemaDir the schema-specific directory
     * @return the ticksPerSubdirectory value
     * @throws SQLException if metadata file is missing or unreadable
     */
    private long loadChunkMetadata(Path schemaDir) throws SQLException {
        try {
            return metadataCache.computeIfAbsent(schemaDir, dir -> {
                Path metaFile = dir.resolve(CHUNK_META_FILENAME);
                if (!Files.exists(metaFile)) {
                    throw new UncheckedSQLException(new SQLException(
                            "Chunk metadata not found: " + metaFile + ". " +
                            "This run may have been created with an older version."));
                }
                return readMetadataFile(metaFile);
            });
        } catch (UncheckedSQLException e) {
            throw e.getCause();
        }
    }

    /**
     * Wraps {@link SQLException} for use inside lambdas that don't allow checked exceptions
     * (e.g., {@link ConcurrentHashMap#computeIfAbsent}).
     */
    private static class UncheckedSQLException extends RuntimeException {

        UncheckedSQLException(SQLException cause) {
            super(cause);
        }

        @Override
        public synchronized SQLException getCause() {
            return (SQLException) super.getCause();
        }
    }

    // ========================================================================
    // Raw chunk write session (stateful: PreparedStatement kept across calls)
    // ========================================================================

    /**
     * {@inheritDoc}
     * <p>
     * Uses per-connection {@link PreparedStatement} for thread-safe batching when
     * multiple indexers share the same strategy (competing consumers).
     * Compresses raw bytes, writes file atomically, and adds tick-range to JDBC batch.
     */
    @Override
    public void writeRawChunk(Connection conn, long firstTick, long lastTick,
                              int tickCount, int samplingInterval, byte[] rawProtobufData) throws SQLException {
        if (mergeSql == null) {
            throw new IllegalStateException(
                "createTables() must be called before writeRawChunk()");
        }
        if (samplingInterval < 1) {
            throw new IllegalStateException("chunk " + firstTick + ".." + lastTick
                + " states no sampling interval; it was written by an older build,"
                + " which is the build to read it with");
        }
        // Get or create PreparedStatement for this connection
        PreparedStatement stmt;
        try {
            stmt = rawChunkStmts.computeIfAbsent(conn, c -> {
                try {
                    return c.prepareStatement(mergeSql);
                } catch (SQLException e) {
                    throw new UncheckedSQLException(e);
                }
            });
        } catch (UncheckedSQLException e) {
            throw e.getCause();
        }

        // Purge stale entries from closed connections (rare: only after connection failure)
        if (rawChunkStmts.size() > 1) {
            purgeClosedConnections(conn);
        }

        // Resolve schema directory (cheap: conn.getSchema() + Path.resolve())
        Path schemaDir = resolveSchemaDirectory(conn);
        try {
            Files.createDirectories(schemaDir);
        } catch (IOException e) {
            throw new SQLException("Failed to create chunk directory: " + schemaDir, e);
        }

        // Ensure metadata (cached per schema directory after first call)
        long ticksPerSubdir = ensureChunkMetadataFromRaw(schemaDir, tickCount, samplingInterval);

        // Compress raw protobuf bytes
        byte[] compressed = compressRawBytes(rawProtobufData);

        // Resolve subdirectory, ensure it exists, then write file first
        // (orphan file is harmless; missing file is not)
        Path subdir = resolveSubdirectory(schemaDir, firstTick, ticksPerSubdir);
        try {
            Files.createDirectories(subdir);
        } catch (IOException e) {
            throw new SQLException("Failed to create chunk subdirectory: " + subdir, e);
        }
        writeChunkFile(subdir, firstTick, compressed);

        // Add to JDBC batch
        stmt.setLong(1, firstTick);
        stmt.setLong(2, lastTick);
        stmt.setInt(3, tickCount);
        stmt.setInt(4, samplingInterval);
        stmt.addBatch();
    }

    /**
     * {@inheritDoc}
     * <p>
     * Executes the accumulated batch for the given connection. The
     * {@link PreparedStatement} is kept open for reuse by subsequent
     * {@link #writeRawChunk} calls. Call {@link #resetStreamingState(Connection)}
     * to close the statement and release session resources.
     */
    @Override
    public void commitRawChunks(Connection conn) throws SQLException {
        PreparedStatement stmt = rawChunkStmts.get(conn);
        if (stmt != null) {
            stmt.executeBatch();
        }
    }

    /**
     * {@inheritDoc}
     * <p>
     * Closes the cached {@link PreparedStatement} for this connection and removes
     * the session entry from {@link #rawChunkStmts}.
     */
    @Override
    public void resetStreamingState(Connection conn) {
        PreparedStatement stmt = rawChunkStmts.remove(conn);
        if (stmt != null) {
            try {
                stmt.close();
            } catch (SQLException ignored) {
                // Best-effort cleanup
            }
        }
    }

    /**
     * Removes entries for closed connections from {@link #rawChunkStmts}.
     * <p>
     * Called opportunistically when the map has more than one entry, which only
     * happens after a connection failure caused the wrapper to acquire a new connection.
     *
     * @param currentConn the active connection (not purged)
     */
    private void purgeClosedConnections(Connection currentConn) {
        rawChunkStmts.entrySet().removeIf(entry -> {
            Connection c = entry.getKey();
            if (c == currentConn) {
                return false;
            }
            try {
                if (!c.isClosed()) {
                    return false;
                }
            } catch (SQLException e) {
                // isClosed() failed — conservatively treat as closed
            }
            try {
                entry.getValue().close();
            } catch (SQLException ignored) {
                // Best-effort cleanup
            }
            return true;
        });
    }

    /**
     * Compresses raw protobuf bytes using the configured compression codec.
     *
     * @param rawProtobufData uncompressed protobuf bytes
     * @return compressed bytes
     * @throws SQLException if compression fails
     */
    private byte[] compressRawBytes(byte[] rawProtobufData) throws SQLException {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            try (OutputStream compressed = codec.wrapOutputStream(baos)) {
                compressed.write(rawProtobufData);
            }
            return baos.toByteArray();
        } catch (IOException e) {
            throw new SQLException("Failed to compress raw chunk data", e);
        }
    }

    // ========================================================================
    // Streaming partial parser — skips organisms, RNG, plugins, genome hashes
    // ========================================================================

    /**
     * Parses compressed chunk data using {@link CodedInputStream}, streaming decompression
     * directly without intermediate byte[] allocation.
     */
    private TickDataChunk parseChunkForEnvironment(byte[] compressedBlob) throws SQLException {
        try {
            ICompressionCodec detectedCodec = CompressionCodecFactory.detectFromMagicBytes(compressedBlob);

            try (InputStream decompressed = detectedCodec.wrapInputStream(new ByteArrayInputStream(compressedBlob))) {
                CodedInputStream cis = CodedInputStream.newInstance(decompressed);
                cis.setSizeLimit(Integer.MAX_VALUE);
                return parseChunk(cis);
            }
        } catch (IOException e) {
            throw new SQLException("Failed to parse chunk for environment rendering", e);
        }
    }

    private TickDataChunk parseChunk(CodedInputStream cis) throws IOException {
        TickDataChunk.Builder builder = TickDataChunk.newBuilder();

        while (true) {
            int tag = cis.readTag();
            if (tag == 0) break;

            int fieldNumber = WireFormat.getTagFieldNumber(tag);

            switch (fieldNumber) {
                case CHUNK_SIMULATION_RUN_ID -> builder.setSimulationRunId(cis.readString());
                case CHUNK_FIRST_TICK -> builder.setFirstTick(cis.readInt64());
                case CHUNK_LAST_TICK -> builder.setLastTick(cis.readInt64());
                case CHUNK_TICK_COUNT -> builder.setTickCount(cis.readInt32());
                case CHUNK_SAMPLING_INTERVAL -> builder.setSamplingInterval(cis.readInt32());
                case CHUNK_SNAPSHOT -> {
                    int length = cis.readRawVarint32();
                    int oldLimit = cis.pushLimit(length);
                    builder.setSnapshot(parseTickData(cis));
                    cis.popLimit(oldLimit);
                }
                case CHUNK_DELTA_TICKS -> {
                    int length = cis.readRawVarint32();
                    int oldLimit = cis.pushLimit(length);
                    while (cis.getBytesUntilLimit() > 0) {
                        builder.addDeltaTicks(cis.readInt64());
                    }
                    cis.popLimit(oldLimit);
                }
                case CHUNK_DELTA_TYPES -> {
                    int length = cis.readRawVarint32();
                    int oldLimit = cis.pushLimit(length);
                    while (cis.getBytesUntilLimit() > 0) {
                        builder.addDeltaTypesValue(cis.readEnum());
                    }
                    cis.popLimit(oldLimit);
                }
                case CHUNK_DELTAS -> {
                    int length = cis.readRawVarint32();
                    int oldLimit = cis.pushLimit(length);
                    builder.addDeltas(parseTickDelta(cis));
                    cis.popLimit(oldLimit);
                }
                default -> cis.skipField(tag);
            }
        }

        return builder.build();
    }

    private TickData parseTickData(CodedInputStream cis) throws IOException {
        TickData.Builder builder = TickData.newBuilder();

        while (true) {
            int tag = cis.readTag();
            if (tag == 0) break;

            int fieldNumber = WireFormat.getTagFieldNumber(tag);

            switch (fieldNumber) {
                case TICKDATA_SIMULATION_RUN_ID -> builder.setSimulationRunId(cis.readString());
                case TICKDATA_TICK_NUMBER -> builder.setTickNumber(cis.readInt64());
                case TICKDATA_CAPTURE_TIME_MS -> builder.setCaptureTimeMs(cis.readInt64());
                case TICKDATA_CELL_COLUMNS -> builder.setCellColumns(CellDataColumns.parseFrom(cis.readBytes()));
                case TICKDATA_TOTAL_ORGANISMS_CREATED -> builder.setTotalOrganismsCreated(cis.readInt64());
                case TICKDATA_TOTAL_UNIQUE_GENOMES -> builder.setTotalUniqueGenomes(cis.readInt64());
                case TICKDATA_ORGANISMS, TICKDATA_RNG_STATE,
                     TICKDATA_PLUGIN_STATES, TICKDATA_GENOME_HASHES -> cis.skipField(tag);
                default -> cis.skipField(tag);
            }
        }

        return builder.build();
    }

    private TickDelta parseTickDelta(CodedInputStream cis) throws IOException {
        TickDelta.Builder builder = TickDelta.newBuilder();

        while (true) {
            int tag = cis.readTag();
            if (tag == 0) break;

            int fieldNumber = WireFormat.getTagFieldNumber(tag);

            switch (fieldNumber) {
                case DELTA_TICK_NUMBER -> builder.setTickNumber(cis.readInt64());
                case DELTA_CAPTURE_TIME_MS -> builder.setCaptureTimeMs(cis.readInt64());
                case DELTA_DELTA_TYPE -> builder.setDeltaType(DeltaType.forNumber(cis.readEnum()));
                case DELTA_CHANGED_CELLS -> builder.setChangedCells(CellDataColumns.parseFrom(cis.readBytes()));
                case DELTA_TOTAL_ORGANISMS_CREATED -> builder.setTotalOrganismsCreated(cis.readInt64());
                case DELTA_TOTAL_UNIQUE_GENOMES -> builder.setTotalUniqueGenomes(cis.readInt64());
                case DELTA_ORGANISMS, DELTA_RNG_STATE, DELTA_PLUGIN_STATES -> cis.skipField(tag);
                default -> cis.skipField(tag);
            }
        }

        return builder.build();
    }
}
