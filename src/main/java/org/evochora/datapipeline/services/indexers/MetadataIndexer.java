package org.evochora.datapipeline.services.indexers;

import com.typesafe.config.Config;
import org.evochora.datapipeline.api.contracts.MetadataInfo;
import org.evochora.datapipeline.api.contracts.SimulationMetadata;
import org.evochora.datapipeline.api.resources.database.IResourceSchemaAwareMetadataWriter;
import org.evochora.datapipeline.api.resources.storage.StoragePath;
import org.evochora.datapipeline.api.services.Ports;
import org.evochora.datapipeline.api.services.Ports.Port;
import org.evochora.datapipeline.api.services.ServiceBindings;
import org.evochora.datapipeline.api.services.ServiceBindings.BoundPorts;
import org.evochora.datapipeline.utils.BuildRevisionCheck;
import org.evochora.util.ConfigReader;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * An indexer service responsible for indexing simulation metadata to the database.
 * <p>
 * This service subscribes to the metadata-topic and receives instant notifications
 * when metadata is written to storage by MetadataPersistenceService. This eliminates
 * the need for polling and enables event-driven metadata indexing.
 * <p>
 * <strong>One-Shot Pattern:</strong> Processes a single metadata notification and stops.
 *
 * @param <ACK> The acknowledgment token type (implementation-specific, e.g., H2's AckToken)
 */
public class MetadataIndexer<ACK> extends AbstractIndexer<MetadataInfo, ACK> {

    /** The ports of this service. */
    private static final Ports PORTS = new Ports(AbstractIndexer.PORTS);
    private static final Port<IResourceSchemaAwareMetadataWriter> DATABASE =
        PORTS.add("database", IResourceSchemaAwareMetadataWriter.class);

    /**
     * The settings of a {@link MetadataIndexer}, read from its {@code settings} block. Every setting is
     * required, except for the run to index; the shipped values stand in {@code reference.conf}.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    private static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys(AbstractIndexer.Settings.KEYS);
        private static final String TOPIC_POLL_TIMEOUT = KEYS.add("topic-poll-timeout");

        /** The milliseconds the indexer waits for the metadata notification before it fails. */
        private final long topicPollTimeoutMs;

        /** The settings every indexer has. */
        private final AbstractIndexer.Settings base;

        /**
         * Reads the settings from the block of the service.
         *
         * @param reader the reader of the block
         * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, of the wrong type or out
         *                                       of its range; the message names the setting
         */
        private Settings(ConfigReader reader) {
            topicPollTimeoutMs = reader.requiredDuration(TOPIC_POLL_TIMEOUT, 0);
            base = new AbstractIndexer.Settings(reader);
        }
    }

    private final IResourceSchemaAwareMetadataWriter database;
    private final long topicPollTimeoutMs;
    
    // Metrics
    private final AtomicLong metadataIndexed = new AtomicLong(0);
    private final AtomicLong metadataFailed = new AtomicLong(0);

    /**
     * Constructs the metadata indexer from its settings and resolves the database resource.
     *
     * @param name      The name of the service instance.
     * @param settings  The settings of the indexer, as {@link Settings} reads them.
     * @param bindings the bindings of the service, which this constructor binds to its ports
     * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, unknown or of the wrong type,
     *                                       or a port the service needs is not bound
     */
    public MetadataIndexer(String name, Config settings, ServiceBindings bindings) {
        this(name, new Settings(ConfigReader.ofEntry(settings, Settings.KEYS)), bindings.bind(PORTS));
    }

    private MetadataIndexer(String name, Settings settings, BoundPorts ports) {
        super(name, settings.base, ports);
        this.database = required(DATABASE);
        this.topicPollTimeoutMs = settings.topicPollTimeoutMs;
    }

    @Override
    protected void indexRun(String runId) throws Exception {
        // Check if metadata already exists in database (resume mode scenario)
        try (IResourceSchemaAwareMetadataWriter db = database) {
            if (db.hasMetadata(runId)) {
                log.debug("Metadata already indexed for run: {} - skipping (resume mode)", runId);
                return;
            }
        }

        log.debug("Waiting for metadata notification for run: {} (timeout: {}ms)", runId, topicPollTimeoutMs);

        // Note: topic.setSimulationRun() already called by AbstractIndexer.discoverRunId()

        // Poll for metadata notification with timeout
        var message = topic.poll(topicPollTimeoutMs, TimeUnit.MILLISECONDS);

        if (message == null) {
            metadataFailed.incrementAndGet();
            log.error("Metadata notification did not arrive within {}ms for run: {}", topicPollTimeoutMs, runId);
            throw new TimeoutException("Metadata notification did not arrive within " + topicPollTimeoutMs
                + "ms for run: " + runId);
        }
        
        MetadataInfo info = message.payload();
        log.debug("Received metadata notification, reading from storage: {}", info.getStoragePath());
        
        // Read metadata from storage
        StoragePath storagePath = StoragePath.of(info.getStoragePath());
        SimulationMetadata metadata = storage.readMessage(storagePath, SimulationMetadata.parser());
        BuildRevisionCheck.warnIfWrittenByAnotherBuild(metadata, log);
        
        // Index metadata to database
        setShutdownPhase(ShutdownPhase.PROCESSING);
        try (IResourceSchemaAwareMetadataWriter db = database) {
            db.insertMetadata(metadata);
            metadataIndexed.incrementAndGet();
            log.debug("Successfully indexed metadata for run: {}, service stopping", runId);
        } catch (Exception e) {
            metadataFailed.incrementAndGet();
            throw e;
        } finally {
            setShutdownPhase(ShutdownPhase.WAITING);
        }

        // Acknowledge message after successful processing
        topic.ack(message);
        log.debug("Acknowledged metadata notification for {}", info.getStoragePath());
    }

    @Override
    protected void addCustomMetrics(Map<String, Number> metrics) {
        super.addCustomMetrics(metrics);
        
        metrics.put("metadata_indexed", metadataIndexed.get());
        metrics.put("metadata_failed", metadataFailed.get());
    }
}