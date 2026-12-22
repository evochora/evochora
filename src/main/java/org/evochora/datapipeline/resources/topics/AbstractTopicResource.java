package org.evochora.datapipeline.resources.topics;

import com.google.protobuf.Message;
import org.evochora.datapipeline.api.resources.IContextualResource;
import org.evochora.datapipeline.api.resources.IWrappedResource;
import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.api.resources.topics.ISimulationRunAwareTopic;
import org.evochora.datapipeline.api.resources.topics.ITopicReader;
import org.evochora.datapipeline.api.resources.topics.ITopicWriter;
import org.evochora.datapipeline.resources.AbstractResource;
import org.evochora.datapipeline.utils.monitoring.SlidingWindowCounter;
import org.evochora.util.ConfigReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Abstract base class for all topic resource implementations.
 * <p>
 * This class provides the Template Method pattern for creating reader and writer delegates,
 * so that every topic implementation creates, tracks and closes them in the same way.
 * <p>
 * <strong>Delegate Pattern:</strong>
 * Topics use delegate classes (not inner classes) because each delegate instance needs its own state:
 * <ul>
 *   <li><strong>Readers:</strong> Each has its own consumer group and read position</li>
 *   <li><strong>Writers:</strong> Each tracks its own send metrics per service</li>
 * </ul>
 * <p>
 * Delegates extend {@link AbstractTopicDelegate} (which extends {@link AbstractResource}) to inherit:
 * <ul>
 *   <li>{@link AbstractResource#recordError(String, String, String)} - delegate-specific errors</li>
 *   <li>{@link AbstractResource#addCustomMetrics(Map)} - delegate-specific metrics</li>
 *   <li>{@link AbstractResource#isHealthy()} - delegate-specific health</li>
 *   <li>Type-safe access to parent resource via generic parameter {@code <P>}</li>
 * </ul>
 * <p>
 * <strong>Lifecycle Management:</strong>
 * The parent resource tracks all active delegates and closes them on shutdown.
 * <p>
 * <strong>Aggregate Metrics:</strong>
 * The parent resource maintains aggregate metrics (messagesPublished, messagesReceived, messagesAcknowledged)
 * across ALL delegates. Individual delegates also track their own per-service metrics.
 * <p>
 * <strong>Simulation Run Awareness:</strong>
 * This class implements {@link ISimulationRunAwareTopic} and automatically propagates the simulation run ID
 * to all delegates when {@link #setSimulationRun(String)} is called. Subclasses can override
 * {@link #onSimulationRunSet(String)} to prepare whatever keeps the messages of that run.
 * <p>
 * <strong>Subclass Responsibilities:</strong>
 * Implement {@link #createReaderDelegate(ResourceContext)} and {@link #createWriterDelegate(ResourceContext)}
 * to provide the readers and writers of the implementation, and hand the {@link Settings} every topic
 * resource has to the constructor.
 *
 * @param <T> The message type (must be a Protobuf {@link Message}).
 * @param <ACK> The acknowledgment token type, chosen by the implementation.
 */
abstract class AbstractTopicResource<T extends Message, ACK> extends AbstractResource implements IContextualResource, ISimulationRunAwareTopic, AutoCloseable {
    
    /**
     * The settings every topic resource has. They are required; the shipped values stand in
     * {@code reference.conf}.
     */
    static final class Settings {

        /** The keys of these settings, with which the keys of an implementation begin. */
        static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
        private static final String METRICS_WINDOW_SECONDS = KEYS.add("metrics-window-seconds");

        /**
         * The seconds over which the throughput metrics are averaged, where a binding names no window
         * of its own; at least 1.
         */
        final int metricsWindowSeconds;

        /**
         * Reads these settings from the block of an implementation.
         *
         * @param reader the reader of the block
         * @throws IllegalArgumentException if a setting is missing or out of its range; the message
         *                                  names the setting
         * @throws com.typesafe.config.ConfigException.WrongType if a setting has the wrong type
         */
        Settings(ConfigReader reader) {
            metricsWindowSeconds = reader.requiredInt(METRICS_WINDOW_SECONDS, 1);
        }
    }

    private static final Logger log = LoggerFactory.getLogger(AbstractTopicResource.class);
    
    // Delegate lifecycle management
    /**
     * Delegates created from this resource, closed one after another when this resource is closed.
     * A concurrent set, because delegates may be created from several service threads.
     */
    protected final Set<AutoCloseable> activeDelegates = ConcurrentHashMap.newKeySet();
    
    // Simulation run awareness
    private volatile String simulationRunId = null;

    /** Held by the caller that sets the topic up for the run; the others wait for it, and can be interrupted. */
    private final ReentrantLock runLock = new ReentrantLock();

    /** Whether every delegate that existed when the run was named has taken it on. Guarded by {@link #runLock}. */
    private boolean delegatesHaveTheRun;
    
    // Aggregate metrics (across ALL delegates/services)
    /** Messages published across all writer delegates, reported as the {@code messages_published} metric. */
    protected final AtomicLong messagesPublished = new AtomicLong(0);
    /** Messages claimed across all reader delegates, reported as the {@code messages_received} metric. */
    protected final AtomicLong messagesReceived = new AtomicLong(0);
    /** Messages acknowledged across all reader delegates, reported as the {@code messages_acknowledged} metric. */
    protected final AtomicLong messagesAcknowledged = new AtomicLong(0);
    /** Deliveries of a message no reader delegate could unpack, reported as the {@code unreadable_messages} metric. */
    protected final AtomicLong unreadableMessages = new AtomicLong(0);
    /** Sliding-window counter of publications; the {@code write_throughput_per_sec} metric reports its rate over the topic's metrics window. */
    protected final SlidingWindowCounter writeThroughput;
    /** Sliding-window counter of claims; the {@code read_throughput_per_sec} metric reports its rate over the topic's metrics window. */
    protected final SlidingWindowCounter readThroughput;

    /** The seconds over which the throughput metrics are averaged, where a binding names no window of its own. */
    private final int metricsWindowSeconds;
    
    /**
     * Creates the part every topic resource shares.
     *
     * @param name The resource name.
     * @param settings The settings every topic resource has.
     */
    protected AbstractTopicResource(String name, Settings settings) {
        super(name);
        this.metricsWindowSeconds = settings.metricsWindowSeconds;
        this.writeThroughput = new SlidingWindowCounter(metricsWindowSeconds);
        this.readThroughput = new SlidingWindowCounter(metricsWindowSeconds);
    }

    /**
     * The window over which a delegate averages its throughput: the binding's URI parameter
     * {@code metricsWindowSeconds}, or the window of this topic where the binding names none.
     *
     * @param context the binding
     * @return the window in seconds
     * @throws IllegalArgumentException if the binding's parameter is no positive whole number
     */
    int bindingWindowSeconds(ResourceContext context) {
        return context.positiveIntParameter("metricsWindowSeconds").orElse(metricsWindowSeconds);
    }
    
    /**
     * Creates a reader delegate for the specified context.
     * <p>
     * Template method - subclasses must implement this to return technology-specific readers.
     * <p>
     * The returned delegate MUST:
     * <ul>
     *   <li>Extend {@link AbstractTopicDelegateReader}</li>
     *   <li>Implement {@link ITopicReader}</li>
     *   <li>Implement {@link AutoCloseable}</li>
     *   <li>Extract consumer group from {@code context.parameters().get("consumerGroup")}</li>
     * </ul>
     *
     * @param context The resource context (includes consumerGroup parameter).
     * @return The reader delegate.
     * @throws IllegalArgumentException if consumerGroup parameter is missing or invalid.
     */
    protected abstract ITopicReader<T, ACK> createReaderDelegate(ResourceContext context);
    
    /**
     * Creates a writer delegate for the specified context.
     * <p>
     * Template method - subclasses must implement this to return technology-specific writers.
     * <p>
     * The returned delegate MUST:
     * <ul>
     *   <li>Extend {@link AbstractTopicDelegateWriter}</li>
     *   <li>Implement {@link ITopicWriter}</li>
     *   <li>Implement {@link AutoCloseable}</li>
     * </ul>
     *
     * @param context The resource context.
     * @return The writer delegate.
     */
    protected abstract ITopicWriter<T> createWriterDelegate(ResourceContext context);
    
    @Override
    public final IWrappedResource getWrappedResource(ResourceContext context) {
        if (context.usageType() == null) {
            throw new IllegalArgumentException(String.format(
                "Topic resource '%s' requires a usageType in the binding URI. " +
                "Expected format: 'usageType:%s' where usageType is one of: topic-write, topic-read",
                getResourceName(), getResourceName()));
        }
        
        IWrappedResource delegate = switch (context.usageType()) {
            case "topic-write" -> (IWrappedResource) createWriterDelegate(context);
            case "topic-read" -> (IWrappedResource) createReaderDelegate(context);
            default -> throw new IllegalArgumentException(String.format(
                "Unsupported usage type '%s' for topic resource '%s'. Supported: topic-write, topic-read",
                context.usageType(), getResourceName()));
        };
        
        // Track delegate for lifecycle management
        if (delegate instanceof AutoCloseable) {
            activeDelegates.add((AutoCloseable) delegate);
        }
        
        // Auto-inherit simulation run ID if parent already has it set
        // This supports both orderings:
        // 1) setSimulationRun() → createDelegate() → auto-inherit
        // 2) createDelegate() → setSimulationRun() → propagate (handled in setSimulationRun)
        if (simulationRunId != null && delegate instanceof ISimulationRunAwareTopic aware) {
            try {
                aware.setSimulationRun(simulationRunId);
            } catch (InterruptedException | RuntimeException e) {
                // Nobody gets hold of a delegate that could not take the run on, so it is closed here
                AutoCloseable unusable = (AutoCloseable) delegate;
                activeDelegates.remove(unusable);
                try {
                    unusable.close();
                } catch (Exception closing) {
                    e.addSuppressed(closing);
                }
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted while binding to topic '" + getResourceName() + "'", e);
                }
                throw (RuntimeException) e;
            }
        }
        
        log.debug("Created delegate for topic '{}': type={}, service={}, runId={}",
            getResourceName(), context.usageType(), context.serviceName(), 
            simulationRunId != null ? simulationRunId : "not-set");
        
        return delegate;
    }
    
    @Override
    public final UsageState getUsageState(String usageType) {
        if (usageType == null) {
            throw new IllegalArgumentException("UsageType cannot be null for topic '" + getResourceName() + "'");
        }
        
        return switch (usageType) {
            case "topic-write" -> getWriteUsageState();
            case "topic-read" -> getReadUsageState();
            default -> throw new IllegalArgumentException(String.format(
                "Unsupported usage type '%s' for topic resource '%s'. Supported: topic-write, topic-read",
                usageType, getResourceName()));
        };
    }
    
    /**
     * Template method for subclasses to provide write usage state logic.
     *
     * @return The current write usage state.
     */
    protected abstract UsageState getWriteUsageState();
    
    /**
     * Template method for subclasses to provide read usage state logic.
     *
     * @return The current read usage state.
     */
    protected abstract UsageState getReadUsageState();
    
    @Override
    protected void addCustomMetrics(Map<String, Number> metrics) {
        super.addCustomMetrics(metrics);
        metrics.put("messages_published", messagesPublished.get());
        metrics.put("messages_received", messagesReceived.get());
        metrics.put("messages_acknowledged", messagesAcknowledged.get());
        metrics.put("unreadable_messages", unreadableMessages.get());
        metrics.put("write_throughput_per_sec", writeThroughput.getRate());
        metrics.put("read_throughput_per_sec", readThroughput.getRate());
    }
    
    /**
     * Records a message write operation.
     * <p>
     * Called by writer delegates after successful message publication.
     * Updates both counter and throughput metrics.
     * <p>
     * Subclasses may override to add implementation-specific metrics, but MUST call super.recordWrite().
     */
    protected void recordWrite() {
        messagesPublished.incrementAndGet();
        writeThroughput.recordCount();
    }
    
    /**
     * Records a message read operation.
     * <p>
     * Called by reader delegates after successful message claim.
     * Updates both counter and throughput metrics.
     * <p>
     * Subclasses may override to add implementation-specific metrics, but MUST call super.recordRead().
     */
    protected void recordRead() {
        messagesReceived.incrementAndGet();
        readThroughput.recordCount();
    }
    
    /**
     * Records a message acknowledgment.
     * <p>
     * Called by reader delegates after successful message acknowledgment.
     * Subclasses may override to add implementation-specific metrics, but MUST call super.recordAcknowledge().
     */
    protected void recordAcknowledge() {
        messagesAcknowledged.incrementAndGet();
    }

    /**
     * Records the delivery of a message that could not be unpacked.
     * <p>
     * Called by a reader delegate each time such a message is delivered to it. The message stays
     * unacknowledged, so a message that keeps being delivered is counted once per delivery.
     * <p>
     * O(1): a single {@link AtomicLong#incrementAndGet()}.
     */
    protected void recordUnreadableMessage() {
        unreadableMessages.incrementAndGet();
    }
    
    /**
     * Returns the current simulation run ID, or null if not yet set.
     *
     * @return The simulation run ID, or null.
     */
    public final String getSimulationRunId() {
        return simulationRunId;
    }
    
    @Override
    public final void setSimulationRun(String simulationRunId) throws InterruptedException {
        if (simulationRunId == null || simulationRunId.isBlank()) {
            throw new IllegalArgumentException("Simulation run ID must not be null or blank");
        }

        // One caller sets the topic up for the run, the others wait for it. A waiting caller can
        // be interrupted, which a caller waiting for a monitor cannot.
        runLock.lockInterruptibly();
        try {
            if (this.simulationRunId != null && !this.simulationRunId.equals(simulationRunId)) {
                throw new IllegalStateException(String.format(
                    "Cannot change simulation run ID from '%s' to '%s' for topic '%s'. " +
                    "Run ID is immutable once set.",
                    this.simulationRunId, simulationRunId, getResourceName()));
            }

            if (this.simulationRunId == null) {
                // Template method: Let subclass perform technology-specific setup
                onSimulationRunSet(simulationRunId);

                // Only now: a setup that failed or was interrupted is done again when the run is named again
                this.simulationRunId = simulationRunId;
            }

            // The delegates created before the run was named take it on now. One that fails
            // keeps the others from being marked done, so that naming the run again reaches it.
            if (!delegatesHaveTheRun) {
                applySimulationRunToDelegates(simulationRunId);
                delegatesHaveTheRun = true;
                log.debug("Simulation run '{}' set for topic '{}'", simulationRunId, getResourceName());
            }
        } finally {
            runLock.unlock();
        }
    }

    /**
     * Template method called after simulation run ID is set.
     * <p>
     * Subclasses override this to create whatever keeps the messages of the run apart from those
     * of other runs.
     * <p>
     * <strong>Note:</strong> This method is called BEFORE delegates are notified, so that what a
     * subclass creates here exists when its delegates switch to the run.
     *
     * <p>
     * An implementation waits here through a disturbance of what lies behind the topic, as the
     * contract of {@code setSimulationRun} says, and gives up only when it is interrupted.
     *
     * @param simulationRunId The simulation run ID.
     * @throws InterruptedException if interrupted while waiting through a disturbance
     */
    protected void onSimulationRunSet(String simulationRunId) throws InterruptedException {
        // Default: no-op. Subclasses override for technology-specific setup.
    }
    
    /**
     * Has the delegates that exist take the run on.
     * <p>
     * Delegates are created by the ServiceManager before a service names the run, so each of them
     * has to switch to the run once the topic is set up for it. A delegate that has taken the run
     * on already is left alone.
     *
     * @param simulationRunId the run the topic has been set up for
     */
    private void applySimulationRunToDelegates(String simulationRunId) {
        for (AutoCloseable delegate : activeDelegates) {
            if (delegate instanceof AbstractTopicDelegate<?> aware) {
                aware.applySimulationRun(simulationRunId);
            }
        }
    }

    /**
     * Takes a delegate that has been closed off the delegates this resource holds.
     *
     * @param delegate the closed delegate
     */
    void delegateClosed(AutoCloseable delegate) {
        activeDelegates.remove(delegate);
    }

    @Override
    public void close() throws Exception {
        if (!activeDelegates.isEmpty()) {
            log.debug("Closing {} delegates for topic '{}'", activeDelegates.size(), getResourceName());
        }
        
        // Close all active delegates
        for (AutoCloseable delegate : activeDelegates) {
            try {
                delegate.close();
            } catch (Exception e) {
                log.warn("Failed to close delegate for topic '{}': {}", getResourceName(), e.toString());
                recordError("DELEGATE_CLOSE_FAILED", "Failed to close delegate",
                    "Topic: " + getResourceName() + ", Cause: " + e);
            }
        }
        activeDelegates.clear();
    }
}

