package org.evochora.datapipeline.resources.queues;

import java.io.UncheckedIOException;
import java.io.OutputStream;
import java.io.InputStream;
import java.io.IOException;
import java.io.ByteArrayOutputStream;
import java.io.ByteArrayInputStream;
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
import jakarta.jms.MessageProducer;
import jakarta.jms.Queue;
import jakarta.jms.Session;

import org.apache.activemq.artemis.core.settings.impl.AddressSettings;
import org.apache.activemq.artemis.api.core.client.FailoverEventType;
import org.apache.activemq.artemis.jms.client.ActiveMQConnection;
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
import org.evochora.datapipeline.resources.Disturbance;
import org.evochora.datapipeline.utils.monitoring.SlidingWindowCounter;
import org.evochora.datapipeline.resources.broker.BrokerManagement;
import org.evochora.datapipeline.resources.broker.BrokerManagement.BrokerManagementException;
import org.evochora.datapipeline.resources.broker.EmbeddedBrokerRegistry;
import org.evochora.datapipeline.utils.compression.CompressionCodecFactory;
import org.evochora.datapipeline.utils.compression.CompressionException;
import org.evochora.datapipeline.utils.compression.ICompressionCodec;
import org.evochora.datapipeline.utils.compression.NoneCodec;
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
 * N messages while it is the one consumer the broker serves and returns a
 * {@link org.evochora.datapipeline.api.resources.queues.StreamingBatch} whose iterator
 * deserializes the payloads one at a time. Peak heap per consumer:
 * {@code N × serializedSize + 1 × deserializedSize}.
 * <p>
 * <strong>One consumer takes at a time:</strong> the queue is exclusive. The broker gives its
 * messages to one of the registered consumers only, until that one leaves, and a consumer
 * registers for the time it takes one batch. A batch therefore holds messages that follow one
 * another in the queue, whichever process the consumers run in, and a consumer whose connection
 * breaks ends its turn with it. The consumers process their batches after they have left, in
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
 *   <li>Consumers: one {@code SESSION_TRANSACTED} session per consumer, used by that
 *       consumer's own thread only.</li>
 * </ul>
 *
 * @param <T> Protobuf message type held in the queue
 */
