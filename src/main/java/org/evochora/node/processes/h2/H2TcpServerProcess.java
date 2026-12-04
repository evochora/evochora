package org.evochora.node.processes.h2;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.evochora.node.processes.AbstractProcess;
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
 *   <li>By default the server listens on this computer only ({@code database.reachableFromNetwork = false})</li>
 *   <li>Set {@code database.reachableFromNetwork = true} to enable remote access (security risk!);
 *       {@code tcpAllowOthers} follows it and can close this server alone</li>
 *   <li>Consider disabling this process in production environments</li>
 * </ul>
 * <p>
 * <strong>Configuration example:</strong>
 * <pre>
 * h2-tcp-server {
 *   className = "org.evochora.node.processes.h2.H2TcpServerProcess"
 *   options {
 *     enabled = false              # Default: false (opt-in)
 *     tcpPort = 9092               # TCP port (default: 9092)
 *     tcpAllowOthers = false       # Allow remote connections (default: false)
 *     database = ${pipeline.resources.index-database.options}   # Required: its jdbcUrl
 *   }
 * }
 * </pre>
 * <p>
 * <strong>Connecting from external clients:</strong>
 * <ul>
 *   <li>JDBC URL: the TCP form of {@code database.jdbcUrl}, which the process writes into the log
 *       at startup, such as {@code jdbc:h2:tcp://localhost:9092//path/to/indexdb}</li>
 *   <li>Username: {@code sa}</li>
 *   <li>Password: (empty)</li>
 * </ul>
 * <p>
 * <strong>Port conflicts:</strong> If the configured port is already in use, a WARN log
 * is emitted and the server start is skipped (no exception thrown).
 */
public class H2TcpServerProcess extends AbstractProcess {
    private static final Logger log = LoggerFactory.getLogger(H2TcpServerProcess.class);

    private static final String H2_PREFIX = "jdbc:h2:";

    private final String databasePath;
    private Server tcpServer;

    /**
     * Constructs a new H2TcpServerProcess.
     *
     * @param processName The name of this process instance from the configuration.
     * @param dependencies Dependencies injected by the Node (currently none required).
     * @param options The configuration for this process, including TCP port and security settings,
     *                and {@code database.jdbcUrl}, the file URL of the database the server serves.
     * @throws IllegalArgumentException if the process is enabled and {@code database.jdbcUrl} is
     *                                  missing or not the URL of an H2 database file.
     */
    public H2TcpServerProcess(final String processName, final Map<String, Object> dependencies, final Config options) {
        super(processName, dependencies, options);
        final boolean enabled = !options.hasPath("enabled") || options.getBoolean("enabled");
        this.databasePath = enabled ? databasePath(options) : null;
    }

    /**
     * The path of the database file in {@code database.jdbcUrl}: what follows {@code jdbc:h2:},
     * up to the first parameter.
     */
    private static String databasePath(final Config options) {
        if (!options.hasPath("database.jdbcUrl")) {
            throw new IllegalArgumentException("The H2 TCP server needs database.jdbcUrl; "
                + "reference.conf sets it to the index database");
        }
        final String jdbcUrl = options.getString("database.jdbcUrl");
        if (!jdbcUrl.startsWith(H2_PREFIX)) {
            throw new IllegalArgumentException("database.jdbcUrl of the H2 TCP server is no H2 URL: " + jdbcUrl);
        }
        final String path = jdbcUrl.substring(H2_PREFIX.length());
        final int parameters = path.indexOf(';');
        return parameters >= 0 ? path.substring(0, parameters) : path;
    }

    @Override
    public void start() {
        // Check if TCP server is explicitly disabled (default: false = disabled)
        if (options.hasPath("enabled") && !options.getBoolean("enabled")) {
            log.debug("H2 TCP server is disabled in configuration. Skipping startup.");
            return;
        }

        if (tcpServer != null) {
            log.warn("H2 TCP server is already running.");
            return;
        }

        final int tcpPort = options.hasPath("tcpPort") 
            ? options.getInt("tcpPort") 
            : 9092;
        
        final boolean tcpAllowOthers = options.hasPath("tcpAllowOthers") 
            && options.getBoolean("tcpAllowOthers");

        // Build H2 TCP server arguments
        final List<String> args = new ArrayList<>();
        args.add("-tcpPort");
        args.add(String.valueOf(tcpPort));
        
        if (tcpAllowOthers) {
            args.add("-tcpAllowOthers");
        }
        final boolean reachableFromNetwork = options.hasPath("database.reachableFromNetwork")
            && options.getBoolean("database.reachableFromNetwork");
        H2ServerNetwork.apply("H2 TCP server", reachableFromNetwork, tcpAllowOthers);

        try {
            tcpServer = Server.createTcpServer(args.toArray(new String[0]));
            tcpServer.start();

            String jdbcUrl = H2_PREFIX + "tcp://localhost:" + tcpPort + "/" + databasePath;
            String accessInfo = tcpAllowOthers ? "remote allowed" : "localhost only";
            
            log.info("H2 TCP server: {} ({})", jdbcUrl, accessInfo);

        } catch (final SQLException e) {
            // Check if error is port-related (graceful handling)
            if (isPortConflictError(e)) {
                log.warn("Port {} already in use - H2 TCP Server not started", tcpPort);
                return; // Silent skip
            }
            
            // Other errors are fatal
            log.error("Failed to start H2 TCP Server: {}", e.getMessage());
            throw new RuntimeException("Failed to start H2 TCP Server", e);
        }
    }

    /**
     * Checks if the SQLException is related to port conflicts.
     *
     * @param e The SQLException to check.
     * @return true if the error is port-related, false otherwise.
     */
    private boolean isPortConflictError(final SQLException e) {
        String message = e.getMessage();
        if (message == null) {
            return false;
        }
        
        // H2 error messages for port conflicts
        message = message.toLowerCase(Locale.ROOT);
        return message.contains("port") 
            || message.contains("bind") 
            || message.contains("address already in use");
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

