package org.evochora.datapipeline.resources.topics;

import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import org.evochora.datapipeline.api.contracts.TopicEnvelope;
import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.api.resources.topics.IResourceTopicReader;
import org.evochora.datapipeline.api.resources.topics.TopicMessage;
import org.evochora.datapipeline.utils.monitoring.SlidingWindowCounter;
import org.evochora.util.ConfigReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Abstract base class for topic reader delegates.
 * <p>
 * This class implements {@link org.evochora.datapipeline.api.resources.topics.ITopicReader#receive()} and
 * {@link org.evochora.datapipeline.api.resources.topics.ITopicReader#poll(long, TimeUnit)}
 * to automatically unwrap {@link TopicEnvelope} before returning to the service.
 * <p>
 * <strong>Message Unwrapping:</strong>
 * The {@code receive()} and {@code poll()} methods are {@code final} to enforce the following flow:
 * <ol>
 *   <li>Delegate to {@link #receiveEnvelope(long, TimeUnit)} for technology-specific reading</li>
 *   <li>Extract {@link TopicEnvelope} and acknowledgment token from {@link ReceivedEnvelope}</li>
 *   <li>Unpack {@code google.protobuf.Any} payload using dynamic type resolution</li>
 *   <li>Return {@link TopicMessage} with unwrapped payload and acknowledgment token</li>
 * </ol>
 * <p>
 * <strong>Consumer Group:</strong>
 * The settings of the binding must name it, as {@code consumer-group}.
 * <p>
 * <strong>Subclass Responsibilities:</strong>
 * <ul>
 *   <li>Implement {@link #receiveEnvelope(long, TimeUnit)} to read from the underlying topic</li>
 *   <li>Implement {@link #acknowledgeMessage(Object)} for technology-specific acknowledgment</li>
 *   <li>Implement {@link #releaseMessage(Object)} for a message the caller did not process</li>
 *   <li>Optionally override {@link #onSimulationRunSet(String)} for run-specific setup (inherited from {@link AbstractTopicDelegate})</li>
 * </ul>
 *
 * @param <P> The parent topic resource type.
 * @param <T> The message type.
 * @param <ACK> The acknowledgment token type.
 */
public abstract class AbstractTopicDelegateReader<P extends AbstractTopicResource<T, ACK>, T extends Message, ACK> 
    extends AbstractTopicDelegate<P> implements IResourceTopicReader<T, ACK> {
    
    /**
     * The settings of a topic reader, read from the settings of the binding.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    private static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys(AbstractTopicDelegate.Settings.KEYS);
        private static final String CONSUMER_GROUP = KEYS.add("consumer-group");

        /** The consumer group the reader belongs to; not blank. */
        private final String consumerGroup;

        /** The settings every topic delegate has. */
        private final AbstractTopicDelegate.Settings base;

        /**
         * Reads the settings from the settings of the binding.
         *
         * @param reader the reader of the block
         * @throws org.evochora.util.InvalidConfigurationException if the consumer group is missing or empty, or
         *                                       a setting is of the wrong type or out of its range; the
         *                                       message names the setting
         */
        private Settings(ConfigReader reader) {
            consumerGroup = reader.requiredString(CONSUMER_GROUP);
            if (consumerGroup.isBlank()) {
                throw reader.invalid(CONSUMER_GROUP, "must not be empty");
            }
            base = new AbstractTopicDelegate.Settings(reader);
        }
    }

    private static final Logger log = LoggerFactory.getLogger(AbstractTopicDelegateReader.class);
    
    /** The consumer group of this reader, from the setting {@code consumer-group} of its binding. */
    protected final String consumerGroup;

    // Delegate-level metrics (O(1), tracked by abstract class)
    private final AtomicLong messagesReceived = new AtomicLong(0);
    private final AtomicLong messagesAcknowledged = new AtomicLong(0);
    private final SlidingWindowCounter readThroughput;
    
    /**
     * Creates a new reader delegate.
     *
     * @param parent The parent topic resource.
     * @param context The binding, whose settings must name the consumer group.
     * @throws org.evochora.util.InvalidConfigurationException if the settings of the binding are rejected; the
     *                                       message names the setting
     */
    protected AbstractTopicDelegateReader(P parent, ResourceContext context) {
        this(parent, new Settings(ConfigReader.ofEntry(context.settings(), Settings.KEYS)));
    }

    private AbstractTopicDelegateReader(P parent, Settings settings) {
        super(parent, settings.base);
        this.consumerGroup = settings.consumerGroup;
        this.readThroughput = new SlidingWindowCounter(metricsWindowSeconds);
    }
    
    @Override
    public final String getConsumerGroup() {
        return consumerGroup;
    }

    @Override
    public final TopicMessage<T, ACK> receive() throws InterruptedException {
        ReceivedEnvelope<ACK> received = receiveEnvelope(0, null);  // Block indefinitely
        if (received == null) {
            throw new IllegalStateException("receiveEnvelope() returned null in blocking mode");
        }
        TopicMessage<T, ACK> message = unwrapEnvelope(received);
        
        // Track message received (O(1), after successful receive)
        messagesReceived.incrementAndGet();
        readThroughput.recordCount();
        
        return message;
    }
    
    @Override
    public final TopicMessage<T, ACK> poll(long timeout, TimeUnit unit) throws InterruptedException {
        ReceivedEnvelope<ACK> received = receiveEnvelope(timeout, unit);
        if (received == null) {
            return null;  // Timeout, no message
        }
        
        TopicMessage<T, ACK> message = unwrapEnvelope(received);
        
        // Track message received (O(1), after successful receive)
        messagesReceived.incrementAndGet();
        readThroughput.recordCount();
        
        return message;
    }
    
    @Override
    public final void ack(TopicMessage<T, ACK> message) {
        if (message == null) {
            throw new NullPointerException("Message cannot be null");
        }
        acknowledgeMessage(message.acknowledgeToken());
        
        // Track acknowledgment (O(1), after successful ack)
        messagesAcknowledged.incrementAndGet();
    }
    
    /**
     * {@inheritDoc}
     * <p>
     * Passes the message's token to {@link #releaseMessage(Object)}.
     */
    @Override
    public final void release(TopicMessage<T, ACK> message) {
        if (message == null) {
            throw new NullPointerException("Message cannot be null");
        }
        releaseMessage(message.acknowledgeToken());
    }

    @Override
    protected void addCustomMetrics(Map<String, Number> metrics) {
        super.addCustomMetrics(metrics);  // Parent's aggregate metrics

        // Delegate-level metrics (tracked by abstract class)
        metrics.put("delegate_messages_received", messagesReceived.get());
        metrics.put("delegate_messages_acknowledged", messagesAcknowledged.get());
        metrics.put("delegate_read_throughput_per_sec", readThroughput.getRate());
    }
    
    /**
     * Receives a wrapped envelope from the underlying topic implementation.
     * <p>
     * The subclass reads the next message that is due for this reader's consumer group and
     * returns it together with the token by which {@link #acknowledgeMessage(Object)} will
     * identify it later.
     * <p>
     * <strong>Blocking Behavior:</strong>
     * <ul>
     *   <li>If {@code timeout == 0} and {@code unit == null}: Block indefinitely</li>
     *   <li>Otherwise: Wait up to {@code timeout} and return {@code null} if no message</li>
     * </ul>
     *
     * @param timeout Maximum time to wait (0 for indefinite blocking).
     * @param unit Time unit (null for indefinite blocking).
     * @return The received envelope with acknowledgment token, or null if timeout.
     * @throws InterruptedException if interrupted while waiting.
     */
    protected abstract ReceivedEnvelope<ACK> receiveEnvelope(long timeout, TimeUnit unit) throws InterruptedException;
    
    /**
     * Acknowledges a message using the implementation-specific token.
     * <p>
     * The subclass records that this reader's consumer group has processed the message the token
     * identifies, so that the group does not receive it again.
     *
     * @param acknowledgeToken The acknowledgment token.
     */
    protected abstract void acknowledgeMessage(ACK acknowledgeToken);

    /**
     * Releases a message that the caller did not process, using the implementation-specific token.
     * <p>
     * The subclass may let its topic hand the message out again sooner than the claim timeout, as
     * {@link org.evochora.datapipeline.api.resources.topics.ITopicReader#release} describes, or do
     * nothing, in which case the message comes again when its claim expires.
     *
     * @param acknowledgeToken The acknowledgment token of the message.
     */
    protected abstract void releaseMessage(ACK acknowledgeToken);
    
    /**
     * Unwraps a TopicEnvelope to extract the payload and create a TopicMessage.
     * <p>
     * Uses dynamic type resolution from {@code google.protobuf.Any}. The type URL embedded
     * in the Any payload (e.g., {@code "type.googleapis.com/org.evochora.datapipeline.api.contracts.BatchInfo"})
     * is used to load the appropriate message class at runtime.
     * <p>
     * <strong>Type Agnostic:</strong>
     * This approach does not require a static {@code messageType} field or configuration.
     * The same topic infrastructure can handle any Protobuf message type, making it flexible
     * for future extensions.
     *
     * @param received The received envelope with acknowledgment token.
     * @return The unwrapped TopicMessage.
     * @throws RuntimeException if the message class cannot be loaded or deserialization fails.
     */
    private TopicMessage<T, ACK> unwrapEnvelope(ReceivedEnvelope<ACK> received) {
        TopicEnvelope envelope = received.envelope();
        
        try {
            com.google.protobuf.Any anyPayload = envelope.getPayload();
            
            // Extract the fully qualified class name from the type URL
            // Format: "type.googleapis.com/org.evochora.datapipeline.api.contracts.BatchInfo"
            // Extract everything after the FIRST '/' to get full package.ClassName
            String typeUrl = anyPayload.getTypeUrl();
            String className = typeUrl.contains("/") 
                ? typeUrl.substring(typeUrl.indexOf('/') + 1)  // Full path after first '/'
                : typeUrl;  // Fallback if no domain prefix
            
            // Dynamically load the message class
            @SuppressWarnings("unchecked")
            Class<? extends Message> messageClass = (Class<? extends Message>) Class.forName(className);
            
            // Unpack the payload
            @SuppressWarnings("unchecked")
            T payload = (T) anyPayload.unpack(messageClass);
            
            return new TopicMessage<>(
                payload,
                envelope.getTimestamp(),
                envelope.getMessageId(),
                consumerGroup,
                received.acknowledgeToken()
            );
            
        } catch (InvalidProtocolBufferException e) {
            log.warn("Failed to deserialize message from topic '{}'", parent.getResourceName());
            parent.recordUnreadableMessage();
            recordError("DESERIALIZATION_ERROR", "Protobuf deserialization failed", 
                "Topic: " + parent.getResourceName() + ", MessageId: " + envelope.getMessageId());
            throw new RuntimeException("Deserialization failed for messageId: " + envelope.getMessageId(), e);
        } catch (ClassNotFoundException e) {
            log.error("Unknown message type in topic '{}'", parent.getResourceName());
            parent.recordUnreadableMessage();
            recordError("UNKNOWN_TYPE", "Message type not found", 
                "Topic: " + parent.getResourceName() + ", TypeUrl: " + envelope.getPayload().getTypeUrl());
            throw new RuntimeException("Unknown message type: " + envelope.getPayload().getTypeUrl(), e);
        }
    }
    
    // Note: getUsageState() is inherited from IResource and MUST be implemented
    // by concrete subclasses.
    // Each implementation checks its own delegate-specific state (connection, queue, notification availability, etc.)
}

