package org.evochora.node.processes;

import com.typesafe.config.Config;
import org.evochora.node.spi.IProcess;
import org.evochora.node.spi.ProcessDefinition;
import org.evochora.node.spi.ProcessStartException;
import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;

import java.util.Collections;
import java.util.Map;

/**
 * An abstract base class for {@link IProcess} implementations. It provides a consistent
 * constructor for dependency injection, ensuring that every process receives its
 * dependencies and specific configuration block.
 *
 * <p>Dependencies are explicitly declared in the configuration and injected via the constructor.
 * Subclasses can use {@link #getDependency(String, Class)} for type-safe access to required
 * dependencies, or {@link #getOptionalDependency(String, Class)} for optional ones.</p>
 *
 * <p>A process with a settings class reads its settings in its constructor. The fault its
 * {@link ConfigReader} reports, an {@link InvalidConfigurationException}, goes through: whoever builds
 * the process, {@link ProcessDefinition}, turns it into the {@link ProcessStartException} that ends the
 * start of the node. The base knows no setting of any process.</p>
 */
public abstract class AbstractProcess implements IProcess {

    /**
     * Name of this process instance, taken from the key under {@code node.processes} that declared
     * it. It distinguishes several instances of the same process class and names the process in the
     * messages of failed dependency lookups.
     */
    protected final String processName;
    /**
     * Services injected into this process, keyed by the local name under which the configuration
     * declared them. Never {@code null}: a process without declared dependencies receives an empty
     * map. Subclasses read it through {@link #getDependency(String, Class)} and
     * {@link #getOptionalDependency(String, Class)}, which add the type check.
     */
    protected final Map<String, Object> dependencies;
    /**
     * The {@code settings} block of this process instance's configuration entry, holding the
     * settings that belong to this instance alone. Every entry of a process has this block; it may
     * be empty.
     */
    protected final Config settings;

    /**
     * Constructs a new AbstractProcess.
     *
     * @param processName The name of this process instance from the configuration.
     * @param dependencies A map of dependency names to their instances, as declared in the configuration.
     * @param settings The HOCON configuration specific to this process instance.
     */
    public AbstractProcess(final String processName, final Map<String, Object> dependencies, final Config settings) {
        this.processName = processName;
        this.dependencies = dependencies != null ? dependencies : Collections.emptyMap();
        this.settings = settings;
    }

    /**
     * Gets the name of this process instance.
     *
     * @return The process name.
     */
    public String getProcessName() {
        return processName;
    }

    /**
     * Retrieves a required dependency with type safety.
     *
     * @param name The dependency name as declared in the configuration
     * @param expectedType The expected type of the dependency
     * @param <T> The type parameter
     * @return The dependency instance, cast to the expected type
     * @throws IllegalArgumentException if the dependency is not found or has the wrong type
     */
    protected <T> T getDependency(final String name, final Class<T> expectedType) {
        final Object dep = dependencies.get(name);

        if (dep == null) {
            throw new IllegalArgumentException(
                "Required dependency '" + name + "' not found for process '" + processName + "'"
            );
        }

        if (!expectedType.isAssignableFrom(dep.getClass())) {
            throw new IllegalArgumentException(
                "Dependency '" + name + "' for process '" + processName + "' is " +
                dep.getClass().getName() + " but expected " + expectedType.getName()
            );
        }

        return expectedType.cast(dep);
    }

    /**
     * Retrieves an optional dependency with type safety.
     *
     * @param name The dependency name as declared in the configuration
     * @param expectedType The expected type of the dependency
     * @param <T> The type parameter
     * @return The dependency instance, or null if not present
     * @throws IllegalArgumentException if the dependency has the wrong type
     */
    protected <T> T getOptionalDependency(final String name, final Class<T> expectedType) {
        final Object dep = dependencies.get(name);

        if (dep == null) {
            return null;
        }

        if (!expectedType.isAssignableFrom(dep.getClass())) {
            throw new IllegalArgumentException(
                "Dependency '" + name + "' for process '" + processName + "' is " +
                dep.getClass().getName() + " but expected " + expectedType.getName()
            );
        }

        return expectedType.cast(dep);
    }
}
