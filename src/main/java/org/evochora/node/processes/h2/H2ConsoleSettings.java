package org.evochora.node.processes.h2;

import org.evochora.util.ConfigReader;

import com.typesafe.config.Config;

/**
 * The settings of the {@link H2ConsoleProcess}, read from the {@code settings} block of its entry.
 * Every setting is required; the shipped values stand in {@code reference.conf}.
 * <p>
 * The block {@code database} holds the values of the database the console is meant for, each a
 * single setting.
 *
 * @param port the port the console listens on
 * @param allowOthers whether the console lets other computers connect
 * @param useSsl whether the console is served over {@code https}
 * @param trace whether H2 writes its trace output for the console
 * @param jdbcUrl the JDBC URL of the database the console is meant for
 * @param username the user that logs in to the database
 * @param password the password of that user; may be empty
 * @param reachableFromNetwork whether the database may be reached from other computers
 */
record H2ConsoleSettings(int port, boolean allowOthers, boolean useSsl, boolean trace, String jdbcUrl,
                        String username, String password, boolean reachableFromNetwork) {

    private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
    private static final String NETWORK = KEYS.add("network");
    private static final String ALLOW_OTHERS = KEYS.add("allow-others");
    private static final String USE_SSL = KEYS.add("use-ssl");
    private static final String TRACE = KEYS.add("trace");
    private static final String DATABASE = KEYS.add("database");

    private static final ConfigReader.Keys NETWORK_KEYS = new ConfigReader.Keys();
    private static final String PORT = NETWORK_KEYS.add("port");

    private static final ConfigReader.Keys DATABASE_KEYS = new ConfigReader.Keys();
    private static final String JDBC_URL = DATABASE_KEYS.add("jdbc-url");
    private static final String USERNAME = DATABASE_KEYS.add("username");
    private static final String PASSWORD = DATABASE_KEYS.add("password");
    private static final String REACHABLE_FROM_NETWORK = DATABASE_KEYS.add("reachable-from-network");

    /**
     * Reads the settings of the console.
     *
     * @param owner the owner the messages name, the process by its entry
     * @param settings the {@code settings} block of the process
     * @return the settings as read
     * @throws IllegalArgumentException if a setting is missing or unknown; the message names the
     *                                  owner and the setting
     * @throws com.typesafe.config.ConfigException.WrongType if a setting has the wrong type
     */
    static H2ConsoleSettings fromConfig(String owner, Config settings) {
        ConfigReader reader = new ConfigReader(owner, settings, KEYS);
        ConfigReader network = reader.block(NETWORK, NETWORK_KEYS);
        ConfigReader database = reader.block(DATABASE, DATABASE_KEYS);
        return new H2ConsoleSettings(
            network.requiredInt(PORT),
            reader.requiredBoolean(ALLOW_OTHERS),
            reader.requiredBoolean(USE_SSL),
            reader.requiredBoolean(TRACE),
            database.requiredString(JDBC_URL),
            database.requiredString(USERNAME),
            database.requiredString(PASSWORD),
            database.requiredBoolean(REACHABLE_FROM_NETWORK));
    }
}
