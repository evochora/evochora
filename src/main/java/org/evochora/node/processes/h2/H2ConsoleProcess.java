package org.evochora.node.processes.h2;

import java.net.BindException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.evochora.node.processes.AbstractProcess;
import org.evochora.node.spi.ProcessStartException;
import org.evochora.util.CauseChain;
import org.evochora.util.InvalidConfigurationException;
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
 *       jdbc-url = ${shared.database.jdbcUrl}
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
    private static final Logger LOGGER = LoggerFactory.getLogger(H2ConsoleProcess.class);

    /** The settings of this process, read when it is built. */
    private final H2ConsoleSettings consoleSettings;
    private Server webServer;

    /**
     * Constructs a new H2ConsoleProcess.
     *
     * @param processName The name of this process instance from the configuration.
     * @param dependencies Dependencies injected by the Node (currently none required).
     * @param settings The configuration for this process, as {@link H2ConsoleSettings} reads it.
     * @throws InvalidConfigurationException if a setting is missing, unknown or of the wrong type;
     *                                       the message names the setting
     */
    public H2ConsoleProcess(final String processName, final Map<String, Object> dependencies, final Config settings) {
        super(processName, dependencies, settings);
        this.consoleSettings = H2ConsoleSettings.fromConfig(settings);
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

        final int port = consoleSettings.port();

        // Build H2 server arguments
        final List<String> args = new ArrayList<>();
        args.add("-web");
        args.add("-webPort");
        args.add(String.valueOf(port));

        // Allow remote connections (security consideration!)
        final boolean allowOthers = consoleSettings.allowOthers();
        if (allowOthers) {
            args.add("-webAllowOthers");
            LOGGER.warn("H2 console allows remote connections - this is a security risk!");
        }
        H2ServerNetwork.apply("H2 web console", consoleSettings.reachableFromNetwork(), allowOthers);

        // Enable SSL if configured
        final boolean useSsl = consoleSettings.useSsl();
        if (useSsl) {
            args.add("-webSSL");
        }

        // Enable trace output
        if (consoleSettings.trace()) {
            args.add("-trace");
        }

        try {
            webServer = Server.createWebServer(args.toArray(new String[0]));
            webServer.start();

            final String consoleAddress = addressOf(webServer.getPort(), useSsl, allowOthers);

            final String username = consoleSettings.username();
            final String password = consoleSettings.password();
            // The console connects to the database the node has open, so the settings the URL
            // carries after the path are not needed to log in
            final String jdbcUrl = consoleSettings.jdbcUrl();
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

