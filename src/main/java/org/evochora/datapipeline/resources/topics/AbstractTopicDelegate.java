package org.evochora.datapipeline.resources.topics;

import org.evochora.datapipeline.api.resources.IWrappedResource;
import org.evochora.datapipeline.api.resources.topics.ISimulationRunAwareTopic;
import org.evochora.datapipeline.resources.AbstractResource;
import org.evochora.datapipeline.utils.monitoring.SlidingWindowCounter;
import org.evochora.util.ConfigReader;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * Abstract base class for all topic delegates (readers and writers).
 * <p>
 * This class provides type-safe access to the parent topic resource and integrates
 * with {@link AbstractResource} for error tracking, metrics, and health monitoring.
 * <p>
 * <strong>Type Safety:</strong>
 * The generic parameter {@code <P>} ensures compile-time type safety when accessing
 * parent resource methods.
 * <p>
 * <strong>Error Tracking:</strong>
 * Delegates track their own errors independently from the parent resource. Use
 * {@link #recordError(String, String, String)} for delegate-specific errors.
 * <p>
 * <strong>Metrics:</strong>
 * Delegates override {@link #addCustomMetrics(Map)} to expose parent's aggregate
 * metrics plus their own delegate-specific metrics.
 * <p>
 * <strong>Consumer Group (Readers Only):</strong>
 * A reader delegate takes its consumer group from the settings of its binding, see {@link
 * AbstractTopicDelegateReader}. Writer delegates do not use consumer groups.
 * <p>
 * <strong>Simulation Run Awareness:</strong>
 * Implements {@link ISimulationRunAwareTopic} to store the simulation run ID and provide
 * access to subclasses via {@link #getSimulationRunId()}. Subclasses can override
 * {@link #onSimulationRunSet(String)} to perform run-specific initialization.
 *
 * @param <P> The parent topic resource type.
 */
public abstract class AbstractTopicDelegate<P extends AbstractTopicResource<?, ?>> extends AbstractResource implements IWrappedResource, ISimulationRunAwareTopic, AutoCloseable {

    /**
     * The settings every topic delegate has, read from the settings of the binding.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    static final class Settings {

        /** The keys of these settings, with which the keys of a reader begin. */
        static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
        private static final String METRICS_WINDOW = KEYS.add("metrics-window");

        /** The milliseconds over which the metrics average, where the binding names them; whole seconds, at least one. */
        private final Optional<Long> metricsWindowMs;

        /**
         * Reads the settings from the settings of the binding.
         *
         * @param reader the reader of the block
         * @throws org.evochora.util.InvalidConfigurationException if a setting is of the wrong type or out of its
         *                                       range; the message names the setting
         */
        Settings(ConfigReader reader) {
            metricsWindowMs = reader.optional(METRICS_WINDOW,
                key -> reader.requiredDuration(key, TimeUnit.SECONDS, 1000, SlidingWindowCounter.MAX_WINDOW_MS));
        }
    }

    /** Topic resource this delegate belongs to; it owns the transport and the aggregate counters this delegate contributes to. */
    protected final P parent;

    /** The milliseconds over which this delegate averages its throughput: the window of its binding, or that of the topic. */
    final long metricsWindowMs;
    
    /**
     * The simulation run ID for this delegate.
     * Set via {@link #setSimulationRun(String)} before sending/reading messages.
     */
    private String simulationRunId;
    
    /**
     * Creates a new topic delegate.
     *
     * @param parent The parent topic resource.
     * @param settings The settings of the binding every topic delegate has.
     */
    AbstractTopicDelegate(P parent, Settings settings) {
        super(parent.getResourceName());
        this.parent = parent;
        this.metricsWindowMs = settings.metricsWindowMs.orElse(parent.metricsWindowMs());
    }
    
    @Override
    public final void setSimulationRun(String simulationRunId) throws InterruptedException {
        if (simulationRunId == null || simulationRunId.isBlank()) {
            throw new IllegalArgumentException("Simulation run ID must not be null or blank");
        }

        // The parent sets itself up for the run first: delegates only switch to what it has prepared
        parent.setSimulationRun(simulationRunId);

        applySimulationRun(simulationRunId);
    }

    /**
     * Has this delegate take the run on, once. The run counts as taken on only when the
     * delegate's own setup has succeeded; until then the delegate does not work for the run, and
     * naming the run again tries the setup again.
     *
     * @param simulationRunId the run the parent has been set up for
     */
    final synchronized void applySimulationRun(String simulationRunId) {
        if (simulationRunId.equals(this.simulationRunId)) {
            return;
        }
        onSimulationRunSet(simulationRunId);
        this.simulationRunId = simulationRunId;
    }
    
    /**
     * Returns the simulation run ID for this delegate.
     * <p>
     * Subclasses can use this to access the run ID for schema selection, path construction, etc.
     *
     * @return The simulation run ID, or null if not yet set.
     */
    protected final String getSimulationRunId() {
        return simulationRunId;
    }
    
    /**
     * Template method called after {@link #setSimulationRun(String)} is invoked.
     * <p>
     * Subclasses can override this to switch the delegate to the messages of the run, using what
     * the parent resource has prepared for it.
     * <p>
     * Default implementation is a no-op.
     *
     * @param simulationRunId The simulation run ID (never null or blank).
     */
    protected void onSimulationRunSet(String simulationRunId) {
        // Default: no-op (subclasses override as needed)
    }
    
    /**
     * Returns the topic resource this delegate was created from.
     * <p>
     * The delegate does not own the parent: closing the delegate leaves the topic resource and the
     * other delegates bound to it untouched.
     *
     * @return the parent topic resource, never null
     */
    public final AbstractResource getWrappedResource() {
        return parent;
    }
    
    /**
     * Closes this delegate and takes it off its topic resource, which then neither keeps nor
     * closes it again.
     * <p>
     * A delegate belongs to one service. It is closed when that service's instance is discarded,
     * or with the topic resource, whichever comes first.
     *
     * @throws Exception if releasing what the delegate holds fails; the delegate is taken off its
     *                   topic resource all the same
     */
    @Override
    public final void close() throws Exception {
        try {
            closeDelegate();
        } finally {
            parent.delegateClosed(this);
        }
    }

    /**
     * Releases what this delegate holds of the underlying transport: its session, its statements,
     * its connection.
     *
     * @throws Exception if releasing fails
     */
    protected abstract void closeDelegate() throws Exception;

    @Override
    protected void addCustomMetrics(Map<String, Number> metrics) {
        super.addCustomMetrics(metrics);
        
        // Include parent's aggregate metrics (type-safe access!)
        metrics.put("parent_messages_published", parent.messagesPublished.get());
        metrics.put("parent_messages_received", parent.messagesReceived.get());
        metrics.put("parent_messages_acknowledged", parent.messagesAcknowledged.get());
    }
}

