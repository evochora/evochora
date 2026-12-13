package org.evochora.datapipeline.resources.queues;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import jakarta.jms.BytesMessage;
import jakarta.jms.Connection;
import jakarta.jms.DeliveryMode;
import jakarta.jms.JMSException;
import jakarta.jms.MessageConsumer;
import jakarta.jms.MessageProducer;
import jakarta.jms.Queue;
import jakarta.jms.Session;

import org.apache.activemq.artemis.api.core.SimpleString;
import org.apache.activemq.artemis.core.server.ActiveMQServer;
import org.apache.activemq.artemis.core.settings.impl.AddressFullMessagePolicy;
import org.apache.activemq.artemis.core.settings.impl.AddressSettings;
import org.apache.activemq.artemis.jms.client.ActiveMQConnectionFactory;
import org.messaginghub.pooled.jms.JmsPoolConnectionFactory;
import org.evochora.datapipeline.api.memory.IMemoryEstimatable;
import org.evochora.datapipeline.api.memory.MemoryEstimate;
import org.evochora.datapipeline.api.memory.SimulationParameters;
import org.evochora.datapipeline.api.resources.IContextualResource;
import org.evochora.datapipeline.api.resources.IWrappedResource;
import org.evochora.datapipeline.api.resources.OperationalError;
import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.api.resources.queues.IOutputQueueResource;
import org.evochora.datapipeline.resources.AbstractResource;
import org.evochora.datapipeline.utils.monitoring.SlidingWindowCounter;
import org.evochora.datapipeline.resources.broker.EmbeddedBrokerRegistry;
import org.evochora.datapipeline.resources.queues.wrappers.DirectOutputQueueWrapper;
import org.evochora.datapipeline.resources.queues.wrappers.MonitoredQueueConsumer;
import org.evochora.datapipeline.resources.queues.wrappers.MonitoredQueueProducer;
import org.evochora.util.CauseChain;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.protobuf.Any;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Artemis JMS-backed queue that stores messages off-heap (journal/memory-mapped files),
 * providing bounded capacity with backpressure and streaming batch consumption.
 * <p>
 * <strong>Motivation:</strong> InMemoryBlockingQueue stores all queued items on the Java heap.
 * For large environments (e.g. 4000x3000 = 12M cells), each TickDataChunk is ~1.1 GB,
 * resulting in ~10 GB heap for a queue of capacity 10. ArtemisQueueResource moves queue
 * contents off-heap into Artemis journal files, reducing heap to ~2-3 GB (only in-flight
 * serialization/deserialization buffers).
 * <p>
 * <strong>Backpressure:</strong> Uses Artemis BLOCK address policy with {@code maxSizeBytes}
 * for native byte-based backpressure. When the address size exceeds the configured byte limit,
 * the broker withholds producer credits and {@code send()} blocks until consumers free space.
 * <p>
 * <strong>Consumers:</strong> The resource does not read from the queue itself. Every service
 * bound to it for reading gets an {@link ArtemisQueueConsumer} with a transacted session of its
 * own, so that what one service commits or hands back is its own batch only. A consumer takes
 * N messages while it holds the drain token and returns a
 * {@link org.evochora.datapipeline.api.resources.queues.StreamingBatch} whose iterator
 * deserializes the payloads one at a time. Peak heap per consumer:
 * {@code N × serializedSize + 1 × deserializedSize}.
 * <p>
 * <strong>Token-Queue Drain Lock:</strong> A second JMS queue ({@code {queueName}.drain-lock})
 * holds exactly one persistent token message, which this resource puts there. A consumer takes
 * the token before it takes messages, so that only one consumer takes at a time, also across
 * JVMs, and gives it back afterwards, before it processes its batch: the consumers write in
 * parallel.
 * <p>
 * <strong>Dual-Mode Deployment:</strong> Works both in-process ({@code vm://0}) with
 * zero-copy InVM transport and distributed ({@code tcp://host:port}) for cloud deployment.
 * <p>
 * <strong>Serialization:</strong> Uses {@code google.protobuf.Any} to wrap messages,
 * embedding the type URL for dynamic deserialization without requiring a parser parameter.
 * <p>
 * <strong>JMS Session Threading:</strong>
 * <ul>
 *   <li>Producer: Session pooling via {@link JmsPoolConnectionFactory} — each send borrows
 *       a pooled session, creates a producer, sends, then returns the session to the pool.</li>
 *   <li>Consumers: per consumer one {@code SESSION_TRANSACTED} session for the messages and one
 *       {@code AUTO_ACKNOWLEDGE} session for the token (the token is consumed on receive and sent
 *       again on release), both used by that consumer's own thread only.</li>
 * </ul>
 *
 * @param <T> Protobuf message type held in the queue
 */
public class ArtemisQueueResource<T extends Message> extends AbstractResource
        implements IContextualResource, IOutputQueueResource<T>, IMemoryEstimatable, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(ArtemisQueueResource.class);

    private final String brokerUrl;
    private final int serverId;
    private final String queueName;
    private final long maxSizeBytes;
    private final int producerWindowSize;
    private final int coalescingDelayMs;
    private final long estimatedBytesPerItem;

    private final ActiveMQConnectionFactory connectionFactory;

    // Producer: pooled session factory — each send borrows a session from the pool
    private final JmsPoolConnectionFactory producerPool;

    // Connection the consumers use; each consumer has its own sessions on it
    private final Connection consumerConnection;

    // Throughput tracking
    private final int metricsWindowSeconds;
    private final SlidingWindowCounter throughputCounter;

    // The consumers created for the services bound to this queue, closed with it
    private final Set<ArtemisQueueConsumer<T>> consumers = ConcurrentHashMap.newKeySet();

    // Track all connections for shutdown
    private final Set<Connection> openConnections = ConcurrentHashMap.newKeySet();

    /**
     * Creates a new Artemis-backed queue resource.
     *
     * @param name    Resource name (used as default queue name if not specified)
     * @param options Configuration options:
     *                <ul>
     *                  <li>{@code brokerUrl} - Artemis broker URL (default: "vm://0")</li>
     *                  <li>{@code queueName} - JMS queue name (default: resource name)</li>
     *                  <li>{@code maxSizeBytes} - Maximum address size in bytes before BLOCK (default: 1 GB)</li>
     *                  <li>{@code producerWindowSize} - Producer credit window in bytes (default: 0 = Artemis default 64 KB)</li>
     *                  <li>{@code coalescingDelayMs} - Delay for batch coalescing (default: 0)</li>
     *                  <li>{@code metricsWindowSeconds} - Throughput calculation window (default: 30)</li>
     *                  <li>{@code estimatedBytesPerItem} - Override for memory estimation (default: 0 = auto)</li>
     *                </ul>
     */
    public ArtemisQueueResource(String name, Config options) {
        super(name, options);
        Config defaults = ConfigFactory.parseMap(Map.of(
            "maxSizeBytes", 1073741824L, // 1 GB — off-heap journal storage, not Java heap
            "coalescingDelayMs", 0,
            "metricsWindowSeconds", 30
        ));
        Config finalConfig = options.withFallback(defaults);

        this.brokerUrl = finalConfig.hasPath("brokerUrl") ? finalConfig.getString("brokerUrl") : "vm://0";
        this.serverId = EmbeddedBrokerRegistry.parseInVmServerId(brokerUrl);
        this.queueName = finalConfig.hasPath("queueName") ? finalConfig.getString("queueName") : name;
        this.maxSizeBytes = finalConfig.getLong("maxSizeBytes");
        this.producerWindowSize = finalConfig.hasPath("producerWindowSize")
            ? finalConfig.getInt("producerWindowSize") : 0;
        this.coalescingDelayMs = finalConfig.getInt("coalescingDelayMs");
        this.metricsWindowSeconds = finalConfig.getInt("metricsWindowSeconds");
        this.estimatedBytesPerItem = finalConfig.hasPath("estimatedBytesPerItem")
            ? finalConfig.getLong("estimatedBytesPerItem") : 0;

        if (maxSizeBytes <= 0) {
            throw new IllegalArgumentException("maxSizeBytes must be positive for resource '" + name + "'.");
        }
        if (coalescingDelayMs < 0) {
            throw new IllegalArgumentException("coalescingDelayMs cannot be negative for resource '" + name + "'.");
        }
        if (estimatedBytesPerItem < 0) {
            throw new IllegalArgumentException("estimatedBytesPerItem cannot be negative for resource '" + name + "'.");
        }
        requireEmbeddedBrokerIfInVm(name);

        this.throughputCounter = new SlidingWindowCounter(metricsWindowSeconds);

        // Configure queue-specific address settings (BLOCK policy with byte-based limit)
        configureQueueAddressSettings();

        // Purge stale messages from a previous run (broker persistence survives restarts,
        // but downstream consumers expect a fresh simulationRunId per run)
        purgeStaleMessages();

        try {
            this.connectionFactory = new ActiveMQConnectionFactory(brokerUrl);
            // No consumer buffers messages ahead of its receive: a consumer is open only while it
            // takes one batch, and what it had buffered beyond that would go back to the queue
            // when it closes.
            this.connectionFactory.setConsumerWindowSize(0);
            if (producerWindowSize > 0) {
                this.connectionFactory.setProducerWindowSize(producerWindowSize);
            }

            // Producer pool: wraps the raw factory to pool sessions for send operations
            this.producerPool = new JmsPoolConnectionFactory();
            this.producerPool.setConnectionFactory(connectionFactory);
            this.producerPool.setMaxConnections(1);
            this.producerPool.start();

            // Connection for the consumers, which create their sessions on it
            this.consumerConnection = createTrackedConnection();

            // Seed the token queue with exactly one token if empty
            seedTokenIfEmpty();

            log.debug("ArtemisQueueResource '{}' initialized (url={}, queue={}, maxSizeBytes={}, coalescing={}ms)",
                name, brokerUrl, queueName, maxSizeBytes, coalescingDelayMs);

        } catch (JMSException e) {
            // Clean up any connections created before the failure.
            // close() iterates openConnections and cascades to sessions/consumers/producers.
            try {
                close();
            } catch (Exception closeEx) {
                log.debug("Error during cleanup after failed initialization: {}", closeEx.getMessage());
            }
            log.error("Failed to initialize ArtemisQueueResource '{}'", name);
            throw new RuntimeException("Failed to initialize ArtemisQueueResource: " + name, e);
        }
    }

    /**
     * Rejects an in-VM broker URL whose broker is not running.
     * <p>
     * For a {@code vm://N} URL there can be no external broker, so a missing one is always a
     * misconfiguration or a wrong startup order — the broker process has to start before the
     * pipeline. Without this check the resource comes up anyway and behaves as if it talked to an
     * external broker: no address settings, so no byte limit and no backpressure; no purge, so
     * messages from an earlier run are delivered into this one; and no metrics. None of that is
     * reported above debug level.
     * <p>
     * External broker URLs are left alone here, where no embedded broker is expected in the first
     * place.
     *
     * @param name the resource name, for the message
     * @throws IllegalStateException if an in-VM broker is configured but not registered
     */
    private void requireEmbeddedBrokerIfInVm(String name) {
        if (serverId >= 0 && EmbeddedBrokerRegistry.getServer(serverId) == null) {
            throw new IllegalStateException("Resource '" + name + "' is configured for the embedded broker at '"
                + brokerUrl + "', but no broker with serverId=" + serverId + " is running. "
                + "The broker process must start before the pipeline.");
        }
    }

    /**
     * Configures BLOCK-based address settings for the data queue.
     * <p>
     * Unlike topics (which use PAGE policy to never block producers), queues use BLOCK
     * policy to provide backpressure. The queue depth is limited by byte size
     * ({@code maxSizeBytes}), enforced natively via Artemis producer credits.
     * <p>
     * The token queue inherits global "#" defaults (PAGE policy). It only ever holds 0-1
     * messages, so no special address settings are needed.
     */
    private void configureQueueAddressSettings() {
        ActiveMQServer server = EmbeddedBrokerRegistry.getServer(serverId);
        if (server == null) {
            log.debug("No embedded server available for address settings - using broker defaults");
            return;
        }

        // Data queue: BLOCK policy with byte-based limit
        AddressSettings dataSettings = new AddressSettings();
        dataSettings.setAddressFullMessagePolicy(AddressFullMessagePolicy.BLOCK);
        dataSettings.setMaxSizeBytes(maxSizeBytes);
        dataSettings.setMaxSizeMessages(-1); // Disable message-count limit, use byte size only
        dataSettings.setDefaultMaxConsumers(-1); // Unlimited consumers
        server.getAddressSettingsRepository().addMatch(queueName, dataSettings);

        // Token queue: inherits global "#" settings (PAGE policy).
        // The token queue only ever holds 0-1 messages, so no special settings needed.

        log.debug("Address settings configured: data queue '{}' (BLOCK, maxSizeBytes={})",
            queueName, maxSizeBytes);
    }

    /**
     * Purges all persisted messages from the data queue.
     * <p>
     * When the broker uses persistent storage, messages from a previous simulation run
     * may still be in the queue after a restart. These stale messages would cause
     * {@code simulationRunId} mismatch errors in downstream consumers.
     * <p>
     * Only purges the data queue, not the drain-lock token queue
     * (which is handled independently by {@link #seedTokenIfEmpty}).
     */
    private void purgeStaleMessages() {
        ActiveMQServer server = EmbeddedBrokerRegistry.getServer(serverId);
        if (server == null) {
            log.warn("Cannot purge stale messages from queue '{}': no embedded server available "
                + "(purgeOnStartup requires an embedded broker)", queueName);
            return;
        }
        try {
            var queue = server.locateQueue(SimpleString.of(queueName));
            if (queue != null && queue.getMessageCount() > 0) {
                int deleted = queue.deleteAllReferences();
                log.info("Purged {} stale messages from queue '{}'", deleted, queueName);
            }
        } catch (Exception e) {
            log.error("Failed to purge stale messages from queue '{}'", queueName);
            throw new RuntimeException("Failed to purge stale messages from queue: " + queueName, e);
        }
    }

    /**
     * Seeds the token queue with exactly one persistent token message if it is currently empty.
     * <p>
     * Uses a non-blocking receive to check if a token exists, then either returns it
     * or creates a new one. The token is a persistent empty BytesMessage that survives
     * broker restarts.
     *
     * @throws JMSException if JMS operations fail
     */
    private void seedTokenIfEmpty() throws JMSException {
        try (Session tokenSession = createTokenSession()) {
            Queue tokenQueue = tokenSession.createQueue(getTokenQueueName());
            // With AUTO_ACKNOWLEDGE, receiving the token also acknowledges it. The consumer is
            // closed right away: one that stays registered could be handed the token later.
            jakarta.jms.Message existingToken;
            try (MessageConsumer tokenConsumer = tokenSession.createConsumer(tokenQueue)) {
                existingToken = tokenConsumer.receiveNoWait();
            }
            MessageProducer tokenProducer = tokenSession.createProducer(tokenQueue);
            tokenProducer.setDeliveryMode(DeliveryMode.PERSISTENT);
            tokenProducer.send(tokenSession.createBytesMessage());
            log.debug("Token queue '{}' {}", getTokenQueueName(),
                existingToken != null ? "already seeded (re-sent existing token)" : "seeded with initial token");
        }
    }

    // =========================================================================
    // Connection Management
    // =========================================================================

    /**
     * Creates a tracked JMS connection.
     * <p>
     * All created connections are tracked for cleanup during {@link #close()}.
     * Connections are started immediately to allow consuming.
     *
     * @return a started JMS connection
     * @throws JMSException if connection creation fails
     */
    private Connection createTrackedConnection() throws JMSException {
        Connection connection = connectionFactory.createConnection();
        connection.start();
        openConnections.add(connection);
        return connection;
    }

    // =========================================================================
    // Serialization
    // =========================================================================

    /**
     * Serializes a Protobuf message to bytes using {@code google.protobuf.Any}.
     * <p>
     * The type URL embedded in Any enables dynamic deserialization without requiring
     * the caller to pass a parser or class reference.
     *
     * @param element the Protobuf message to serialize
     * @return serialized bytes
     */
    private byte[] serialize(T element) {
        return Any.pack(element).toByteArray();
    }

    /**
     * Deserializes bytes back to a Protobuf message using {@code google.protobuf.Any}.
     * <p>
     * Extracts the type URL from the Any wrapper, loads the corresponding class,
     * and unpacks the payload.
     *
     * @param data the serialized bytes
     * @return the deserialized Protobuf message
     * @throws InvalidProtocolBufferException if the data is not valid protobuf
     */
    private T deserialize(byte[] data) throws InvalidProtocolBufferException {
        Any any = Any.parseFrom(data);

        // Extract fully qualified class name from type URL
        // Format: "type.googleapis.com/org.evochora.datapipeline.api.contracts.TickDataChunk"
        String typeUrl = any.getTypeUrl();
        String className = typeUrl.substring(typeUrl.indexOf('/') + 1);

        try {
            Class<?> rawClass = Class.forName(className);
            if (!Message.class.isAssignableFrom(rawClass)) {
                throw new InvalidProtocolBufferException(
                    "Class '" + className + "' from type URL '" + typeUrl +
                    "' does not implement com.google.protobuf.Message");
            }
            @SuppressWarnings("unchecked")
            Class<T> messageClass = (Class<T>) rawClass;
            return any.unpack(messageClass);
        } catch (ClassNotFoundException e) {
            throw new InvalidProtocolBufferException(
                "Cannot find class for type URL: " + typeUrl + ". " +
                "Ensure the Protobuf class is on the classpath.");
        }
    }

    /**
     * Extracts the Protobuf payload from a JMS BytesMessage.
     *
     * @param msg the JMS message
     * @return the deserialized Protobuf message
     * @throws JMSException if JMS operations fail
     * @throws InvalidProtocolBufferException if deserialization fails
     */
    T extractPayload(jakarta.jms.Message msg) throws JMSException, InvalidProtocolBufferException {
        if (!(msg instanceof BytesMessage bytesMsg)) {
            throw new JMSException("Expected BytesMessage, got: " + msg.getClass().getName());
        }

        // Body is already available: the consumer called reset() right after the receive to
        // force the download of a large message. This second reset() is a no-op.
        bytesMsg.reset();
        byte[] data = new byte[(int) bytesMsg.getBodyLength()];
        bytesMsg.readBytes(data);
        return deserialize(data);
    }

    // =========================================================================
    // IOutputQueueResource — Producer Methods
    // =========================================================================

    /**
     * {@inheritDoc}
     * <p>
     * Non-blocking offer. Checks the address size via Artemis server API and returns
     * false immediately if the byte limit is reached.
     */
    @Override
    public boolean offer(T element) {
        if (isQueueAtCapacity()) {
            return false;
        }
        byte[] data = serialize(element);
        try {
            sendMessage(data);
            throughputCounter.recordCount();
            return true;
        } catch (JMSException e) {
            log.warn("Failed to offer message to queue '{}'", queueName);
            recordError("OFFER_FAILED", "Failed to send message", e.getMessage());
            return false;
        }
    }

    /**
     * {@inheritDoc}
     * <p>
     * Blocking put. BLOCK policy withholds producer credits when address exceeds maxSizeBytes.
     */
    @Override
    public void put(T element) throws InterruptedException {
        byte[] data = serialize(element);
        try {
            sendMessage(data);
            throughputCounter.recordCount();
        } catch (JMSException e) {
            if (CauseChain.isInterruptInduced(e)) {
                throw new InterruptedException("put() interrupted");
            }
            log.error("Failed to put message to queue '{}'", queueName);
            throw new RuntimeException("Failed to put message to queue: " + queueName, e);
        }
    }

    /**
     * {@inheritDoc}
     * <p>
     * Blocking offer with timeout. Uses a dedicated connection with callTimeout.
     */
    @Override
    public boolean offer(T element, long timeout, TimeUnit unit) throws InterruptedException {
        byte[] data = serialize(element);
        try {
            sendMessageWithTimeout(data, unit.toMillis(timeout));
            throughputCounter.recordCount();
            return true;
        } catch (JMSException e) {
            if (CauseChain.isInterruptInduced(e)) {
                throw new InterruptedException("offer() interrupted");
            }
            return false;
        }
    }

    /** {@inheritDoc} */
    @Override
    public void putAll(Collection<T> elements) throws InterruptedException {
        for (T element : elements) {
            put(element);
        }
    }

    /** {@inheritDoc} */
    @Override
    public int offerAll(Collection<T> elements) {
        if (elements == null) {
            throw new NullPointerException("elements collection cannot be null");
        }
        int count = 0;
        for (T element : elements) {
            if (element == null) {
                throw new NullPointerException("collection cannot contain null elements");
            }
            if (offer(element)) {
                count++;
            } else {
                break;
            }
        }
        return count;
    }

    /**
     * Sends a serialized message to the data queue using a pooled session.
     */
    private void sendMessage(byte[] data) throws JMSException {
        try (Connection conn = producerPool.createConnection()) {
            conn.start();
            try (Session session = conn.createSession(false, Session.AUTO_ACKNOWLEDGE)) {
                Queue queue = session.createQueue(queueName);
                try (MessageProducer producer = session.createProducer(queue)) {
                    producer.setDeliveryMode(DeliveryMode.PERSISTENT);
                    BytesMessage message = session.createBytesMessage();
                    message.writeBytes(data);
                    producer.send(message);
                }
            }
        }
    }

    /**
     * Sends a serialized message using a temporary connection with callTimeout.
     */
    private void sendMessageWithTimeout(byte[] data, long timeoutMs) throws JMSException {
        try (ActiveMQConnectionFactory timeoutFactory = new ActiveMQConnectionFactory(brokerUrl)) {
            timeoutFactory.setBlockOnDurableSend(true);
            timeoutFactory.setCallTimeout(timeoutMs);
            if (producerWindowSize > 0) {
                timeoutFactory.setProducerWindowSize(producerWindowSize);
            }

            try (Connection connection = timeoutFactory.createConnection()) {
                connection.start();
                try (Session session = connection.createSession(false, Session.AUTO_ACKNOWLEDGE)) {
                    Queue queue = session.createQueue(queueName);
                    try (MessageProducer producer = session.createProducer(queue)) {
                        producer.setDeliveryMode(DeliveryMode.PERSISTENT);
                        BytesMessage message = session.createBytesMessage();
                        message.writeBytes(data);
                        producer.send(message);
                    }
                }
            }
        }
    }

    /**
     * Checks if the data queue address has reached its byte-size limit.
     */
    private boolean isQueueAtCapacity() {
        ActiveMQServer server = EmbeddedBrokerRegistry.getServer(serverId);
        if (server == null) {
            return false; // Can't check, let send proceed (BLOCK policy handles it)
        }
        try {
            var pgStore = server.getPagingManager().getPageStore(SimpleString.of(queueName));
            if (pgStore != null) {
                return pgStore.getAddressSize() >= maxSizeBytes;
            }
            return false;
        } catch (Exception e) {
            return false; // Can't check, let send proceed
        }
    }

    // =========================================================================
    // What the consumers of this queue share
    // =========================================================================

    /**
     * The name of the JMS queue the messages are in.
     *
     * @return the queue name
     */
    String getQueueName() {
        return queueName;
    }

    /**
     * How long a consumer waits for further messages after the first one of a batch, when the
     * queue is empty then.
     *
     * @return the delay in milliseconds, 0 for none
     */
    int coalescingDelayMs() {
        return coalescingDelayMs;
    }

    /**
     * The name of the JMS queue that holds the drain token.
     *
     * @return the token queue name
     */
    String getTokenQueueName() {
        return queueName + ".drain-lock";
    }

    /**
     * Creates a session for the drain token, in which a token is acknowledged when it is received.
     *
     * @return the session
     * @throws JMSException if the session cannot be created
     */
    Session createTokenSession() throws JMSException {
        return consumerConnection.createSession(false, Session.AUTO_ACKNOWLEDGE);
    }

    /**
     * Creates the transacted session of one consumer.
     *
     * @return a session in which messages stay unacknowledged until it is committed
     * @throws JMSException if the session cannot be created
     */
    Session createConsumerSession() throws JMSException {
        return consumerConnection.createSession(true, Session.SESSION_TRANSACTED);
    }

    /**
     * Counts one consumed message for the queue's throughput.
     */
    void recordConsumed() {
        throughputCounter.recordCount();
    }

    /**
     * Whether no message waits in the data queue to be taken. A message a consumer has taken and
     * not yet acknowledged does not wait, and neither does one the broker holds back for a later
     * redelivery.
     *
     * @return true if no message waits; false if one does or the queue cannot be asked
     */
    boolean hasNoWaitingMessage() {
        ActiveMQServer server = EmbeddedBrokerRegistry.getServer(serverId);
        if (server == null) {
            return false;
        }
        try {
            var queueControl = server.locateQueue(SimpleString.of(queueName));
            // The broker creates the queue with its first consumer or producer; until then it holds nothing
            return queueControl == null || queueControl.getMessageCount()
                - queueControl.getDeliveringCount() - queueControl.getScheduledCount() <= 0;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Checks if the data queue currently has no messages available.
     *
     * @return true if the queue is known to be empty; false if it holds messages or cannot be asked
     */
    boolean isDataQueueEmpty() {
        ActiveMQServer server = EmbeddedBrokerRegistry.getServer(serverId);
        if (server == null) {
            return false; // Can't check, assume non-empty (skip coalescing)
        }
        try {
            var queueControl = server.locateQueue(SimpleString.of(queueName));
            // The broker creates the queue with its first consumer or producer; until then it holds nothing
            return queueControl == null || queueControl.getMessageCount() == 0;
        } catch (Exception e) {
            return false; // Can't check, assume non-empty
        }
    }

    // =========================================================================
    // IContextualResource
    // =========================================================================

    /**
     * {@inheritDoc}
     * <p>
     * Supports the same usage types as {@link InMemoryBlockingQueue}:
     * {@code queue-in}, {@code queue-in-direct}, {@code queue-out}, {@code queue-out-direct}.
     */
    @Override
    public UsageState getUsageState(String usageType) {
        if (usageType == null) {
            throw new IllegalArgumentException(String.format(
                "Queue resource '%s' requires a non-null usageType", getResourceName()
            ));
        }

        return switch (usageType) {
            case "queue-in", "queue-in-direct" ->
                isDataQueueEmpty() ? UsageState.WAITING : UsageState.ACTIVE;
            case "queue-out", "queue-out-direct" ->
                isQueueAtCapacity() ? UsageState.WAITING : UsageState.ACTIVE;
            default -> throw new IllegalArgumentException(String.format(
                "Unknown usageType '%s' for queue resource '%s'", usageType, getResourceName()
            ));
        };
    }

    /** {@inheritDoc} */
    @Override
    public IWrappedResource getWrappedResource(ResourceContext context) {
        if (context.usageType() == null) {
            throw new IllegalArgumentException(String.format(
                "Queue resource '%s' requires a usageType in the binding URI. " +
                "Expected format: 'usageType:%s' where usageType is one of: " +
                "queue-in, queue-in-direct, queue-out, queue-out-direct",
                getResourceName(), getResourceName()
            ));
        }

        return switch (context.usageType()) {
            case "queue-in" -> new MonitoredQueueConsumer<>(newConsumer(), context);
            case "queue-in-direct" -> newConsumer();
            case "queue-out" -> new MonitoredQueueProducer<>(this, context);
            case "queue-out-direct" -> new DirectOutputQueueWrapper<>(this);
            default -> throw new IllegalArgumentException(String.format(
                "Unsupported usage type '%s' for queue resource '%s'. " +
                "Supported types: queue-in, queue-in-direct, queue-out, queue-out-direct",
                context.usageType(), getResourceName()
            ));
        };
    }

    /**
     * Creates the consumer of one service bound to this queue for reading.
     *
     * @return a consumer with a session of its own
     * @throws RuntimeException if the consumer cannot be created
     */
    private ArtemisQueueConsumer<T> newConsumer() {
        try {
            ArtemisQueueConsumer<T> consumer = new ArtemisQueueConsumer<>(this);
            consumers.add(consumer);
            return consumer;
        } catch (JMSException e) {
            log.error("Failed to create a consumer on queue '{}'", queueName);
            recordError("CONSUMER_CREATE_FAILED", "Failed to create a consumer", e.getMessage());
            throw new RuntimeException("Failed to create a consumer on queue: " + queueName, e);
        }
    }

    /**
     * Takes a consumer that has been closed off the consumers this resource holds.
     *
     * @param consumer the closed consumer
     */
    void consumerClosed(ArtemisQueueConsumer<T> consumer) {
        consumers.remove(consumer);
    }

    // =========================================================================
    // IMemoryEstimatable
    // =========================================================================

    /**
     * {@inheritDoc}
     * <p>
     * Estimates minimal heap usage since queue contents are stored off-heap in Artemis.
     * Only in-flight serialization/deserialization buffers contribute to heap.
     */
    @Override
    public List<MemoryEstimate> estimateWorstCaseMemory(SimulationParameters params) {
        long bytesPerItem = estimatedBytesPerItem > 0
            ? estimatedBytesPerItem
            : params.estimateBytesPerChunk();
        long inFlightBytes = 2 * bytesPerItem;
        long sessionOverhead = 64L * 1024; // ~64KB for JMS sessions

        long totalBytes = inFlightBytes + sessionOverhead;

        String explanation = String.format("2 x %s/item (in-flight) + 64 KB sessions (queue contents off-heap in Artemis)",
            SimulationParameters.formatBytes(bytesPerItem));

        return List.of(new MemoryEstimate(
            getResourceName(),
            totalBytes,
            explanation,
            MemoryEstimate.Category.QUEUE
        ));
    }

    // =========================================================================
    // Metrics & Monitoring
    // =========================================================================

    @Override
    protected void addCustomMetrics(Map<String, Number> metrics) {
        super.addCustomMetrics(metrics);
        metrics.put("max_size_bytes", maxSizeBytes);
        metrics.put("address_size_bytes", getAddressSize());
        metrics.put("message_count", getQueueMessageCount());
        metrics.put("throughput_per_sec", throughputCounter.getRate());
    }

    private long getQueueMessageCount() {
        ActiveMQServer server = EmbeddedBrokerRegistry.getServer(serverId);
        if (server == null) {
            return 0;
        }
        try {
            var queueControl = server.locateQueue(SimpleString.of(queueName));
            if (queueControl != null) {
                return queueControl.getMessageCount();
            }
            return 0;
        } catch (Exception e) {
            return 0;
        }
    }

    /**
     * Clears errors from the resource's error list based on a predicate.
     *
     * @param filter A predicate to select which errors to remove.
     */
    public void clearErrors(Predicate<OperationalError> filter) {
        clearErrorsIf(filter);
    }

    /**
     * Returns the configured maximum address size in bytes.
     *
     * @return The byte limit before BLOCK policy halts producers.
     */
    public long getMaxSizeBytes() {
        return maxSizeBytes;
    }

    private long getAddressSize() {
        ActiveMQServer server = EmbeddedBrokerRegistry.getServer(serverId);
        if (server == null) {
            return 0;
        }
        try {
            var pgStore = server.getPagingManager().getPageStore(SimpleString.of(queueName));
            if (pgStore != null) {
                return pgStore.getAddressSize();
            }
            return 0;
        } catch (Exception e) {
            return 0;
        }
    }

    // =========================================================================
    // Lifecycle
    // =========================================================================

    /**
     * Closes all JMS resources: producer pool, connections, and connection factory.
     */
    @Override
    public void close() throws Exception {
        // The consumers first: each closes its sessions on its own thread and ends that thread
        for (ArtemisQueueConsumer<T> consumer : consumers) {
            consumer.close();
        }

        // Stop the producer session pool
        try {
            producerPool.stop();
        } catch (Exception e) {
            log.debug("Error stopping producer pool: {}", e.getMessage());
        }

        // Close all tracked connections — this cascades to sessions, consumers, producers
        for (Connection conn : openConnections) {
            try {
                conn.close();
            } catch (Exception e) {
                // Ignore connection close errors during shutdown
            }
        }
        openConnections.clear();

        // Close the underlying factory (releases thread pools, server locators)
        try {
            connectionFactory.close();
        } catch (Exception e) {
            log.debug("Error closing connection factory: {}", e.getMessage());
        }

        log.debug("ArtemisQueueResource '{}' closed", getResourceName());
    }
}
