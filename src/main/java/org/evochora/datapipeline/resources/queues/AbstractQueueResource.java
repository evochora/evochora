package org.evochora.datapipeline.resources.queues;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

import org.evochora.datapipeline.api.resources.IContextualResource;
import org.evochora.datapipeline.api.resources.IWrappedResource;
import org.evochora.datapipeline.api.resources.OperationalError;
import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.resources.AbstractResource;
import org.evochora.datapipeline.utils.monitoring.SlidingWindowCounter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.typesafe.config.Config;

/**
 * Base class of every queue resource that services bind to with the usage types {@code queue-in}
 * and {@code queue-out}.
 * <p>
 * It checks a binding's usage type and hands the binding to the factory method of the
 * implementation: {@link #createConsumer(ResourceContext)} for {@code queue-in},
 * {@link #createProducer(ResourceContext)} for {@code queue-out}. What the factory method returns
 * and can be closed is remembered until it is closed; {@link #closeBindings()} closes what is
 * still open.
 * <p>
 * It also checks the usage type a usage state is asked for and answers with the implementation's
 * {@link #getReadUsageState()} or {@link #getWriteUsageState()}, and it reports the queue's
 * throughput as {@code throughput_per_sec}: the messages an implementation counts with
 * {@link #recordThroughput()}, averaged over the metrics window the implementation passes in.
 * <p>
 * The base class reads no option; an implementation reads its options and passes the window.
 * <p>
 * <strong>Thread Safety:</strong> bindings may be created, closed and reported closed, and the
 * throughput counted and read, by several threads at once.
 *
 * @param <T> the type of the elements the queue holds
 */
public abstract class AbstractQueueResource<T> extends AbstractResource implements IContextualResource {

    private static final Logger log = LoggerFactory.getLogger(AbstractQueueResource.class);

    private static final String QUEUE_IN = "queue-in";
    private static final String QUEUE_OUT = "queue-out";


    /** Messages the implementation counts, reported as {@code throughput_per_sec}. */
    private final int metricsWindowSeconds;
    private final SlidingWindowCounter throughput;

    /** The bindings this queue has handed out and that are not closed yet. */
    private final Set<AutoCloseable> bindings = ConcurrentHashMap.newKeySet();

    /**
     * Creates the part every queue resource shares.
     *
     * @param name                 the resource's name
     * @param options              the resource's options
     * @param metricsWindowSeconds the seconds over which {@code throughput_per_sec} is averaged, as
     *                             the implementation has read it from its options
     * @throws IllegalArgumentException if {@code metricsWindowSeconds} is not positive
     */
    protected AbstractQueueResource(String name, Config options, int metricsWindowSeconds) {
        super(name, options);
        if (metricsWindowSeconds <= 0) {
            throw new IllegalArgumentException(
                "metrics-window-seconds must be positive for resource '" + name + "'.");
        }
        this.metricsWindowSeconds = metricsWindowSeconds;
        this.throughput = new SlidingWindowCounter(metricsWindowSeconds);
    }

    /**
     * The window over which a binding averages its throughput: the binding's URI parameter
     * {@code metricsWindowSeconds}, or the window of this queue where the binding names none.
     *
     * @param context the binding
     * @return the window in seconds
     * @throws IllegalArgumentException if the binding's parameter is no positive whole number
     */
    int bindingWindowSeconds(ResourceContext context) {
        String window = context.parameters().get("metricsWindowSeconds");
        if (window == null) {
            return metricsWindowSeconds;
        }
        int seconds;
        try {
            seconds = Integer.parseInt(window);
        } catch (NumberFormatException e) {
            seconds = 0;
        }
        if (seconds <= 0) {
            throw new IllegalArgumentException(String.format(
                "metricsWindowSeconds must be a positive whole number in the binding of service '%s' to queue '%s', but is '%s'.",
                context.serviceName(), getResourceName(), window));
        }
        return seconds;
    }

    /**
     * {@inheritDoc}
     * <p>
     * Supports the usage types {@code queue-in}, answered by {@link #createConsumer(ResourceContext)},
     * and {@code queue-out}, answered by {@link #createProducer(ResourceContext)}. A binding that
     * can be closed is remembered until it is closed.
     *
     * @throws IllegalArgumentException if the binding names no usage type or one this queue does
     *                                  not support
     */
    @Override
    public final IWrappedResource getWrappedResource(ResourceContext context) {
        if (context.usageType() == null) {
            throw new IllegalArgumentException(String.format(
                "Queue resource '%s' requires a usageType in the binding URI. " +
                "Expected format: 'usageType:%s' where usageType is one of: queue-in, queue-out",
                getResourceName(), getResourceName()
            ));
        }

        IWrappedResource binding = switch (context.usageType()) {
            case QUEUE_IN -> createConsumer(context);
            case QUEUE_OUT -> createProducer(context);
            default -> throw new IllegalArgumentException(String.format(
                "Unsupported usage type '%s' for queue resource '%s'. Supported types: queue-in, queue-out",
                context.usageType(), getResourceName()
            ));
        };
        if (binding instanceof AutoCloseable closeable) {
            bindings.add(closeable);
        }
        return binding;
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
     * @return the binding's object, an {@link org.evochora.datapipeline.api.resources.queues.IInputQueueResource}
     */
    protected abstract IWrappedResource createConsumer(ResourceContext context);

    /**
     * Creates what a service bound to this queue for writing receives.
     *
     * @param context the binding
     * @return the binding's object, an {@link org.evochora.datapipeline.api.resources.queues.IOutputQueueResource}
     */
    protected abstract IWrappedResource createProducer(ResourceContext context);

    /**
     * {@inheritDoc}
     * <p>
     * Answers {@code queue-in} with {@link #getReadUsageState()} and {@code queue-out} with
     * {@link #getWriteUsageState()}.
     *
     * @throws IllegalArgumentException if the usage type is null or not one this queue supports
     */
    @Override
    public final UsageState getUsageState(String usageType) {
        if (usageType == null) {
            throw new IllegalArgumentException(String.format(
                "Queue resource '%s' requires a non-null usageType", getResourceName()
            ));
        }

        return switch (usageType) {
            case QUEUE_IN -> getReadUsageState();
            case QUEUE_OUT -> getWriteUsageState();
            default -> throw new IllegalArgumentException(String.format(
                "Unknown usageType '%s' for queue resource '%s'", usageType, getResourceName()
            ));
        };
    }

    /**
     * The state of the queue for a service that reads from it.
     *
     * @return the usage state for {@code queue-in}
     */
    protected abstract UsageState getReadUsageState();

    /**
     * The state of the queue for a service that writes to it.
     *
     * @return the usage state for {@code queue-out}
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
