package org.evochora.node;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;

import org.evochora.node.spi.IProcess;
import org.evochora.node.spi.IServiceProvider;
import org.evochora.node.spi.ProcessStartException;
import org.evochora.util.ConfigReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigObject;
import com.typesafe.config.ConfigValueType;

import ch.qos.logback.classic.LoggerContext;

/**
 * The main entry point for the Evochora application node. This class initializes the system,
 * loads and starts all configured background processes, and manages their lifecycle.
 *
 * <p>Processes can declare dependencies on other processes via the configuration. The Node
 * resolves these dependencies using topological sorting and injects them via constructors.</p>
 *
 * <p>A start gives a complete node or none: a process that cannot be read, built or started ends
 * the start, and the processes started before it are stopped again. A process ends it for a known
 * cause with a {@link ProcessStartException}, which the node reports as one line without a stack
 * trace; every other failure is reported with its stack trace.</p>
 */
public final class Node {
    private static final Logger LOGGER = LoggerFactory.getLogger(Node.class);
    private static final String PROCESSES_CONFIG_PATH = "processes";

    private final Map<String, IProcess> managedProcesses = new LinkedHashMap<>();
    private Thread shutdownHook;

    /**
     * Constructs the Node, initializing all processes with dependency injection.
     * <p>
     * The node reads the processes it runs from the setting {@code processes} of its block; a block
     * without that setting ends the construction, since a node that starts nothing would hide the
     * missing setting.
     * <p>
     * The processes are built and started in the order of their dependencies, and the first that
     * cannot be read, built or started ends the construction: the processes started before it are
     * stopped in reverse order, as {@link #stop()} stops them. A process that ends the start for a
     * known cause, with a {@link ProcessStartException} from its constructor or its
     * {@code start()}, is reported as the one line {@code The node cannot start: <message>} at
     * ERROR without a stack trace. Any other failure is logged with its stack trace.
     *
     * @param nodeBlock the resolved block {@code node} of the configuration
     * @throws IllegalArgumentException if the block has no setting {@code processes}; the message
     *                                  names the setting
     * @throws NodeStartException if a process ended the start for a known cause, which is logged
     * @throws IllegalStateException if the processes cannot be initialized for any other cause
     */
    public Node(final Config nodeBlock) {
        final ConfigObject processesConfig =
            new ConfigReader("Node", nodeBlock).freeBlock(PROCESSES_CONFIG_PATH).root();
        try {
            initializeProcesses(processesConfig);
        } catch (final Exception | Error e) {
            // A start gives a complete node or none: what was started is stopped again
            stopProcesses();
            final ProcessStartException knownCause = knownCauseOf(e);
            if (knownCause != null) {
                LOGGER.error("The node cannot start: {}", knownCause.getMessage());
                throw new NodeStartException(knownCause);
            }
            if (e instanceof Error error) {
                throw error;
            }
            LOGGER.error("Failed to initialize the node.", e);
            throw new IllegalStateException("Node initialization failed", e);
        }
    }

    /**
     * Returns the end of the start a process reported for a known cause: a
     * {@link ProcessStartException} thrown by its {@code start()}, or by its constructor, which the
     * reflection that calls the constructor wraps.
     *
     * @param failure what ended the initialization of the processes
     * @return the process's report of a known cause, or {@code null} if the failure is none
     */
    private static ProcessStartException knownCauseOf(final Throwable failure) {
        if (failure instanceof ProcessStartException known) {
            return known;
        }
        if (failure instanceof InvocationTargetException wrapped && wrapped.getCause() instanceof ProcessStartException known) {
            return known;
        }
        return null;
    }

