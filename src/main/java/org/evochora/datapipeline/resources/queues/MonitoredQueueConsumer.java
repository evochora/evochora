package org.evochora.datapipeline.resources.queues;

import org.evochora.datapipeline.api.resources.IMonitorable;
import org.evochora.datapipeline.api.resources.IResource;
import org.evochora.datapipeline.api.resources.IWrappedResource;
import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.api.resources.queues.IInputQueueResource;
import org.evochora.datapipeline.api.resources.queues.StreamingBatch;
import org.evochora.datapipeline.resources.AbstractResource;

import java.util.concurrent.TimeUnit;

/**
 * The consumer of a queue that implements {@link IInputQueueResource} itself: it passes every
 * receive to that queue, and {@link AbstractQueueConsumer} counts and logs it for the binding.
 *
 * @param <T> The type of elements consumed from the queue.
 */
public class MonitoredQueueConsumer<T> extends AbstractQueueConsumer<T> {

    private final IInputQueueResource<T> delegate;

    /**
     * Constructs a new MonitoredQueueConsumer.
     *
     * @param delegate The underlying queue resource to wrap.
     * @param context  The resource context for this specific consumer, used for configuration and monitoring.
     */
    public MonitoredQueueConsumer(IInputQueueResource<T> delegate, ResourceContext context) {
        super(((AbstractResource) delegate).getResourceName(), ((AbstractResource) delegate).getOptions(), context);
        this.delegate = delegate;
    }

    /**
     * {@inheritDoc}
     * <p>
     * Passes the receive to the wrapped queue.
     */
    @Override
    protected StreamingBatch<T> takeBatch(int maxSize, long timeout, TimeUnit unit) throws InterruptedException {
        return delegate.receiveBatch(maxSize, timeout, unit);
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
        // Default to ACTIVE if delegate doesn't support usage state
        return IResource.UsageState.ACTIVE;
    }
}
