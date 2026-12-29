package org.evochora.datapipeline.services.indexers;

import com.typesafe.config.Config;
import org.evochora.datapipeline.api.contracts.TickDataChunk;
import org.evochora.datapipeline.api.services.Ports;
import org.evochora.datapipeline.api.services.ServiceBindings;
import org.evochora.datapipeline.api.services.ServiceBindings.BoundPorts;
import org.evochora.util.ConfigReader;

import java.util.EnumSet;
import java.util.Set;

/**
 * Test indexer for validating batch indexing infrastructure.
 * <p>
 * <strong>Scope:</strong>
 * <ul>
 *   <li>Extends {@link AbstractBatchIndexer} for batch processing</li>
 *   <li>Uses MetadataReadingComponent (waits for metadata before processing)</li>
 *   <li>Processes chunks from batch-topic</li>
 *   <li>Reads TickDataChunks from storage (length-delimited format)</li>
 *   <li>Logs chunk and tick counts (no database writes)</li>
 * </ul>
 * <p>
 * <strong>Purpose:</strong> Validate AbstractBatchIndexer infrastructure and component
 * system before implementing production indexers (EnvironmentIndexer, OrganismIndexer).
 * <p>
 * <strong>Thread Safety:</strong> This class is <strong>NOT thread-safe</strong>.
 * Each service instance must run in exactly one thread.
 *
 * @param <ACK> The acknowledgment token type (implementation-specific, e.g., H2's AckToken)
 */
public class DummyIndexer<ACK> extends AbstractBatchIndexer<ACK> {

    /** The ports of this service. */
    private static final Ports PORTS = new Ports(AbstractBatchIndexer.PORTS);

    /**
     * The settings of a {@link DummyIndexer}, read from its {@code settings} block. Every setting is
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

    private final long metadataPollIntervalMs;
    private final long metadataMaxPollDurationMs;

    /**
     * Creates a new DummyIndexer.
     *
     * @param name Service name (must not be null/blank)
     * @param settings The settings of the indexer, as {@link Settings} reads them
     * @param bindings the bindings of the service, which this constructor binds to its ports
     * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, unknown or out of its range,
     *                                       or a port the service needs is not bound
     */
    public DummyIndexer(String name, Config settings, ServiceBindings bindings) {
        this(name, new Settings(ConfigReader.ofEntry(settings, Settings.KEYS)), bindings.bind(PORTS));
    }

    private DummyIndexer(String name, Settings settings, BoundPorts ports) {
        super(name, settings.base, ports);
        this.metadataPollIntervalMs = settings.base.metadataPollIntervalMs;
        this.metadataMaxPollDurationMs = settings.base.metadataMaxPollDurationMs;
    }

    @Override
    protected Set<ComponentType> getRequiredComponents() {
        return EnumSet.of(ComponentType.METADATA);
    }

    @Override
    protected void processChunk(TickDataChunk chunk) {
        log.debug("Processed chunk: ticks=[{}-{}], tickCount={} (DummyIndexer: no DB writes)",
            chunk.getFirstTick(), chunk.getLastTick(), chunk.getTickCount());
    }

    @Override
    protected void commitProcessedChunks() {
        log.debug("Committed processed chunks (DummyIndexer: no-op)");
    }

    @Override
    protected void logStarted() {
        log.debug("DummyIndexer started: metadata=[pollInterval={}ms, maxPollDuration={}ms]",
            metadataPollIntervalMs, metadataMaxPollDurationMs);
    }
}
