package org.evochora.datapipeline;

import java.util.List;

import org.evochora.util.ConfigReader;

import com.typesafe.config.Config;

/**
 * The options of the {@link ServiceManager}, read from the block {@code pipeline}. Every option is
 * required; the shipped values stand in {@code reference.conf}.
 * <p>
 * The keys of the blocks {@code resources} and {@code services} are the names the user gives the
 * resources and the services. Both blocks are taken as they stand; the service manager reads the
 * definition under each name.
 *
 * @param autoStart whether the service manager starts the services of the startup sequence when
 *                  it is built
 * @param startupSequence the services to start, in this order; may be empty
 * @param resources the definitions of the resources, keyed by their names; may be empty
 * @param services the definitions of the services, keyed by their names; may be empty
 */
record ServiceManagerOptions(boolean autoStart, List<String> startupSequence, Config resources, Config services) {

    private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
    private static final String STARTUP = KEYS.add("startup");
    private static final String RESOURCES = KEYS.add("resources");
    private static final String SERVICES = KEYS.add("services");

    private static final ConfigReader.Keys STARTUP_KEYS = new ConfigReader.Keys();
    private static final String AUTO_START = STARTUP_KEYS.add("auto-start");
    private static final String SEQUENCE = STARTUP_KEYS.add("sequence");

    /**
     * Reads the options of the service manager.
     *
     * @param pipeline the block {@code pipeline}
     * @return the options as read
     * @throws IllegalArgumentException if an option is missing or unknown; the message names the
     *                                  option
     * @throws com.typesafe.config.ConfigException.WrongType if an option has the wrong type
     */
    static ServiceManagerOptions fromConfig(Config pipeline) {
        ConfigReader reader = new ConfigReader("Pipeline", pipeline, KEYS);
        ConfigReader startup = reader.block(STARTUP, STARTUP_KEYS);
        return new ServiceManagerOptions(
            startup.requiredBoolean(AUTO_START), startup.requiredStringList(SEQUENCE),
            reader.freeBlock(RESOURCES), reader.freeBlock(SERVICES));
    }
}
