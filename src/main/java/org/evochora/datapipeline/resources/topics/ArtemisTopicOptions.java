package org.evochora.datapipeline.resources.topics;

import org.evochora.util.ConfigReader;

import com.typesafe.config.Config;

/**
 * The options of an {@link ArtemisTopicResource}, read from its {@code options} block. Every
 * option is required; the shipped values stand in {@code reference.conf}.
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
 */
record ArtemisTopicOptions(String brokerUrl, String username, String password, String topicName,
                           int claimTimeoutSeconds, int consumerWindowSize, int metricsWindowSeconds) {

    private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
    private static final String BROKER_URL = KEYS.add("broker-url");
    private static final String USERNAME = KEYS.add("username");
    private static final String PASSWORD = KEYS.add("password");
    private static final String TOPIC_NAME = KEYS.add("topic-name");
    private static final String CLAIM_TIMEOUT = KEYS.add("claim-timeout");
    private static final String CONSUMER_WINDOW_SIZE = KEYS.add("consumer-window-size");
    private static final String METRICS_WINDOW_SECONDS = KEYS.add("metrics-window-seconds");

    /**
     * Reads the options of a topic resource.
     *
     * @param resourceName the resource's name, for the messages
     * @param config the resource's options
     * @return the options as read
     * @throws IllegalArgumentException if an option is missing or unknown, or the metrics window is
     *                                  below 1; the message names the option
     * @throws com.typesafe.config.ConfigException.WrongType if an option has the wrong type
     */
    static ArtemisTopicOptions fromConfig(String resourceName, Config config) {
        ConfigReader reader = new ConfigReader("Topic resource '" + resourceName + "'", config, KEYS);
        return new ArtemisTopicOptions(
            reader.requiredString(BROKER_URL), reader.requiredString(USERNAME), reader.requiredString(PASSWORD),
            reader.requiredString(TOPIC_NAME), reader.requiredInt(CLAIM_TIMEOUT),
            reader.requiredInt(CONSUMER_WINDOW_SIZE), reader.requiredInt(METRICS_WINDOW_SECONDS, 1));
    }
}
