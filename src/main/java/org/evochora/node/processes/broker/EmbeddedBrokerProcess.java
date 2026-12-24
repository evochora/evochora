package org.evochora.node.processes.broker;

import java.util.Map;

import org.evochora.datapipeline.backends.artemis.BrokerDataDirectoryInUseException;
import org.evochora.datapipeline.backends.artemis.EmbeddedBrokerDefinition;
import org.evochora.datapipeline.backends.artemis.EmbeddedBrokerRegistry;
import org.evochora.node.processes.AbstractProcess;
import org.evochora.node.spi.ProcessStartException;
import org.evochora.util.InvalidConfigurationException;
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
 * <strong>Startup ordering:</strong> the startup sequence of the node names the broker processes
 * before the {@code pipeline} process. The Node constructs and starts each process in the order
 * of the sequence, guaranteeing all brokers are running before ServiceManager creates resources.
 * <p>
 * <strong>Shutdown ordering:</strong> Node stops processes in the reverse order of the sequence
 * (LIFO), so the pipeline (and all its services/resources) stops first, then the brokers shut
 * down cleanly.
 * <p>
 * <strong>Dual-mode deployment:</strong> a node whose resources connect to an external broker
 * ({@code broker-url = "tcp://..."}) leaves the broker processes out of its startup sequence.
 * <p>
 * <strong>Configuration:</strong> the process itself reads no setting. Its {@code settings} block
 * belongs to the broker: the process has it read by
 * {@link EmbeddedBrokerRegistry#readSettings(Config)} when it is built, which rejects a key
 * the broker does not know, and starts the broker with what was read;
 * {@code reference.conf} holds the blocks of the two brokers a node starts. A fault of the
 * settings is an {@link InvalidConfigurationException} that names the setting, and ends the start of
 * the node.
 * <p>
 * A broker whose data directory is held by another broker, such as the broker of a second node on
 * the same data, ends the start of the node with a {@link ProcessStartException} once its wait for
 * the directory runs out.
 */
public class EmbeddedBrokerProcess extends AbstractProcess {

    private static final Logger log = LoggerFactory.getLogger(EmbeddedBrokerProcess.class);

    /** The broker this process starts, as its settings were read when the process was built. */
    private final EmbeddedBrokerDefinition broker;

    /** The InVM server-ID of the broker this process started; null as long as it has started none. */
    private volatile Integer serverId;

    /**
     * Constructs a new EmbeddedBrokerProcess.
     *
     * @param processName  The name of this process instance from the configuration.
     * @param dependencies Dependencies injected by the Node (currently none required).
     * @param settings     The configuration for the embedded broker.
     * @throws InvalidConfigurationException if a setting of the broker is missing, unknown or of the
     *                                       wrong type, or the settings do not fit together; the
     *                                       message names the setting
     */
    public EmbeddedBrokerProcess(final String processName, final Map<String, Object> dependencies,
                                 final Config settings) {
        super(processName, dependencies, settings);
        this.broker = EmbeddedBrokerRegistry.readSettings(settings);
    }

    /**
     * {@inheritDoc}
     * <p>
     * Starts the broker with the settings this process read when it was built.
     *
     * @throws ProcessStartException if the broker's data directory is held by another broker after
     *                               the broker has waited for it as long as its settings say; the
     *                               message names the directory
     * @throws RuntimeException if the broker cannot be started for any other cause
     */
    @Override
    public void start() {
        try {
            serverId = EmbeddedBrokerRegistry.ensureStarted(broker);
        } catch (final BrokerDataDirectoryInUseException e) {
            throw new ProcessStartException("its data directory "
                + e.dataDirectory() + " is in use by another node", e);
        }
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
