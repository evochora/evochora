package org.evochora.datapipeline.services.indexers;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeoutException;

import org.evochora.datapipeline.api.resources.IResource;
import org.evochora.datapipeline.api.resources.database.ISchemaAwareDatabase;
import org.evochora.datapipeline.api.resources.storage.IResourceBatchStorageRead;
import org.evochora.datapipeline.api.resources.topics.IResourceTopicReader;
import org.evochora.datapipeline.api.resources.topics.ISimulationRunAwareTopic;
import org.evochora.datapipeline.api.services.Ports;
import org.evochora.datapipeline.api.services.Ports.Port;
import org.evochora.datapipeline.api.services.ServiceBindings.BoundPorts;
import org.evochora.datapipeline.services.AbstractService;
import org.evochora.util.ConfigReader;

import com.google.protobuf.Message;

/**
 * An abstract base class for indexer services that process data from a simulation run.
 * <p>
 * All indexers subscribe to a topic for event-driven notification and read data from storage.
 * This eliminates polling and enables instant processing when new data is available.
 * <p>
 * <strong>Resources:</strong>
 * <ul>
 *   <li>{@code storage} - Required: Storage backend for reading data files</li>
 *   <li>{@code topic} - Required: Topic for receiving notifications (must be named "topic")</li>
 * </ul>
 *
 * @param <T> The message type read from the topic (e.g., MetadataInfo, BatchInfo)
 * @param <ACK> The acknowledgment token type (implementation-specific, e.g., H2's AckToken)
 */
public abstract class AbstractIndexer<T extends Message, ACK> extends AbstractService {

    /** The ports every indexer has, with which the ports of an implementation begin. */
    static final Ports PORTS = new Ports();
    private static final Port<IResourceBatchStorageRead> STORAGE = PORTS.add("storage", IResourceBatchStorageRead.class);
    private static final Port<IResourceTopicReader<?, ?>> TOPIC = PORTS.add("topic", IResourceTopicReader.class);

    /**
     * The settings every indexer has. They are required, except for the run to index; the shipped
     * values stand in {@code reference.conf}.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    protected static final class Settings {

        /** The keys of these settings, with which the keys of an implementation begin. */
        static final ConfigReader.Keys KEYS = new ConfigReader.Keys(AbstractService.Settings.KEYS);
        private static final String RUN_ID = KEYS.add("run-id");
        private static final String POLL_INTERVAL = KEYS.add("poll-interval");
        private static final String MAX_POLL_DURATION = KEYS.add("max-poll-duration");

        /** The run to index; without one the indexer waits for a run that starts after it. */
        private final Optional<String> runId;

        /** The milliseconds between two looks into the storage while the indexer waits for a run. */
        private final long pollIntervalMs;

        /** The milliseconds the indexer waits for a run before it fails. */
        private final long maxPollDurationMs;

        /** The settings every service has. */
        private final AbstractService.Settings base;

