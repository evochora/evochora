package org.evochora.node.processes.h2;

import org.evochora.util.ConfigReader;

import com.typesafe.config.Config;

/**
 * The settings of the {@link H2TcpServerProcess}, read from the {@code settings} block of its entry.
 * Every setting is required; the shipped values stand in {@code reference.conf}.
 * <p>
 * The block {@code database} holds the values of the database the server gives access to, each a
 * single setting. Its JDBC URL must be the URL of an H2 database file, since the server builds the
 * URL a client connects with from the path of that file.
 *
 * @param tcpPort the port the server listens on
 * @param tcpAllowOthers whether the server lets other computers connect
 * @param databasePath the path of the database file: what follows {@code jdbc:h2:} in the JDBC
 *                     URL, up to the first parameter
 * @param reachableFromNetwork whether the database may be reached from other computers
 */
record H2TcpServerSettings(int tcpPort, boolean tcpAllowOthers, String databasePath, boolean reachableFromNetwork) {

    /** The beginning of the JDBC URL of an H2 database. */
    static final String H2_PREFIX = "jdbc:h2:";

    private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
    private static final String TCP_PORT = KEYS.add("tcp-port");
    private static final String TCP_ALLOW_OTHERS = KEYS.add("tcp-allow-others");
    private static final String DATABASE = KEYS.add("database");

    private static final ConfigReader.Keys DATABASE_KEYS = new ConfigReader.Keys();
    private static final String JDBC_URL = DATABASE_KEYS.add("jdbc-url");
    private static final String REACHABLE_FROM_NETWORK = DATABASE_KEYS.add("reachable-from-network");

    /**
     * Reads the settings of the server.
     *
     * @param owner the owner the messages name, the process by its entry
     * @param settings the {@code settings} block of the process
     * @return the settings as read
     * @throws IllegalArgumentException if a setting is missing or unknown, or {@code database.jdbc-url}
     *                                  is no H2 URL; the message names the owner and the setting
     * @throws com.typesafe.config.ConfigException.WrongType if a setting has the wrong type
     */
    static H2TcpServerSettings fromConfig(String owner, Config settings) {
        ConfigReader reader = new ConfigReader(owner, settings, KEYS);
        ConfigReader database = reader.block(DATABASE, DATABASE_KEYS);
        String jdbcUrl = database.requiredString(JDBC_URL);
        if (!jdbcUrl.startsWith(H2_PREFIX)) {
            throw new IllegalArgumentException(owner + ": setting '" + DATABASE + "." + JDBC_URL
                + "' is no H2 URL: " + jdbcUrl);
        }
        String path = jdbcUrl.substring(H2_PREFIX.length());
        int parameters = path.indexOf(';');
        return new H2TcpServerSettings(
            reader.requiredInt(TCP_PORT),
            reader.requiredBoolean(TCP_ALLOW_OTHERS),
            parameters >= 0 ? path.substring(0, parameters) : path,
            database.requiredBoolean(REACHABLE_FROM_NETWORK));
    }
}
