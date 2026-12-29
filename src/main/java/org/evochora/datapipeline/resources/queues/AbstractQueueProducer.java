package org.evochora.datapipeline.resources.queues;

import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.evochora.datapipeline.api.resources.IWrappedResource;
import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.api.resources.queues.IOutputQueueResource;
import org.evochora.datapipeline.resources.AbstractResource;
import org.evochora.datapipeline.utils.monitoring.SlidingWindowCounter;
import org.evochora.util.ConfigReader;

/**
 * Base class of the object a queue hands to one service that binds to it in order to write to it.
 * <p>
 * Every method of {@link IOutputQueueResource} is final: it hands the element or elements to the
 * implementation's matching protected method and counts what the queue accepted as
 * {@code messages_sent} and {@code throughput_per_sec}. A failure other than an interrupt is
 * recorded as an error of this binding, with the service and the queue, and passed on unchanged;
 * an interrupt is passed on without a record.
 * <p>
 * The throughput is averaged over the binding's setting {@code metrics-window}, or over the
 * window of the queue where the binding does not set it.
 * <p>
 * <strong>Thread Safety:</strong> the counters, the metrics, the health and {@link #close()} may
 * be used by several threads at once. Whether several threads may send through one binding at
 * once is for the implementation to say.
 * <p>
 * An implementation fills the protected element methods, {@link #release()},
 * {@link #getUsageState()} and, where it has more to report, {@link #isHealthy()}.
 *
 * @param <T> the type of the elements sent to the queue
 */