    /**
     * Registers the shutdown hook for graceful termination.
     * <p>
     * All processes are already started during {@link #Node(Config) construction}
     * in dependency order. This method only registers the JVM shutdown hook.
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

    private void initializeProcesses(final ConfigObject processesConfig) throws Exception {
        LOGGER.debug("Initializing processes...");
        LOGGER.debug("Found {} configured process(es): {}", processesConfig.keySet().size(), processesConfig.keySet());

        // Step 1: Parse all process definitions
        final Map<String, ProcessDefinition> processDefs = new LinkedHashMap<>();
        for (final String processName : processesConfig.keySet()) {
            // A process set to null is not there: that is how a configuration takes a process
            // out that the defaults declare.
            if (processesConfig.get(processName).valueType() == ConfigValueType.NULL) {
                LOGGER.debug("Process '{}' is set to null and is not loaded.", processName);
                continue;
            }
            try {
                final Config processConfig = processesConfig.toConfig().getConfig(processName);
                final String className = processConfig.getString("className");
                final Config options = processConfig.hasPath("options")
                    ? processConfig.getConfig("options")
                    : com.typesafe.config.ConfigFactory.empty();

                final Map<String, String> requires = new HashMap<>();
                if (processConfig.hasPath("require")) {
                    final ConfigObject requireConfig = processConfig.getObject("require");
                    for (final String localName : requireConfig.keySet()) {
                        // A dependency set to null is not required, like a process set to null
                        // is not there.
                        if (requireConfig.get(localName).valueType() == ConfigValueType.NULL) {
                            continue;
                        }
                        requires.put(localName, requireConfig.toConfig().getString(localName));
                    }
                }

                processDefs.put(processName, new ProcessDefinition(processName, className, options, requires));
                LOGGER.debug("Parsed process definition: '{}' (class: {}, dependencies: {})",
                    processName, className, requires.isEmpty() ? "none" : requires.values());
            } catch (final RuntimeException e) {
                throw new IllegalStateException("Failed to parse process '" + processName + "'", e);
            }
        }

        // Step 2: Perform topological sort to determine instantiation order
        final List<String> orderedProcessNames;
        try {
            orderedProcessNames = topologicalSort(processDefs);
            LOGGER.debug("Process instantiation order: {}", orderedProcessNames);
        } catch (final IllegalStateException e) {
            LOGGER.error("Failed to resolve process dependencies: {}", e.getMessage());
            throw e;
        }

        // Step 3: Instantiate and start processes in dependency order.
        // Each process is started immediately after construction so that its
        // services are available when the next process is instantiated.
        // Example: EmbeddedBrokerProcess must be running before ServiceManagerProcess
        // constructs ArtemisQueueResource (which connects to vm://0).
        final Map<String, Object> exposedServices = new HashMap<>();

        for (final String processName : orderedProcessNames) {
            final ProcessDefinition def = processDefs.get(processName);
            if (def == null) {
                continue; // Shouldn't happen, but be defensive
            }

            try {
                // Resolve dependencies for this process
                final Map<String, Object> injectedDeps = new HashMap<>();
                for (final Map.Entry<String, String> reqEntry : def.requires.entrySet()) {
                    final String localName = reqEntry.getKey();
                    final String sourceProcess = reqEntry.getValue();
                    final Object service = exposedServices.get(sourceProcess);

                    if (service == null) {
                        throw new IllegalStateException(
                            "Process '" + processName + "' requires service from '" + sourceProcess +
                            "' but it is not available. Check configuration order.");
                    }

                    injectedDeps.put(localName, service);
                    LOGGER.debug("Injecting dependency '{}' from process '{}' into '{}'",
                        localName, sourceProcess, processName);
                }

                // Instantiate the process
                LOGGER.debug("Instantiating process '{}' with class '{}'", processName, def.className);
                final Class<?> processClass = Class.forName(def.className);

                if (!IProcess.class.isAssignableFrom(processClass)) {
                    throw new IllegalArgumentException("Class " + def.className + " does not implement IProcess.");
                }

                final Constructor<?> constructor = processClass.getConstructor(
                    String.class, Map.class, Config.class);
                final IProcess processInstance = (IProcess) constructor.newInstance(
                    processName, injectedDeps, def.options);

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

            } catch (final Exception e) {
                // A known cause is passed on as the process reported it; any other failure is named
                // with the process it belongs to, for the stack trace that reports it
                if (knownCauseOf(e) != null) {
                    throw e;
                }
                throw new IllegalStateException("Failed to initialize process '" + processName + "'", e);
            }
        }

        LOGGER.debug("Initialized {} process(es) successfully.", managedProcesses.size());
    }

    /**
     * Performs topological sort on process definitions to determine dependency order.
     * Uses Kahn's algorithm to detect cycles and resolve dependencies.
     *
     * @param processDefs The process definitions with their dependencies
     * @return List of process names in dependency order (dependencies first)
     * @throws IllegalStateException if a circular dependency is detected
     */
    private List<String> topologicalSort(final Map<String, ProcessDefinition> processDefs) {
        // Build adjacency list and in-degree map
        final Map<String, Set<String>> dependents = new HashMap<>(); // Who depends on this process
        final Map<String, Integer> inDegree = new HashMap<>();

        // Initialize
        for (final String processName : processDefs.keySet()) {
            dependents.putIfAbsent(processName, new HashSet<>());
            inDegree.putIfAbsent(processName, 0);
        }

        // Build graph
        for (final ProcessDefinition def : processDefs.values()) {
            for (final String requiredProcess : def.requires.values()) {
                if (!processDefs.containsKey(requiredProcess)) {
                    throw new IllegalStateException(
                        "Process '" + def.name + "' depends on '" + requiredProcess +
                        "' which is not defined in the configuration.");
                }
                dependents.get(requiredProcess).add(def.name);
                inDegree.put(def.name, inDegree.get(def.name) + 1);
            }
        }

        // Kahn's algorithm
        final Queue<String> queue = new LinkedList<>();
        final List<String> result = new ArrayList<>();

        // Start with processes that have no dependencies
        for (final Map.Entry<String, Integer> entry : inDegree.entrySet()) {
            if (entry.getValue() == 0) {
                queue.add(entry.getKey());
            }
        }

        while (!queue.isEmpty()) {
            final String current = queue.poll();
            result.add(current);

            // Reduce in-degree for all dependents
            for (final String dependent : dependents.get(current)) {
                final int newDegree = inDegree.get(dependent) - 1;
                inDegree.put(dependent, newDegree);
                if (newDegree == 0) {
                    queue.add(dependent);
                }
            }
        }

        // Check for cycles
        if (result.size() != processDefs.size()) {
            final List<String> remaining = new ArrayList<>(processDefs.keySet());
            remaining.removeAll(result);
            throw new IllegalStateException(
                "Circular dependency detected among processes: " + remaining +
                ". Check the 'require' configuration.");
        }

        return result;
    }

    /**
     * Internal representation of a process definition from configuration.
     */
    private static class ProcessDefinition {
        final String name;
        final String className;
        final Config options;
        final Map<String, String> requires; // local name -> source process name

        ProcessDefinition(final String name, final String className, final Config options,
                         final Map<String, String> requires) {
            this.name = name;
            this.className = className;
            this.options = options;
            this.requires = requires;
        }
    }
}