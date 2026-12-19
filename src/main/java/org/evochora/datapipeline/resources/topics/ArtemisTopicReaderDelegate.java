package org.evochora.datapipeline.resources.topics;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import jakarta.jms.BytesMessage;
import jakarta.jms.JMSException;
import jakarta.jms.MessageConsumer;
import jakarta.jms.Session;
import jakarta.jms.Topic;

import org.apache.activemq.artemis.api.jms.ActiveMQJMSConstants;
import org.evochora.datapipeline.backends.artemis.BrokerSession;
import org.evochora.datapipeline.backends.artemis.BrokerManagement.BrokerManagementException;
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
 * <strong>Released and Stuck Messages:</strong>
 * The session is recovered in two cases, and the broker then delivers every message of this
 * reader that is not acknowledged again, after its redelivery delay, to this or another consumer
 * of the group:
 * <ul>
 *   <li>The reader's own thread recovers it when the caller releases a message it did not
 *       process ({@link #releaseMessage(jakarta.jms.Message)}).</li>
 *   <li>The watchdog recovers it for a reader that holds a message longer than the claim timeout
 *       without releasing it. The reader keeps, for every message it has received and not yet
 *       acknowledged, the time it received it; the parent {@link ArtemisTopicResource} runs a
 *       watchdog thread that calls {@link #isStuck(Instant)} periodically and, if the oldest of
 *       these messages has been held too long, {@link #recover()}.</li>
 * </ul>
 * <p> A message is forgotten once the broker has taken its acknowledgment; one whose
 * acknowledgment failed stays held. A recovery, and the loss or replacement
 * of the consumer, forget all of them, since the broker delivers them again.
 * <p>
 * <strong>Thread Safety:</strong> the record of held messages is written by the thread that
 * receives and acknowledges, and read and cleared by the watchdog thread.
 *
 * @param <T> The message type (must be a Protobuf {@link Message}).
 */
public class ArtemisTopicReaderDelegate<T extends Message> 
    extends AbstractTopicDelegateReader<ArtemisTopicResource<T>, T, jakarta.jms.Message> {

    private static final Logger log = LoggerFactory.getLogger(ArtemisTopicReaderDelegate.class);

    /** The timeout that stands for waiting until a message comes. */
    private static final long RECEIVE_FOR_EVER = -1;
    
    /** The reader's connection, opened by the first receive and replaced after a loss. */
    private final BrokerSession connection;
    /** The session the consumer was created on: another session needs another consumer. */
    private volatile Session consumerSession;
    
    // Volatile and lazily initialized to ensure thread-safety and robustness
    // against out-of-order calls to setSimulationRun()
    private volatile MessageConsumer consumer;
    
    // Keep track of the topic and subscription this consumer is attached to
    private volatile String activeTopicName;
    private volatile String activeSubscriptionName;
    
    /**
     * The messages received and not yet acknowledged, with the time each was received. A message
     * is its own key: it is the acknowledge token handed out with it, and Artemis compares its
     * messages by identity.
     */
    private final Map<jakarta.jms.Message, Instant> heldMessages = new ConcurrentHashMap<>();

    /**
     * Creates a new Artemis reader delegate.
     *
     * @param parent  The parent resource managing this delegate
     * @param context Resource context with consumer group configuration
     */
    public ArtemisTopicReaderDelegate(ArtemisTopicResource<T> parent, ResourceContext context) {
        super(parent, context);
        // INDIVIDUAL_ACKNOWLEDGE: each message is confirmed by itself, when it has been processed
        this.connection = parent.newSession(false, ActiveMQJMSConstants.INDIVIDUAL_ACKNOWLEDGE);

        // Register with parent for watchdog monitoring
        parent.registerReader(this);

        log.debug("Created Artemis reader delegate for consumer group='{}', claim-timeout={}s",
            consumerGroup, parent.getClaimTimeoutSeconds());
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
        } catch (JMSException e) {
            // The broker did not answer. The next receive opens the connection and subscribes;
            // nothing is lost by waiting
            connection.attemptFailed(e);
        } catch (BrokerManagementException e) {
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
                // The broker delivers the messages of a closed consumer again
                forgetHeldMessages();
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
        final Session session = connection.get();
        if (session != consumerSession) {
            // The consumer went with the connection it was on, and the broker delivers the
            // messages it held again
            forgetHeldMessages();
            this.consumer = null;
            this.activeTopicName = null;
            this.activeSubscriptionName = null;
            this.consumerSession = null;
        }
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
        this.consumerSession = session;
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
                connection.attemptSucceeded();
                return received;
            } catch (JMSException e) {
                if (connection.attemptFailed(e) == BrokerSession.Failure.INTERRUPTED) {
                    log.debug("JMS receive interrupted during shutdown (topic: {})", activeTopicName);
                    throw new InterruptedException("JMS receive interrupted");
                }
            } catch (BrokerManagementException e) {
                // The replay goes over the topic's management access, which has a connection of its own
                if (CauseChain.isInterruptInduced(e)) {
                    throw new InterruptedException("JMS receive interrupted");
                }
                parent.disturbance().attemptFailed(e.getMessage());
            }
            long leftMs = deadlineMs - System.currentTimeMillis();
            if (leftMs <= 0) {
                return null;
            }
            connection.awaitRetry(leftMs);
            if (System.currentTimeMillis() >= deadlineMs) {
                // The time the caller gave is over: no further attempt begins
                return null;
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
            
            final Session session = this.consumerSession;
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
                if (connection.current() != session) {
                    throw new JMSException("The connection to the broker is lost");
                }
                return null;
            }
            
            heldMessages.put(message, Instant.now());
            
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
                    forgetHeldMessages();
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
                recordError("UNEXPECTED_MESSAGE_TYPE", "Message is not a BytesMessage",
                    "Topic: " + activeTopicName + ", Delivery: " + deliveryCount
                        + ", Type: " + message.getClass().getName());
                parent.recordUnreadableMessage();
                session.recover();
                forgetHeldMessages();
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
            heldMessages.remove(message);
            // Record metrics (O(1) - AtomicLong increment)
            parent.recordAcknowledge();
        } catch (JMSException e) {
            // The message stays held: the broker has not taken the acknowledgment, so it is
            // delivered again, after the claim timeout or when the session ends. Consumers are
            // idempotent, so that is safe. At DEBUG, because this happens at every shutdown.
            log.debug("ACK failed (the message is delivered again): topic={}, subscription={}",
                activeTopicName, activeSubscriptionName);
        }
    }
    
    /**
     * {@inheritDoc}
     * <p>
     * Recovers the session on the caller's thread, as {@link #recover()} does: every message of
     * this reader that is not acknowledged is delivered again after the broker's redelivery delay,
     * the released one among them. If the broker does not take the recovery, the reader gives up
     * its consumer, as {@link #recover()} describes: the broker then delivers every message the
     * consumer held again, and the reader subscribes anew at its next poll.
     */
    @Override
    protected void releaseMessage(jakarta.jms.Message message) {
        try {
            recover();
        } catch (JMSException e) {
            log.debug("Release failed, the consumer is given up and its messages are delivered again: topic={}, subscription={}: {}",
                activeTopicName, activeSubscriptionName, CauseChain.messages(e));
        }
    }

    /**
     * Forgets every held message, when the broker is to deliver all of them again.
     */
    private void forgetHeldMessages() {
        heldMessages.clear();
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
     * Checks if this reader has a stuck message: whether the oldest message it holds without
     * acknowledgment was received before the given threshold.
     * <p>
     * Called by the watchdog thread of the parent resource.
     *
     * @param threshold Messages received before this time are considered stuck
     * @return {@code true} if there is a stuck message
     */
    boolean isStuck(Instant threshold) {
        for (Instant receivedAt : heldMessages.values()) {
            if (receivedAt.isBefore(threshold)) {
                return true;
            }
        }
        return false;
    }
    
    /**
     * Forces session recovery to trigger broker-side redelivery of unacknowledged messages.
     * <p>
     * Called by the watchdog when a stuck message is detected, and on the reader's own thread
     * when a message is released. This forgets every held
     * message and calls {@link Session#recover()}, which tells the broker to redeliver
     * all unacknowledged messages in this session.
     * <p>
     * If the broker does not take the recovery, the reader gives up its consumer: the broker
     * delivers every message of a closed consumer again, so the forgotten messages are not left
     * unacknowledged with no one to recover them, and the next receive subscribes anew.
     *
     * @throws JMSException if session recovery fails; the consumer is given up by then
     */
    synchronized void recover() throws JMSException {
        // Forgotten before the recovery: a message the reader receives in between is delivered
        // again and stays recorded until it is acknowledged, where the other order would forget
        // a message delivered after the recovery
        forgetHeldMessages();

        // Session.recover() marks all unacknowledged messages for redelivery. Without a
        // connection the broker has put them back already.
        Session open = connection.current();
        if (open != null && open == consumerSession) {
            try {
                open.recover();
            } catch (JMSException e) {
                invalidateConsumer();
                throw e;
            }
        }
        
        log.debug("Session recovered for Artemis reader (topic: {}, subscription: {})", activeTopicName, activeSubscriptionName);
    }

    /**
     * {@inheritDoc}
     * <p>
     * The state is that of the topic.
     */
    @Override
    public UsageState getUsageState(String usageType) {
        return parent.getUsageState(usageType);
    }

    @Override
    protected void closeDelegate() throws Exception {
        // Unregister from parent watchdog
        parent.unregisterReader(this);
        
        // The connection takes its session and its consumer with it, and a reader that waits
        // for the next attempt stops waiting
        connection.close();
    }
}
