package org.evochora.datapipeline.resources.queues;

import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.evochora.datapipeline.api.resources.IWrappedResource;
import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.api.resources.queues.IInputQueueResource;
import org.evochora.datapipeline.api.resources.queues.StreamingBatch;
import org.evochora.datapipeline.resources.AbstractResource;
import org.evochora.datapipeline.utils.monitoring.SlidingWindowCounter;
import org.evochora.util.CauseChain;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Base class of the object a queue hands to one service that binds to it with {@code queue-in}.
 * <p>
 * {@link #receiveBatch(int, long, TimeUnit)} is final: it takes the batch with the implementation's
 * {@link #takeBatch(int, long, TimeUnit)}, counts the messages in it as {@code messages_consumed}
 * and {@code throughput_per_sec}, and logs a failure with the service and the queue before it
 * passes the failure on. A failure that follows from an interrupt is logged at DEBUG, any other at
 * ERROR. The log lines are written under the logger of the concrete class.
 * <p>
 * The throughput is averaged over the binding's URI parameter {@code metricsWindowSeconds}, or
 * over the window of the queue where the binding does not set it.
 * <p>
 * <strong>Thread Safety:</strong> the counters, the metrics, the health and {@link #close()} may
 * be used by several threads at once. Whether several threads may receive through one binding at
 * once is for the implementation to say.
 * <p>
 * An implementation fills {@link #takeBatch(int, long, TimeUnit)}, {@link #release()},
 * {@link #getUsageState(String)} and, where it has more to report, {@link #isHealthy()}.
 *
 * @param <T> the type of the elements consumed from the queue
 */
public abstract class AbstractQueueConsumer<T> extends AbstractResource
        implements IInputQueueResource<T>, IWrappedResource, AutoCloseable {

    private final Logger log = LoggerFactory.getLogger(getClass());

    private final AbstractQueueResource<T> queue;
    private final ResourceContext context;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicLong messagesConsumed = new AtomicLong(0);
    private final SlidingWindowCounter throughputCounter;

    /**
     * Creates the part every queue consumer shares. The consumer takes the name and the settings of
     * its queue.
     *
     * @param queue   the queue the consumer reads from, which it tells when it is closed
     * @param context the binding this consumer serves
     * @throws IllegalArgumentException if the binding's URI parameter {@code metricsWindowSeconds}
     *                                  is no positive whole number
     */
    protected AbstractQueueConsumer(AbstractQueueResource<T> queue, ResourceContext context) {
        super(queue.getResourceName(), queue.getSettings());
        this.queue = queue;
        this.context = context;
        this.throughputCounter = new SlidingWindowCounter(queue.bindingWindowSeconds(context));
    }

    /**
     * {@inheritDoc}
     * <p>
     * Takes the batch with {@link #takeBatch(int, long, TimeUnit)} and counts its size. The message
     * count is known immediately from {@link StreamingBatch#size()}.
     *
     * @param maxSize maximum number of elements to receive
     * @param timeout maximum time to wait for at least one element
     * @param unit    time unit for the timeout parameter
     * @return a {@link StreamingBatch} containing 0 to {@code maxSize} elements (never null)
     * @throws InterruptedException if interrupted while waiting
     */
    @Override
    public final StreamingBatch<T> receiveBatch(int maxSize, long timeout, TimeUnit unit) throws InterruptedException {
        try {
            StreamingBatch<T> batch = takeBatch(maxSize, timeout, unit);
            if (batch.size() > 0) {
                recordConsumptions(batch.size());
            }
            return batch;
        } catch (InterruptedException e) {
            log.debug("receiveBatch interrupted: service={}, queue={}",
                context.serviceName(), getResourceName());
            throw e;
        } catch (Exception e) {
            if (CauseChain.isInterruptInduced(e)) {
                log.debug("receiveBatch interrupted: service={}, queue={}",
                    context.serviceName(), getResourceName());
            } else {
                log.error("receiveBatch failed: service={}, queue={}, error={}",
                    context.serviceName(), getResourceName(), e.getMessage());
            }
            throw e;
        }
    }

    /**
     * Takes up to {@code maxSize} elements from the queue for this binding.
     *
     * @param maxSize maximum number of elements to take
     * @param timeout maximum time to wait for at least one element
     * @param unit    time unit for the timeout parameter
     * @return a {@link StreamingBatch} containing 0 to {@code maxSize} elements (never null)
     * @throws InterruptedException if interrupted while waiting
     */
    protected abstract StreamingBatch<T> takeBatch(int maxSize, long timeout, TimeUnit unit)
        throws InterruptedException;

    /**
     * Releases what the implementation holds with {@link #release()} and takes this consumer off
     * its queue, which then neither keeps nor closes it again. Closing a second time does nothing.
     *
     * @throws Exception if releasing fails; the consumer is taken off its queue all the same
     */
    @Override
    public final void close() throws Exception {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        try {
            release();
        } finally {
            queue.bindingClosed(this);
        }
    }

    /**
     * {@inheritDoc}
     * <p>
     * A binding is healthy while it has recorded no error of its own and its queue is healthy.
     */
    @Override
    public boolean isHealthy() {
        return super.isHealthy() && queue.isHealthy();
    }

    /**
     * Releases what the implementation holds for this binding. Called once, by {@link #close()}.
     *
     * @throws Exception if releasing fails
     */
    protected abstract void release() throws Exception;

    /**
     * Counts consumed messages. O(1).
     *
     * @param count the number of messages consumed
     */
    private void recordConsumptions(int count) {
        messagesConsumed.addAndGet(count);
        throughputCounter.recordSum(count);
    }

    /**
     * {@inheritDoc}
     * <p>
     * Adds {@code messages_consumed} and {@code throughput_per_sec}.
     */
    @Override
    protected void addCustomMetrics(Map<String, Number> metrics) {
        super.addCustomMetrics(metrics);
        metrics.put("messages_consumed", messagesConsumed.get());
        metrics.put("throughput_per_sec", throughputCounter.getRate());
    }
}
