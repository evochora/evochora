package org.evochora.datapipeline.resources.queues;

import java.io.UncheckedIOException;
import java.io.OutputStream;
import java.io.InputStream;
import java.io.IOException;
import java.io.ByteArrayOutputStream;
import java.io.ByteArrayInputStream;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import jakarta.jms.BytesMessage;
import jakarta.jms.JMSException;

import org.apache.activemq.artemis.core.settings.impl.AddressSettings;
import org.evochora.datapipeline.api.memory.IMemoryEstimatable;
import org.evochora.datapipeline.api.memory.MemoryEstimate;
import org.evochora.datapipeline.api.memory.SimulationParameters;
import org.evochora.datapipeline.api.resources.IWrappedResource;
import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.resources.Disturbance;
import org.evochora.datapipeline.backends.artemis.BrokerConnections;
import org.evochora.datapipeline.backends.artemis.BrokerManagement;
import org.evochora.datapipeline.backends.artemis.BrokerManagement.BrokerManagementException;
import org.evochora.datapipeline.backends.artemis.EmbeddedBrokerRegistry;
import org.evochora.datapipeline.utils.compression.CompressionCodecFactory;
import org.evochora.datapipeline.utils.compression.CompressionException;
import org.evochora.datapipeline.utils.compression.ICompressionCodec;
import org.evochora.datapipeline.utils.compression.NoneCodec;
import org.evochora.util.ConfigReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.protobuf.Any;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import com.typesafe.config.Config;

/**
 * A queue kept by an ActiveMQ Artemis broker. It limits how much it holds and hands messages out
 * in batches that are read one message at a time.
 * <p>
 * <strong>Heap use:</strong> A broker that keeps a journal stores the queued messages in its
 * files on disk rather than on the Java heap. What is on the heap besides is what is being sent
 * or received at that moment: the serialized form of a message while it is sent, and the
 * messages of the batch a consumer is working on.
 * <p>
 * <strong>Backpressure:</strong> Uses Artemis BLOCK address policy with {@code max-size-bytes}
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
 * <strong>Order:</strong> a batch that is closed without a commit goes back to its place in the
 * queue at once, and is therefore delivered again before the messages sent after it.
 * <p>
 * <strong>Dual-Mode Deployment:</strong> The broker is reached either in the same process,
 * over the in-VM transport ({@code vm://<serverId>}), or on another machine over TCP
 * ({@code tcp://host:port}).
 * <p>
 * <strong>Serialization:</strong> Uses {@code google.protobuf.Any} to wrap messages,
 * embedding the type URL for dynamic deserialization without requiring a parser parameter.
 * <p>
 * <strong>Producers:</strong> The resource does not send to the queue itself either. Every
 * service bound to it for writing gets an {@link ArtemisQueueProducer}.
 * <p>
 * <strong>Connections:</strong> every producer and every consumer has a connection of its own
 * with a session it keeps, a consumer a {@code SESSION_TRANSACTED} one that only its own thread
 * uses. What the resource asks its broker goes over the connection of its management access.
 * <p>
 * <strong>Broker figures:</strong> how many bytes and messages the queue holds only the broker
 * knows. A thread of the resource asks for both at the interval of
 * {@code metrics-refresh-interval-ms} and keeps the last answer; the metrics and the usage
 * states read that answer and never ask the broker themselves. They are therefore up to one
 * interval old. While no answer is kept, before the first one and while the broker cannot be
 * asked, the two metrics are left out and the usage state is {@code FAILED}.
 *
 * @param <T> Protobuf message type held in the queue
 */
