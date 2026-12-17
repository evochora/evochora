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
}