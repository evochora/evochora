package org.evochora.node;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.evochora.node.spi.IProcess;
import org.evochora.node.spi.IServiceProvider;
import org.evochora.node.spi.ProcessDefinition;
import org.evochora.node.spi.ProcessStartException;
import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.typesafe.config.Config;

import ch.qos.logback.classic.LoggerContext;

/**
 * The main entry point for the Evochora application node. This class initializes the system,
 * builds and starts the background processes its configuration names, and manages their lifecycle.
 *
 * <p>The setting {@code startup-sequence} of the node's block names the processes the node starts
 * and the order it starts them in; a process that is defined under {@code processes} and not named
 * there is not built. A process can be handed the service of another process through its
 * {@code require}; that process must stand before it in the sequence, and the node injects its
 * service through the constructor.</p>
 *
 * <p>A start gives a complete node or none: a fault of the node's block, or a process that cannot
 * be built or started, ends the start, and the processes started before it are stopped again. A
 * fault of the block, and a process that ends the start for a known cause with a
 * {@link ProcessStartException}, are reported as one line without a stack trace; every other
 * failure is reported with its stack trace.</p>
 */
public final class Node {

    /**
     * The settings of the node, read from the block {@code node}. Every setting is required; the
     * shipped values stand in {@code reference.conf}.
     * <p>
     * The keys of the block {@code processes} are the names the user gives the processes, and every
     * entry under it is read here, those {@code startup-sequence} does not name included, so that a
     * fault in one is found before any process is built.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    private static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
        private static final String STARTUP_SEQUENCE = KEYS.add("startup-sequence");
        private static final String PROCESSES = KEYS.add("processes");

        /**
         * The definitions of the processes the node starts, in this order, each process once; may be
         * empty.
         */
        private final List<ProcessDefinition> startupSequence;