public class ArtemisQueueResource<T extends Message> extends AbstractQueueResource<T>
        implements IMemoryEstimatable, AutoCloseable {

    /**
     * The settings of an {@link ArtemisQueueResource}, read from its {@code settings} block. Every
     * setting is required; the shipped values stand in {@code reference.conf}.
     */
    static final class Settings {

        private static final ConfigReader.Keys KEYS =
            new ConfigReader.Keys(AbstractQueueResource.Settings.KEYS);
        private static final String BROKER_URL = KEYS.add("broker-url");
        private static final String USERNAME = KEYS.add("username");
        private static final String PASSWORD = KEYS.add("password");
        private static final String QUEUE_NAME = KEYS.add("queue-name");
        private static final String MAX_SIZE_BYTES = KEYS.add("max-size-bytes");
        private static final String PRODUCER_WINDOW_SIZE = KEYS.add("producer-window-size");
        private static final String COALESCING_DELAY_MS = KEYS.add("coalescing-delay-ms");
        private static final String METRICS_REFRESH_INTERVAL_MS = KEYS.add("metrics-refresh-interval-ms");
        private static final String ESTIMATED_BYTES_PER_ITEM = KEYS.add("estimated-bytes-per-item");
        private static final String EMPTY_ON_START = KEYS.add("empty-on-start");
        private static final String COMPRESSION = KEYS.add("compression");

        /**
         * Where the queue's broker is: {@code vm://<serverId>} for a broker in this process,
         * {@code tcp://<host>:<port>} for the broker of another node.
         */
        final String brokerUrl;

        /** The user the resource logs in to the broker as. */
        final String username;

        /** That user's password. */
        final String password;

        /** The name of the queue in the broker. */
        final String queueName;

        /** The bytes of messages the queue holds before the broker makes producers wait. */
        final long maxSizeBytes;

        /**
         * The bytes a producer may send before it asks the broker for further credit; 0 leaves the size
         * to Artemis.
         */
        final int producerWindowSize;

        /**
         * The milliseconds a consumer waits for further messages after the first one of a batch, when
         * no other message waits; 0 for no wait.
         */
        final int coalescingDelayMs;

        /**
         * The milliseconds between two requests in which the resource asks its broker how many bytes
         * and messages the queue holds.
         */
        final int metricsRefreshIntervalMs;

        /**
         * The bytes of one message the memory estimate assumes; 0 takes the size of a chunk as the
         * simulation's parameters give it.
         */
        final long estimatedBytesPerItem;

        /**
         * The codec a message is compressed with before it is sent; the codec that leaves the bytes as
         * they are where compression is switched off.
         */
        final ICompressionCodec compression;

        /** Whether the queue is emptied when the node starts that this resource belongs to. */
        final boolean emptyOnStart;

        /** The settings every queue resource has. */
        final AbstractQueueResource.Settings base;

        /**
         * Reads the settings from the block of the resource.
         *
         * @param reader the reader of the block
         * @throws IllegalArgumentException if a setting is missing or out of its range; the message
         *                                  names the setting
         * @throws com.typesafe.config.ConfigException.WrongType if a setting has the wrong type
         */
        Settings(ConfigReader reader) {
            brokerUrl = reader.requiredString(BROKER_URL);
            username = reader.requiredString(USERNAME);
            password = reader.requiredString(PASSWORD);
            queueName = reader.requiredString(QUEUE_NAME);
            maxSizeBytes = reader.requiredLong(MAX_SIZE_BYTES, 1);
            producerWindowSize = reader.requiredInt(PRODUCER_WINDOW_SIZE, 0);
            coalescingDelayMs = reader.requiredInt(COALESCING_DELAY_MS, 0);
            metricsRefreshIntervalMs = reader.requiredInt(METRICS_REFRESH_INTERVAL_MS, 1);
            estimatedBytesPerItem = reader.requiredLong(ESTIMATED_BYTES_PER_ITEM, 0);
            compression = CompressionCodecFactory.read(reader, COMPRESSION);
            emptyOnStart = reader.requiredBoolean(EMPTY_ON_START);
            base = new AbstractQueueResource.Settings(reader);
        }
    }

    private static final Logger log = LoggerFactory.getLogger(ArtemisQueueResource.class);

    private final String brokerUrl;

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


    // The connections to the broker, of which every producer, consumer and the management access opens its own
    private final BrokerConnections connections;

    // What the resource asks its broker beyond sending and receiving
    private final BrokerManagement broker;

    /** The thread that asks the broker for the queue's figures; absent while the construction has not reached it. */
    private final ScheduledExecutorService figuresRefresh;

    /** The figures of the last refresh, or null while the broker could not be asked. */
    private volatile BrokerFigures figures;

    /**
     * Creates a new Artemis-backed queue resource.
     *
     * @param name   the resource's name
     * @param config the resource's settings, as {@link Settings} reads them
     * @throws IllegalArgumentException if a setting is missing or out of its range
     */
    public ArtemisQueueResource(String name, Config config) {
        this(name, new Settings(new ConfigReader("Queue resource '" + name + "'", config, Settings.KEYS)));
    }

    private ArtemisQueueResource(String name, Settings settings) {
        super(name, settings.base);
        this.brokerUrl = settings.brokerUrl;
        this.serverId = EmbeddedBrokerRegistry.parseInVmServerId(brokerUrl);
        this.queueName = settings.queueName;
        this.maxSizeBytes = settings.maxSizeBytes;
        this.producerWindowSize = settings.producerWindowSize;
        this.coalescingDelayMs = settings.coalescingDelayMs;
        this.estimatedBytesPerItem = settings.estimatedBytesPerItem;
        this.disturbance = new Disturbance(log,
            "Queue resource '" + name + "' (broker " + brokerUrl + ")", this::recordError);
        this.compression = settings.compression;
        this.compresses = !(compression instanceof NoneCodec);
        try {
            // Fails here, at startup, where the codec's native library cannot be loaded
            compression.validateEnvironment();
        } catch (CompressionException e) {
            throw new IllegalStateException("Compression cannot be used for queue resource '" + name + "': "
                + e.getMessage(), e);
        }
        requireEmbeddedBrokerIfInVm(name);

        // No consumer buffers messages ahead of its receive: a consumer is open only while it
        // takes one batch, and what it had buffered beyond that would go back to the queue when
        // it closes.
        this.connections = new BrokerConnections(brokerUrl, settings.username, settings.password,
            0, producerWindowSize);

        try {
            // What the resource asks its broker goes over a connection of the management access;
            // every consumer has one of its own
            this.broker = new BrokerManagement(connections, disturbance);

            // Configure queue-specific address settings (BLOCK policy with byte-based limit)
            configureQueueAddressSettings();

            // Before any service of this node reads from the queue
            if (settings.emptyOnStart) {
                purgeStaleMessages();
            }

            this.figuresRefresh = Executors.newSingleThreadScheduledExecutor(task -> {
                Thread thread = new Thread(task, "artemis-queue-figures-" + name);
                thread.setDaemon(true);
                return thread;
            });
            figuresRefresh.scheduleWithFixedDelay(this::refreshFigures,
                0, settings.metricsRefreshIntervalMs, TimeUnit.MILLISECONDS);

            log.debug("ArtemisQueueResource '{}' initialized (url={}, queue={}, max-size-bytes={}, coalescing={}ms)",
                name, brokerUrl, queueName, maxSizeBytes, coalescingDelayMs);

        } catch (JMSException | RuntimeException e) {
            // Nobody gets hold of a resource whose construction failed, so what it has opened
            // so far is closed here. A connection left open would go on reporting disturbances
            // in the name of a queue the node does not have.
            try {
                close();
            } catch (Exception closeEx) {
                log.debug("Error during cleanup after failed initialization: {}", closeEx.getMessage());
            }
            throw new RuntimeException("cannot set up queue " + queueName + " at broker " + brokerUrl + ": "
                + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()), e);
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
                + brokerUrl + "', but no broker with server-id=" + serverId + " is running. "
                + "The broker process must start before the pipeline.");
        }
    }

    /**
     * Sets the rules the broker applies to the data queue, before the queue is created.
     * <p>
     * Unlike topics (which use PAGE policy to never block producers), queues use BLOCK
     * policy to provide backpressure. The queue depth is limited by byte size
     * ({@code max-size-bytes}), enforced natively via Artemis producer credits.
     * <p>
     * The queue is exclusive, so that only one consumer takes messages at a time.
     * <p>
     * A batch that is handed back is not held back for a while: the broker puts it in its place
     * again, before the messages sent after it, so that the queue keeps its order.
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
            + ",\"redeliveryDelay\":0"         // a message handed back comes before those sent after it
            + ",\"pageSizeBytes\":" + pageSizeBytes + "}");

        log.debug("Address settings configured: data queue '{}' (BLOCK, max-size-bytes={})",
            queueName, maxSizeBytes);
    }

    /**
     * Removes what an earlier run left in the queue.
     * <p>
     * A node whose simulation engine fills the queue starts with an empty queue: the engine
     * begins a new run or continues from the storage, and the chunks still in the queue are stale
     * either way. They have to be gone before a persistence service of the node reads, which
     * starts before the engine does; a chunk of an earlier run would tie it to that run.
     * <p>
     * A node that only persists what the engine of another node sends must not do this: the
     * chunks in the queue are the ones it is there to write. Whether a node empties the queue is
     * therefore a setting of the resource, since the resource cannot tell which kind of node it
     * is created in.
     */
    private void purgeStaleMessages() {
        int deleted = broker.removeAllMessages(queueName);
        if (deleted > 0) {
            log.info("Purged {} stale messages from queue '{}'", deleted, queueName);
        }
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
    byte[] serialize(T element) {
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
    // What the consumers of this queue share
    // =========================================================================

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
        return connections.retryIntervalMs();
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
     * The connections of this queue to its broker, on which a consumer opens the one it works on.
     *
     * @return the connections
     */
    BrokerConnections connections() {
        return connections;
    }

    /**
     * Counts one consumed message for the queue's throughput.
     */
    void recordConsumed() {
        recordThroughput();
    }

    /**
     * Counts one message a producer has sent for the queue's throughput.
     */
    void recordSent() {
        recordThroughput();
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

    // =========================================================================
    // Broker figures
    // =========================================================================

    /**
     * How many bytes and messages the queue held when the broker was asked, from one refresh.
     *
     * @param addressSizeBytes the bytes the queue's messages take up in the broker
     * @param messageCount     the messages the queue holds
     */
    private record BrokerFigures(long addressSizeBytes, long messageCount) {
    }

    /**
     * Asks the broker how many bytes and messages the queue holds and keeps the answer. A broker
     * that cannot be asked leaves no figures. That says nothing in the log and records no error:
     * the disturbance is reported by the resource's connections and by the consumers and
     * producers that try again.
     */
    private void refreshFigures() {
        try {
            figures = new BrokerFigures(broker.addressSize(queueName), broker.messageCount(queueName));
        } catch (BrokerManagementException e) {
            figures = null;
        } catch (RuntimeException e) {
            // An exception that left this method would stop every later refresh
            figures = null;
            log.error("Queue resource '{}' cannot read the figures of its broker", getResourceName(), e);
            recordError("FIGURES_REFRESH_FAILED", "The figures of the broker cannot be read",
                "Queue: " + queueName + ", " + e);
        }
    }

    // =========================================================================
    // IContextualResource
    // =========================================================================

    /**
     * {@inheritDoc}
     * <p>
     * {@code WAITING} while the queue holds no message, {@code FAILED} while no figures of the
     * broker are kept, else {@code ACTIVE}. Read from the last refresh of the broker figures.
     */
    @Override
    protected UsageState getReadUsageState() {
        BrokerFigures known = knownFigures();
        if (known == null) {
            // A queue whose broker cannot be asked is neither waiting nor active
            return UsageState.FAILED;
        }
        return known.messageCount() == 0 ? UsageState.WAITING : UsageState.ACTIVE;
    }

    /**
     * {@inheritDoc}
     * <p>
     * {@code WAITING} while the queue holds its byte limit, {@code FAILED} while no figures of the
     * broker are kept, else {@code ACTIVE}. Read from the last refresh of the broker figures.
     */
    @Override
    protected UsageState getWriteUsageState() {
        BrokerFigures known = knownFigures();
        if (known == null) {
            // A queue whose broker cannot be asked is neither waiting nor active
            return UsageState.FAILED;
        }
        return known.addressSizeBytes() >= maxSizeBytes ? UsageState.WAITING : UsageState.ACTIVE;
    }

    /**
     * {@inheritDoc}
     * <p>
     * A new {@link ArtemisQueueConsumer}, with a session of its own.
     */
    @Override
    protected IWrappedResource createConsumer(ResourceContext context) {
        return new ArtemisQueueConsumer<>(this, context);
    }

    /**
     * {@inheritDoc}
     * <p>
     * A new {@link ArtemisQueueProducer}, which opens a connection of its own when it first sends.
     */
    @Override
    protected IWrappedResource createProducer(ResourceContext context) {
        return new ArtemisQueueProducer<>(this, context);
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

    /**
     * {@inheritDoc}
     * <p>
     * Adds the queue's byte limit, which the resource knows itself, and the bytes and messages the
     * queue holds ({@code address_size_bytes}, {@code message_count}), which only the broker knows,
     * as the last refresh of the broker figures read them. The last two are missing while no
     * figures are kept.
     */
    @Override
    protected void addCustomMetrics(Map<String, Number> metrics) {
        super.addCustomMetrics(metrics);
        metrics.put("max_size_bytes", maxSizeBytes);
        // Only the broker knows these two. While it cannot be asked they are left out: a number
        // in their place would be read as the state of the queue.
        BrokerFigures known = knownFigures();
        if (known != null) {
            metrics.put("address_size_bytes", known.addressSizeBytes());
            metrics.put("message_count", known.messageCount());
        }
    }

    /**
     * Returns the configured maximum address size in bytes.
     *
     * @return The byte limit before BLOCK policy halts producers.
     */
    public long getMaxSizeBytes() {
        return maxSizeBytes;
    }

    // =========================================================================
    // Lifecycle
    // =========================================================================

    /**
     * Stops the refresh of the broker figures, then closes the queue's connections to its broker,
     * and with them its consumers, its producers and its management access.
     */
    @Override
    public void close() throws Exception {
        stopFiguresRefresh();

        // Then the connections: a connection that has lost the broker is given up, and every
        // call that waits on it returns. What follows then finds its sessions closed already
        // and waits for nothing.
        connections.close();

        closeBindings();

        // Absent when the construction failed before the broker could be asked
        if (broker != null) {
            broker.close();
        }

        log.debug("ArtemisQueueResource '{}' closed", getResourceName());
    }

    /**
     * Ends the refresh of the broker figures: no further refresh starts, and the figures count as
     * unknown from here on. A refresh under way is neither waited for nor interrupted; its request
     * ends when the connections of this resource are closed.
     */
    private void stopFiguresRefresh() {
        // Absent when the construction failed before the refresh was started
        if (figuresRefresh != null) {
            figuresRefresh.shutdown();
        }
    }

    /**
     * The figures of the last refresh.
     *
     * @return the figures, or null while none are known or once the refresh has ended
     */
    private BrokerFigures knownFigures() {
        return figuresRefresh == null || figuresRefresh.isShutdown() ? null : figures;
    }
}
