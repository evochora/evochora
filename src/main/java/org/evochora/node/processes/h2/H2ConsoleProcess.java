package org.evochora.node.processes.h2;

import java.net.BindException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.evochora.node.processes.AbstractProcess;
import org.evochora.node.spi.ProcessStartException;
import org.evochora.util.CauseChain;
import org.evochora.util.ConfigReader;
import org.h2.tools.Server;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.typesafe.config.Config;

/**
 * A manageable process that runs the H2 database web console on a separate port.
 * The console provides a web-based interface for browsing and querying H2 databases.
 *
 * <p>Security considerations:</p>
 * <ul>
 *   <li>By default the console listens on this computer only ({@code database.reachable-from-network = false})</li>
 *   <li>Set {@code database.reachable-from-network = true} to enable remote access (security risk!);
 *       {@code allow-others} follows it and can close the console alone</li>
 *   <li>Consider leaving this process out of the startup sequence in production environments</li>
 * </ul>
 *
 * <p>Configuration example:</p>
 * <pre>
 * h2-console {
 *   class-name = "org.evochora.node.processes.h2.H2ConsoleProcess"
 *   settings {
 *     network {
 *       port = 8082
 *     }
 *     allow-others = false
 *     database {
 *       jdbc-url = ${shared.database.jdbc-url}
 *       username = ${shared.database.username}
 *       password = ${shared.database.password}
 *       reachable-from-network = ${shared.database.reachableFromNetwork}
 *     }
 *     use-ssl = false
 *     trace = false
 *   }
 * }
 * </pre>
 *
 * <p>After starting, the console is accessible from this computer at
 * {@code http://localhost:8082}, on the configured port and with {@code https} when
 * {@code use-ssl} is set; the process writes the address into the log. If the port cannot be
 * opened, the process ends the start of the node with a {@link ProcessStartException} that names
 * the port and the reason.</p>
 *
 * <p>Users must manually enter database connection details on first access:</p>
 * <ul>
 *   <li>JDBC URL: {@code database.jdbc-url}, which the process writes into the log at startup</li>
 *   <li>Username: {@code database.username}, which the process writes into the log as well</li>
 *   <li>Password: {@code database.password}</li>
 * </ul>
 */
public class H2ConsoleProcess extends AbstractProcess {

    /**
     * The settings of an {@link H2ConsoleProcess}, read from its {@code settings} block. Every setting
     * is required; the shipped values stand in {@code reference.conf}.
     * <p>
     * The block {@code database} holds the values of the database the console is meant for, each a
     * single setting.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    private static final class Settings {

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

        /** The port the console listens on. */
        private final int port;

        /** Whether the console lets other computers connect. */
        private final boolean allowOthers;

        /** Whether the console is served over {@code https}. */
        private final boolean useSsl;

        /** Whether H2 writes its trace output for the console. */
        private final boolean trace;

        /** The JDBC URL of the database the console is meant for. */
        private final String jdbcUrl;

        /** The user that logs in to the database. */
        private final String username;

        /** The password of that user; may be empty. */
        private final String password;

        /** Whether the database may be reached from other computers. */
        private final boolean reachableFromNetwork;

