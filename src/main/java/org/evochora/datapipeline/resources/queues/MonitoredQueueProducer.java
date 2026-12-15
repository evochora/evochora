package org.evochora.datapipeline.resources.queues;

import org.evochora.datapipeline.api.resources.IMonitorable;
import org.evochora.datapipeline.api.resources.IResource;
import org.evochora.datapipeline.api.resources.IWrappedResource;
import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.api.resources.queues.IOutputQueueResource;
import org.evochora.datapipeline.resources.AbstractResource;

import java.util.Collection;
import java.util.concurrent.TimeUnit;

/**
 * The producer of a queue that implements {@link IOutputQueueResource} itself: it passes every
 * call to that queue, and {@link AbstractQueueProducer} counts and records it for the binding.
 *
 * @param <T> The type of elements sent to the queue.
 */
public class MonitoredQueueProducer<T> extends AbstractQueueProducer<T> {

    private final IOutputQueueResource<T> delegate;

    /**
     * Constructs a new MonitoredQueueProducer.
     *
     * @param delegate The underlying queue resource to wrap.
     * @param context  The resource context for this specific producer, used for configuration and monitoring.
     */
    public MonitoredQueueProducer(IOutputQueueResource<T> delegate, ResourceContext context) {
        super(((AbstractResource) delegate).getResourceName(), ((AbstractResource) delegate).getOptions(), context);
        this.delegate = delegate;
    }

    /**
     * {@inheritDoc}
     * <p>
     * Passes the call to the wrapped queue.
     */
    @Override
    protected int offerElements(Collection<T> elements) {
        return delegate.offerAll(elements);
    }

    /**
     * {@inheritDoc}
     * <p>
     * Passes the call to the wrapped queue.
     */
    @Override
    protected boolean offerElement(T element) {
        return delegate.offer(element);
    }

    /**
     * {@inheritDoc}
     * <p>
     * Passes the call to the wrapped queue.
     */
    @Override
    protected void putElement(T element) throws InterruptedException {
        delegate.put(element);
    }

    /**
     * {@inheritDoc}
     * <p>
     * Passes the call to the wrapped queue.
     */
    @Override
    protected boolean offerElement(T element, long timeout, TimeUnit unit) throws InterruptedException {
        return delegate.offer(element, timeout, unit);
    }

    /**
     * {@inheritDoc}
     * <p>
     * Passes the call to the wrapped queue.
     */
    @Override
    protected void putElements(Collection<T> elements) throws InterruptedException {
        delegate.putAll(elements);
    }

    /**
     * Closes what this wrapper wraps, if that is a binding of its own: an object the queue made
     * for this one service, which is itself an {@link IWrappedResource}, and which can be closed.
     * A queue resource that every service bound to it shares is wrapped directly and stays open.
     *
     * @throws Exception if closing the wrapped binding fails
     */
    @Override
    public void close() throws Exception {
        if (delegate instanceof IWrappedResource && delegate instanceof AutoCloseable closeable) {
            closeable.close();
        }
    }

    /**
     * Checks health of this wrapper and the underlying delegate.
     * <p>
     * Wrapper is unhealthy if it has errors OR if the delegate is unhealthy.
     */
    @Override
    public boolean isHealthy() {
        // Check own errors first (from AbstractResource)
        if (!super.isHealthy()) {
            return false;
        }

        // Then check delegate health if available
        if (delegate instanceof IMonitorable) {
            return ((IMonitorable) delegate).isHealthy();
        }

        return true;
    }

    /**
     * {@inheritDoc}
     * This implementation delegates to the underlying resource if it implements IResource.
     */
    @Override
    public IResource.UsageState getUsageState(String usageType) {
        if (delegate instanceof IResource) {
            return ((IResource) delegate).getUsageState(usageType);
        }
        return IResource.UsageState.ACTIVE;
    }
}
