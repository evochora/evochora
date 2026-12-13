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
 * @param maxPoolConnections the connections the writers share for sending
 * @param maxSizeBytesForEstimation the bytes of messages the memory estimate assumes the topic's
 *                                  address holds in memory before the broker pages them to disk
 */
record ArtemisTopicOptions(String brokerUrl, String username, String password, String topicName,
                           int claimTimeoutSeconds, int consumerWindowSize, int maxPoolConnections,
                           long maxSizeBytesForEstimation) {

    private static final String BROKER_URL = "brokerUrl";
    private static final String USERNAME = "username";
    private static final String PASSWORD = "password";
    private static final String TOPIC_NAME = "topicName";
    private static final String CLAIM_TIMEOUT = "claimTimeout";
    private static final String CONSUMER_WINDOW_SIZE = "consumerWindowSize";
    private static final String MAX_POOL_CONNECTIONS = "maxPoolConnections";
    private static final String MAX_SIZE_BYTES_FOR_ESTIMATION = "maxSizeBytesForEstimation";

    /**
     * Reads the options of a topic resource.
     *
     * @param resourceName the resource's name, for the messages
     * @param config the resource's options
     * @return the options as read
     * @throws IllegalArgumentException if an option is missing; the message names the option
     * @throws com.typesafe.config.ConfigException.WrongType if an option has the wrong type
     */
    static ArtemisTopicOptions fromConfig(String resourceName, Config config) {
        ConfigReader reader = new ConfigReader("Topic resource '" + resourceName + "'", config);
        return new ArtemisTopicOptions(
            reader.requiredString(BROKER_URL), reader.requiredString(USERNAME), reader.requiredString(PASSWORD),
            reader.requiredString(TOPIC_NAME), reader.requiredInt(CLAIM_TIMEOUT),
            reader.requiredInt(CONSUMER_WINDOW_SIZE), reader.requiredInt(MAX_POOL_CONNECTIONS),
            reader.requiredLong(MAX_SIZE_BYTES_FOR_ESTIMATION));
    }
}
