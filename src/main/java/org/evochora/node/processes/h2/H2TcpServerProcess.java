package org.evochora.node.processes.h2;

import java.net.BindException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.evochora.node.processes.AbstractProcess;
import org.evochora.node.spi.ProcessStartException;
import org.evochora.util.InvalidConfigurationException;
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
 *       jdbc-url = ${shared.database.jdbcUrl}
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
    private static final Logger log = LoggerFactory.getLogger(H2TcpServerProcess.class);

    /** The settings of this process, read when it is built. */
    private final H2TcpServerSettings serverSettings;
    private Server tcpServer;

    /**
     * Constructs a new H2TcpServerProcess.
     *
     * @param processName The name of this process instance from the configuration.
     * @param dependencies Dependencies injected by the Node (currently none required).
     * @param settings The configuration for this process, as {@link H2TcpServerSettings} reads it.
     * @throws InvalidConfigurationException if a setting is missing, unknown or of the wrong type, or
     *                                       {@code database.jdbc-url} is not the URL of an H2
     *                                       database file; the message names the setting
     */
    public H2TcpServerProcess(final String processName, final Map<String, Object> dependencies, final Config settings) {
        super(processName, dependencies, settings);
        this.serverSettings = H2TcpServerSettings.fromConfig(settings);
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

        final int tcpPort = serverSettings.tcpPort();
        final boolean tcpAllowOthers = serverSettings.tcpAllowOthers();

        // Build H2 TCP server arguments
        final List<String> args = new ArrayList<>();
        args.add("-tcpPort");
        args.add(String.valueOf(tcpPort));
        
        if (tcpAllowOthers) {
            args.add("-tcpAllowOthers");
        }
        H2ServerNetwork.apply("H2 TCP server", serverSettings.reachableFromNetwork(), tcpAllowOthers);

        try {
            tcpServer = Server.createTcpServer(args.toArray(new String[0]));
            tcpServer.start();

            String jdbcUrl = H2TcpServerSettings.H2_PREFIX + "tcp://localhost:" + tcpPort + "/" + serverSettings.databasePath();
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

