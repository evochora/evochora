package org.evochora.datapipeline.resources.queues;

import com.typesafe.config.Config;
import org.evochora.datapipeline.api.contracts.SystemContracts;
import org.evochora.datapipeline.api.resources.queues.IDeadLetterQueueResource;
import org.evochora.datapipeline.resources.AbstractResource;

import java.util.Collection;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A dead letter queue that counts the messages it is given and discards them.
 * <p>
 * A service bound to it gives a message up for good: the service goes on as if the message had
 * been kept, and the message is gone. Nothing of it can be looked at or processed again later;
 * only the count {@code total_messages_received} tells that it happened.
 * <ul>
 *   <li>Every {@code put}, {@code offer}, {@code putAll} and {@code offerAll} accepts at once and
 *       succeeds.</li>
 *   <li>It takes no settings.</li>
 *   <li>It is always usable, and healthy as long as it has recorded no error, which it never
 *       does.</li>
 * </ul>
 * <p>
 * <strong>Thread Safety:</strong> all methods may be called concurrently; the count is atomic.
 *
 * @param <T> The type of the original message contained in the DeadLetterMessage.
 */
public class NullDeadLetterQueue<T> extends AbstractResource implements IDeadLetterQueueResource<T> {

    private final AtomicLong totalReceived = new AtomicLong(0);

    /**
     * Creates a dead letter queue that counts and discards.
     *
     * @param name    the resource's name from the configuration
     * @param settings the resource's settings; none is read
     */
    public NullDeadLetterQueue(String name, Config settings) {
        super(name, settings);
    }

    @Override
    public boolean offer(SystemContracts.DeadLetterMessage element) {
        totalReceived.incrementAndGet();
        return true;
    }

    @Override
    public void put(SystemContracts.DeadLetterMessage element) {
        totalReceived.incrementAndGet();
    }

    @Override
    public boolean offer(SystemContracts.DeadLetterMessage element, long timeout, TimeUnit unit) {
        totalReceived.incrementAndGet();
        return true;
    }

    @Override
    public void putAll(Collection<SystemContracts.DeadLetterMessage> elements) {
        totalReceived.addAndGet(elements.size());
    }

    @Override
    public int offerAll(Collection<SystemContracts.DeadLetterMessage> elements) {
        totalReceived.addAndGet(elements.size());
        return elements.size();
    }

    @Override
    protected void addCustomMetrics(Map<String, Number> metrics) {
        super.addCustomMetrics(metrics);
        metrics.put("total_messages_received", totalReceived.get());
    }

    /**
     * {@inheritDoc}
     * <p>
     * Always {@code ACTIVE}: it never waits and never fails.
     */
    @Override
    public UsageState getUsageState(String usageType) {
        return UsageState.ACTIVE;
    }
}
