package org.evochora.datapipeline.resources.queues;

import java.util.concurrent.TimeUnit;

import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.api.resources.queues.IInputQueueResource;
import org.evochora.datapipeline.api.resources.queues.StreamingBatch;

/**
 * The consumer of a queue that implements {@link IInputQueueResource} itself: it passes every
 * receive to that queue, and {@link AbstractQueueConsumer} counts and logs it for the binding.
 * <p>
 * The queue is shared by every service bound to it, so the consumer holds nothing of its own to
 * release. Its health includes the queue's, and its usage state is the queue's.
 *
 * @param <T> The type of elements consumed from the queue.
 */
public class MonitoredQueueConsumer<T> extends AbstractQueueConsumer<T> {

    /** The queue, as the receiving side the consumer passes its receives to. */
    private final IInputQueueResource<T> source;

    /** The queue, as the resource whose health and usage state the consumer reports. */
    private final AbstractQueueResource<T> queue;

    /**
     * Constructs a new MonitoredQueueConsumer.
     *
     * @param queue   the queue to read from
     * @param context the resource context for this specific consumer, used for configuration and monitoring
     * @param <Q>     the type of the queue, a queue resource that serves {@link IInputQueueResource} itself
     */
    public <Q extends AbstractQueueResource<T> & IInputQueueResource<T>> MonitoredQueueConsumer(
            Q queue, ResourceContext context) {
        super(queue, context);
        this.source = queue;
        this.queue = queue;
    }

    /**
     * {@inheritDoc}
     * <p>
     * Passes the receive to the wrapped queue.
     */
    @Override
    protected StreamingBatch<T> takeBatch(int maxSize, long timeout, TimeUnit unit) throws InterruptedException {
        return source.receiveBatch(maxSize, timeout, unit);
    }

    /**
     * {@inheritDoc}
     * <p>
     * Holds nothing: the queue is shared and stays open.
     */
    @Override
    protected void release() {
        // The queue belongs to every service bound to it
    }

    /**
     * Checks health of this wrapper and the underlying queue.
     * <p>
     * Wrapper is unhealthy if it has errors OR if the queue is unhealthy.
     */
    @Override
    public boolean isHealthy() {
        return super.isHealthy() && queue.isHealthy();
    }

    /**
     * {@inheritDoc}
     * <p>
     * The state is that of the queue.
     */
    @Override
    public UsageState getUsageState(String usageType) {
        return queue.getUsageState(usageType);
    }
}
