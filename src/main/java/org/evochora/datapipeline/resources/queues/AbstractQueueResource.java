package org.evochora.datapipeline.resources.queues;

import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import org.evochora.datapipeline.api.resources.IContextualResource;
import org.evochora.datapipeline.api.resources.IWrappedResource;
import org.evochora.datapipeline.api.resources.OperationalError;
import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.api.resources.queues.IInputQueueResource;
import org.evochora.datapipeline.api.resources.queues.IOutputQueueResource;
import org.evochora.datapipeline.resources.AbstractResource;
import org.evochora.datapipeline.utils.monitoring.SlidingWindowCounter;
import org.evochora.util.ConfigReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Base class of every queue resource that services bind to in order to read from it or to write to it.
 * <p>
 * It hands a binding to the factory method of the implementation: {@link
 * #createConsumer(ResourceContext)} for one that requires an {@link IInputQueueResource}, {@link
 * #createProducer(ResourceContext)} for one that requires an {@link IOutputQueueResource}. What the
 * factory method returns and can be closed is remembered until it is closed; {@link #closeBindings()}
 * closes what is still open.
 * <p>
 * The consumer and the producer of a binding answer for their use of the queue with the
 * implementation's {@link #getReadUsageState()} and {@link #getWriteUsageState()}. The class also
 * reports the queue's throughput as {@code throughput_per_sec}: the messages an implementation counts with
 * {@link #recordThroughput()}, averaged over the metrics window of its settings.
 * <p>
 * What it needs from the settings is its {@link Settings}, which an implementation reads as a part of
 * its own.
 * <p>
 * <strong>Thread Safety:</strong> bindings may be created, closed and reported closed, and the
 * throughput counted and read, by several threads at once.
 *
 * @param <T> the type of the elements the queue holds
 */
abstract class AbstractQueueResource<T> extends AbstractResource implements IContextualResource {

    /**
     * The settings every queue resource has. They are required; the shipped values stand in
     * {@code reference.conf}.
     */
    static final class Settings {

        /** The keys of these settings, with which the keys of an implementation begin. */
        static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
        private static final String METRICS_WINDOW = KEYS.add("metrics-window");

        /**
         * The milliseconds over which the throughput metric is averaged, where a binding names no window of
         * its own; at least 1.
         */
        private final long metricsWindowMs;

        /**
         * Reads these settings from the block of an implementation.
         *
         * @param reader the reader of the block
         * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, of the wrong type or out of
         *                                       its range; the message names the setting
         */
        Settings(ConfigReader reader) {
            metricsWindowMs = reader.requiredDuration(METRICS_WINDOW, TimeUnit.SECONDS, 1000,
                SlidingWindowCounter.MAX_WINDOW_MS);
        }
    }

    private static final Logger log = LoggerFactory.getLogger(AbstractQueueResource.class);

    private final long metricsWindowMs;

    /** Messages the implementation counts, reported as {@code throughput_per_sec}. */
    private final SlidingWindowCounter throughput;

    /** The bindings this queue has handed out and that are not closed yet. */
    private final Set<AutoCloseable> bindings = ConcurrentHashMap.newKeySet();

    /**
     * Creates the part every queue resource shares.
     *
     * @param name     the resource's name
     * @param settings the settings every queue resource has
     */
    protected AbstractQueueResource(String name, Settings settings) {
        super(name);
        this.metricsWindowMs = settings.metricsWindowMs;
        this.throughput = new SlidingWindowCounter(metricsWindowMs);
    }

    /**
     * The window over which a binding of this queue averages its throughput where it names none.
     *
     * @return the window in milliseconds
     */
    long metricsWindowMs() {
        return metricsWindowMs;
    }

    /**
     * {@inheritDoc}
     * <p>
     * Offers {@link IInputQueueResource}, answered by {@link #createConsumer(ResourceContext)}, and
     * {@link IOutputQueueResource}, answered by {@link #createProducer(ResourceContext)}. A binding that
     * can be closed is remembered until it is closed.
     */
    @Override
    public final Optional<IWrappedResource> getWrappedResource(ResourceContext context) {
        IWrappedResource binding;
        if (context.requiredInterface() == IInputQueueResource.class) {
            binding = createConsumer(context);
        } else if (context.requiredInterface() == IOutputQueueResource.class) {
            binding = createProducer(context);
        } else {
            return Optional.empty();
        }
        if (binding instanceof AutoCloseable closeable) {
            bindings.add(closeable);
        }
        return Optional.of(binding);
    }

    /**
     * Takes a binding that has been closed off the bindings this queue holds, so that
     * {@link #closeBindings()} does not close it again. Called by the binding when it is closed.
     *
     * @param binding the closed binding
     */
    void bindingClosed(AutoCloseable binding) {
        bindings.remove(binding);
    }

    /**
     * Closes the bindings this queue has handed out that are still open. A binding that fails to
     * close is logged and recorded as an error of this queue, and the others are closed all the
     * same. An implementation calls this when it is closed itself.
     */
    protected void closeBindings() {
        // The set tolerates removal while it is iterated: closing a binding takes it off through
        // bindingClosed
        for (AutoCloseable binding : bindings) {
            try {
                binding.close();
            } catch (Exception e) {
                log.warn("Failed to close a binding of queue '{}': {}", getResourceName(), e.toString());
                recordError("BINDING_CLOSE_FAILED", "Failed to close binding",
                    "Queue: " + getResourceName() + ", Cause: " + e);
            }
            bindings.remove(binding);
        }
    }

    /**
     * Creates what a service bound to this queue for reading receives.
     *
     * @param context the binding
     * @return the binding's object, an {@link IInputQueueResource}
     */
    protected abstract IWrappedResource createConsumer(ResourceContext context);

    /**
     * Creates what a service bound to this queue for writing receives.
     *
     * @param context the binding
     * @return the binding's object, an {@link IOutputQueueResource}
     */
    protected abstract IWrappedResource createProducer(ResourceContext context);

    /**
     * {@inheritDoc}
     * <p>
     * The state of the whole queue: a binding answers for its use of it.
     */
    @Override
    public final UsageState getUsageState() {
        return isHealthy() ? UsageState.ACTIVE : UsageState.FAILED;
    }

    /**
     * The state of the queue for a service that reads from it.
     *
     * @return the usage state for reading
     */
    protected abstract UsageState getReadUsageState();

    /**
     * The state of the queue for a service that writes to it.
     *
     * @return the usage state for writing
     */
    protected abstract UsageState getWriteUsageState();

    /**
     * Counts one message for {@code throughput_per_sec}. O(1).
     */
    protected void recordThroughput() {
        throughput.recordCount();
    }

    /**
     * Counts several messages for {@code throughput_per_sec} in one step. O(1).
     *
     * @param count the number of messages
     */
    protected void recordThroughput(long count) {
        throughput.recordSum(count);
    }

    /**
     * {@inheritDoc}
     * <p>
     * Adds {@code throughput_per_sec}. An implementation calls this first and adds its own metrics.
     */
    @Override
    protected void addCustomMetrics(Map<String, Number> metrics) {
        super.addCustomMetrics(metrics);
        metrics.put("throughput_per_sec", throughput.getRate());
    }

    /**
     * Removes the errors of this resource that the filter selects.
     *
     * @param filter selects the errors to remove
     */
    public void clearErrors(Predicate<OperationalError> filter) {
        clearErrorsIf(filter);
    }
}
