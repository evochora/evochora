package org.evochora.node.processes.broker;

import java.util.Map;

import org.evochora.datapipeline.backends.artemis.EmbeddedBrokerRegistry;
import org.evochora.node.processes.AbstractProcess;
import org.evochora.node.spi.IServiceProvider;
import org.evochora.util.ConfigReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.typesafe.config.Config;

/**
 * Node process that manages the lifecycle of an embedded ActiveMQ Artemis broker.
 * <p>
 * The broker itself and its Artemis configuration live in
 * {@link EmbeddedBrokerRegistry}; this class only ties one of them to the node's process model.
 * Several instances can run in the same JVM, each configured with its own InVM server-ID.
 * <p>
 * <strong>Startup ordering:</strong> The {@code pipeline} process declares
 * {@code require} dependencies on broker processes so that topological sorting places
 * them before {@code pipeline}. The Node constructs and starts each process
 * in dependency order, guaranteeing all brokers are running before ServiceManager
 * creates resources.
 * <p>
 * <strong>Shutdown ordering:</strong> Node stops processes in reverse topological order
 * (LIFO). Since {@code pipeline} depends on the broker processes, the pipeline
 * (and all its services/resources) stops first, then the brokers shut down cleanly.
 * <p>
 * <strong>Dual-mode deployment:</strong> When connecting to an external broker
 * ({@code broker-url = "tcp://..."}), set {@code enabled = false} to skip embedded
 * broker startup.
 * <p>
 * <strong>Configuration:</strong> the process itself reads only {@code enabled}. Every other
 * option of its {@code options} block belongs to the broker: the process hands the block on
 * without {@code enabled} to {@link EmbeddedBrokerRegistry#ensureStarted(Config)}, which rejects a
 * key the broker does not know; {@code reference.conf} holds the blocks of the two brokers a node
 * starts.
 */
public class EmbeddedBrokerProcess extends AbstractProcess implements IServiceProvider {

    private static final Logger log = LoggerFactory.getLogger(EmbeddedBrokerProcess.class);

    private static final String ENABLED = "enabled";

    /** Whether this process starts a broker; false when the node uses a broker outside this JVM. */
    private final boolean enabled;

    /** The InVM server-ID of the broker this process started; null as long as it has started none. */
    private volatile Integer serverId;

    /**
     * Constructs a new EmbeddedBrokerProcess.
     *
     * @param processName  The name of this process instance from the configuration.
     * @param dependencies Dependencies injected by the Node (currently none required).
     * @param options      The configuration for the embedded broker.
     * @throws IllegalArgumentException if {@code enabled} is missing
     */
    public EmbeddedBrokerProcess(final String processName, final Map<String, Object> dependencies,
                                 final Config options) {
        super(processName, dependencies, options);
        this.enabled = new ConfigReader("Embedded broker process '" + processName + "'", options)
            .requiredBoolean(ENABLED);
    }

    /**
     * {@inheritDoc}
     * <p>
     * Exposes this process instance so that dependent processes (e.g. {@code pipeline})
     * can declare a startup-order dependency via {@code require}. The pipeline process
     * does not use the injected object — the dependency exists solely to guarantee the
     * broker is running before resources connect.
     *
     * @return this process instance (non-null to satisfy the require contract)
     */
    @Override
    public Object getExposedService() {
        return this;
    }

    @Override
    public void start() {
        if (!enabled) {
            log.debug("Embedded broker process '{}' is disabled in configuration. Skipping startup.", processName);
            return;
        }

        serverId = EmbeddedBrokerRegistry.ensureStarted(options.withoutPath(ENABLED));
    }

    @Override
    public void stop() {
        Integer startedServerId = serverId;
        if (startedServerId == null || !EmbeddedBrokerRegistry.isBrokerStarted(startedServerId)) {
            return;
        }

        try {
            EmbeddedBrokerRegistry.stopBroker(startedServerId);
        } catch (Exception e) {
            log.error("Failed to stop embedded broker (server-id={})", startedServerId);
            throw new RuntimeException("Failed to stop embedded broker (server-id=" + startedServerId + ")", e);
        }
    }
}
