package org.evochora.datapipeline.services.indexers;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import org.evochora.datapipeline.api.contracts.SimulationMetadata;
import org.evochora.datapipeline.api.memory.IMemoryEstimatable;
import org.evochora.datapipeline.api.memory.MemoryEstimate;
import org.evochora.datapipeline.api.memory.SimulationParameters;
import org.evochora.datapipeline.api.resources.database.IResourceSchemaAwareEnvironmentDataWriter;
import org.evochora.datapipeline.api.resources.storage.StoragePath;
import org.evochora.datapipeline.api.services.Ports;
import org.evochora.datapipeline.api.services.Ports.Port;
import org.evochora.datapipeline.api.services.ServiceBindings;
import org.evochora.datapipeline.api.services.ServiceBindings.BoundPorts;
import org.evochora.datapipeline.utils.MetadataConfigHelper;
import org.evochora.runtime.model.EnvironmentProperties;
import org.evochora.util.ConfigReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.typesafe.config.Config;

/**
 * Indexes environment cell states from TickDataChunks for efficient spatial queries.
 * <p>
 * This indexer uses streaming raw-byte pass-through: chunks are read as raw protobuf
 * bytes and written directly to the database without parsing or re-serialization.
 * This eliminates the parse/serialize round-trip and reduces peak heap from ~10.5 GB
 * to ~25 MB (one raw chunk at a time).
 * <p>
 * <strong>Processing flow:</strong>
 * <ol>
 *   <li>Reads raw protobuf bytes via {@code storage.forEachRawChunk()}</li>
 *   <li>Passes bytes directly to {@code database.writeRawChunk()}</li>
 *   <li>Commits batch via {@code database.commitRawChunks()}</li>
 * </ol>
 * <p>
 * <strong>Delta Compression:</strong> Chunks are stored as-is without decompression.
 * Decompression is deferred to query time in the EnvironmentController, which uses
 * DeltaCodec to reconstruct individual ticks.
 * <p>
 * <strong>Organisms:</strong> Raw bytes include organism data. The read path
 * ({@code RowPerChunkStrategy.parseChunkForEnvironment}) strips organisms at the
 * wire level during queries.
 * <p>
 * <strong>Resources Required:</strong>
 * <ul>
 *   <li>{@code storage} - IBatchStorageRead for reading TickDataChunk batches</li>
 *   <li>{@code topic} - ITopicReader for batch notifications</li>
 *   <li>{@code metadata} - IMetadataReader for simulation metadata</li>
 *   <li>{@code database} - IEnvironmentDataWriter for writing chunks</li>
 * </ul>
 * <p>
 * <strong>Competing Consumers:</strong> Multiple instances can run in parallel
 * using the same consumer group. Topic distributes batches across instances,
 * and MERGE ensures idempotent writes even with concurrent access.
 *
 * @param <ACK> The acknowledgment token type (implementation-specific)
 */
public class EnvironmentIndexer<ACK> extends AbstractBatchIndexer<ACK> implements IMemoryEstimatable {

    /** The ports of this service. */
    private static final Ports PORTS = new Ports(AbstractBatchIndexer.PORTS);
    private static final Port<IResourceSchemaAwareEnvironmentDataWriter> DATABASE =
        PORTS.add("database", IResourceSchemaAwareEnvironmentDataWriter.class);

    /**
     * The settings of an {@link EnvironmentIndexer}, read from its {@code settings} block. Every setting is
     * required, except for the run to index and for {@code max-retries}, which belongs to the dead letter
     * queue; the shipped values stand in {@code reference.conf}.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    private static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys(AbstractBatchIndexer.Settings.KEYS);

        /** The settings every batch indexer has. */
        private final AbstractBatchIndexer.Settings base;

