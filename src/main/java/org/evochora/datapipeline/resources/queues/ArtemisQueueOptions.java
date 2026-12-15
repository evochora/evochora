package org.evochora.datapipeline.resources.queues;

import org.evochora.datapipeline.utils.compression.CompressionCodecFactory;
import org.evochora.datapipeline.utils.compression.ICompressionCodec;
import org.evochora.datapipeline.utils.compression.NoneCodec;
import org.evochora.util.ConfigReader;

import com.typesafe.config.Config;

/**
 * The options of an {@link ArtemisQueueResource}, read from its {@code options} block. Every
 * option is required; the shipped values stand in {@code reference.conf}.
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
 * @param metricsRefreshIntervalSeconds the seconds between two requests in which the resource asks
 *                                      its broker how many bytes and messages the queue holds
 * @param estimatedBytesPerItem the bytes of one message the memory estimate assumes; 0 takes the
 *                              size of a chunk as the simulation's parameters give it
 * @param compression the codec a message is compressed with before it is sent; the codec that
 *                    leaves the bytes as they are where compression is switched off
 * @param emptyOnStart whether the queue is emptied when the node starts that this resource
 *                     belongs to
 */
record ArtemisQueueOptions(String brokerUrl, String username, String password, String queueName,
                           long maxSizeBytes, int producerWindowSize, int coalescingDelayMs,
                           int metricsWindowSeconds, int metricsRefreshIntervalSeconds,
                           long estimatedBytesPerItem,
                           ICompressionCodec compression, boolean emptyOnStart) {

    private static final String BROKER_URL = "brokerUrl";
    private static final String USERNAME = "username";
    private static final String PASSWORD = "password";
    private static final String QUEUE_NAME = "queueName";
    private static final String MAX_SIZE_BYTES = "maxSizeBytes";
    private static final String PRODUCER_WINDOW_SIZE = "producerWindowSize";
    private static final String COALESCING_DELAY_MS = "coalescingDelayMs";
    private static final String METRICS_WINDOW_SECONDS = "metricsWindowSeconds";
    private static final String METRICS_REFRESH_INTERVAL_SECONDS = "metricsRefreshIntervalSeconds";
    private static final String ESTIMATED_BYTES_PER_ITEM = "estimatedBytesPerItem";
    private static final String EMPTY_ON_START = "emptyOnStart";
    private static final String COMPRESSION_ENABLED = "compression.enabled";
    private static final String COMPRESSION_CODEC = "compression.codec";
    private static final String COMPRESSION_LEVEL = "compression.level";

    /**
     * Reads and checks the options of a queue resource.
     *
     * @param resourceName the resource's name, for the messages
     * @param config the resource's options
     * @return the options as read
     * @throws IllegalArgumentException if an option is missing or out of its range; the message
     *                                  names the option
     * @throws com.typesafe.config.ConfigException.WrongType if an option has the wrong type
     */
    static ArtemisQueueOptions fromConfig(String resourceName, Config config) {
        ConfigReader reader = new ConfigReader("Queue resource '" + resourceName + "'", config);
        ArtemisQueueOptions options = new ArtemisQueueOptions(
            reader.requiredString(BROKER_URL), reader.requiredString(USERNAME), reader.requiredString(PASSWORD),
            reader.requiredString(QUEUE_NAME), reader.requiredLong(MAX_SIZE_BYTES),
            reader.requiredInt(PRODUCER_WINDOW_SIZE), reader.requiredInt(COALESCING_DELAY_MS),
            reader.requiredInt(METRICS_WINDOW_SECONDS), reader.requiredInt(METRICS_REFRESH_INTERVAL_SECONDS),
            reader.requiredLong(ESTIMATED_BYTES_PER_ITEM),
            readCompression(reader), reader.requiredBoolean(EMPTY_ON_START));
        if (options.maxSizeBytes() <= 0) {
            throw new IllegalArgumentException(MAX_SIZE_BYTES + " must be positive for resource '" + resourceName + "'.");
        }
        if (options.metricsRefreshIntervalSeconds() <= 0) {
            throw new IllegalArgumentException(
                METRICS_REFRESH_INTERVAL_SECONDS + " must be positive for resource '" + resourceName + "'.");
        }
        requireNotNegative(options.producerWindowSize(), PRODUCER_WINDOW_SIZE, resourceName);
        requireNotNegative(options.coalescingDelayMs(), COALESCING_DELAY_MS, resourceName);
        requireNotNegative(options.estimatedBytesPerItem(), ESTIMATED_BYTES_PER_ITEM, resourceName);
        return options;
    }

    private static ICompressionCodec readCompression(ConfigReader reader) {
        if (!reader.requiredBoolean(COMPRESSION_ENABLED)) {
            return new NoneCodec();
        }
        return CompressionCodecFactory.create(
            reader.requiredString(COMPRESSION_CODEC), reader.requiredInt(COMPRESSION_LEVEL));
    }

    private static void requireNotNegative(long value, String option, String resourceName) {
        if (value < 0) {
            throw new IllegalArgumentException(option + " cannot be negative for resource '" + resourceName + "'.");
        }
    }
}
