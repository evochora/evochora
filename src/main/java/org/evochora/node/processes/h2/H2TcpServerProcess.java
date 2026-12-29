package org.evochora.node.processes.h2;

import java.net.BindException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.evochora.node.processes.AbstractProcess;
import org.evochora.node.spi.ProcessStartException;
import org.evochora.util.ConfigReader;
import org.h2.tools.Server;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.typesafe.config.Config;

/**
 * A manageable process that runs the H2 TCP server to allow external database clients
 * (IntelliJ, DBeaver, etc.) to connect to the H2 database while the application is running.
 * <p>
 * This is an alternative to using {@code AUTO_SERVER=TRUE} in the JDBC URL, which is
 * incompatible with {@code DB_CLOSE_ON_EXIT=FALSE} required for graceful shutdown.
 * <p>
 * <strong>Security considerations:</strong>
 * <ul>
 *   <li>By default the server listens on this computer only ({@code database.reachable-from-network = false})</li>
 *   <li>Set {@code database.reachable-from-network = true} to enable remote access (security risk!);
 *       {@code tcp-allow-others} follows it and can close this server alone</li>
 *   <li>Consider leaving this process out of the startup sequence in production environments</li>
 * </ul>
 * <p>
 * <strong>Configuration example:</strong>
 * <pre>
 * h2-tcp-server {
 *   class-name = "org.evochora.node.processes.h2.H2TcpServerProcess"
 *   settings {
 *     tcp-port = 9092
 *     tcp-allow-others = false
 *     database {
 *       jdbc-url = ${shared.database.jdbc-url}
 *       reachable-from-network = ${shared.database.reachableFromNetwork}
 *     }
 *   }
 * }
 * </pre>
 * <p>
 * <strong>Connecting from external clients:</strong>
 * <ul>
 *   <li>JDBC URL: the TCP form of {@code database.jdbc-url}, which the process writes into the log
 *       at startup, such as {@code jdbc:h2:tcp://localhost:9092//path/to/indexdb}</li>
 *   <li>Username: {@code sa}</li>
 *   <li>Password: (empty)</li>
 * </ul>
 * <p>
 * <strong>Port conflicts:</strong> If the configured port cannot be opened, the process ends the
 * start of the node with a {@link ProcessStartException} that names the port and the reason.
 */
public class H2TcpServerProcess extends AbstractProcess {

    /**
     * The settings of an {@link H2TcpServerProcess}, read from its {@code settings} block. Every setting
     * is required; the shipped values stand in {@code reference.conf}.
     * <p>
     * The block {@code database} holds the values of the database the server gives access to, each a
     * single setting. Its JDBC URL must be the URL of an H2 database file, since the server builds the
     * URL a client connects with from the path of that file.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    private static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
        private static final String TCP_PORT = KEYS.add("tcp-port");
        private static final String TCP_ALLOW_OTHERS = KEYS.add("tcp-allow-others");
        private static final String DATABASE = KEYS.add("database");

        private static final ConfigReader.Keys DATABASE_KEYS = new ConfigReader.Keys();
        private static final String JDBC_URL = DATABASE_KEYS.add("jdbc-url");
        private static final String REACHABLE_FROM_NETWORK = DATABASE_KEYS.add("reachable-from-network");

        /** The port the server listens on. */
        private final int tcpPort;

        /** Whether the server lets other computers connect. */
        private final boolean tcpAllowOthers;

        /**
         * The path of the database file: what follows {@code jdbc:h2:} in the JDBC URL, up to the first
         * parameter.
         */
        private final String databasePath;

        /** Whether the database may be reached from other computers. */
        private final boolean reachableFromNetwork;

        /**
         * Reads the settings of the server.
         *
         * @param reader the reader of the {@code settings} block of the process
         * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, of the wrong type or, in a
         *                                       nested block, unknown, or {@code database.jdbc-url} is no
         *                                       H2 URL; the message names the setting
         */
        private Settings(final ConfigReader reader) {
            final ConfigReader database = reader.block(DATABASE, DATABASE_KEYS);
            final String jdbcUrl = database.requiredString(JDBC_URL);
            if (!jdbcUrl.startsWith(H2_PREFIX)) {
                throw database.invalid(JDBC_URL, "is no H2 URL: " + jdbcUrl);
            }
            final String path = jdbcUrl.substring(H2_PREFIX.length());
            final int parameters = path.indexOf(';');
            tcpPort = reader.requiredInt(TCP_PORT);
            tcpAllowOthers = reader.requiredBoolean(TCP_ALLOW_OTHERS);
            databasePath = parameters >= 0 ? path.substring(0, parameters) : path;
            reachableFromNetwork = database.requiredBoolean(REACHABLE_FROM_NETWORK);
        }
    }

    /** The beginning of the JDBC URL of an H2 database. */
    private static final String H2_PREFIX = "jdbc:h2:";

    private static final Logger log = LoggerFactory.getLogger(H2TcpServerProcess.class);

    /** The settings of this process, read when it is built. */
    private final Settings serverSettings;
    private Server tcpServer;

    /**
     * Constructs a new H2TcpServerProcess.
     *
     * @param processName The name of this process instance from the configuration.
     * @param dependencies Dependencies injected by the Node (currently none required).
     * @param settings The configuration for this process, as {@link Settings} reads it.
     * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, unknown or of the wrong type, or
     *                                       {@code database.jdbc-url} is not the URL of an H2
     *                                       database file; the message names the setting
     */
    public H2TcpServerProcess(final String processName, final Map<String, Object> dependencies, final Config settings) {
        super(processName, dependencies);
        this.serverSettings = new Settings(ConfigReader.ofEntry(settings, Settings.KEYS));
    }

    /**
     * {@inheritDoc}
     * <p>
     * Starts the H2 TCP server on its port.
     *
     * @throws ProcessStartException if the port cannot be opened; the message names the port and the
     *                               reason
     * @throws RuntimeException if the server cannot be started for any other cause
     */
    @Override
    public void start() {
        if (tcpServer != null) {
            log.warn("H2 TCP server is already running.");
            return;
        }

        final int tcpPort = serverSettings.tcpPort;
        final boolean tcpAllowOthers = serverSettings.tcpAllowOthers;

        // Build H2 TCP server arguments
        final List<String> args = new ArrayList<>();
        args.add("-tcpPort");
        args.add(String.valueOf(tcpPort));
        
        if (tcpAllowOthers) {
            args.add("-tcpAllowOthers");
        }
        H2ServerNetwork.apply("H2 TCP server", serverSettings.reachableFromNetwork, tcpAllowOthers);

        try {
            tcpServer = Server.createTcpServer(args.toArray(new String[0]));
            tcpServer.start();

            String jdbcUrl = H2_PREFIX + "tcp://localhost:" + tcpPort + "/" + serverSettings.databasePath;
            String accessInfo = tcpAllowOthers ? "remote allowed" : "localhost only";
            
            log.info("H2 TCP server: {} ({})", jdbcUrl, accessInfo);

        } catch (final SQLException e) {
            final BindException portFailure = H2ServerNetwork.portFailureOf(e);
            if (portFailure != null) {
                throw new ProcessStartException("cannot open port " + tcpPort + ": "
                    + portFailure.getMessage(), e);
            }
            
            // Other errors are fatal
            log.error("Failed to start H2 TCP Server: {}", e.getMessage());
            throw new RuntimeException("Failed to start H2 TCP Server", e);
        }
    }

    @Override
    public void stop() {
        if (tcpServer != null) {
            tcpServer.stop();
            tcpServer = null;
            log.debug("H2 TCP Server stopped.");
        }
    }
}

