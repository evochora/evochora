package org.evochora.node.processes.pipeline;

import com.typesafe.config.Config;
import org.evochora.datapipeline.PipelineStartException;
import org.evochora.datapipeline.ServiceManager;
import org.evochora.node.processes.AbstractProcess;
import org.evochora.node.spi.IServiceProvider;
import org.evochora.node.spi.ProcessStartException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;

/**
 * A Node process that wraps {@link ServiceManager} and manages its lifecycle.
 * This process exposes the ServiceManager instance to other processes via dependency injection.
 *
 * <p>This wrapper ensures that ServiceManager is properly started and stopped as part of
 * the Node's process lifecycle, fixing the issue where services were not shut down gracefully.</p>
 *
 * <p>Configuration structure (placed under node.processes.pipeline): its settings are the block
 * {@code pipeline}, handed to the {@link ServiceManager} as they are.</p>
 * <pre>
 * pipeline {
 *   class-name = "org.evochora.node.processes.pipeline.ServiceManagerProcess"
 *   settings = ${pipeline}
 * }
 * </pre>
 */
public class ServiceManagerProcess extends AbstractProcess implements IServiceProvider {

    private static final Logger LOGGER = LoggerFactory.getLogger(ServiceManagerProcess.class);

    private final ServiceManager serviceManager;

    /**
     * Constructs a new ServiceManagerProcess, which builds the {@link ServiceManager} and with it
     * brings the pipeline up.
     * <p>
     * A pipeline that cannot start for a known cause ends the start of the node: the service
     * manager has taken down what it started, and its message, which names the block, the resource
     * or the service at fault, is reported as it stands.
     *
     * @param processName The name of this process instance from the configuration.
     * @param dependencies Dependencies injected by the Node (currently none required).
     * @param settings The block {@code pipeline}: {@code startup}, {@code resources} and
     *                 {@code services}.
     * @throws ProcessStartException if the pipeline cannot start for a known cause; the message says
     *                               what cannot be read, built or started
     */
    public ServiceManagerProcess(final String processName, final Map<String, Object> dependencies, final Config settings) {
        super(processName, dependencies, settings);

        try {
            this.serviceManager = new ServiceManager(settings);
        } catch (final PipelineStartException e) {
            throw ProcessStartException.ofNamedEntry(e.getMessage(), e);
        }
        LOGGER.debug("ServiceManagerProcess '{}' initialized.", processName);
    }

    @Override
    public void start() {
        LOGGER.debug("ServiceManagerProcess '{}' start() called. ServiceManager handles auto-start internally.", processName);
        // ServiceManager auto-starts services in its constructor if startup.auto-start is true
        // No explicit action needed here
    }

    @Override
    public void stop() {
        LOGGER.debug("Stopping ServiceManagerProcess '{}'...", processName);
        serviceManager.shutdown(); // Complete shutdown: stops services + closes resources
        LOGGER.debug("ServiceManagerProcess '{}' stopped.", processName);
    }

    @Override
    public Object getExposedService() {
        return serviceManager;
    }
}
