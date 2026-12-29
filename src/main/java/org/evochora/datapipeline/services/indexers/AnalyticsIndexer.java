package org.evochora.datapipeline.services.indexers;

import java.io.IOException;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.evochora.datapipeline.api.analytics.AnalyticsPluginDefinition;
import org.evochora.datapipeline.api.analytics.ColumnType;
import org.evochora.datapipeline.api.analytics.IAnalyticsContext;
import org.evochora.datapipeline.api.analytics.IAnalyticsPlugin;
import org.evochora.datapipeline.api.analytics.TableDescription;
import org.evochora.datapipeline.api.contracts.SimulationMetadata;
import org.evochora.datapipeline.api.contracts.TickData;
import org.evochora.datapipeline.api.contracts.TickDataChunk;
import org.evochora.datapipeline.api.contracts.TickDelta;
import org.evochora.datapipeline.api.delta.ChunkCorruptedException;
import org.evochora.datapipeline.api.delta.ICellStateSource;
import org.evochora.datapipeline.api.memory.IMemoryEstimatable;
import org.evochora.datapipeline.api.memory.MemoryEstimate;
import org.evochora.datapipeline.api.memory.SimulationParameters;
import org.evochora.datapipeline.api.resources.analytics.IAnalyticsDataWriter;
import org.evochora.datapipeline.api.resources.database.dto.TickRange;
import org.evochora.datapipeline.api.resources.storage.ITickRelevance;
import org.evochora.datapipeline.api.resources.storage.StoragePath;
import org.evochora.datapipeline.api.services.Ports;
import org.evochora.datapipeline.api.services.Ports.Port;
import org.evochora.datapipeline.api.services.ServiceBindings;
import org.evochora.datapipeline.api.services.ServiceBindings.BoundPorts;
import org.evochora.datapipeline.utils.MetadataConfigHelper;
import org.evochora.datapipeline.utils.delta.DeltaCodec;
import org.evochora.util.CauseChain;
import org.evochora.util.ConfigReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.typesafe.config.Config;

/**
 * Indexer service that turns the recorded ticks of a run into the tables of its analytics plugins
 * and writes them to an analytics store.
 * <p>
 * <strong>Architecture:</strong> Plugins define their tables and extract rows from a recorded tick;
 * the indexer feeds them the ticks of every chunk and hands their rows to the store bound as
 * {@code analytics-output}, an {@link IAnalyticsDataWriter}. How the store keeps the rows is its
 * own business.
 * <p>
 * <strong>Lifecycle:</strong>
 * <ol>
 *   <li><strong>Start</strong> ({@link #prepareTables}): every plugin is initialized and its table
 *       and cards are described to the store.</li>
 *   <li><strong>Collect</strong> ({@link #processChunk}): the recorded ticks of a chunk a plugin
 *       samples are handed to it, and its rows are held per table in memory together with the
 *       tick range of the chunk: from its first tick to the tick before the next chunk
 *       begins.</li>
 *   <li><strong>Commit</strong> ({@link #commitProcessedChunks}): after {@code insert-batch-size}
 *       chunks, on timeout or at shutdown, every table gets one
 *       {@link IAnalyticsDataWriter#replaceRows} with the tick ranges of all chunks collected
 *       since the last commit, also a table that got no row in them, so that a chunk delivered
 *       again leaves no row it no longer has.</li>
 * </ol>
 * <p>
 * <strong>Repeated chunks:</strong> A write replaces what a table holds for its tick ranges, so a
 * chunk delivered again, alone or grouped with others, leaves every row once.
 * <p>
 * <strong>Checks:</strong> The {@code tick} of every row a plugin returns must be the number of
 * the recorded tick it was returned for; a row that breaks this is a failure of its plugin. The
 * indexer checks nothing the store checks: a value of another class than its column's type, or
 * two rows of one tick in a table with a summed column, is refused by the store, and that refusal
 * is the failure of the plugin whose table it is.
 * <p>
 * <strong>Error Handling:</strong> A plugin that fails for a recorded tick of a chunk collected
 * for a commit, by throwing or by a row that breaks a check, is a failed plugin of that commit:
 * it is not called again until the commit, and its table is not written in it, so the table keeps
 * what it held. The other plugins go on for every recorded tick, and their tables are written. A
 * table whose write fails is a failure of its plugin in the same way. Once the other tables are
 * written, a commit with a failed plugin fails: the batches are left unacknowledged and the topic
 * redelivers them, and a failure that persists moves them to the dead letter queue after the
 * configured number of retries. A failed plugin is logged and recorded once per commit, with its
 * first failure.
 *
 * @param <ACK> The acknowledgment token type (implementation-specific, e.g., H2's AckToken)
 */