        /**
         * Reads the settings of the console.
         *
         * @param reader the reader of the {@code settings} block of the process
         * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, of the wrong type or, in a
         *                                       nested block, unknown; the message names the setting
         */
        private Settings(final ConfigReader reader) {
            final ConfigReader network = reader.block(NETWORK, NETWORK_KEYS);
            final ConfigReader database = reader.block(DATABASE, DATABASE_KEYS);
            port = network.requiredInt(PORT);
            allowOthers = reader.requiredBoolean(ALLOW_OTHERS);
            useSsl = reader.requiredBoolean(USE_SSL);
            trace = reader.requiredBoolean(TRACE);
            jdbcUrl = database.requiredString(JDBC_URL);
            username = database.requiredString(USERNAME);
            password = database.requiredString(PASSWORD);
            reachableFromNetwork = database.requiredBoolean(REACHABLE_FROM_NETWORK);
        }
    }

    private static final Logger LOGGER = LoggerFactory.getLogger(H2ConsoleProcess.class);

    /** The settings of this process, read when it is built. */
    private final Settings consoleSettings;
    private Server webServer;

    /**
     * Constructs a new H2ConsoleProcess.
     *
     * @param processName The name of this process instance from the configuration.
     * @param dependencies Dependencies injected by the Node (currently none required).
     * @param settings The configuration for this process, as {@link Settings} reads it.
     * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, unknown or of the wrong type;
     *                                       the message names the setting
     */
    public H2ConsoleProcess(final String processName, final Map<String, Object> dependencies, final Config settings) {
        super(processName, dependencies);
        this.consoleSettings = new Settings(ConfigReader.ofEntry(settings, Settings.KEYS));
    }

    /**
     * {@inheritDoc}
     * <p>
     * Starts the H2 web console on its port.
     *
     * @throws ProcessStartException if the port cannot be opened; the message names the port and the
     *                               reason
     * @throws RuntimeException if the console cannot be started for any other cause
     */
    @Override
    public void start() {
        if (webServer != null) {
            LOGGER.warn("H2 web console is already running.");
            return;
        }

        final int port = consoleSettings.port;

        // Build H2 server arguments
        final List<String> args = new ArrayList<>();
        args.add("-web");
        args.add("-webPort");
        args.add(String.valueOf(port));

        // Allow remote connections (security consideration!)
        final boolean allowOthers = consoleSettings.allowOthers;
        if (allowOthers) {
            args.add("-webAllowOthers");
            LOGGER.warn("H2 console allows remote connections - this is a security risk!");
        }
        H2ServerNetwork.apply("H2 web console", consoleSettings.reachableFromNetwork, allowOthers);

        // Enable SSL if configured
        final boolean useSsl = consoleSettings.useSsl;
        if (useSsl) {
            args.add("-webSSL");
        }

        // Enable trace output
        if (consoleSettings.trace) {
            args.add("-trace");
        }

        try {
            webServer = Server.createWebServer(args.toArray(new String[0]));
            webServer.start();

            final String consoleAddress = addressOf(webServer.getPort(), useSsl, allowOthers);

            final String username = consoleSettings.username;
            final String password = consoleSettings.password;
            // The console connects to the database the node has open, so the settings the URL
            // carries after the path are not needed to log in
            final String jdbcUrl = consoleSettings.jdbcUrl;
            final int settings = jdbcUrl.indexOf(';');
            LOGGER.info("H2 web console: {} - JDBC URL: {}, user: {}, password: {}",
                consoleAddress,
                settings < 0 ? jdbcUrl : jdbcUrl.substring(0, settings),
                username,
                password.isEmpty() ? "(empty)" : "***");

        } catch (final SQLException e) {
            final BindException portFailure = H2ServerNetwork.portFailureOf(e);
            if (portFailure != null) {
                throw new ProcessStartException("cannot open port " + port + ": "
                    + portFailure.getMessage(), e);
            }
            // Known ground: the address or the database the console is configured for; the causes
            // say which
            LOGGER.error("Failed to start H2 web console: {}", CauseChain.messages(e));
            throw new RuntimeException("Failed to start H2 web console", e);
        }
    }
    
    // The address that reaches the console from this computer, followed by whether other
    // computers may connect
    private static String addressOf(final int port, final boolean useSsl, final boolean allowOthers) {
        return (useSsl ? "https" : "http") + "://localhost:" + port
            + (allowOthers ? " (remote allowed)" : " (localhost only)");
    }

    @Override
    public void stop() {
        if (webServer != null) {
            webServer.stop();
            webServer = null;
            LOGGER.debug("H2 web console stopped.");
        }
    }
}

