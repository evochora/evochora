package org.evochora.datapipeline.resources.queues;

import org.evochora.datapipeline.utils.compression.CompressionCodecFactory;
import org.evochora.datapipeline.utils.compression.ICompressionCodec;
import org.evochora.datapipeline.utils.compression.NoneCodec;
import org.evochora.util.ConfigReader;

import com.typesafe.config.Config;

/**
 * The settings of an {@link ArtemisQueueResource}, read from its {@code settings} block. Every
 * setting is required; the shipped values stand in {@code reference.conf}.
 *
 * @param brokerUrl where the queue's broker is: {@code vm://<serverId>} for a broker in this
 *                  process, {@code tcp://<host>:<port>} for the broker of another node
 * @param username the user the resource logs in to the broker as
 * @param password that user's password
 * @param queueName the name of the queue in the broker
 * @param maxSizeBytes the bytes of messages the queue holds before the broker makes producers wait
 * @param producerWindowSize the bytes a producer may send before it asks the broker for further
 *                           credit; 0 leaves the size to Artemis
 * @param coalescingDelayMs the milliseconds a consumer waits for further messages after the first
 *                          one of a batch, when no other message waits; 0 for no wait
 * @param metricsWindowSeconds the seconds over which the throughput metric is averaged
 * @param metricsRefreshIntervalMs the milliseconds between two requests in which the resource asks
 *                                its broker how many bytes and messages the queue holds
 * @param estimatedBytesPerItem the bytes of one message the memory estimate assumes; 0 takes the
 *                              size of a chunk as the simulation's parameters give it
 * @param compression the codec a message is compressed with before it is sent; the codec that
 *                    leaves the bytes as they are where compression is switched off
 * @param emptyOnStart whether the queue is emptied when the node starts that this resource
 *                     belongs to
 */
record ArtemisQueueSettings(String brokerUrl, String username, String password, String queueName,
                           long maxSizeBytes, int producerWindowSize, int coalescingDelayMs,
                           int metricsWindowSeconds, int metricsRefreshIntervalMs,
                           long estimatedBytesPerItem,
                           ICompressionCodec compression, boolean emptyOnStart) {

    private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
    private static final String BROKER_URL = KEYS.add("broker-url");
    private static final String USERNAME = KEYS.add("username");
    private static final String PASSWORD = KEYS.add("password");
    private static final String QUEUE_NAME = KEYS.add("queue-name");
    private static final String MAX_SIZE_BYTES = KEYS.add("max-size-bytes");
    private static final String PRODUCER_WINDOW_SIZE = KEYS.add("producer-window-size");
    private static final String COALESCING_DELAY_MS = KEYS.add("coalescing-delay-ms");
    private static final String METRICS_WINDOW_SECONDS = KEYS.add("metrics-window-seconds");
    private static final String METRICS_REFRESH_INTERVAL_MS = KEYS.add("metrics-refresh-interval-ms");
    private static final String ESTIMATED_BYTES_PER_ITEM = KEYS.add("estimated-bytes-per-item");
    private static final String EMPTY_ON_START = KEYS.add("empty-on-start");
    private static final String COMPRESSION = KEYS.add("compression");

    private static final ConfigReader.Keys COMPRESSION_KEYS = new ConfigReader.Keys();
    private static final String COMPRESSION_ENABLED = COMPRESSION_KEYS.add("enabled");
    private static final String COMPRESSION_CODEC = COMPRESSION_KEYS.add("codec");
    private static final String COMPRESSION_LEVEL = COMPRESSION_KEYS.add("level");

    /**
     * Reads and checks the settings of a queue resource.
     *
     * @param resourceName the resource's name, for the messages
     * @param config the resource's settings
     * @return the settings as read
     * @throws IllegalArgumentException if a setting is missing, unknown or out of its range; the message
     *                                  names the setting
     * @throws com.typesafe.config.ConfigException.WrongType if a setting has the wrong type
     */
    static ArtemisQueueSettings fromConfig(String resourceName, Config config) {
        ConfigReader reader = new ConfigReader("Queue resource '" + resourceName + "'", config, KEYS);
        ArtemisQueueSettings settings = new ArtemisQueueSettings(
            reader.requiredString(BROKER_URL), reader.requiredString(USERNAME), reader.requiredString(PASSWORD),
            reader.requiredString(QUEUE_NAME), reader.requiredLong(MAX_SIZE_BYTES),
            reader.requiredInt(PRODUCER_WINDOW_SIZE), reader.requiredInt(COALESCING_DELAY_MS),
            reader.requiredInt(METRICS_WINDOW_SECONDS), reader.requiredInt(METRICS_REFRESH_INTERVAL_MS),
            reader.requiredLong(ESTIMATED_BYTES_PER_ITEM),
            readCompression(reader), reader.requiredBoolean(EMPTY_ON_START));
        if (settings.maxSizeBytes() <= 0) {
            throw new IllegalArgumentException(MAX_SIZE_BYTES + " must be positive for resource '" + resourceName + "'.");
        }
        if (settings.metricsRefreshIntervalMs() <= 0) {
            throw new IllegalArgumentException(
                METRICS_REFRESH_INTERVAL_MS + " must be positive for resource '" + resourceName + "'.");
        }
        requireNotNegative(settings.producerWindowSize(), PRODUCER_WINDOW_SIZE, resourceName);
        requireNotNegative(settings.coalescingDelayMs(), COALESCING_DELAY_MS, resourceName);
        requireNotNegative(settings.estimatedBytesPerItem(), ESTIMATED_BYTES_PER_ITEM, resourceName);
        return settings;
    }

    private static ICompressionCodec readCompression(ConfigReader reader) {
        ConfigReader compression = reader.block(COMPRESSION, COMPRESSION_KEYS);
        if (!compression.requiredBoolean(COMPRESSION_ENABLED)) {
            return new NoneCodec();
        }
        return CompressionCodecFactory.create(
            compression.requiredString(COMPRESSION_CODEC), compression.requiredInt(COMPRESSION_LEVEL));
    }

    private static void requireNotNegative(long value, String setting, String resourceName) {
        if (value < 0) {
            throw new IllegalArgumentException(setting + " cannot be negative for resource '" + resourceName + "'.");
        }
    }
}
