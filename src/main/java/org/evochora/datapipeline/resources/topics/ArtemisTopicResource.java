package org.evochora.datapipeline.resources.topics;

import org.apache.activemq.artemis.api.core.RoutingType;
import org.apache.activemq.artemis.api.core.QueueConfiguration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import jakarta.jms.Connection;
import jakarta.jms.JMSException;

import org.evochora.util.CauseChain;
import org.evochora.datapipeline.api.memory.IMemoryEstimatable;
import org.evochora.datapipeline.api.memory.MemoryEstimate;
import org.evochora.datapipeline.api.memory.SimulationParameters;
import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.api.resources.topics.ITopicReader;
import org.evochora.datapipeline.api.resources.topics.ITopicWriter;
import org.evochora.datapipeline.resources.Disturbance;
import org.evochora.datapipeline.resources.broker.BrokerConnections;
import org.evochora.datapipeline.resources.broker.BrokerManagement;
import org.evochora.datapipeline.resources.broker.BrokerManagement.BrokerManagementException;
import org.evochora.datapipeline.resources.broker.EmbeddedBrokerRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.protobuf.Message;
import com.typesafe.config.Config;

/**
 * ActiveMQ Artemis-based topic implementation.
 * <p>
 * Provides high-performance, persistent messaging using either:
 * <ul>
 *   <li>In-VM transport (vm://0) - Ultra low latency, in-process</li>
 *   <li>TCP transport (tcp://host:port) - Networked, distributed</li>
 * </ul>
 * <p>
 * <strong>Persistence:</strong>
 * Uses Artemis Journal (Append-Only) for durability. Faster than SQL-based H2.
 * <p>
 * <strong>Connections:</strong> every writer and every reader has a connection of its own with
 * a session it keeps: a writer for sending, a reader with {@code INDIVIDUAL_ACKNOWLEDGE} for its
 * durable subscription. What the resource asks its broker goes over the connection of its
 * management access.
 * <p>
 * <strong>Competing Consumers:</strong>
 * Supported natively via JMS 2.0 Shared Subscriptions.
 * <p>
 * <strong>Stuck Message Handling:</strong>
 * A watchdog thread monitors all reader delegates. If a message is held without
 * acknowledgment longer than {@code claimTimeout}, the session is recovered,
 * causing the broker to redeliver the message to another consumer.
 *
 * @param <T> The message type (must be a Protobuf {@link Message}).
 */