public class AnalyticsIndexer<ACK> extends AbstractBatchIndexer<ACK> implements IMemoryEstimatable {

    /** The ports of this service. */
    private static final Ports PORTS = new Ports(AbstractBatchIndexer.PORTS);
    private static final Port<IAnalyticsDataWriter> ANALYTICS_OUTPUT =
        PORTS.add("analytics-output", IAnalyticsDataWriter.class);

    /**
     * The settings of an {@link AnalyticsIndexer}, read from its {@code settings} block. Every setting is
     * required, except for the run to index and for {@code max-retries}, which belongs to the dead letter
     * queue; the shipped values stand in {@code reference.conf}.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    private static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys(AbstractBatchIndexer.Settings.KEYS);
        private static final String PLUGINS = KEYS.add("plugins");

        /** The definitions of the plugins the indexer runs, in the alphabetical order of their names; may be empty. */
        private final List<AnalyticsPluginDefinition> plugins;

        /** The settings every batch indexer has. */
        private final AbstractBatchIndexer.Settings base;

        /**
         * Reads the settings from the block of the service.
         *
         * @param reader the reader of the block
         * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, of the wrong type or out of
         *                                       its range, or an entry of {@code plugins} lacks a setting
         *                                       or holds an unknown one or one of the wrong type; the
         *                                       message names the setting, or the plugin and the setting
         */
        private Settings(ConfigReader reader) {
            plugins = AnalyticsPluginDefinition.Settings.readAll(reader, PLUGINS).entrySet().stream()
                .map(entry -> new AnalyticsPluginDefinition(entry.getKey(), entry.getValue())).toList();
            base = new AbstractBatchIndexer.Settings(reader);
        }
    }

    private static final Logger log = LoggerFactory.getLogger(AnalyticsIndexer.class);

    /** Bytes of a held row's object array beside its values: header and one reference per column. */
    private static final long ROW_ARRAY_BYTES = 16;

    /** Bytes one value of a held row takes: its reference and its boxed number or flag. */
    private static final long BOXED_VALUE_BYTES = 8 + 16;

    /** Bytes one text value of a held row takes: its reference and a short string. */
    private static final long TEXT_VALUE_BYTES = 8 + 56;

    private final IAnalyticsDataWriter analyticsOutput;
    private final List<IAnalyticsPlugin> plugins;

    /** The tables of the run, one per plugin; built by {@link #prepareTables}. */
    private List<PluginTable> tables = List.of();

    /** The rows of each table collected since the last commit. */
    private final Map<PluginTable, List<Object[]>> pendingRows = new LinkedHashMap<>();

    /** The plugins that failed since the last commit, each with its first failure. */
    private final Map<PluginTable, String> failedTables = new LinkedHashMap<>();

    /** The tick ranges of the chunks collected since the last commit. */
    private final List<TickRange> pendingRanges = new ArrayList<>();

    /** Reconstructs the cells of a chunk for the plugins that read them; created per commit. */
    private DeltaCodec.Decoder decoder;

    /**
     * One plugin and its table.
     *
     * @param plugin   The plugin
     * @param tableId  The id of its table, its metric id
     * @param interval Ticks between two recorded ticks the plugin samples
     */
    private record PluginTable(IAnalyticsPlugin plugin, String tableId, long interval) {
    }

    /**
     * Creates a new AnalyticsIndexer.
     *
     * @param name Service name
     * @param settings The settings of the indexer, as {@link Settings} reads them
     * @param bindings the bindings of the service, which this constructor binds to its ports
     * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, unknown or out of its range, or a
     *                                       plugin cannot be built from its entry; the message names the
     *                                       setting, or the plugin and the setting
     * @throws RuntimeException if a plugin fails to be built for another cause, as
     *                          {@link AnalyticsPluginDefinition#build()} says
     */
    public AnalyticsIndexer(String name, Config settings, ServiceBindings bindings) {
        this(name, new Settings(ConfigReader.ofEntry(settings, Settings.KEYS)), bindings.bind(PORTS));
    }

    private AnalyticsIndexer(String name, Settings settings, BoundPorts ports) {
        super(name, settings.base, ports);
        this.analyticsOutput = required(ANALYTICS_OUTPUT);
        this.plugins = settings.plugins.stream().map(AnalyticsPluginDefinition::build).toList();
    }

    @Override
    protected Set<ComponentType> getRequiredComponents() {
        return EnumSet.of(ComponentType.METADATA);
    }

    @Override
    protected Set<ComponentType> getOptionalComponents() {
        return EnumSet.of(ComponentType.IDEMPOTENCY, ComponentType.RETRY_COUNT, ComponentType.DLQ);
    }

    /**
     * {@inheritDoc}
     * <p>
     * Initializes every plugin and describes its table and cards to the store, at every start of
     * the indexer: what stands there then belongs to the build that goes on writing.
     */
    @Override
    protected void prepareTables(String runId) throws Exception {
        IAnalyticsContext context = new AnalyticsContextImpl(runId);
        List<PluginTable> prepared = new ArrayList<>(plugins.size());
        for (IAnalyticsPlugin plugin : plugins) {
            try {
                plugin.initialize(context);
                analyticsOutput.describeTable(runId, TableDescription.of(plugin), plugin.getManifestEntries());
                prepared.add(new PluginTable(plugin, plugin.getMetricId(),
                    plugin.getTickInterval()));
            } catch (Exception e) {
                throw new RuntimeException("Failed to initialize plugin: " + plugin.getMetricId(), e);
            }
        }
        tables = List.copyOf(prepared);
        clearPending();

        tickRelevance = buildTickRelevance();

        log.debug("AnalyticsIndexer prepared for run: {}", runId);
    }

    /**
     * {@inheritDoc}
     * <p>
     * A batch is relevant when at least one configured plugin samples a tick inside the range.
     * <p>
     * With no plugins configured nothing is relevant, which matches {@link #processChunk} returning
     * immediately in that case.
     */
    @Override
    protected boolean batchRequiresProcessing(long tickStart, long tickEnd) {
        for (IAnalyticsPlugin plugin : plugins) {
            long interval = plugin.getTickInterval();
            // Largest multiple of interval not beyond tickEnd; inside the range iff >= tickStart
            if (tickEnd / interval * interval >= tickStart) {
                return true;
            }
        }
        return false;
    }

    @Override
    protected void onShutdown() throws Exception {
        clearPending();

        for (IAnalyticsPlugin plugin : plugins) {
            try {
                plugin.onFinish();
            } catch (Exception e) {
                log.warn("Plugin {} failed during onFinish(): {}",
                    plugin.getMetricId(), e.getMessage());
                log.debug("Plugin onFinish() error details:", e);
            }
        }

        log.debug("AnalyticsIndexer shutdown cleanup completed");
    }

    /**
     * {@inheritDoc}
     * <p>
     * Hands the chunk's recorded ticks to the plugins that sample them and holds their rows, with
     * the chunk's tick range, until {@link #commitProcessedChunks()}.
     */
    @Override
    protected void processChunk(TickDataChunk chunk) throws Exception {
        if (tables.isEmpty()) {
            return;
        }
        if (decoder == null && tables.stream().anyMatch(table -> table.plugin().needsEnvironmentData())) {
            decoder = createDecoder();
        }

        // From the chunk's first tick to the tick before the next chunk begins
        pendingRanges.add(new TickRange(chunk.getFirstTick(),
            chunk.getFirstTick() + (long) chunk.getTickCount() * chunk.getSamplingInterval() - 1));

        try {
            processChunkTicks(chunk);
        } catch (ChunkCorruptedException e) {
            log.warn("Skipping corrupt chunk: {}", e.getMessage());
            recordError("CORRUPT_CHUNK", e.getMessage(),
                String.format("firstTick=%d, lastTick=%d", chunk.getFirstTick(), chunk.getLastTick()));
        }
    }

    /**
     * {@inheritDoc}
     * <p>
     * Writes the table of every plugin that did not fail with the tick ranges of the chunks
     * collected since the last commit. The table of a failed plugin is left as it is. A table whose
     * write fails is a failure of its plugin, and the others are still written; a commit with a
     * failed plugin then fails, which leaves the batches unacknowledged.
     */
    @Override
    protected void commitProcessedChunks() throws Exception {
        if (pendingRanges.isEmpty()) {
            return;
        }
        String runId = getMetadata().getSimulationRunId();
        List<TickRange> ranges = List.copyOf(pendingRanges);

        Exception firstFailure = null;
        int failureCount = 0;
        try {
            for (PluginTable table : tables) {
                String extractFailure = failedTables.get(table);
                if (extractFailure != null) {
                    log.warn("Plugin {} failed, its table '{}' is not written in this commit: {}",
                        table.tableId(), table.tableId(), extractFailure);
                    recordError("PLUGIN_EXTRACT_ERROR", "Plugin failed during row extraction",
                        String.format("Plugin: %s, Table: %s, First failure: %s", table.tableId(), table.tableId(),
                            extractFailure));
                    if (firstFailure == null) {
                        firstFailure = new IllegalStateException(extractFailure);
                    }
                    failureCount++;
                    continue;
                }
                List<Object[]> rows = pendingRows.get(table);
                try {
                    analyticsOutput.replaceRows(runId, table.tableId(), ranges, rows);
                    log.debug("Plugin {} wrote {} rows for {} tick ranges", table.tableId(), rows.size(), ranges.size());
                } catch (IOException | IllegalArgumentException e) {
                    log.warn("Failed to write the rows of plugin {}: {}", table.tableId(), e.getMessage());
                    recordError("ANALYTICS_IO_ERROR", "Failed to write analytics data",
                        String.format("Plugin: %s, tick ranges: %d", table.tableId(), ranges.size()));
                    if (firstFailure == null) {
                        firstFailure = e;
                    }
                    failureCount++;
                }
            }
        } finally {
            clearPending();
        }

        if (failureCount > 0) {
            throw new IOException("Analytics commit failed for " + failureCount + " of "
                + tables.size() + " tables", firstFailure);
        }
    }

    /**
     * Drops what was collected since the last commit, and the decoder, whose state belongs to it.
     */
    private void clearPending() {
        pendingRanges.clear();
        pendingRows.clear();
        failedTables.clear();
        for (PluginTable table : tables) {
            pendingRows.put(table, new ArrayList<>());
        }
        decoder = null;
    }

    /**
     * Hands the recorded ticks of a chunk to the plugins.
     * <p>
     * For a tick no plugin that samples it reads cells of, the organisms are taken from the delta
     * directly; otherwise the stateful decoder reconstructs the cells, reusing its state for
     * sequential forward access.
     *
     * @param chunk The chunk to process
     */
    private void processChunkTicks(TickDataChunk chunk) throws ChunkCorruptedException {
        String runId = chunk.getSimulationRunId();

        // Process snapshot first (always has full environment data). Routing it through the
        // decoder loads its cells into the decoder's state, which is where plugins read them -
        // and is what the deltas that follow build upon anyway.
        TickData snapshot = chunk.getSnapshot();
        if (decoder != null) {
            TickData snapshotTick = decoder.decompressTickCellsInState(chunk, snapshot.getTickNumber());
            processTickForPlugins(snapshotTick, decoder.getCellState());
        } else {
            processTickForPlugins(snapshot, null);
        }

        for (TickDelta delta : chunk.getDeltasList()) {
            long tickNumber = delta.getTickNumber();

            boolean anyPluginNeedsThisTick = false;
            boolean needsEnvironmentForThisTick = false;
            for (PluginTable table : tables) {
                if (tickNumber % table.interval() == 0) {
                    anyPluginNeedsThisTick = true;
                    if (table.plugin().needsEnvironmentData()) {
                        needsEnvironmentForThisTick = true;
                        break;
                    }
                }
            }
            if (!anyPluginNeedsThisTick) {
                continue;
            }

            if (needsEnvironmentForThisTick && decoder != null) {
                // Reconstruct the environment, but leave the cells in the decoder's state: the
                // plugins that read them do so once, so packing them into the message is waste.
                TickData fullTick = decoder.decompressTickCellsInState(chunk, tickNumber);
                processTickForPlugins(fullTick, decoder.getCellState());
            } else {
                processTickForPlugins(createLightweightTickData(runId, delta), null);
            }

            // Yield after each delta to prevent system freezing during heavy chunk processing
            Thread.yield();
        }
    }

    /**
     * Creates a lightweight TickData with only organism data (no environment).
     * <p>
     * Used for plugins that don't need environment data, avoiding expensive decompression.
     */
    private TickData createLightweightTickData(String runId, TickDelta delta) {
        return TickData.newBuilder()
                .setSimulationRunId(runId)
                .setTickNumber(delta.getTickNumber())
                .setCaptureTimeMs(delta.getCaptureTimeMs())
                // Note: CellColumns is empty - plugins that need it should declare needsEnvironmentData()
                .addAllOrganisms(delta.getOrganismsList())
                .setTotalOrganismsCreated(delta.getTotalOrganismsCreated())
                .setTotalUniqueGenomes(delta.getTotalUniqueGenomes())
                .setRngState(delta.getRngState())
                .addAllPluginStates(delta.getPluginStatesList())
                .build();
    }

    /**
     * Hands one recorded tick to every plugin that samples it and has not failed since the last
     * commit, and holds the rows it returns.
     */
    private void processTickForPlugins(TickData tick, ICellStateSource cells) {
        long tickNumber = tick.getTickNumber();
        for (PluginTable table : tables) {
            if (tickNumber % table.interval() != 0 || failedTables.containsKey(table)) {
                continue;
            }
            try {
                List<Object[]> rows = table.plugin().extractRows(tick, cells);
                checkRows(table, rows, tickNumber);
                List<Object[]> pending = pendingRows.get(table);
                for (Object[] row : rows) {
                    // A plugin may hand out the same array for every recorded tick; the rows are
                    // held until the commit, so each keeps its own
                    pending.add(row.clone());
                }
            } catch (Exception e) {
                // Its table cannot be written in this commit; its rows are of no use any more
                failedTables.put(table, "at the recorded tick " + tickNumber + ": " + CauseChain.messages(e));
                pendingRows.get(table).clear();
            }
        }
    }

    /**
     * Refuses rows a plugin returned for a recorded tick that cannot stand in its table.
     *
     * @param table      The plugin and its table
     * @param rows       The rows the plugin returned for the recorded tick
     * @param tickNumber The recorded tick
     * @throws IllegalStateException if a row's tick is not the recorded tick
     */
    private static void checkRows(PluginTable table, List<Object[]> rows, long tickNumber) {
        for (Object[] row : rows) {
            Object tick = row.length > 0 ? row[0] : null;
            if (!(tick instanceof Number number) || number.longValue() != tickNumber) {
                throw new IllegalStateException("Metric '" + table.tableId() + "' returned a row of table '"
                    + table.tableId() + "' with the tick " + tick + " for the recorded tick " + tickNumber);
            }
        }
    }

    /**
     * The relevance the chunks of this run are read with, or {@link ITickRelevance#EVERYTHING} when
     * the run's layout cannot be vouched for.
     * <p>
     * Built once per run, since it depends only on the run's recording layout and the configured
     * plugins.
     */
    private ITickRelevance tickRelevance = ITickRelevance.EVERYTHING;

    /**
     * Builds the relevance for this run from the configured plugins.
     * <p>
     * Without plugins there is nothing to narrow down, so everything is read.
     *
     * @return the relevance to read this run's chunks with
     */
    private ITickRelevance buildTickRelevance() {
        if (plugins.isEmpty()) {
            return ITickRelevance.EVERYTHING;
        }

        List<Long> organismIntervals = new ArrayList<>();
        List<Long> cellIntervals = new ArrayList<>();
        for (IAnalyticsPlugin plugin : plugins) {
            long interval = plugin.getTickInterval();
            if (plugin.needsEnvironmentData()) {
                cellIntervals.add(interval);
            } else {
                organismIntervals.add(interval);
            }
        }
        return new AnalyticsTickRelevance(organismIntervals, cellIntervals);
    }

    /**
     * {@inheritDoc}
     * <p>
     * Reads with the run's relevance, so the payload of recordings no plugin consumes is never
     * turned into objects.
     */
    @Override
    protected void readAndProcessChunks(StoragePath path, String messageId) throws Exception {
        storage.forEachChunk(path, getChunkFieldFilter(), tickRelevance, chunk -> {
            processChunk(chunk);
            onChunkStreamed(messageId, chunk.getTickCount());
        });
    }

    private DeltaCodec.Decoder createDecoder() {
        SimulationMetadata metadata = getMetadata();
        if (metadata == null || metadata.getResolvedConfigJson().isEmpty()) {
            throw new IllegalStateException(
                "Cannot decode environment data: the run metadata carries no resolved configuration, "
                + "so the environment shape is unknown. Every run written by SimulationEngine has one.");
        }
        long totalCellsLong = 1L;
        for (int dim : MetadataConfigHelper.getEnvironmentShape(metadata)) {
            totalCellsLong *= dim;
        }
        // DeltaCodec.Decoder uses int arrays, so environments > 2.1B cells are not supported
        if (totalCellsLong > Integer.MAX_VALUE) {
            throw new IllegalStateException(
                "Environment too large for delta decoding: " + totalCellsLong + " cells exceeds Integer.MAX_VALUE. " +
                "Reduce environment dimensions.");
        }
        return new DeltaCodec.Decoder((int) totalCellsLong);
    }

    /**
     * Context implementation passed to plugins.
     */
    private class AnalyticsContextImpl implements IAnalyticsContext {
        private final String runId;

        AnalyticsContextImpl(String runId) {
            this.runId = runId;
        }

        @Override
        public SimulationMetadata getMetadata() {
            return AnalyticsIndexer.this.getMetadata();
        }

        @Override
        public String getRunId() {
            return runId;
        }
    }

    // ==================== IMemoryEstimatable ====================

    /**
     * {@inheritDoc}
     * <p>
     * The rows of every table are held until a commit, which covers {@code insert-batch-size}
     * chunks and so {@code insert-batch-size} times the simulation ticks of a chunk. Each plugin
     * states the most rows it returns for that span ({@link IAnalyticsPlugin#maxRowsIn}); the
     * estimate adds up those bounds, each row at the heap the types of its
     * columns take ({@link IAnalyticsPlugin#columnTypes}).
     */
    @Override
    public List<MemoryEstimate> estimateWorstCaseMemory(SimulationParameters params) {
        List<MemoryEstimate> estimates = new ArrayList<>();

        // 1. Streaming: one parsed chunk at a time
        long bytesPerChunk = params.estimateBytesPerChunk();
        estimates.add(new MemoryEstimate(
            serviceName,
            bytesPerChunk,
            String.format("1 parsed chunk <= %s (streaming, no buffering)",
                SimulationParameters.formatBytes(bytesPerChunk)),
            MemoryEstimate.Category.SERVICE_BATCH
        ));

        // 2. The rows of every table held until a commit, over insert-batch-size chunks
        int insertBatchSize = getInsertBatchSize();
        long commitTicks = (long) insertBatchSize * params.simulationTicksPerChunk();
        long heldRowBytes = 0;
        for (IAnalyticsPlugin plugin : plugins) {
            heldRowBytes += plugin.maxRowsIn(params, commitTicks) * estimateRowBytes(plugin.columnTypes(params));
        }
        estimates.add(new MemoryEstimate(
            serviceName + " (rows)",
            heldRowBytes,
            String.format("rows held until a commit of %d chunks (%d ticks): the bounds the %d plugins state for"
                + " those ticks", insertBatchSize, commitTicks, plugins.size()),
            MemoryEstimate.Category.SERVICE_BATCH
        ));

        // 3. MutableCellState for delta decompression (2 int[] arrays: moleculeData + ownerIds)
        long envTotalCells = params.totalCells();
        long mutableCellStateBytes = envTotalCells * 8L;  // 2 int arrays × 4 bytes = 8 bytes/cell
        estimates.add(new MemoryEstimate(
            serviceName + " (decompression)",
            mutableCellStateBytes,
            String.format("MutableCellState: %d cells x 8 bytes (2 int[] arrays)", envTotalCells),
            MemoryEstimate.Category.SERVICE_BATCH
        ));

        // 4. Plugin-specific internal state estimates
        for (IAnalyticsPlugin plugin : plugins) {
            estimates.addAll(plugin.estimateWorstCaseMemory(params));
        }

        return estimates;
    }

    /**
     * Estimates the heap one held row takes: its object array and its boxed values.
     *
     * @param columnTypes The types of the row's columns
     * @return Estimated bytes per row
     */
    private static long estimateRowBytes(List<ColumnType> columnTypes) {
        long bytes = ROW_ARRAY_BYTES;
        for (ColumnType type : columnTypes) {
            bytes += switch (type) {
                case VARCHAR -> TEXT_VALUE_BYTES;
                case BIGINT, INTEGER, DOUBLE, BOOLEAN -> BOXED_VALUE_BYTES;
            };
        }
        return bytes;
    }
}
