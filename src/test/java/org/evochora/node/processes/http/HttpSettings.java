package org.evochora.node.processes.http;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Complete settings for an {@link HttpServerProcess} that serves nothing, on a free port of this
 * computer. A test puts the settings it is about over them.
 */
final class HttpSettings {

    private static final Config NOTHING_SERVED = ConfigFactory.parseString("""
        network {
          host = "127.0.0.1"
          port = 0
          thread-pool { min-threads = 8, max-threads = 20, idle-timeout-ms = 60000 }
        }
        resource-bindings {}
        static-files {}
        controllers {}
        """);

    private HttpSettings() {
    }

    /**
     * Returns complete settings in which the given ones take the place of the others.
     *
     * @param settings the settings the test is about, in the form of a configuration file
     * @return the settings for the process
     */
    static Config with(final String settings) {
        return ConfigFactory.parseString(settings).withFallback(NOTHING_SERVED);
    }
}