public class ArtemisTopicResource<T extends Message> extends AbstractTopicResource<T, jakarta.jms.Message> 
        implements IMemoryEstimatable {
    
    private static final Logger log = LoggerFactory.getLogger(ArtemisTopicResource.class);

    
    /** Subscriptions this JVM knows to exist in the broker with what they were owed (as {@link #subscriptionKey} names them). */
    private static final Set<String> settledSubscriptions = ConcurrentHashMap.newKeySet();

    /** New subscriptions that are still owed the messages sent before them (as {@link #subscriptionKey} names them). */
    private static final Set<String> subscriptionsOwedTheHistory = ConcurrentHashMap.newKeySet();
    
    private final String brokerUrl;
    private final int serverId;
    private final String baseTopicName; // Renamed from topicName
    private final int claimTimeoutSeconds;

    // The connections to the broker, of which every writer, reader and the management access opens its own
    private final BrokerConnections connections;

    /** Whether the broker is away, and the lines in the log that tell of it. */
    private final Disturbance disturbance;

    /** What the resource asks its broker beyond sending and receiving. */
    private final BrokerManagement broker;
    
    // The effective topic name, incorporating the runId if set
    private volatile String effectiveTopicName;
    
    
    // Track reader delegates for stuck message detection
    private final Set<ArtemisTopicReaderDelegate<T>> readerDelegates = ConcurrentHashMap.newKeySet();
    
    private final long maxSizeBytesForEstimation;


    // Watchdog for stuck message detection (null if claimTimeout disabled)
    private final ScheduledExecutorService watchdog;

    /**
     * Creates a new Artemis topic resource.
     *
     * @param name    the resource's name
     * @param options the resource's options, as {@link ArtemisTopicOptions} reads them
     * @throws IllegalArgumentException if an option is missing
     */
    public ArtemisTopicResource(String name, Config options) {
        super(name, options);
        
        ArtemisTopicOptions topicOptions = ArtemisTopicOptions.fromConfig(name, options);
        this.disturbance = new Disturbance(log,
            "Topic resource '" + name + "' (broker " + topicOptions.brokerUrl() + ")", this::recordError);
        this.brokerUrl = topicOptions.brokerUrl();
        this.serverId = EmbeddedBrokerRegistry.parseInVmServerId(brokerUrl);
        this.baseTopicName = topicOptions.topicName();
        this.effectiveTopicName = this.baseTopicName; // Default to base name until runId is set
        this.claimTimeoutSeconds = topicOptions.claimTimeoutSeconds();
        this.maxSizeBytesForEstimation = topicOptions.maxSizeBytesForEstimation();

        // For a vm://N URL the broker runs in this process, so a missing one is always a
        // misconfiguration or a wrong startup order: the broker process has to start before the
        // pipeline. The check names that cause, where the failed connection alone would not.
        if (serverId >= 0 && !EmbeddedBrokerRegistry.isBrokerStarted(serverId)) {
            throw new IllegalStateException("Resource '" + name + "' is configured for the embedded broker at '"
                + brokerUrl + "', but no broker with serverId=" + serverId + " is running. "
                + "The broker process must start before the pipeline.");
        }

        this.connections = new BrokerConnections(brokerUrl, topicOptions.username(), topicOptions.password(),
            topicOptions.consumerWindowSize(), 0);

        try {
            // What the resource asks its broker beyond sending and receiving
            this.broker = new BrokerManagement(connections, disturbance);

            log.debug("Artemis topic resource '{}' initialized (url={}, topic={}, claimTimeout={}s)",
                name, brokerUrl, effectiveTopicName, claimTimeoutSeconds);

        } catch (JMSException | RuntimeException e) {
            // Nobody gets hold of a resource whose construction failed, so what it has opened
            // so far is closed here. A connection left open would go on reporting disturbances
            // in the name of a topic the node does not have.
            connections.close();
            log.error("Failed to initialize Artemis topic resource '{}'", name);
            recordError("INIT_FAILED", "Artemis initialization failed", "Topic: " + name + ", Url: " + brokerUrl);
            throw new RuntimeException("Failed to initialize Artemis topic: " + name, e);
        }
        
        // Start watchdog if claimTimeout is enabled
        if (claimTimeoutSeconds > 0) {
            this.watchdog = Executors.newSingleThreadScheduledExecutor(
                r -> {
                    Thread t = new Thread(r, "artemis-watchdog-" + name);
                    t.setDaemon(true);
                    return t;
                });
            
            // Check interval: claimTimeout/10 but at least 10 seconds, at most 60 seconds
            long checkIntervalSeconds = Math.max(10, Math.min(60, claimTimeoutSeconds / 10));
            watchdog.scheduleAtFixedRate(
                this::checkStuckMessages,
                checkIntervalSeconds,
                checkIntervalSeconds,
                TimeUnit.SECONDS);
            
            log.debug("Artemis watchdog started for '{}' (check interval: {}s)", name, checkIntervalSeconds);
        } else {
            this.watchdog = null;
            log.debug("Artemis watchdog disabled for '{}' (claimTimeout=0)", name);
        }
    }

    /**
     * Checks all reader delegates for stuck messages.
     * <p>
     * Called periodically by the watchdog thread. If a delegate has held a message
     * longer than {@code claimTimeoutSeconds}, forces session recovery to trigger
     * broker-side redelivery.
     */
    private void checkStuckMessages() {
        if (claimTimeoutSeconds <= 0) {
            return;
        }
        
        Instant threshold = Instant.now().minusSeconds(claimTimeoutSeconds);
        
        for (ArtemisTopicReaderDelegate<T> reader : readerDelegates) {
            if (reader.isStuck(threshold)) {
                String consumerGroup = reader.getSubscriptionName();
                log.warn("Stuck message detected in topic '{}' (consumer: {}), forcing session recovery for redelivery",
                    effectiveTopicName, consumerGroup);
                
                try {
                    reader.recover();
                    recordError("STUCK_MESSAGE_RECOVERED", 
                        "Stuck message recovered via session.recover()", 
                        "Consumer: " + consumerGroup + ", Timeout: " + claimTimeoutSeconds + "s");
                } catch (Exception e) {
                    log.error("Failed to recover session for stuck message in topic '{}' (consumer: {})",
                        effectiveTopicName, consumerGroup);
                    recordError("STUCK_MESSAGE_RECOVERY_FAILED",
                        "Failed to recover stuck message",
                        "Consumer: " + consumerGroup + ", Error: " + e.getMessage());
                }
            }
        }
    }
    
    /**
     * Registers a reader delegate for watchdog monitoring.
     *
     * @param reader The reader delegate to track
     */
    void registerReader(ArtemisTopicReaderDelegate<T> reader) {
        readerDelegates.add(reader);
    }
    
    /**
     * Unregisters a reader delegate from watchdog monitoring.
     *
     * @param reader The reader delegate to remove
     */
    void unregisterReader(ArtemisTopicReaderDelegate<T> reader) {
        readerDelegates.remove(reader);
    }
    
    /**
     * Returns the claim timeout in seconds.
     *
     * @return Claim timeout (0 = disabled)
     */
    public int getClaimTimeoutSeconds() {
        return claimTimeoutSeconds;
    }
    
    /**
     * Creates a raw JMS connection for reader delegates.
     * <p>
     * Readers need dedicated connections with {@code INDIVIDUAL_ACKNOWLEDGE} mode
     * and long-lived sessions for durable subscriptions. Session pooling does not
     * apply to readers.
     *
     * <p>
     * The connection is given up the moment it loses the broker, so that no call of its reader
     * waits for the broker inside Artemis; the reader then opens a new one.
     *
     * @return a started JMS connection tracked for cleanup on close
     * @throws JMSException if the broker cannot be reached
     */
    protected Connection createConnection() throws JMSException {
        return connections.open(disturbance);
    }

    /**
     * Drops a connection of a reader or writer without asking the broker, after a call on it was
     * broken off.
     *
     * @param connection a connection {@link #createConnection()} returned
     */
    void discardConnection(Connection connection) {
        connections.discard(connection);
    }

    /**
     * Whether a connection of a reader has been given up or closed.
     *
     * @param connection a connection {@link #createConnection()} returned
     * @return true if the reader has to open a new one
     */
    boolean isGone(Connection connection) {
        return connections.isGone(connection);
    }

    /**
     * Closes a JMS connection opened by this resource and removes it from the set closed at
     * shutdown.
     * <p>
     * A failing close is logged and swallowed, so the method can be used on a shutdown path
     * without guarding it. A null connection is ignored.
     *
     * @param connection the connection to close, may be null
     */
    protected void closeConnection(Connection connection) {
        if (connection != null) {
            try {
                connections.release(connection);
            } catch (JMSException e) {
                log.warn("Error closing JMS connection");
                recordError("CONNECTION_CLOSE_FAILED", "Failed to close a JMS connection", e.getMessage());
            }
        }
    }

    /**
     * Returns the topic name that sends and subscriptions currently use.
     * <p>
     * Before a simulation run is set this is the configured base name; afterwards it is that name
     * with the run ID appended. Callers must read it per operation instead of caching it, because
     * setting the run changes it.
     *
     * @return the topic name in effect, never null
     */
    public String getTopicName() {
        return effectiveTopicName;
    }

    /**
     * Returns the base topic name (without runId suffix).
     * <p>
     * Used by readers to build unique subscription names that include the topic name,
     * preventing queue name collisions between different topics.
     *
     * @return Base topic name (e.g., "batch-topic")
     */
    public String getBaseTopicName() {
        return baseTopicName;
    }

    @Override
    protected ITopicReader<T, jakarta.jms.Message> createReaderDelegate(ResourceContext context) {
        return new ArtemisTopicReaderDelegate<>(this, context);
    }

    @Override
    protected ITopicWriter<T> createWriterDelegate(ResourceContext context) {
        return new ArtemisTopicWriterDelegate<>(this, context);
    }

    @Override
    protected UsageState getWriteUsageState() {
        // Lightweight check if we can create a session? 
        // Or simply assume ACTIVE if brokerStarted.
        // For now, assume ACTIVE if no recent errors.
        return UsageState.ACTIVE;
    }

    @Override
    protected UsageState getReadUsageState() {
        return UsageState.ACTIVE;
    }
    
    @Override
    protected void onSimulationRunSet(String simulationRunId) throws InterruptedException {
        // Physically isolate topics by runId to prevent consumers from reading
        // messages from a different simulation run.
        if (simulationRunId != null && !simulationRunId.trim().isEmpty()) {
            this.effectiveTopicName = this.baseTopicName + "_" + simulationRunId.trim();
            log.debug("Artemis topic for '{}' is now physically isolated for runId '{}'. Effective topic name: {}",
                baseTopicName, simulationRunId, effectiveTopicName);
            // No message of the run may be sent before this has succeeded. A broker that cannot
            // be reached is waited for; a broker that refuses is a failure.
            while (true) {
                try {
                    storeMessagesSentBeforeTheFirstConsumerGroup();
                    disturbance.attemptSucceeded();
                    break;
                } catch (BrokerManagementException e) {
                    if (CauseChain.isInterruptInduced(e)) {
                        throw new InterruptedException("Interrupted while setting the topic up for the run");
                    }
                    if (!e.brokerUnreachable()) {
                        throw e;
                    }
                    disturbance.attemptFailed(e.getMessage());
                    Thread.sleep(retryIntervalMs());
                }
            }
        } else {
            this.effectiveTopicName = this.baseTopicName;
            log.debug("Artemis topic for '{}' is using base topic name: {}", baseTopicName, effectiveTopicName);
        }
    }

    @Override
    public List<MemoryEstimate> estimateWorstCaseMemory(SimulationParameters params) {
        // Estimate Artemis memory usage based on the configured maxSizeBytes for the address,
        // which represents the max heap buffer before paging. Add a baseline for the broker itself.
        long brokerBaseline = 32L * 1024 * 1024; // ~32MB baseline for broker internals
        long estimatedBytes = brokerBaseline + this.maxSizeBytesForEstimation;

        return List.of(new MemoryEstimate(
            getResourceName(),
            estimatedBytes,
            "Artemis Broker (" + (brokerBaseline / 1024 / 1024) + "MB) + Topic Heap Buffer ("
                + (this.maxSizeBytesForEstimation / 1024 / 1024) + "MB)",
            MemoryEstimate.Category.TOPIC
        ));
    }

    // =========================================================================
    // Journal Retention API
    // =========================================================================

    /**
     * Makes sure that no message of this run is lost while no consumer group is subscribed.
     * <p>
     * Artemis keeps a message only for the consumer groups that are subscribed when it is sent.
     * While no group is subscribed, Artemis throws every message away. A run that was recorded
     * without indexers could then never be indexed.
     * <p>
     * This method creates one extra queue on the topic, before the first message is sent. With
     * it Artemis writes every message to its journal, and a consumer group that subscribes later
     * gets the messages from there.
     * <p>
     * Nobody reads the extra queue. Artemis keeps only the newest message in it, so it does not
     * grow.
     */
    private void storeMessagesSentBeforeTheFirstConsumerGroup() {
        broker.createQueue(QueueConfiguration.of(effectiveTopicName + ".stored")
            .setAddress(effectiveTopicName).setAutoCreateAddress(true)
            .setRoutingType(RoutingType.MULTICAST).setDurable(true).setRingSize(1L));
    }

    /**
     * What this resource knows about a disturbance of its broker. Its readers and writers report
     * their attempts here.
     *
     * @return the resource's disturbance record
     */
    Disturbance disturbance() {
        return disturbance;
    }

    /**
     * How long to wait before an operation that failed is tried again: the interval at which the
     * connection itself is tried again.
     *
     * @return the interval in milliseconds
     */
    long retryIntervalMs() {
        return connections.retryIntervalMs();
    }

    /**
     * Whether the broker has a queue of the given name. A reader asks this before it subscribes,
     * to tell a consumer group that is new from one the broker already knows.
     *
     * @param queueName the name of the queue (the subscription name)
     * @return true if the queue exists
     * @throws BrokerManagementException if the broker cannot be asked; the reader then tries
     *                                   again and neither subscribes nor replays before it knows
     */
    boolean queueExistsInBroker(String queueName) {
        return broker.queueExists(queueName);
    }

    /**
     * Names a subscription for what this JVM remembers about it. The broker is part of the name:
     * a topic of the same name at another broker has subscriptions of its own.
     *
     * @param topicName the topic
     * @param subscriptionName the subscription on it
     * @return the name under which the subscription is remembered
     */
    String subscriptionKey(String topicName, String subscriptionName) {
        return brokerUrl + "::" + topicName + "::" + subscriptionName;
    }

    /**
     * Whether a subscription needs nothing more in this JVM: it exists in the broker, and it has
     * the messages it was owed.
     *
     * @param subscription the subscription, as {@link #subscriptionKey} names it
     * @return true if it is settled
     */
    static boolean isSubscriptionSettled(String subscription) {
        return settledSubscriptions.contains(subscription);
    }

    /**
     * Notes that a subscription is new and is owed the messages sent before it. The note stays
     * until {@link #settleSubscription(String)}, so that an attempt that fails after the
     * subscription was created in the broker still leads to a replay.
     *
     * @param subscription the subscription, as {@link #subscriptionKey} names it
     */
    static void markHistoryOwed(String subscription) {
        subscriptionsOwedTheHistory.add(subscription);
    }

    /**
     * Whether a subscription is still owed the messages sent before it.
     *
     * @param subscription the subscription, as {@link #subscriptionKey} names it
     * @return true if a replay is still to be done for it
     */
    static boolean owesHistory(String subscription) {
        return subscriptionsOwedTheHistory.contains(subscription);
    }

    /**
     * Notes that a subscription exists in the broker and has what it was owed.
     *
     * @param subscription the subscription, as {@link #subscriptionKey} names it
     */
    static void settleSubscription(String subscription) {
        settledSubscriptions.add(subscription);
        subscriptionsOwedTheHistory.remove(subscription);
    }

    /**
     * Forgets what this JVM knows about subscriptions.
     * <p>
     * Must be called between tests to prevent stale state from skipping
     * broker queries and replay logic in subsequent test runs.
     */
    static void resetKnownSubscriptionsForTesting() {
        settledSubscriptions.clear();
        subscriptionsOwedTheHistory.clear();
    }

    /**
     * Has the broker deliver the messages it retains for an address once more, into one queue of
     * that address. Used when a consumer group is new, to give it the messages sent before it
     * subscribed.
     *
     * @param addressName the address (topic) whose retained messages to deliver again
     * @param queueName the queue to deliver them into (the subscription name)
     * @return true if the broker replays; false if it keeps no retention journal
     * @throws BrokerManagementException if the replay fails or the broker cannot be asked
     */
    boolean triggerReplay(String addressName, String queueName) {
        log.debug("Replaying retained messages from address '{}' to queue '{}'...", addressName, queueName);
        long startTime = System.currentTimeMillis();
        boolean replayed = broker.replay(addressName, queueName);
        log.debug("Replay for queue '{}' {} after {} ms", queueName,
            replayed ? "completed" : "skipped, the broker keeps no retention journal",
            System.currentTimeMillis() - startTime);
        return replayed;
    }

    @Override
    public void close() throws Exception {
        // Stop watchdog first
        if (watchdog != null) {
            watchdog.shutdown();
            try {
                if (!watchdog.awaitTermination(5, TimeUnit.SECONDS)) {
                    watchdog.shutdownNow();
                }
            } catch (InterruptedException e) {
                watchdog.shutdownNow();
                Thread.currentThread().interrupt();
            }
            log.debug("Artemis watchdog stopped for '{}'", getResourceName());
        }
        
        // The connections first: a connection that has lost the broker is given up, and every
        // call that waits on it returns. What follows then finds its sessions closed already
        // and waits for nothing.
        connections.close();

        super.close(); // Closes delegates (readers/writers)

        broker.close();

        readerDelegates.clear();
    }
}
