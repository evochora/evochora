package org.evochora.datapipeline.resources.topics;

import java.time.Instant;
import java.util.concurrent.TimeUnit;

import jakarta.jms.BytesMessage;
import jakarta.jms.Connection;
import jakarta.jms.JMSException;
import jakarta.jms.MessageConsumer;
import jakarta.jms.Session;
import jakarta.jms.Topic;

import org.apache.activemq.artemis.api.jms.ActiveMQJMSConstants;
import org.evochora.datapipeline.resources.broker.BrokerManagement.BrokerManagementException;
import org.evochora.datapipeline.api.contracts.TopicEnvelope;
import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.util.CauseChain;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.protobuf.Message;

/**
 * ActiveMQ Artemis implementation of a topic reader.
 * <p>
 * Uses JMS 2.0 Shared Subscriptions for Competing Consumers support.
 * Uses Artemis INDIVIDUAL_ACKNOWLEDGE mode for precise message acknowledgment.
 * <p>
 * <strong>Unreadable Message Handling:</strong>
 * A message that fails deserialization is NOT acknowledged. Instead, {@link Session#recover()}
 * is called, which returns the message to the broker for redelivery. Nothing is lost by that,
 * so every such delivery is reported with a warning. The message is delivered again until a
 * reader can read it; other messages are delivered in between.
 * <p>
 * <strong>Stuck Message Handling:</strong>
 * Tracks when messages are received (claimed). The parent {@link ArtemisTopicResource}
 * runs a watchdog thread that calls {@link #isStuck(Instant)} periodically. If a message
 * has been held too long without acknowledgment, {@link #recover()} is called to force
 * session recovery, causing the broker to redeliver the message to another consumer.
 *
 * @param <T> The message type (must be a Protobuf {@link Message}).
 */
