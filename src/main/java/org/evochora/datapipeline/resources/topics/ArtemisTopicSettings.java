package org.evochora.datapipeline.resources.topics;

import org.evochora.util.ConfigReader;

import com.typesafe.config.Config;

/**
 * The settings of an {@link ArtemisTopicResource}, read from its {@code settings} block. Every
 * setting is required; the shipped values stand in {@code reference.conf}.
 *
 * @param brokerUrl where the topic's broker is: {@code vm://<serverId>} for a broker in this
 *                  process, {@code tcp://<host>:<port>} for the broker of another node
 * @param username the user the resource logs in to the broker as
 * @param password that user's password
 * @param topicName the name of the topic in the broker, to which the run's id is added
 * @param claimTimeoutSeconds the seconds after which a message that was delivered and not
 *                            acknowledged is delivered again; 0 for never
 * @param consumerWindowSize the bytes of messages a consumer fetches ahead of its work; 0 for none
 * @param metricsWindowSeconds the seconds over which the throughput metrics are averaged, where a
 *                             binding names no window of its own; at least 1
 * @param redeliveryDelayMs the milliseconds before a message that was not acknowledged is delivered
 *                          again; at least 0
 * @param redeliveryMultiplier the factor the delay grows by with every further delivery; at least 1
 * @param maxRedeliveryDelayMs the milliseconds the delay grows to at most; not below
 *                             {@code redeliveryDelayMs}
 * @param maxSizeBytes the bytes of messages the topic holds in memory before it pages to disk; at
 *                     least 1, since without a limit its memory would not be bounded
 * @param pageSizeBytes the bytes of one page file; at least 1, not above {@code maxSizeBytes}, and
 *                      at most {@value #MAX_PAGE_SIZE_BYTES}
 */
record ArtemisTopicSettings(String brokerUrl, String username, String password, String topicName,
                           int claimTimeoutSeconds, int consumerWindowSize, int metricsWindowSeconds,
                           long redeliveryDelayMs, double redeliveryMultiplier, long maxRedeliveryDelayMs,
                           long maxSizeBytes, int pageSizeBytes) {

    /** The greatest page size: a consumer group reads two pages back, and Artemis counts that in an int. */
    private static final int MAX_PAGE_SIZE_BYTES = Integer.MAX_VALUE / 2;

    private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
    private static final String BROKER_URL = KEYS.add("broker-url");
    private static final String USERNAME = KEYS.add("username");
    private static final String PASSWORD = KEYS.add("password");
    private static final String TOPIC_NAME = KEYS.add("topic-name");
    private static final String CLAIM_TIMEOUT = KEYS.add("claim-timeout");
    private static final String CONSUMER_WINDOW_SIZE = KEYS.add("consumer-window-size");
    private static final String METRICS_WINDOW_SECONDS = KEYS.add("metrics-window-seconds");
    private static final String REDELIVERY_DELAY_MS = KEYS.add("redelivery-delay-ms");
    private static final String REDELIVERY_MULTIPLIER = KEYS.add("redelivery-multiplier");
    private static final String MAX_REDELIVERY_DELAY_MS = KEYS.add("max-redelivery-delay-ms");
    private static final String MAX_SIZE_BYTES = KEYS.add("max-size-bytes");
    private static final String PAGE_SIZE_BYTES = KEYS.add("page-size-bytes");

    /**
     * Reads the settings of a topic resource.
     *
     * @param resourceName the resource's name, for the messages
     * @param config the resource's settings
     * @return the settings as read
     * @throws IllegalArgumentException if a setting is missing, unknown or out of its range, the page
     *                                  size is greater than the memory limit, or the longest
     *                                  redelivery delay is smaller than the first; the message names
     *                                  the setting
     * @throws com.typesafe.config.ConfigException.WrongType if a setting has the wrong type
     */
    static ArtemisTopicSettings fromConfig(String resourceName, Config config) {
        String owner = "Topic resource '" + resourceName + "'";
        ConfigReader reader = new ConfigReader(owner, config, KEYS);

        long redeliveryDelayMs = reader.requiredLong(REDELIVERY_DELAY_MS, 0);
        long maxRedeliveryDelayMs = reader.requiredLong(MAX_REDELIVERY_DELAY_MS);
        if (maxRedeliveryDelayMs < redeliveryDelayMs) {
            throw new IllegalArgumentException(owner + ": setting '" + MAX_REDELIVERY_DELAY_MS
                + "' must not be smaller than '" + REDELIVERY_DELAY_MS + "', but was " + maxRedeliveryDelayMs
                + " and " + redeliveryDelayMs);
        }

        // The broker rejects such a page size only when the topic is set up for its run
        long maxSizeBytes = reader.requiredLong(MAX_SIZE_BYTES, 1);
        int pageSizeBytes = reader.requiredInt(PAGE_SIZE_BYTES, 1, MAX_PAGE_SIZE_BYTES);
        if (pageSizeBytes > maxSizeBytes) {
            throw new IllegalArgumentException(owner + ": setting '" + PAGE_SIZE_BYTES
                + "' must not be greater than '" + MAX_SIZE_BYTES + "', but was " + pageSizeBytes
                + " and " + maxSizeBytes);
        }

        return new ArtemisTopicSettings(
            reader.requiredString(BROKER_URL), reader.requiredString(USERNAME), reader.requiredString(PASSWORD),
            reader.requiredString(TOPIC_NAME), reader.requiredInt(CLAIM_TIMEOUT),
            reader.requiredInt(CONSUMER_WINDOW_SIZE), reader.requiredInt(METRICS_WINDOW_SECONDS, 1),
            redeliveryDelayMs, reader.requiredDouble(REDELIVERY_MULTIPLIER, 1), maxRedeliveryDelayMs,
            maxSizeBytes, pageSizeBytes);
    }
}