        /**
         * Reads these settings from the block of an implementation.
         *
         * @param reader the reader of the block
         * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, of the wrong type or out
         *                                       of its range; the message names the setting
         */
        Settings(ConfigReader reader) {
            runId = reader.optional(RUN_ID, reader::requiredString);
            pollIntervalMs = reader.requiredDuration(POLL_INTERVAL, 1);
            maxPollDurationMs = reader.requiredDuration(MAX_POLL_DURATION, 0);
            base = new AbstractService.Settings(reader);
        }
    }

    /** Storage the run's data files are read from; bound for the lifetime of the service. */
    protected final IResourceBatchStorageRead storage;

    /**
     * Topic the indexer waits on for notifications that new data has arrived. Required, so an
     * indexer without one fails at construction rather than when it first waits.
     */
    protected final IResourceTopicReader<T, ACK> topic;

    private final String configuredRunId;
    private final long pollIntervalMs;
    private final long maxPollDurationMs;
    private final Instant indexerStartTime;

    /**
     * Returns the instant this indexer was constructed, which bounds run discovery from below so
     * that runs already present when the service started are ignored.
     *
     * @return the construction time of this indexer
     */
    protected Instant getIndexerStartTime() {
        return indexerStartTime;
    }

    /**
     * Binds the indexer to its storage and topic and takes the settings governing run discovery.
     * <p>
     * Neither resource is contacted here: discovery and indexing begin when the service thread
     * runs.
     *
     * @param name      resource name from the configuration
     * @param settings  the settings every indexer has
     * @param ports     the bound ports; {@code storage} and {@code topic} are required
     * @throws org.evochora.util.InvalidConfigurationException if one of the two is not bound
     */
    protected AbstractIndexer(String name, Settings settings, BoundPorts ports) {
        super(name, settings.base, ports);
        this.storage = required(STORAGE);
        
        @SuppressWarnings("unchecked")
        IResourceTopicReader<T, ACK> topicReader = (IResourceTopicReader<T, ACK>) required(TOPIC);
        this.topic = topicReader;
        
        this.configuredRunId = settings.runId.orElse(null);
        this.pollIntervalMs = settings.pollIntervalMs;
        this.maxPollDurationMs = settings.maxPollDurationMs;
        this.indexerStartTime = Instant.now();
    }

    /**
     * Determines which simulation run this indexer works on.
     * <p>
     * A configured run id is taken as given; it is checked against storage, and a run that storage
     * reports as absent is rejected. Should storage be unreachable at that moment, the check is
     * skipped and the configured id used unverified. Without a configured id, storage is polled
     * until a run started after {@link #getIndexerStartTime()} appears.
     *
     * @return the run id to index
     * @throws InterruptedException if the wait is interrupted
     * @throws TimeoutException     if no run appears within {@code max-poll-duration}
     */
    protected String discoverRunId() throws InterruptedException, TimeoutException {
        String runId = null;
        
        if (configuredRunId != null) {
            log.debug("Using configured runId: {}", configuredRunId);

            // Validate that the run actually exists in storage
            try {
                if (storage.findMetadataPath(configuredRunId).isEmpty()) {
                    throw new IllegalArgumentException(
                        "No simulation data found in storage for configured run-id: " + configuredRunId +
                        ". Verify that the run-id is correct.");
                }
            } catch (IOException e) {
                log.warn("Could not validate runId in storage: {}", e.getMessage());
                // Continue — storage may be temporarily unavailable
            }

            runId = configuredRunId;
        } else {
            log.debug("Discovering runId from storage (timestamp-based, after {})", indexerStartTime);
            long startTime = System.currentTimeMillis();

            while (!Thread.currentThread().isInterrupted()) {
                try {
                    List<String> runIds = storage.listRunIds(indexerStartTime);
                    if (!runIds.isEmpty()) {
                        runId = runIds.get(0);
                        log.debug("Discovered runId from storage: {}", runId);
                        break;
                    }

                    if (System.currentTimeMillis() - startTime > maxPollDurationMs) {
                        throw new TimeoutException("No simulation run appeared within " + maxPollDurationMs + "ms.");
                    }

                    Thread.sleep(pollIntervalMs);
                } catch (IOException e) {
                    log.debug("Error listing run IDs from storage, retrying: {}", e.getMessage());
                    Thread.sleep(pollIntervalMs);
                }
            }
            
            if (runId == null) {
                throw new InterruptedException("Run discovery interrupted.");
            }
        }
        
        // Set schema for all database resources of this indexer
        // This creates the schema if it doesn't exist and switches to it. It writes to the
        // database, so a stop must not interrupt it: H2 writes its file through an interruptible
        // channel, which an interrupt closes for every thread.
        // The topics are told the run in the same protected section. A topic may wait there for
        // a broker that cannot be reached, and a stop then takes effect only when the section's
        // grace period is over.
        // TODO: Take the topics out of the protected section, once a topic that writes to a
        //  database protects that write itself.
        setShutdownPhase(ShutdownPhase.PROCESSING);
        try {
            setSchemaForAllDatabaseResources(runId);
        } finally {
            setShutdownPhase(ShutdownPhase.WAITING);
        }
        
        return runId;
    }

    /**
     * Sets the schema for all schema-aware resources of this indexer.
     * <p>
     * Called automatically by discoverRunId() after run discovery.
     * Goes through what is bound to this indexer's ports and calls setSimulationRun() on:
     * <ul>
     *   <li>{@link ISchemaAwareDatabase} instances - creates schema if needed and sets it</li>
     *   <li>{@link ISimulationRunAwareTopic} instances - switches to schema-specific tables</li>
     * </ul>
     * <p>
     * Each indexer instance only sets schema for its own resources, not for other indexers.
     * <p>
     * <strong>Schema Creation:</strong> The schema is created automatically by
     * {@link org.evochora.datapipeline.resources.database.AbstractDatabaseWrapper#setSimulationRun(String)}
     * using idempotent CREATE SCHEMA IF NOT EXISTS.
     *
     * @param runId The simulation run ID
     */
    private void setSchemaForAllDatabaseResources(String runId) throws InterruptedException {
        for (IResource resource : boundObjects()) {
            if (resource instanceof ISchemaAwareDatabase database) {
                database.setSimulationRun(runId);
                log.debug("Set schema for database resource: {}", resource.getResourceName());
            }
            if (resource instanceof ISimulationRunAwareTopic boundTopic) {
                boundTopic.setSimulationRun(runId);
                log.debug("Set simulation run for topic resource: {}", resource.getResourceName());
            }
        }
    }

    /**
     * Indexes the given run. Called once; returning from it ends the service thread.
     *
     * @param runId the run discovered for this indexer
     * @throws Exception if indexing fails, which puts the service into its error state
     */
    protected abstract void indexRun(String runId) throws Exception;

    @Override
    protected void run() throws InterruptedException {
        String runId;
        
        // Phase 1: Discover run ID
        try {
            runId = discoverRunId();
        } catch (InterruptedException e) {
            log.debug("Run discovery interrupted during shutdown");
            throw e;
        } catch (TimeoutException e) {
            log.error("Run discovery timeout after {}ms", maxPollDurationMs);
            throw new RuntimeException("Run discovery timeout after " + maxPollDurationMs + "ms", e);  // Fatal → ERROR state
        } catch (Exception e) {
            throw new RuntimeException("Run discovery failed", e);  // Fatal → ERROR state
        }
        
        // Phase 2: Index the run
        try {
            indexRun(runId);
        } catch (InterruptedException e) {
            log.debug("Indexing interrupted during shutdown for run: {}", runId);
            throw e;
        } catch (TimeoutException e) {
            log.error("Indexing timeout for run: {}", runId);
            throw new RuntimeException("Indexing timeout for run: " + runId, e);  // Fatal → ERROR state
        } catch (Exception e) {
            throw new RuntimeException("Indexing failed for run: " + runId, e);  // Fatal → ERROR state
        }
    }
}