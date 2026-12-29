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

import jakarta.jms.JMSException;

import org.evochora.util.CauseChain;
import org.evochora.util.ConfigReader;
import org.evochora.datapipeline.api.memory.IMemoryEstimatable;
import org.evochora.datapipeline.api.memory.MemoryEstimate;
import org.evochora.datapipeline.api.memory.SimulationParameters;
import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.api.resources.topics.ITopicReader;
import org.evochora.datapipeline.api.resources.topics.ITopicWriter;
import org.evochora.datapipeline.resources.Disturbance;
import org.evochora.datapipeline.backends.artemis.BrokerSession;
import org.evochora.datapipeline.backends.artemis.BrokerConnections;
import org.evochora.datapipeline.backends.artemis.BrokerManagement;
import org.evochora.datapipeline.backends.artemis.BrokerManagement.BrokerManagementException;
import org.evochora.datapipeline.backends.artemis.EmbeddedBrokerRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.protobuf.Message;
import com.typesafe.config.Config;

/**
 * A topic kept by an ActiveMQ Artemis broker.
 * <p>
 * The broker is reached either in the same process, over the in-VM transport
 * ({@code vm://0}), or on another machine over TCP ({@code tcp://host:port}).
 * <p>
 * <strong>Persistence:</strong>
 * Messages are sent as persistent. A broker that keeps a journal holds each of them across a
 * restart until every consumer group has acknowledged it.
 * <p>
 * <strong>Rules of the topic's address:</strong> the resource sets them at the broker for the address
 * of each run, before the first message is sent there. The address holds messages in memory up to
 * {@code max-size} and pages the rest to disk, so that a writer never waits for the consumers.
 * A message that is not acknowledged is delivered again after a delay, which lets later messages
 * pass it: a topic keeps no order.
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
 * acknowledgment longer than {@code claim-timeout}, the session is recovered,
 * causing the broker to redeliver the message to another consumer.
 *
 * @param <T> The message type (must be a Protobuf {@link Message}).
 */