public class ArtemisTopicReaderDelegate<T extends Message> 
    extends AbstractTopicDelegateReader<ArtemisTopicResource<T>, T, jakarta.jms.Message> {

    private static final Logger log = LoggerFactory.getLogger(ArtemisTopicReaderDelegate.class);

    /** The timeout that stands for waiting until a message comes. */
    private static final long RECEIVE_FOR_EVER = -1;
    
    /**
     * The reader's connection and its session: opened on first use, given up when the connection
     * loses the broker, and opened anew by the next receive. Guarded by this object's monitor.
     */
    private Connection connection;
    private Session session;
    private final String consumerGroup; // The base name for the subscription
    
    // Volatile and lazily initialized to ensure thread-safety and robustness
    // against out-of-order calls to setSimulationRun()
    private volatile MessageConsumer consumer;
    
    // Keep track of the topic and subscription this consumer is attached to
    private volatile String activeTopicName;
    private volatile String activeSubscriptionName;
    
    // Stuck message tracking - volatile for watchdog thread visibility
    private volatile Instant claimedAt;

    /**
     * Creates a new Artemis reader delegate.
     *
     * @param parent  The parent resource managing this delegate
     * @param context Resource context with consumer group configuration
     */
    public ArtemisTopicReaderDelegate(ArtemisTopicResource<T> parent, ResourceContext context) {
        super(parent, context);
        this.consumerGroup = context.parameters().get("consumerGroup");
        
        // The connection, the session and the consumer are created on the first receive, so that
        // a reader can be created also while the broker cannot be reached.

        // Register with parent for watchdog monitoring
        parent.registerReader(this);

        log.debug("Created Artemis reader delegate for consumer group='{}', claimTimeout={}s",
            consumerGroup, parent.getClaimTimeoutSeconds());
    }

    /**
     * Opens the reader's connection and session, on first use and after the connection was given
     * up for having lost the broker. With the connection the consumer on it is gone as well.
     *
     * @throws JMSException if the broker cannot be reached
     */
    private synchronized void openConnectionIfNeeded() throws JMSException {
        if (connection != null && parent.isGone(connection)) {
            dropConnection();
        }
        if (connection == null) {
            Connection opened = parent.createConnection();
            try {
                // Use INDIVIDUAL_ACKNOWLEDGE for precise message acknowledgment.
                session = opened.createSession(false, ActiveMQJMSConstants.INDIVIDUAL_ACKNOWLEDGE);
                connection = opened;
            } catch (JMSException | RuntimeException e) {
                parent.closeConnection(opened);
                throw e;
            }
        }
    }

    private synchronized boolean connectionIsGone() {
        return connection == null || parent.isGone(connection);
    }

    /** Closes the reader's connection, if it has one, and forgets the consumer that was on it. */
    private synchronized void dropConnection() {
        if (connection != null) {
            parent.closeConnection(connection);
            connection = null;
            session = null;
            consumer = null;
            activeTopicName = null;
            activeSubscriptionName = null;
        }
    }

    @Override
    protected synchronized void onSimulationRunSet(String simulationRunId) {
        super.onSimulationRunSet(simulationRunId);
        // The parent resource has updated its effectiveTopicName.
        // We must recreate our consumer to subscribe to the new topic and use a new unique subscription name.
        try {
            ensureConsumerInitialized();
            log.debug("Artemis consumer for group '{}' was recreated for new runId '{}'. New subscription: '{}' on topic '{}'.",
                this.consumerGroup, simulationRunId, this.activeSubscriptionName, this.activeTopicName);
        } catch (JMSException | BrokerManagementException e) {
            // The broker did not answer. The next receive opens the connection and subscribes;
            // nothing is lost by waiting
            parent.disturbance().attemptFailed(e.getMessage());
        }
    }

    /**
     * Closes the current consumer if it exists and sets it to null.
     * This forces lazy recreation on the next receive call.
     */
    private synchronized void invalidateConsumer() {
        if (this.consumer != null) {
            try {
                // IMPORTANT: In JMS, closing the consumer of a durable subscription does NOT
                // remove the subscription from the broker. This is by design.
                // Since our subscription name is now dynamic per runId, we don't need to
                // worry about unsubscribing, as the old subscription will simply be abandoned.
                this.consumer.close();
            } catch (JMSException e) {
                log.warn("Error closing invalidated Artemis consumer for subscription '{}': {}. A new consumer will be created anyway.",
                        activeSubscriptionName, CauseChain.messages(e));
                recordError("CONSUMER_CLOSE_FAILED", "Failed to close an invalidated consumer",
                    "Subscription: " + activeSubscriptionName + ", Cause: " + e.getMessage());
            } finally {
                this.consumer = null;
                this.activeTopicName = null;
                this.activeSubscriptionName = null;
            }
        }
    }

    /**
     * Ensures the consumer is initialized and subscribed to the correct topic.
     * <p>
     * Implements lazy initialization and re-creation after invalidation.
     * <p>
     * <b>Journal Retention Replay:</b>
     * If journal retention is enabled and this is a NEW subscription (queue
     * doesn't exist in broker), we trigger a replay of all retained messages
     * after creating the subscription. This gives new consumer groups access
     * to all historical messages.
     *
     * @throws JMSException if consumer creation fails
     */
    private synchronized void ensureConsumerInitialized() throws JMSException {
        openConnectionIfNeeded();
        final String targetTopicName = parent.getTopicName();
        final String runId = parent.getSimulationRunId();

        // Build subscription name: baseTopicName + consumerGroup + runId for global uniqueness
        // The baseTopicName prefix prevents collisions between different topic resources
        // that might use the same consumer group name.
        final String targetSubscriptionName = parent.getBaseTopicName() + "_" + this.consumerGroup
            + (runId != null ? "_" + runId.trim() : "");

        // If consumer exists and is on correct subscription, nothing to do
        if (this.consumer != null && targetSubscriptionName.equals(this.activeSubscriptionName)) {
            return;
        }

        // Invalidate old consumer if exists
        invalidateConsumer();

        // =================================================================
        // Journal Retention: Detect if this is a NEW subscription
        // =================================================================
        boolean shouldReplay = false;
        // Artemis names the queue of a JMS shared durable subscription after the subscription,
        // and the subscription name carries the topic's name as its prefix.
        String brokerQueueName = targetSubscriptionName;

        // A subscription is settled once it exists in the broker and has the messages it was
        // owed. Until then every attempt works it out anew, so that an attempt the broker did not
        // answer leaves nothing behind that would make the next one skip the replay.
        final String subscription = parent.subscriptionKey(targetTopicName, targetSubscriptionName);
        if (!ArtemisTopicResource.isSubscriptionSettled(subscription)) {
            if (!ArtemisTopicResource.owesHistory(subscription) && !parent.queueExistsInBroker(brokerQueueName)) {
                // The broker does not know the subscription: it is new, and stays owed the history
                // until the replay has succeeded, also if this attempt fails after creating it
                ArtemisTopicResource.markHistoryOwed(subscription);
                log.debug("Detected NEW subscription '{}' on topic '{}' - will replay history",
                    targetSubscriptionName, targetTopicName);
            }
            shouldReplay = ArtemisTopicResource.owesHistory(subscription);
        }
        // =================================================================

        // Create the JMS consumer (this creates the queue in broker if not exists)
        Topic topic = session.createTopic(targetTopicName);
        this.consumer = session.createSharedDurableConsumer(topic, targetSubscriptionName);
        this.activeTopicName = targetTopicName;
        this.activeSubscriptionName = targetSubscriptionName;

        log.debug("Artemis consumer initialized for topic '{}' with subscription '{}'",
            this.activeTopicName, this.activeSubscriptionName);

        // =================================================================
        // Journal Retention: Trigger replay for new subscriptions
        // =================================================================
        if (shouldReplay) {
            try {
                // A broker without a retention journal has no history to replay; the group starts
                // with the messages sent from now on, as on any topic without retention.
                parent.triggerReplay(targetTopicName, brokerQueueName);
            } catch (BrokerManagementException e) {
                // The consumer must not read without the history: a new consumer group exists to
                // work through the messages that are already there. It is given up for this
                // attempt, and the next one replays, since the subscription stays owed the history.
                invalidateConsumer();
                throw e;
            }
        }
        ArtemisTopicResource.settleSubscription(subscription);
        // =================================================================
    }

    @Override
    protected ReceivedEnvelope<jakarta.jms.Message> receiveEnvelope(long timeout, TimeUnit unit) throws InterruptedException {
        boolean forEver = timeout == 0 && unit == null;
        long deadlineMs = forEver ? Long.MAX_VALUE : System.currentTimeMillis() + unit.toMillis(timeout);
        // A receive that fails for the broker is repeated until the deadline. The caller gets
        // nothing then, as when no message came, and is never handed the failure.
        while (true) {
            try {
                ReceivedEnvelope<jakarta.jms.Message> received =
                    receiveOnce(forEver ? RECEIVE_FOR_EVER : Math.max(1, deadlineMs - System.currentTimeMillis()));
                parent.disturbance().attemptSucceeded();
                return received;
            } catch (JMSException | BrokerManagementException e) {
                // Check if this is caused by thread interruption (graceful shutdown)
                if (CauseChain.isInterruptInduced(e)) {
                    log.debug("JMS receive interrupted during shutdown (topic: {})", activeTopicName);
                    throw new InterruptedException("JMS receive interrupted");
                }
                parent.disturbance().attemptFailed(e.getMessage());
                long leftMs = deadlineMs - System.currentTimeMillis();
                if (leftMs <= 0) {
                    return null;
                }
                Thread.sleep(Math.min(parent.retryIntervalMs(), leftMs));
            }
        }
    }

    /**
     * Receives one message in one attempt.
     *
     * @param timeoutMs how long to wait for a message, or {@link #RECEIVE_FOR_EVER}
     * @return the message, or null if none came in time or the one that came cannot be read
     * @throws JMSException if the broker cannot be asked
     */
    private ReceivedEnvelope<jakarta.jms.Message> receiveOnce(long timeoutMs) throws JMSException {
        {
            // Lazy initialization: ensure consumer exists and is on the correct topic
            ensureConsumerInitialized();
            
            final MessageConsumer receivingFrom = this.consumer;
            if (receivingFrom == null) {
                throw new JMSException("The reader has no consumer: its connection was closed");
            }
            jakarta.jms.Message message = timeoutMs == RECEIVE_FOR_EVER
                ? receivingFrom.receive()
                : receivingFrom.receive(timeoutMs);

            if (message == null) {
                // A receive also returns nothing when its connection is given up under it. That
                // is the broker gone, not a wait that ended without a message.
                if (connectionIsGone()) {
                    throw new JMSException("The connection to the broker is lost");
                }
                return null;
            }
            
            // Track claim time for stuck message detection
            this.claimedAt = Instant.now();
            
            if (message instanceof BytesMessage bytesMessage) {
                // Read bytes
                long length = bytesMessage.getBodyLength();
                byte[] data = new byte[(int) length];
                bytesMessage.readBytes(data);

                // Deserialize Envelope — errors are non-fatal (corrupt message, not transport failure)
                TopicEnvelope envelope;
                try {
                    envelope = TopicEnvelope.parseFrom(data);
                } catch (Exception e) {
                    // Do NOT acknowledge: session.recover() marks unacknowledged messages for
                    // redelivery, and the broker delivers the message again.
                    int deliveryCount = getDeliveryCount(message);
                    log.warn("Failed to deserialize message from topic '{}' (delivery #{})",
                        activeTopicName, deliveryCount);
                    recordError("DESERIALIZE_FAILED", "Message deserialization failed",
                        "Topic: " + activeTopicName + ", Delivery: " + deliveryCount
                            + ", Error: " + e.getMessage());

                    parent.recordUnreadableMessage();

                    session.recover();
                    clearClaimTracking();
                    return null;
                }

                // Record metrics (O(1) - AtomicLong increment + SlidingWindowCounter)
                parent.recordRead();

                // Return with message itself as ACK token
                return new ReceivedEnvelope<>(envelope, message);
            } else {
                // Non-BytesMessage: cannot process. Left unacknowledged, it is delivered again.
                int deliveryCount = getDeliveryCount(message);
                log.warn("Received non-BytesMessage in Artemis topic '{}': {} (delivery #{})",
                    activeTopicName, message.getClass().getName(), deliveryCount);
                parent.recordUnreadableMessage();
                session.recover();
                clearClaimTracking();
                return null;
            }

        }
    }
    
    /**
     * Extracts the JMS delivery count from a message.
     * <p>
     * Uses the standard {@code JMSXDeliveryCount} property which Artemis sets on each delivery.
     * Returns 0 if the property is unavailable (defensive fallback).
     *
     * @param message the JMS message
     * @return delivery count (1 = first delivery), or 0 if unavailable
     */
    private int getDeliveryCount(jakarta.jms.Message message) {
        try {
            return message.getIntProperty("JMSXDeliveryCount");
        } catch (JMSException e) {
            return 0;
        }
    }


    @Override
    protected void acknowledgeMessage(jakarta.jms.Message message) {
        try {
            message.acknowledge();
            // Record metrics (O(1) - AtomicLong increment)
            parent.recordAcknowledge();
        } catch (JMSException e) {
            // ACK failures during shutdown are harmless - message will be redelivered.
            // Consumers are idempotent, so redelivery on next startup is safe.
            // Log at DEBUG to keep shutdown logs clean.
            log.debug("ACK failed (will redeliver on restart): topic={}, subscription={}", 
                activeTopicName, activeSubscriptionName);
        } finally {
            // Clear tracking regardless of ACK success
            clearClaimTracking();
        }
    }
    
    /**
     * Clears the claim tracking state after successful acknowledgment or recovery.
     */
    private void clearClaimTracking() {
        this.claimedAt = null;
    }
    
    /**
     * Returns the subscription name (consumer group) for this reader.
     *
     * @return The subscription name
     */
    String getSubscriptionName() {
        // Return the dynamic, active subscription name
        return activeSubscriptionName;
    }
    
    /**
     * Checks if this reader has a stuck message.
     * <p>
     * A message is considered stuck if it was received before the given threshold
     * and has not been acknowledged.
     *
     * @param threshold Messages received before this time are considered stuck
     * @return {@code true} if there is a stuck message
     */
    boolean isStuck(Instant threshold) {
        Instant claimed = this.claimedAt;
        return claimed != null && claimed.isBefore(threshold);
    }
    
    /**
     * Forces session recovery to trigger broker-side redelivery of unacknowledged messages.
     * <p>
     * Called by the watchdog when a stuck message is detected. This clears the claim
     * tracking and calls {@link Session#recover()}, which tells the broker to redeliver
     * all unacknowledged messages in this session.
     *
     * @throws JMSException if session recovery fails
     */
    synchronized void recover() throws JMSException {
        // Clear tracking first (message will be redelivered)
        clearClaimTracking();

        // Session.recover() marks all unacknowledged messages for redelivery. Without a
        // connection the broker has put them back already.
        if (connection != null && !parent.isGone(connection)) {
            session.recover();
        }
        
        log.debug("Session recovered for Artemis reader (topic: {}, subscription: {})", activeTopicName, activeSubscriptionName);
    }

    @Override
    public UsageState getUsageState(String usageType) {
        return UsageState.ACTIVE;
    }

    @Override
    protected void closeDelegate() throws Exception {
        // Unregister from parent watchdog
        parent.unregisterReader(this);
        
        // The connection takes its session and its consumer with it. A connection that has lost
        // the broker is given up, so that closing never waits for the broker.
        dropConnection();
    }
}