        /**
         * Reads the settings from the block of the service.
         *
         * @param reader the reader of the block
         * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, of the wrong type or out of
         *                                       its range; the message names the setting
         */
        private Settings(ConfigReader reader) {
            base = new AbstractBatchIndexer.Settings(reader);
        }
    }

    private static final Logger log = LoggerFactory.getLogger(EnvironmentIndexer.class);

    private final IResourceSchemaAwareEnvironmentDataWriter database;
    private EnvironmentProperties envProps;

    /**
     * Creates a new environment indexer.
     * <p>
     * Uses streaming raw-byte processing (no chunk buffering).
     *
     * @param name Service name (must not be null/blank)
     * @param settings The settings of the indexer, as {@link Settings} reads them
     * @param bindings the bindings of the service, which this constructor binds to its ports
     * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, unknown or out of its range,
     *                                       or a port the service needs is not bound
     */
    public EnvironmentIndexer(String name, Config settings, ServiceBindings bindings) {
        this(name, new Settings(ConfigReader.ofEntry(settings, Settings.KEYS)), bindings.bind(PORTS));
    }

    private EnvironmentIndexer(String name, Settings settings, BoundPorts ports) {
        super(name, settings.base, ports);
        this.database = required(DATABASE);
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
     * Prepares database tables for environment data storage.
     * <p>
     * Extracts environment properties from metadata and creates the environment_chunks table.
     * <strong>Idempotent:</strong> Safe to call multiple times (uses CREATE TABLE IF NOT EXISTS).
     *
     * @param runId The simulation run ID (schema already set by AbstractIndexer)
     * @throws Exception if table preparation fails
     */
    @Override
    protected void prepareTables(String runId) throws Exception {
        SimulationMetadata metadata = getMetadata();
        this.envProps = MetadataConfigHelper.environmentProperties(metadata);

        int dimensions = envProps.getWorldShape().length;
        database.createEnvironmentDataTable(dimensions);

        log.debug("Environment tables prepared: {} dimensions", dimensions);
    }

    /**
     * Reads raw chunks from storage and writes them directly to the database.
     * <p>
     * Overrides the default template method to use raw-byte pass-through:
     * chunks are never parsed into Java objects. Each raw chunk is passed
     * directly to the database strategy for compression and file writing.
     *
     * @param path Storage path of the batch file
     * @param messageId The id of the message that announced the batch, under which the batch is tracked
     * @throws Exception if read or write fails
     */
    @Override
    protected void readAndProcessChunks(StoragePath path, String messageId) throws Exception {
        storage.forEachRawChunk(path, rawChunk -> {
            database.writeRawChunk(rawChunk.firstTick(), rawChunk.lastTick(),
                                   rawChunk.tickCount(), rawChunk.samplingInterval(), rawChunk.data());
            onChunkStreamed(messageId, rawChunk.tickCount());
        });
    }

    /**
     * Not called — {@link #readAndProcessChunks} uses raw-byte pass-through instead.
     *
     * @throws UnsupportedOperationException always
     */
    @Override
    protected void processChunk(org.evochora.datapipeline.api.contracts.TickDataChunk chunk) {
        throw new UnsupportedOperationException(
            "EnvironmentIndexer uses raw-byte pass-through via readAndProcessChunks");
    }

    /**
     * Commits all raw chunks accumulated since the last commit.
     *
     * @throws Exception if commit fails
     */
    @Override
    protected void commitProcessedChunks() throws Exception {
        database.commitRawChunks();
    }

    // ==================== IMemoryEstimatable ====================

    /**
     * {@inheritDoc}
     * <p>
     * Estimates memory for the EnvironmentIndexer at worst-case.
     * <p>
     * Chunks are streamed as raw protobuf bytes without being parsed, one at a time. The database
     * compresses each chunk, writes it to its file at once and keeps only its tick range for the
     * commit, so no chunk is held until the commit and {@code insert-batch-size} does not change
     * the figure.
     * <p>
     * Peak heap is reached while a chunk is compressed: the raw chunk, the buffer the compressed
     * bytes are written into, and the copy of them that is returned. Each of the three is counted
     * as large as a raw chunk, as if compression achieved no reduction; this holds for every
     * configured compression, none included. Output that does not shrink at all, for which the
     * buffer would grow beyond the size of a chunk, is not assumed.
     */
    @Override
    public List<MemoryEstimate> estimateWorstCaseMemory(SimulationParameters params) {
        long bytesPerRawChunk = params.estimateSerializedBytesPerChunk();
        long peakBytes = Math.multiplyExact(3L, bytesPerRawChunk);

        String explanation = String.format(
            "1 raw chunk <= %s + compression buffer <= %s + returned copy <= %s"
                + " (streaming, no parse, no compression assumed)",
            SimulationParameters.formatBytes(bytesPerRawChunk),
            SimulationParameters.formatBytes(bytesPerRawChunk),
            SimulationParameters.formatBytes(bytesPerRawChunk));

        return List.of(
            new MemoryEstimate(serviceName, peakBytes, explanation,
                               MemoryEstimate.Category.SERVICE_BATCH)
        );
    }
}
