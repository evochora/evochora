package org.evochora.datapipeline.resources.queues;

import java.util.Map;
import java.util.concurrent.TimeUnit;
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

import com.typesafe.config.Config;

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
 * over a fixed window where the binding does not set it.
 * <p>
 * An implementation fills {@link #takeBatch(int, long, TimeUnit)}, {@link #close()},
 * {@link #getUsageState(String)} and, where it has more to report, {@link #isHealthy()}.
 *
 * @param <T> the type of the elements consumed from the queue
 */
public abstract class AbstractQueueConsumer<T> extends AbstractResource
        implements IInputQueueResource<T>, IWrappedResource, AutoCloseable {

    private final Logger log = LoggerFactory.getLogger(getClass());

    private final ResourceContext context;
    private final AtomicLong messagesConsumed = new AtomicLong(0);
    private final SlidingWindowCounter throughputCounter;

    /**
     * Creates the part every queue consumer shares.
     *
     * @param name    the name of the queue the consumer reads from
     * @param options the options of that queue
     * @param context the binding this consumer serves
     */
    protected AbstractQueueConsumer(String name, Config options, ResourceContext context) {
        super(name, options);
        this.context = context;
        int windowSeconds = Integer.parseInt(context.parameters().getOrDefault("metricsWindowSeconds", "30"));
        this.throughputCounter = new SlidingWindowCounter(windowSeconds);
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
     * Releases what the implementation holds for this binding.
     *
     * @throws Exception if releasing fails
     */
    @Override
    public abstract void close() throws Exception;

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