public class ArtemisQueueResource<T extends Message> extends AbstractResource
        implements IContextualResource, IOutputQueueResource<T>, IMemoryEstimatable, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(ArtemisQueueResource.class);

    /** The value of Artemis' reconnect attempts that stands for no limit. */
    private static final int RECONNECT_FOR_EVER = -1;

    private final String brokerUrl;
    private final String username;
    private final String password;

    /** Whether the broker is away, and the lines in the log that tell of it. */
    private final Disturbance disturbance;

    /** The codec a message is compressed with before it is sent, and whether it changes the bytes at all. */
    private final ICompressionCodec compression;
    private final boolean compresses;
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

    // What the resource asks its broker beyond sending and receiving, over the same connection
    private final BrokerManagement broker;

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
     * @param name    the resource's name
     * @param options the resource's options, as {@link ArtemisQueueOptions} reads them
     * @throws IllegalArgumentException if an option is missing or out of its range
     */
    public ArtemisQueueResource(String name, Config options) {
        super(name, options);
        ArtemisQueueOptions queueOptions = ArtemisQueueOptions.fromConfig(name, options);
        this.brokerUrl = queueOptions.brokerUrl();
        this.serverId = EmbeddedBrokerRegistry.parseInVmServerId(brokerUrl);
        this.username = queueOptions.username();
        this.password = queueOptions.password();
        this.queueName = queueOptions.queueName();
        this.maxSizeBytes = queueOptions.maxSizeBytes();
        this.producerWindowSize = queueOptions.producerWindowSize();
        this.coalescingDelayMs = queueOptions.coalescingDelayMs();
        this.metricsWindowSeconds = queueOptions.metricsWindowSeconds();
        this.estimatedBytesPerItem = queueOptions.estimatedBytesPerItem();
        this.disturbance = new Disturbance(log,
            "Queue resource '" + name + "' (broker " + brokerUrl + ")", this::recordError);
        this.compression = queueOptions.compression();
        this.compresses = !(compression instanceof NoneCodec);
        try {
            // Fails here, at startup, where the codec's native library cannot be loaded
            compression.validateEnvironment();
        } catch (CompressionException e) {
            throw new IllegalStateException("Compression cannot be used for queue resource '" + name + "': "
                + e.getMessage(), e);
        }
        requireEmbeddedBrokerIfInVm(name);

        this.throughputCounter = new SlidingWindowCounter(metricsWindowSeconds);

        try {
            this.connectionFactory = new ActiveMQConnectionFactory(brokerUrl);
            this.connectionFactory.setUser(username);
            this.connectionFactory.setPassword(password);
            // A connection that is lost is set up again, however long the broker is away
            this.connectionFactory.setReconnectAttempts(RECONNECT_FOR_EVER);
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
            watch(consumerConnection);
            this.broker = new BrokerManagement(consumerConnection, connectionFactory.getCallTimeout());

            // Configure queue-specific address settings (BLOCK policy with byte-based limit)
            configureQueueAddressSettings();

            // Purge stale messages from a previous run (broker persistence survives restarts,
            // but downstream consumers expect a fresh simulationRunId per run)
            purgeStaleMessages();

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
     * For a {@code vm://N} URL the broker runs in this process, so a missing one is always a
     * misconfiguration or a wrong startup order: the broker process has to start before the
     * pipeline. The check names that cause, where the failed connection alone would not.
     *
     * @param name the resource name, for the message
     * @throws IllegalStateException if an in-VM broker is configured but not registered
     */
    private void requireEmbeddedBrokerIfInVm(String name) {
        if (serverId >= 0 && !EmbeddedBrokerRegistry.isBrokerStarted(serverId)) {
            throw new IllegalStateException("Resource '" + name + "' is configured for the embedded broker at '"
                + brokerUrl + "', but no broker with serverId=" + serverId + " is running. "
                + "The broker process must start before the pipeline.");
        }
    }

    /**
     * Sets the rules the broker applies to the data queue, before the queue is created.
     * <p>
     * Unlike topics (which use PAGE policy to never block producers), queues use BLOCK
     * policy to provide backpressure. The queue depth is limited by byte size
     * ({@code maxSizeBytes}), enforced natively via Artemis producer credits.
     * <p>
     * The queue is exclusive, so that only one consumer takes messages at a time.
     */
    private void configureQueueAddressSettings() {
        // Artemis rejects settings whose page size is not below the size limit, and assumes its
        // default page size where none is named. An address that blocks never pages.
        long pageSizeBytes = Math.min(AddressSettings.DEFAULT_PAGE_SIZE, maxSizeBytes - 1);
        broker.setAddressSettings(queueName, "{\"addressFullMessagePolicy\":\"BLOCK\""
            + ",\"maxSizeBytes\":" + maxSizeBytes
            + ",\"maxSizeMessages\":-1"       // no limit by message count, the byte size alone counts
            + ",\"defaultMaxConsumers\":-1"   // any number of consumers
            + ",\"defaultExclusiveQueue\":true" // the broker gives messages to one consumer at a time
            + ",\"pageSizeBytes\":" + pageSizeBytes + "}");

        log.debug("Address settings configured: data queue '{}' (BLOCK, maxSizeBytes={})",
            queueName, maxSizeBytes);
    }

    /**
     * Purges all persisted messages from the data queue.
     * <p>
     * When the broker uses persistent storage, messages from a previous simulation run
     * may still be in the queue after a restart. These stale messages would cause
     * {@code simulationRunId} mismatch errors in downstream consumers.
     */
    private void purgeStaleMessages() {
        int deleted = broker.removeAllMessages(queueName);
        if (deleted > 0) {
            log.info("Purged {} stale messages from queue '{}'", deleted, queueName);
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
        byte[] serialized = Any.pack(element).toByteArray();
        if (!compresses) {
            return serialized;
        }
        ByteArrayOutputStream compressed = new ByteArrayOutputStream(serialized.length / 4);
        try (OutputStream out = compression.wrapOutputStream(compressed)) {
            out.write(serialized);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to compress a message for queue '" + queueName + "'", e);
        }
        return compressed.toByteArray();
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
        // What the bytes are decides how they are read, whatever this resource itself sends: a
        // queue may hold compressed and uncompressed messages side by side.
        ICompressionCodec sentWith = CompressionCodecFactory.detectFromMagicBytes(data);
        Any any;
        if (sentWith instanceof NoneCodec) {
            any = Any.parseFrom(data);
        } else {
            try (InputStream in = sentWith.wrapInputStream(new ByteArrayInputStream(data))) {
                any = Any.parseFrom(in);
            } catch (InvalidProtocolBufferException e) {
                throw e;
            } catch (IOException e) {
                throw new InvalidProtocolBufferException("Cannot unpack a compressed message: " + e.getMessage());
            }
        }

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
            disturbance.attemptSucceeded();
            throughputCounter.recordCount();
            return true;
        } catch (JMSException e) {
            disturbance.attemptFailed(e.getMessage());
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
        // Returns once the broker has accepted the message. A send that fails is repeated: the
        // caller waits through a disturbance and learns of nothing but its own interruption.
        while (true) {
            try {
                sendMessage(data);
                disturbance.attemptSucceeded();
                throughputCounter.recordCount();
                return;
            } catch (JMSException e) {
                if (CauseChain.isInterruptInduced(e)) {
                    throw new InterruptedException("put() interrupted");
                }
                disturbance.attemptFailed(e.getMessage());
                Thread.sleep(retryIntervalMs());
            }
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
            disturbance.attemptSucceeded();
            throughputCounter.recordCount();
            return true;
        } catch (JMSException e) {
            if (CauseChain.isInterruptInduced(e)) {
                throw new InterruptedException("offer() interrupted");
            }
            // Also the answer when the time ran out because the queue is full, which is no disturbance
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
        try (ActiveMQConnectionFactory timeoutFactory = new ActiveMQConnectionFactory(brokerUrl, username, password)) {
            timeoutFactory.setReconnectAttempts(RECONNECT_FOR_EVER);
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
        try {
            return broker.addressSize(queueName) >= maxSizeBytes;
        } catch (BrokerManagementException e) {
            return false; // Can't check, let send proceed (BLOCK policy handles it)
        }
    }

    // =========================================================================
    // What the consumers of this queue share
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
     * What this resource knows about a disturbance of its broker. A consumer reports its
     * attempts to receive here.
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
        try {
            return broker.waitingMessageCount(queueName) == 0;
        } catch (BrokerManagementException e) {
            return false;
        }
    }

    /**
     * Checks if the data queue currently has no messages available.
     *
     * @return true if the queue is known to be empty; false if it holds messages or cannot be asked
     */
    boolean isDataQueueEmpty() {
        try {
            return broker.messageCount(queueName) == 0;
        } catch (BrokerManagementException e) {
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
        try {
            return broker.messageCount(queueName);
        } catch (BrokerManagementException e) {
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
        try {
            return broker.addressSize(queueName);
        } catch (BrokerManagementException e) {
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

        broker.close();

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