        /**
         * Reads the settings of the node.
         *
         * @param reader the reader of the block {@code node}
         * @throws InvalidConfigurationException if a setting is missing, unknown or of the wrong type,
         *                                       an entry of {@code processes} is no block, lacks a
         *                                       setting or holds an unknown one, or {@code
         *                                       startup-sequence} names a process twice, one that has
         *                                       no entry, or one without naming a process it requires
         *                                       before it; the message names the setting, and the
         *                                       process where there is one
         */
        private Settings(final ConfigReader reader) {
            final List<String> sequence = reader.requiredStringList(STARTUP_SEQUENCE);
            final Set<String> named = new HashSet<>();
            for (final String name : sequence) {
                if (!named.add(name)) {
                    throw reader.invalid(STARTUP_SEQUENCE, "names '" + name + "' twice");
                }
            }
            final Map<String, ProcessDefinition.Settings> processes = ProcessDefinition.Settings.readAll(reader, PROCESSES);
            final List<ProcessDefinition> definitions = new ArrayList<>();
            final Set<String> before = new HashSet<>();
            for (final String name : sequence) {
                if (!processes.containsKey(name)) {
                    throw reader.invalid(STARTUP_SEQUENCE, "names '" + name + "', which is no entry of '" + PROCESSES + "'");
                }
                final ProcessDefinition definition = new ProcessDefinition(name, processes.get(name));
                for (final String required : definition.requires().values()) {
                    if (!before.contains(required)) {
                        throw reader.invalid(STARTUP_SEQUENCE, "must name '" + required + "' before '" + name
                            + "', which requires it");
                    }
                }
                definitions.add(definition);
                before.add(name);
            }
            startupSequence = List.copyOf(definitions);
        }
    }

    private static final Logger LOGGER = LoggerFactory.getLogger(Node.class);

    private final Map<String, IProcess> managedProcesses = new LinkedHashMap<>();
    private Thread shutdownHook;

    /**
     * Constructs the Node, building and starting the processes of its startup sequence.
     * <p>
     * The node reads its block as {@link Settings} before it builds anything. A
     * fault of the block, such as a missing setting, a name of {@code startup-sequence} without an
     * entry or a process that requires one that does not stand before it, is reported as the one
     * line that says what is wrong, at ERROR without a stack trace, and nothing is built.
     * <p>
     * The processes are built and started in the order of {@code startup-sequence}, each started
     * before the next is built, and the first that cannot be built or started ends the
     * construction: the processes started before it are stopped in reverse order, as
     * {@link #stop()} stops them. A process that ends the start for a known cause, with a
     * {@link ProcessStartException} from its constructor or its {@code start()}, is reported as one
     * such line, which begins with {@code Process '<name>': } unless the message names an entry of
     * its own. Any other failure is logged with its stack trace.
     *
     * @param nodeBlock the resolved block {@code node} of the configuration
     * @throws NodeStartException if the block has a fault or a process ended the start for a known
     *                            cause, which is logged
     * @throws IllegalStateException if the processes cannot be initialized for any other cause
     */
    public Node(final Config nodeBlock) {
        final Settings settings = readSettings(nodeBlock);
        try {
            initializeProcesses(settings.startupSequence);
        } catch (final Exception | Error e) {
            // A start gives a complete node or none: what was started is stopped again
            stopProcesses();
            if (e instanceof ProcessStartException knownCause) {
                throw cannotStart(knownCause.getMessage(), knownCause);
            }
            if (e instanceof Error error) {
                throw error;
            }
            LOGGER.error("Failed to initialize the node.", e);
            throw new IllegalStateException("Node initialization failed", e);
        }
    }

    /**
     * Reads the settings of the node; a fault of its block ends the start as a known cause.
     *
     * @throws NodeStartException if a setting is missing, unknown, of the wrong type or breaks a
     *                            rule of the block, which is logged
     */
    private static Settings readSettings(final Config nodeBlock) {
        try {
            return new Settings(ConfigReader.named("Node", nodeBlock, Settings.KEYS));
        } catch (final InvalidConfigurationException e) {
            throw cannotStart(e.getMessage(), e);
        }
    }

    /**
     * Logs the one line that says why the node cannot start, and returns the exception that says
     * so to whoever started it.
     *
     * @param reason what keeps the node from starting, complete, as one line
     * @param cause the exception that reported it
     * @return the exception to throw
     */
    private static NodeStartException cannotStart(final String reason, final Throwable cause) {
        LOGGER.error("{}", reason);
        return new NodeStartException(reason, cause);
    }

    /**
     * Registers the shutdown hook for graceful termination.
     * <p>
     * All processes are already started during {@link #Node(Config) construction}
     * in the order of the startup sequence. This method only registers the JVM shutdown hook.
     */
    public void start() {
        if (managedProcesses.isEmpty()) {
            LOGGER.warn("No processes configured to start. The node will be idle.");
        }

        shutdownHook = new Thread(this::stop, "shutdown");
        Runtime.getRuntime().addShutdownHook(shutdownHook);
        LOGGER.info("Node started. Press Ctrl+C to stop.");
    }

    /**
     * Stops all managed processes gracefully. This method is typically called via the shutdown hook.
     */
    public void stop() {
        LOGGER.info("Shutting down...");

        // Check if we're in actual JVM shutdown (called from shutdown hook thread)
        final boolean isJvmShutdown = shutdownHook != null && Thread.currentThread() == shutdownHook;

        // Remove shutdown hook to prevent double execution
        if (shutdownHook != null && !isJvmShutdown) {
            try {
                Runtime.getRuntime().removeShutdownHook(shutdownHook);
            } catch (final IllegalStateException e) {
                // Shutdown hook is already running or JVM is shutting down
                LOGGER.debug("Could not remove shutdown hook: {}", e.getMessage());
            }
        }

        LOGGER.debug("\u001B[34m========== Management Interface Shutdown ==========\u001B[0m");
        stopProcesses();
        LOGGER.info("Node stopped.");
        
        // Ensure all logs are flushed before JVM exits (only during actual JVM shutdown)
        if (isJvmShutdown) {
            flushAndStopLogger();
        }
    }
    
    /**
     * Stops the managed processes in reverse order (LIFO - last started, first stopped). A process
     * that fails to stop is logged and the others are stopped all the same.
     */
    private void stopProcesses() {
        final List<String> processNames = new ArrayList<>(managedProcesses.keySet());
        Collections.reverse(processNames);

        for (final String name : processNames) {
            try {
                LOGGER.debug("Stopping process '{}'...", name);
                managedProcesses.get(name).stop();
                LOGGER.debug("Process '{}' stopped successfully.", name);
            } catch (final Exception e) {
                LOGGER.error("Error while stopping process '{}': {}", name, e.getMessage());
            }
        }
    }

    /**
     * Flushes all pending log messages and stops the logging framework.
     * <p>
     * <strong>Important:</strong> This method stops the global LoggerContext, which affects
     * all loggers in the JVM. It is only called during actual JVM shutdown (from the shutdown
     * hook thread), never during normal {@link #stop()} calls in tests or programmatic shutdown.
     * <p>
     * This must be called at the very end of the shutdown sequence to ensure
     * all log messages are written before the JVM exits. Without this, logs
     * written during shutdown may be lost.
     * <p>
     * Uses Logback's {@link LoggerContext#stop()} which:
     * <ul>
     *   <li>Flushes all appenders</li>
     *   <li>Waits for async appenders to complete</li>
     *   <li>Closes all resources</li>
     * </ul>
     * A failure to stop is not caught: in the shutdown hook the JVM reports it with its stack trace.
     */
    private void flushAndStopLogger() {
        if (LoggerFactory.getILoggerFactory() instanceof LoggerContext context) {
            context.stop();
        }
    }

    /**
     * Builds and starts the processes of the startup sequence in its order, each started before
     * the next is built, so that the service a process exposes is there for the processes after it
     * that require it.
     *
     * @param startupSequence the processes to start, in this order
     * @throws Exception the first failure of a process, named with the process it belongs to: a
     *                   {@link ProcessStartException} for a known cause, whose message names its
     *                   entry, and any other exception for any other cause
     */
    private void initializeProcesses(final List<ProcessDefinition> startupSequence) throws Exception {
        LOGGER.debug("Initializing processes...");
        LOGGER.debug("Startup sequence: {}", startupSequence.stream().map(ProcessDefinition::name).toList());

        final Map<String, Object> exposedServices = new HashMap<>();

        for (final ProcessDefinition def : startupSequence) {
            final String processName = def.name();
            try {
                // Resolve dependencies for this process
                final Map<String, Object> injectedDeps = new HashMap<>();
                for (final Map.Entry<String, String> reqEntry : def.requires().entrySet()) {
                    final String localName = reqEntry.getKey();
                    final String sourceProcess = reqEntry.getValue();
                    final Object service = exposedServices.get(sourceProcess);

                    if (service == null) {
                        throw new IllegalStateException(
                            ProcessDefinition.Settings.ownerOf(processName) + " requires service from '" + sourceProcess +
                            "' but that process exposes no service.");
                    }

                    injectedDeps.put(localName, service);
                    LOGGER.debug("Injecting dependency '{}' from process '{}' into '{}'",
                        localName, sourceProcess, processName);
                }

                // Instantiate the process
                final IProcess processInstance = def.build(injectedDeps);

                // Start the process immediately so its services are available
                // for subsequent processes that depend on it.
                LOGGER.debug("Starting process '{}'...", processName);
                processInstance.start();
                LOGGER.debug("Process '{}' started successfully.", processName);

                managedProcesses.put(processName, processInstance);

                // Collect exposed service if the process implements IServiceProvider
                if (processInstance instanceof IServiceProvider) {
                    final Object exposedService = ((IServiceProvider) processInstance).getExposedService();
                    if (exposedService != null) {
                        exposedServices.put(processName, exposedService);
                        LOGGER.debug("Process '{}' exposes service: {}", processName, exposedService.getClass().getSimpleName());
                    }
                }

                LOGGER.debug("Successfully initialized process '{}'.", processName);

            } catch (final ProcessStartException e) {
                throw e.namesEntry() ? e : ProcessStartException.ofNamedEntry(
                    ProcessDefinition.Settings.ownerOf(processName) + ": " + e.getMessage(), e);
            } catch (final Exception e) {
                throw new IllegalStateException("Failed to initialize process '" + processName + "'", e);
            }
        }

        LOGGER.debug("Initialized {} process(es) successfully.", managedProcesses.size());
    }
}