public abstract class AbstractQueueProducer<T> extends AbstractResource
        implements IOutputQueueResource<T>, IWrappedResource, AutoCloseable {

    /**
     * The settings of a queue producer, read from the settings of the binding.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    private static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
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
        private Settings(ConfigReader reader) {
            metricsWindowMs = reader.optional(METRICS_WINDOW,
                key -> reader.requiredDuration(key, TimeUnit.SECONDS, 1000, SlidingWindowCounter.MAX_WINDOW_MS));
        }
    }

    private final AbstractQueueResource<T> queue;
    private final ResourceContext context;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicLong messagesSent = new AtomicLong(0);
    private final SlidingWindowCounter throughputCounter;

    /**
     * Creates the part every queue producer shares. The producer takes the name of its queue.
     *
     * @param queue   the queue the producer writes to, which it tells when it is closed
     * @param context the binding this producer serves
     * @throws org.evochora.util.InvalidConfigurationException if the settings of the binding are rejected; the
     *                                       message names the setting
     */
    protected AbstractQueueProducer(AbstractQueueResource<T> queue, ResourceContext context) {
        super(queue.getResourceName());
        this.queue = queue;
        this.context = context;
        Settings settings = new Settings(ConfigReader.ofEntry(context.settings(), Settings.KEYS));
        this.throughputCounter = new SlidingWindowCounter(
            settings.metricsWindowMs.orElse(queue.metricsWindowMs()));
    }

    /**
     * {@inheritDoc}
     * <p>
     * Counts the number of elements the queue accepted. A failure is recorded as
     * {@code OFFER_ALL_ERROR} and passed on.
     */
    @Override
    public final int offerAll(Collection<T> elements) {
        try {
            int count = offerElements(elements);
            if (count > 0) {
                recordProductions(count);
            }
            return count;
        } catch (Exception e) {
            recordFailure("OFFER_ALL_ERROR", "Error offering elements to queue", e);
            throw e;
        }
    }

    /**
     * {@inheritDoc}
     * <p>
     * Counts the element if the queue accepted it. A failure is recorded as {@code OFFER_ERROR}
     * and passed on.
     */
    @Override
    public final boolean offer(T element) {
        try {
            boolean success = offerElement(element);
            if (success) {
                recordProduction();
            }
            return success;
        } catch (Exception e) {
            recordFailure("OFFER_ERROR", "Error offering element to queue", e);
            throw e;
        }
    }

    /**
     * {@inheritDoc}
     * <p>
     * Counts the element once the queue holds it. A failure other than an interrupt is recorded as
     * {@code PUT_ERROR} and passed on.
     */
    @Override
    public final void put(T element) throws InterruptedException {
        try {
            putElement(element);
            recordProduction();
        } catch (InterruptedException e) {
            throw e;
        } catch (Exception e) {
            recordFailure("PUT_ERROR", "Error putting element to queue", e);
            throw e;
        }
    }

    /**
     * {@inheritDoc}
     * <p>
     * Counts the element if the queue accepted it. A failure other than an interrupt is recorded as
     * {@code OFFER_TIMEOUT_ERROR} and passed on.
     */
    @Override
    public final boolean offer(T element, long timeout, TimeUnit unit) throws InterruptedException {
        try {
            boolean success = offerElement(element, timeout, unit);
            if (success) {
                recordProduction();
            }
            return success;
        } catch (InterruptedException e) {
            throw e;
        } catch (Exception e) {
            recordFailure("OFFER_TIMEOUT_ERROR", "Error offering element to queue with timeout", e);
            throw e;
        }
    }

    /**
     * {@inheritDoc}
     * <p>
     * Counts every element of the collection once the queue holds them all. A failure other than
     * an interrupt is recorded as {@code PUT_ALL_ERROR} and passed on.
     */
    @Override
    public final void putAll(Collection<T> elements) throws InterruptedException {
        try {
            putElements(elements);
            recordProductions(elements.size());
        } catch (InterruptedException e) {
            throw e;
        } catch (Exception e) {
            recordFailure("PUT_ALL_ERROR", "Error putting elements to queue", e);
            throw e;
        }
    }

    /**
     * Offers as many of the elements as the queue accepts without waiting.
     *
     * @param elements the elements to offer
     * @return the number of elements the queue accepted
     */
    protected abstract int offerElements(Collection<T> elements);

    /**
     * Offers one element without waiting.
     *
     * @param element the element to offer
     * @return {@code true} if the queue accepted the element
     */
    protected abstract boolean offerElement(T element);

    /**
     * Puts one element, waiting for space if necessary.
     *
     * @param element the element to put
     * @throws InterruptedException if interrupted while waiting
     */
    protected abstract void putElement(T element) throws InterruptedException;

    /**
     * Offers one element, waiting up to the given time for space.
     *
     * @param element the element to offer
     * @param timeout maximum time to wait
     * @param unit    time unit for the timeout parameter
     * @return {@code true} if the queue accepted the element
     * @throws InterruptedException if interrupted while waiting
     */
    protected abstract boolean offerElement(T element, long timeout, TimeUnit unit) throws InterruptedException;

    /**
     * Puts all elements, waiting for space if necessary.
     *
     * @param elements the elements to put
     * @throws InterruptedException if interrupted while waiting
     */
    protected abstract void putElements(Collection<T> elements) throws InterruptedException;

    /**
     * Releases what the implementation holds with {@link #release()} and takes this producer off
     * its queue, which then neither keeps nor closes it again. Closing a second time does nothing.
     *
     * @throws Exception if releasing fails; the producer is taken off its queue all the same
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

    /** Counts one sent message. O(1). */
    private void recordProduction() {
        messagesSent.incrementAndGet();
        throughputCounter.recordCount();
    }

    /**
     * Counts sent messages. O(1).
     *
     * @param count the number of messages sent
     */
    private void recordProductions(int count) {
        messagesSent.addAndGet(count);
        throughputCounter.recordSum(count);
    }

    private void recordFailure(String code, String message, Exception e) {
        recordError(code, message,
            String.format("Service: %s, Queue: %s, Error: %s", context.serviceName(), getResourceName(), e.getMessage()));
    }

    /**
     * {@inheritDoc}
     * <p>
     * Adds {@code messages_sent} and {@code throughput_per_sec}.
     */
    @Override
    protected void addCustomMetrics(Map<String, Number> metrics) {
        super.addCustomMetrics(metrics);
        metrics.put("messages_sent", messagesSent.get());
        metrics.put("throughput_per_sec", throughputCounter.getRate());
    }
}
