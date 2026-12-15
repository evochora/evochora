package org.evochora.datapipeline.resources.topics;

import org.evochora.datapipeline.api.contracts.TopicEnvelope;

/**
 * What a reader delegate hands to {@link AbstractTopicDelegateReader} for one received message:
 * the {@link TopicEnvelope} as it was read, and the token by which the delegate will recognise the
 * message when it is acknowledged.
 * <p>
 * {@link AbstractTopicDelegateReader} unpacks the envelope and builds the
 * {@link org.evochora.datapipeline.api.resources.topics.TopicMessage} a service receives from it.
 * The token passes through unread; only the delegate that issued it knows what it holds.
 *
 * @param envelope The wrapped Protobuf envelope (contains message_id, timestamp, Any payload).
 * @param acknowledgeToken Implementation-specific token for acknowledgment.
 * @param <ACK> The acknowledgment token type.
 */
public record ReceivedEnvelope<ACK>(TopicEnvelope envelope, ACK acknowledgeToken) {
}