public class ArtemisTopicResource<T extends Message> extends AbstractTopicResource<T, jakarta.jms.Message> 
        implements IMemoryEstimatable {

    /**
     * The settings of an {@link ArtemisTopicResource}, read from its {@code settings} block. Every
     * setting is required; the shipped values stand in {@code reference.conf}.
     */
    private static final class Settings {

        /** The greatest page size: a consumer group reads two pages back, and Artemis counts that in an int. */
        private static final int MAX_PAGE_SIZE_BYTES = Integer.MAX_VALUE / 2;

        private static final ConfigReader.Keys KEYS =
            new ConfigReader.Keys(AbstractTopicResource.Settings.KEYS);
        private static final String BROKER_URL = KEYS.add("broker-url");
        private static final String USERNAME = KEYS.add("username");
        private static final String PASSWORD = KEYS.add("password");
        private static final String TOPIC_NAME = KEYS.add("topic-name");
        private static final String CLAIM_TIMEOUT = KEYS.add("claim-timeout");
        private static final String CONSUMER_WINDOW_SIZE = KEYS.add("consumer-window-size");
        private static final String REDELIVERY_DELAY = KEYS.add("redelivery-delay");
        private static final String REDELIVERY_MULTIPLIER = KEYS.add("redelivery-multiplier");
        private static final String MAX_REDELIVERY_DELAY = KEYS.add("max-redelivery-delay");
        private static final String MAX_SIZE = KEYS.add("max-size");
        private static final String PAGE_SIZE = KEYS.add("page-size");

        /**
         * Where the topic's broker is: {@code vm://<serverId>} for a broker in this process,
         * {@code tcp://<host>:<port>} for the broker of another node.
         */
        private final String brokerUrl;

        /** The user the resource logs in to the broker as. */
        private final String username;

        /** That user's password. */
        private final String password;

        /** The name of the topic in the broker, to which the run's id is added. */
        private final String topicName;

        /**
         * The milliseconds after which a message that was delivered and not acknowledged is delivered again;
         * whole seconds, 0 for never.
         */
        private final long claimTimeoutMs;

        /** The bytes of messages a consumer fetches ahead of its work; 0 for none. */
        private final int consumerWindowSize;

        /** The milliseconds before a message that was not acknowledged is delivered again; at least 0. */
        private final long redeliveryDelayMs;

        /** The factor the delay grows by with every further delivery; at least 1. */
        private final double redeliveryMultiplier;

        /** The milliseconds the delay grows to at most; not below {@code redeliveryDelayMs}. */
        private final long maxRedeliveryDelayMs;

        /**
         * The bytes of messages the topic holds in memory before it pages to disk; at least 1, since
         * without a limit its memory would not be bounded.
         */
        private final long maxSizeBytes;

        /**
         * The bytes of one page file; at least 1, not above {@code maxSizeBytes}, and at most
         * {@value #MAX_PAGE_SIZE_BYTES}.
         */
        private final int pageSizeBytes;

        /** The settings every topic resource has. */
        private final AbstractTopicResource.Settings base;

        /**
         * Reads the settings from the block of the resource.
         *
         * @param reader the reader of the block
         * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, of the wrong type or out of
         *                                       its range, the longest redelivery delay is smaller than
         *                                       the first, or the page size is greater than the memory
         *                                       limit; the message names the setting
         */
        private Settings(ConfigReader reader) {
            brokerUrl = reader.requiredString(BROKER_URL);
            username = reader.requiredString(USERNAME);
            password = reader.requiredString(PASSWORD);
            topicName = reader.requiredString(TOPIC_NAME);
            claimTimeoutMs = reader.requiredDuration(CLAIM_TIMEOUT, TimeUnit.SECONDS, 0, MAX_CLAIM_TIMEOUT_MS);
            consumerWindowSize = (int) reader.requiredBytes(CONSUMER_WINDOW_SIZE, 0, Integer.MAX_VALUE);
            redeliveryDelayMs = reader.requiredDuration(REDELIVERY_DELAY, 0);
            redeliveryMultiplier = reader.requiredDouble(REDELIVERY_MULTIPLIER, 1);
            maxRedeliveryDelayMs = reader.requiredDuration(MAX_REDELIVERY_DELAY, 0);
            maxSizeBytes = reader.requiredBytes(MAX_SIZE, 1);
            pageSizeBytes = (int) reader.requiredBytes(PAGE_SIZE, 1, MAX_PAGE_SIZE_BYTES);
            base = new AbstractTopicResource.Settings(reader);

            if (maxRedeliveryDelayMs < redeliveryDelayMs) {
                throw reader.invalid(MAX_REDELIVERY_DELAY, "must not be smaller than '" + REDELIVERY_DELAY
                    + "', but was " + reader.requiredString(MAX_REDELIVERY_DELAY) + " and "
                    + reader.requiredString(REDELIVERY_DELAY));
            }
            // The broker rejects such a page size only when the topic is set up for its run
            if (pageSizeBytes > maxSizeBytes) {
                throw reader.invalid(PAGE_SIZE, "must not be greater than '" + MAX_SIZE
                    + "', but was " + reader.requiredString(PAGE_SIZE) + " and " + reader.requiredString(MAX_SIZE));
            }
        }
    }
    
    private static final Logger log = LoggerFactory.getLogger(ArtemisTopicResource.class);

    
    /** Subscriptions this JVM knows to exist in the broker with what they were owed (as {@link #subscriptionKey} names them). */
    private static final Set<String> settledSubscriptions = ConcurrentHashMap.newKeySet();

    /** New subscriptions that are still owed the messages sent before them (as {@link #subscriptionKey} names them). */
    private static final Set<String> subscriptionsOwedTheHistory = ConcurrentHashMap.newKeySet();
    
    private final String brokerUrl;
    private final int serverId;
    private final String baseTopicName;
    private final long claimTimeoutMs;

    /** The rules of the topic's address at the broker, as the settings give them. */
    private final long redeliveryDelayMs;
    private final double redeliveryMultiplier;
    private final long maxRedeliveryDelayMs;
    private final long maxSizeBytes;
    private final int pageSizeBytes;

    /** The bytes of paged messages the queue of one consumer group reads back into memory at a time. */
    private final int readBackLimitBytes;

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


    // Watchdog for stuck message detection (null if claim-timeout disabled)
    private final ScheduledExecutorService watchdog;

    /**
     * Creates a new Artemis topic resource.
     *
     * @param name     the resource's name
     * @param settings the resource's settings, as {@link Settings} reads them
     * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, unknown or out of its range
     */
    public ArtemisTopicResource(String name, Config settings) {
        this(name, new Settings(ConfigReader.ofEntry(settings, Settings.KEYS)));
    }

    private ArtemisTopicResource(String name, Settings settings) {
        super(name, settings.base);

        this.disturbance = new Disturbance(log,
            "Topic resource '" + name + "' (broker " + settings.brokerUrl + ")", this::recordError);
        this.brokerUrl = settings.brokerUrl;
        this.serverId = EmbeddedBrokerRegistry.parseInVmServerId(brokerUrl);
        this.baseTopicName = settings.topicName;
        this.effectiveTopicName = this.baseTopicName; // Default to base name until runId is set
        this.claimTimeoutMs = settings.claimTimeoutMs;
        this.redeliveryDelayMs = settings.redeliveryDelayMs;
        this.redeliveryMultiplier = settings.redeliveryMultiplier;
        this.maxRedeliveryDelayMs = settings.maxRedeliveryDelayMs;
        this.maxSizeBytes = settings.maxSizeBytes;
        this.pageSizeBytes = settings.pageSizeBytes;
        this.readBackLimitBytes = 2 * pageSizeBytes;

        // For a vm://N URL the broker runs in this process, so a missing one is always a
        // misconfiguration or a wrong startup order: the broker process has to start before the
        // pipeline. The check names that cause, where the failed connection alone would not.
        if (serverId >= 0 && !EmbeddedBrokerRegistry.isBrokerStarted(serverId)) {
            throw new IllegalStateException("configured for the embedded broker at '"
                + brokerUrl + "', but no broker with server-id=" + serverId + " is running. "
                + "The broker process must start before the pipeline.");
        }

        this.connections = new BrokerConnections(brokerUrl, settings.username, settings.password,
            settings.consumerWindowSize, 0);

        try {
            // What the resource asks its broker beyond sending and receiving
            this.broker = new BrokerManagement(connections, disturbance);

            log.debug("Artemis topic resource '{}' initialized (url={}, topic={}, claim-timeout={}s)",
                name, brokerUrl, effectiveTopicName, TimeUnit.MILLISECONDS.toSeconds(claimTimeoutMs));

        } catch (JMSException | RuntimeException e) {
            // Nobody gets hold of a resource whose construction failed, so what it has opened
            // so far is closed here. A connection left open would go on reporting disturbances
            // in the name of a topic the node does not have.
            connections.close();
            throw new RuntimeException("cannot connect to broker " + brokerUrl + ": "
                + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()), e);
        }
        
        // Start watchdog if claim-timeout is enabled
        if (claimTimeoutMs > 0) {
            this.watchdog = Executors.newSingleThreadScheduledExecutor(
                r -> {
                    Thread t = new Thread(r, "artemis-watchdog-" + name);
                    t.setDaemon(true);
                    return t;
                });
            
            // Check interval: claim-timeout/10 but at least 10 seconds, at most 60 seconds
            long checkIntervalSeconds = Math.max(10, Math.min(60, TimeUnit.MILLISECONDS.toSeconds(claimTimeoutMs) / 10));
            watchdog.scheduleAtFixedRate(
                this::checkStuckMessages,
                checkIntervalSeconds,
                checkIntervalSeconds,
                TimeUnit.SECONDS);
            
            log.debug("Artemis watchdog started for '{}' (check interval: {}s)", name, checkIntervalSeconds);
        } else {
            this.watchdog = null;
            log.debug("Artemis watchdog disabled for '{}' (claim-timeout=0)", name);
        }
    }

    /**
     * Checks all reader delegates for stuck messages.
     * <p>
     * Called periodically by the watchdog thread. If a delegate has held a message
     * longer than {@code claimTimeoutMs}, forces session recovery to trigger
     * broker-side redelivery.
     */
    private void checkStuckMessages() {
        if (claimTimeoutMs <= 0) {
            return;
        }
        
        Instant threshold = Instant.now().minusMillis(claimTimeoutMs);
        
        for (ArtemisTopicReaderDelegate<T> reader : readerDelegates) {
            if (reader.isStuck(threshold)) {
                String consumerGroup = reader.getSubscriptionName();
                log.warn("Stuck message detected in topic '{}' (consumer: {}), forcing session recovery for redelivery",
                    effectiveTopicName, consumerGroup);
                
                try {
                    reader.recover();
                    recordError("STUCK_MESSAGE_RECOVERED", 
                        "Stuck message recovered via session.recover()", 
                        "Consumer: " + consumerGroup + ", Timeout: " + TimeUnit.MILLISECONDS.toSeconds(claimTimeoutMs) + "s");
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
     * Returns the claim timeout in milliseconds.
     *
     * @return Claim timeout, a whole number of seconds (0 = disabled)
     */
    long getClaimTimeoutMs() {
        return claimTimeoutMs;
    }
    
    /**
     * Gives a reader or a writer delegate its connection to the broker with a session. The
     * broker is not asked yet.
     *
     * @param transacted whether the session is a transacted one
     * @param acknowledgeMode the acknowledge mode of a session that is not transacted
     * @return the holder of the delegate's connection and session
     */
    BrokerSession newSession(boolean transacted, int acknowledgeMode) {
        return connections.session(disturbance, transacted, acknowledgeMode);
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

    /**
     * {@inheritDoc}
     * <p>
     * The topic has failed while its broker is disturbed. The broker is not asked for this: the
     * topic knows of a disturbance from the attempts of its readers and writers, so one that
     * nobody uses notices an outage only with the next attempt.
     */
    @Override
    protected UsageState getWriteUsageState() {
        return disturbance.isOngoing() ? UsageState.FAILED : UsageState.ACTIVE;
    }

    /**
     * {@inheritDoc}
     * <p>
     * The same as for writing: a disturbance of the broker is one for readers and writers alike.
     */
    @Override
    protected UsageState getReadUsageState() {
        return getWriteUsageState();
    }
    
    @Override
    protected void onSimulationRunSet(String simulationRunId) throws InterruptedException {
        // Physically isolate topics by runId to prevent consumers from reading
        // messages from a different simulation run.
        if (simulationRunId != null && !simulationRunId.trim().isEmpty()) {
            // The topic takes the name of the run only once it is set up for it: a set-up that is
            // broken off leaves the name the topic had
            String runTopicName = this.baseTopicName + "_" + simulationRunId.trim();
            while (true) {
                try {
                    configureTopicAddressSettings(runTopicName);
                    storeMessagesSentBeforeTheFirstConsumerGroup(runTopicName);
                    disturbance.attemptSucceeded();
                    break;
                } catch (BrokerManagementException e) {
                    if (CauseChain.isInterruptInduced(e)) {
                        throw new InterruptedException("Interrupted while setting the topic up for the run");
                    }
                    disturbance.attemptFailed(e.getMessage());
                    Thread.sleep(retryIntervalMs());
                }
            }
            this.effectiveTopicName = runTopicName;
            log.debug("Artemis topic for '{}' is now physically isolated for runId '{}'. Effective topic name: {}",
                baseTopicName, simulationRunId, effectiveTopicName);
        } else {
            this.effectiveTopicName = this.baseTopicName;
            log.debug("Artemis topic for '{}' is using base topic name: {}", baseTopicName, effectiveTopicName);
        }
    }

    /**
     * {@inheritDoc}
     * <p>
     * The topic's messages are held by its broker, so the topic reports memory only when the
     * broker runs in this JVM; a topic on the broker of another node reports nothing. The broker
     * holds messages of the topic's address in memory up to the address's limit, and pages the
     * rest to disk; each consumer group's queue reads paged messages back up to the read-back
     * limit. Both limits are the ones this resource sets for the address, and the consumer groups
     * are those of this node's readers of the topic.
     */
    @Override
    public List<MemoryEstimate> estimateWorstCaseMemory(SimulationParameters params) {
        if (serverId < 0) {
            return List.of();
        }
        long consumerGroups = readerDelegates.stream()
            .map(ArtemisTopicReaderDelegate::getConsumerGroup)
            .distinct()
            .count();
        long estimatedBytes = Math.addExact(maxSizeBytes,
            Math.multiplyExact(consumerGroups, readBackLimitBytes));

        return List.of(new MemoryEstimate(
            getResourceName(),
            estimatedBytes,
            String.format("address limit %s + %d consumer %s x read-back limit %s",
                SimulationParameters.formatBytes(maxSizeBytes), consumerGroups,
                consumerGroups == 1 ? "group" : "groups",
                SimulationParameters.formatBytes(readBackLimitBytes)),
            MemoryEstimate.Category.TOPIC
        ));
    }

    /**
     * Sets the rules the broker applies to the topic's address, before anything creates the address.
     *
     * @param topicName the name of the topic at the broker
     * @throws BrokerManagementException if the broker rejects the rules or cannot be asked
     */
    private void configureTopicAddressSettings(String topicName) {
        broker.setAddressSettings(topicName, "{\"addressFullMessagePolicy\":\"PAGE\"" // a writer never waits
            + ",\"maxSizeBytes\":" + maxSizeBytes
            + ",\"pageSizeBytes\":" + pageSizeBytes
            + ",\"maxReadPageBytes\":" + readBackLimitBytes
            + ",\"redeliveryDelay\":" + redeliveryDelayMs
            + ",\"redeliveryMultiplier\":" + redeliveryMultiplier
            + ",\"maxRedeliveryDelay\":" + maxRedeliveryDelayMs + "}");

        log.debug("Address settings configured: topic '{}' (PAGE, max-size={}, page-size={}, "
            + "redelivery=[delay={}ms, multiplier={}, maxDelay={}ms])", topicName, maxSizeBytes, pageSizeBytes,
            redeliveryDelayMs, redeliveryMultiplier, maxRedeliveryDelayMs);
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
     *
     * @param topicName the name of the topic at the broker
     */
    private void storeMessagesSentBeforeTheFirstConsumerGroup(String topicName) {
        broker.createQueue(QueueConfiguration.of(topicName + ".stored")
            .setAddress(topicName).setAutoCreateAddress(true)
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
        if (replayed) {
            log.debug("Replay for queue '{}' completed after {} ms", queueName, System.currentTimeMillis() - startTime);
        } else {
            log.warn("The broker of topic '{}' keeps no retention journal: consumer group queue '{}' receives only "
                + "the messages sent from now on, none that were sent before it subscribed", addressName, queueName);
            recordError("NO_RETENTION_JOURNAL", "The broker keeps no retention journal",
                "Topic: " + addressName + ", Queue: " + queueName
                    + ". Messages sent before the consumer group subscribed are not delivered to it.");
        }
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
