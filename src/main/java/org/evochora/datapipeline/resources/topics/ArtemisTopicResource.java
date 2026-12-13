package org.evochora.datapipeline.resources.topics;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import jakarta.jms.Connection;
import jakarta.jms.ConnectionFactory;
import jakarta.jms.JMSException;

import org.apache.activemq.artemis.api.core.QueueConfiguration;
import org.apache.activemq.artemis.api.core.RoutingType;
import org.apache.activemq.artemis.api.core.client.FailoverEventType;
import org.apache.activemq.artemis.jms.client.ActiveMQConnection;
import org.apache.activemq.artemis.jms.client.ActiveMQConnectionFactory;
import org.messaginghub.pooled.jms.JmsPoolConnectionFactory;
import org.evochora.datapipeline.api.memory.IMemoryEstimatable;
import org.evochora.datapipeline.api.memory.MemoryEstimate;
import org.evochora.datapipeline.api.memory.SimulationParameters;
import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.api.resources.topics.ITopicReader;
import org.evochora.datapipeline.api.resources.topics.ITopicWriter;
import org.evochora.datapipeline.resources.Disturbance;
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
 * <strong>JMS Session Threading:</strong>
 * <ul>
 *   <li>Writer: Session pooling via {@link JmsPoolConnectionFactory} — each send borrows
 *       a pooled session, sends, then returns the session to the pool. This avoids TCP
 *       round-trips for session creation.</li>
 *   <li>Reader: Dedicated connection with {@code INDIVIDUAL_ACKNOWLEDGE} and long-lived
 *       session for durable subscriptions. Not pooled.</li>
 * </ul>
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

    /** The value of Artemis' reconnect attempts that stands for no limit. */
    private static final int RECONNECT_FOR_EVER = -1;
    
    /** Fast-path registry of known subscriptions (format: "topicName::subscriptionName"). */
    private static final Set<String> knownSubscriptions = ConcurrentHashMap.newKeySet();
    
    private final String brokerUrl;
    private final int serverId;
    private final String baseTopicName; // Renamed from topicName
    private final ActiveMQConnectionFactory connectionFactory;
    private final int claimTimeoutSeconds;

    // Writer: pooled session factory — each send borrows a session from the pool.
    // Avoids TCP round-trips for session creation while keeping thread safety.
    private final JmsPoolConnectionFactory writerPool;

    /** Whether the broker is away, and the lines in the log that tell of it. */
    private final Disturbance disturbance;

    /** What the resource asks its broker beyond sending and receiving. */
    private final BrokerManagement broker;
    
    // The effective topic name, incorporating the runId if set
    private volatile String effectiveTopicName;
    
    // Track connections to close them on shutdown
    private final Set<Connection> openConnections = ConcurrentHashMap.newKeySet();
    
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

        // Create ConnectionFactory and writer pool
        try {
            this.connectionFactory = new ActiveMQConnectionFactory(brokerUrl);
            this.connectionFactory.setUser(topicOptions.username());
            this.connectionFactory.setPassword(topicOptions.password());
            // A connection that is lost is set up again, however long the broker is away
            this.connectionFactory.setReconnectAttempts(RECONNECT_FOR_EVER);
            this.connectionFactory.setConsumerWindowSize(topicOptions.consumerWindowSize());

            // Writer pool: wraps the raw factory to pool sessions for send operations.
            // One connection is sufficient for InVM; increase for TCP under high throughput.
            this.writerPool = new JmsPoolConnectionFactory();
            this.writerPool.setConnectionFactory(connectionFactory);
            this.writerPool.setMaxConnections(topicOptions.maxPoolConnections());
            this.writerPool.start();

            // Connection for what the resource asks its broker beyond sending and receiving
            Connection ownConnection = createConnection();
            watch(ownConnection);
            this.broker = new BrokerManagement(ownConnection, connectionFactory.getCallTimeout());

            log.debug("Artemis topic resource '{}' initialized (url={}, topic={}, claimTimeout={}s)",
                name, brokerUrl, effectiveTopicName, claimTimeoutSeconds);

        } catch (JMSException e) {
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
     * @return a started JMS connection tracked for cleanup on close
     * @throws JMSException if connection creation fails
     */
    protected Connection createConnection() throws JMSException {
        Connection connection = connectionFactory.createConnection();
        try {
            connection.start();
        } catch (JMSException e) {
            connection.close();
            throw e;
        }
        openConnections.add(connection);
        return connection;
    }

    /**
     * Returns the writer session pool for topic writer delegates.
     * <p>
     * Writers borrow a pooled session per send, avoiding TCP round-trips for session
     * creation while maintaining thread safety (JMS sessions are not thread-safe).
     *
     * @return the shared writer connection pool
     */
    ConnectionFactory getWriterPool() {
        return writerPool;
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
                connection.close();
            } catch (JMSException e) {
                log.warn("Error closing JMS connection");
            }
            openConnections.remove(connection);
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
    protected void onSimulationRunSet(String simulationRunId) {
        // Physically isolate topics by runId to prevent consumers from reading
        // messages from a different simulation run.
        if (simulationRunId != null && !simulationRunId.trim().isEmpty()) {
            this.effectiveTopicName = this.baseTopicName + "_" + simulationRunId.trim();
            log.debug("Artemis topic for '{}' is now physically isolated for runId '{}'. Effective topic name: {}",
                baseTopicName, simulationRunId, effectiveTopicName);
            storeMessagesSentBeforeTheFirstConsumerGroup();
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
     * Has the given connection tell this resource when it loses its broker and when it has it
     * back, which Artemis knows before any operation fails: a receive simply waits through an
     * outage.
     *
     * @param connection a connection of this resource
     * @throws JMSException if the connection takes no listener
     */
    private void watch(Connection connection) throws JMSException {
        ((ActiveMQConnection) connection).setFailoverListener(event -> {
            if (event == FailoverEventType.FAILURE_DETECTED) {
                disturbance.began("the connection to the broker is lost");
            } else if (event == FailoverEventType.FAILOVER_COMPLETED) {
                disturbance.ended();
            }
        });
    }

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
        return connectionFactory.getRetryInterval();
    }

    /**
     * Whether the broker has a queue of the given name. A reader asks this before it subscribes,
     * to tell a consumer group that is new from one the broker already knows.
     * <p>
     * A broker that cannot be asked is a failure, not an answer: taking the queue for existing
     * would make a new consumer group miss the history, taking it for missing would replay the
     * history to a group that has processed it.
     *
     * @param queueName the name of the queue (the subscription name)
     * @return true if the queue exists
     * @throws RuntimeException if the broker cannot be asked
     */
    boolean queueExistsInBroker(String queueName) {
        try {
            return broker.queueExists(queueName);
        } catch (BrokerManagementException e) {
            String errorMsg = String.format(
                "Cannot determine if queue '%s' exists in broker. " +
                "Broker query failed: %s. " +
                "Consumer cannot start safely - fix broker connectivity first.",
                queueName, e.getMessage());
            log.error(errorMsg);
            throw new RuntimeException(errorMsg, e);
        }
    }

    /**
     * Registers a subscription in the in-memory registry.
     * <p>
     * Returns true if this is the first time we've seen this subscription
     * in the current JVM lifetime. Used as fast-path before broker query.
     * <p>
     * <b>Thread Safety:</b> Safe to call concurrently (uses ConcurrentHashMap).
     *
     * @param topicName the topic name (address), must not be null
     * @param subscriptionName the subscription name, must not be null
     * @return true if newly registered (first time), false if already known
     */
    static boolean registerSubscriptionInMemory(String topicName, String subscriptionName) {
        String key = topicName + "::" + subscriptionName;
        return knownSubscriptions.add(key);
    }

    /**
     * Clears the static in-memory subscription registry.
     * <p>
     * Must be called between tests to prevent stale state from skipping
     * broker queries and replay logic in subsequent test runs.
     */
    static void resetKnownSubscriptionsForTesting() {
        knownSubscriptions.clear();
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
        
        super.close(); // Closes delegates (readers/writers)

        broker.close();

        // Stop writer pool first (returns pooled connections/sessions)
        try {
            writerPool.stop();
        } catch (Exception e) {
            log.debug("Error stopping writer pool: {}", e.getMessage());
        }

        // Close all tracked reader connections
        for (Connection conn : openConnections) {
            try {
                conn.close();
            } catch (Exception e) {
                // Ignore connection close errors during shutdown
            }
        }
        openConnections.clear();
        readerDelegates.clear();

        // Close the underlying factory (releases server locator, Netty transport channels)
        try {
            connectionFactory.close();
        } catch (Exception e) {
            log.debug("Error closing connection factory: {}", e.getMessage());
        }
    }
}
