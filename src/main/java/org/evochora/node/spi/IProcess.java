package org.evochora.node.spi;

/**
 * Defines the contract for a long-running, manageable background process within the Node.
 * Each process must be self-contained and expose methods to control its lifecycle.
 * <p>
 * The node builds a process from its entry in the configuration through the constructor
 * {@code (String, Map, Config)}. A process that cannot be built or started for a known cause throws
 * a {@link ProcessStartException} from that constructor or from {@link #start()}, with a message
 * that says what is wrong and does not name the process: the node puts {@code Process '<name>': }
 * before it. An {@link org.evochora.util.InvalidConfigurationException} of the constructor, with which
 * {@link org.evochora.util.ConfigReader} reports a fault of the settings, is a known cause as well.
 */
public interface IProcess {

    /**
     * Starts the process. This method should be non-blocking if the process runs continuously.
     * For example, it might start a new thread or submit a task to an executor service.
     */
    void start();

    /**
     * Stops the process gracefully. This method should ensure that all resources are released
     * and the process terminates cleanly.
     */
    void stop();
}