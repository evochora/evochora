package org.evochora.datapipeline.resources.queues;

import java.util.Collection;
import java.util.concurrent.TimeUnit;

import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.api.resources.queues.IOutputQueueResource;

/**
 * The producer of a queue that implements {@link IOutputQueueResource} itself: it passes every
 * call to that queue, and {@link AbstractQueueProducer} counts and records it for the binding.
 * <p>
 * The queue is shared by every service bound to it, so the producer holds nothing of its own to
 * release. Its health includes the queue's, and its usage state is the queue's.
 *
 * @param <T> The type of elements sent to the queue.
 */
public class MonitoredQueueProducer<T> extends AbstractQueueProducer<T> {

    /** The queue, as the sending side the producer passes its calls to. */
    private final IOutputQueueResource<T> target;

    /** The queue, as the resource whose health and usage state the producer reports. */
    private final AbstractQueueResource<T> queue;

    /**
     * Constructs a new MonitoredQueueProducer.
     *
     * @param queue   the queue to write to
     * @param context the resource context for this specific producer, used for configuration and monitoring
     * @param <Q>     the type of the queue, a queue resource that serves {@link IOutputQueueResource} itself
     */
    public <Q extends AbstractQueueResource<T> & IOutputQueueResource<T>> MonitoredQueueProducer(
            Q queue, ResourceContext context) {
        super(queue, context);
        this.target = queue;
        this.queue = queue;
    }

    /**
     * {@inheritDoc}
     * <p>
     * Passes the call to the wrapped queue.
     */
    @Override
    protected int offerElements(Collection<T> elements) {
        return target.offerAll(elements);
    }

    /**
     * {@inheritDoc}
     * <p>
     * Passes the call to the wrapped queue.
     */
    @Override
    protected boolean offerElement(T element) {
        return target.offer(element);
    }

    /**
     * {@inheritDoc}
     * <p>
     * Passes the call to the wrapped queue.
     */
    @Override
    protected void putElement(T element) throws InterruptedException {
        target.put(element);
    }

    /**
     * {@inheritDoc}
     * <p>
     * Passes the call to the wrapped queue.
     */
    @Override
    protected boolean offerElement(T element, long timeout, TimeUnit unit) throws InterruptedException {
        return target.offer(element, timeout, unit);
    }

    /**
     * {@inheritDoc}
     * <p>
     * Passes the call to the wrapped queue.
     */
    @Override
    protected void putElements(Collection<T> elements) throws InterruptedException {
        target.putAll(elements);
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
