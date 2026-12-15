package org.evochora.datapipeline.api.resources.queues;

import org.evochora.datapipeline.api.contracts.SystemContracts;

/**
 * A queue that takes the messages a service has given up on.
 * <p>
 * A service that still cannot process a message after repeated attempts hands it to its dead
 * letter queue, together with what is known about the failure, and goes on with the messages
 * behind it. The pipeline only ever writes to a dead letter queue, which is why this interface is
 * an output queue; what becomes of the messages collected there is up to whoever operates the
 * node.
 *
 * @param <T> The type of original message elements this DLQ handles (used for type safety in service code).
 */
public interface IDeadLetterQueueResource<T> extends IOutputQueueResource<SystemContracts.DeadLetterMessage> {

    /**
     * Gets the name of the primary queue that this DLQ serves.
     * This helps in routing and monitoring.
     *
     * @return The name of the primary queue, or null if this DLQ serves multiple queues.
     */
    default String getPrimaryQueueName() {
        return null;
    }

    /**
     * Gets the maximum number of messages this DLQ can hold before alerting or dropping messages.
     * This is important for preventing DLQ overflow in high-failure scenarios.
     *
     * @return The capacity limit, or -1 if unlimited.
     */
    default long getCapacityLimit() {
        return -1L;
    }
}