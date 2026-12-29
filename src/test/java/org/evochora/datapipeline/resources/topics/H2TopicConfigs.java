package org.evochora.datapipeline.resources.topics;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Builds the settings of an {@link H2TopicResource} for a test that opens one: every setting the topic
 * requires except the address of its database. A test lays the address, and any other value it is
 * about, over these settings with {@link Config#withFallback}.
 */
public final class H2TopicConfigs {

    private static final Config WITHOUT_ADDRESS = ConfigFactory.parseString("""
        username = "sa"
        password = ""
        max-pool-size = 10
        min-idle = 1
        metrics-window-seconds = 30
        claim-timeout = 300
        poll-interval-ms = 500
        """);

    private H2TopicConfigs() {
    }

    /**
     * Returns the settings, complete but for the address.
     *
     * @return the settings without {@code jdbc-url}
     */
    public static Config settings() {
        return WITHOUT_ADDRESS;
    }
}
