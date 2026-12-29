package org.evochora.datapipeline.backends.artemis;

import java.io.File;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import org.apache.activemq.artemis.api.core.TransportConfiguration;
import org.apache.activemq.artemis.core.config.Configuration;
import org.apache.activemq.artemis.core.config.impl.ConfigurationImpl;
import org.apache.activemq.artemis.core.config.impl.SecurityConfiguration;
import org.apache.activemq.artemis.core.remoting.impl.invm.InVMAcceptorFactory;
import org.apache.activemq.artemis.core.remoting.impl.invm.TransportConstants;
import org.apache.activemq.artemis.core.security.Role;
import org.apache.activemq.artemis.core.settings.impl.AddressSettings;
import org.apache.activemq.artemis.spi.core.security.ActiveMQJAASSecurityManager;
import org.apache.activemq.artemis.spi.core.security.jaas.InVMLoginModule;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Translates the settings of an embedded broker into what Artemis is started with: its
 * configuration and the user it knows.
 * <p>
 * The translation needs no running broker and keeps no state. {@link EmbeddedBrokerRegistry}
 * starts a broker with its result.
 */
final class EmbeddedBrokerConfiguration {

    private static final Logger log = LoggerFactory.getLogger(EmbeddedBrokerConfiguration.class);

    /** The role of the one user a broker knows; it is granted every permission on every address. */
    private static final String PIPELINE_ROLE = "pipeline";

    /** The value of Artemis' max delivery attempts that stands for no limit. */
    private static final int NEVER_GIVE_UP = 0;

    private EmbeddedBrokerConfiguration() {
    }

    /**
     * Builds the Artemis configuration of a broker.
     *
     * @param settings the broker's settings
     * @return the configuration to start the broker with
     * @throws Exception if Artemis rejects the network address
     */
    static Configuration of(EmbeddedBrokerSettings settings) throws Exception {
        Configuration artemisConfig = new ConfigurationImpl();
        configurePersistence(settings, artemisConfig);
        configureTransport(settings, artemisConfig);
        configureSecurity(artemisConfig);
        configureDiskUsage(settings, artemisConfig);
        configureJournalRetention(settings, artemisConfig);
        configureAddressSettings(artemisConfig);
        return artemisConfig;
    }

    /**
     * Builds the security manager that knows the one user of a broker.
     *
     * @param settings the broker's settings
     * @return the security manager to start the broker with
     */
    static ActiveMQJAASSecurityManager loginOf(EmbeddedBrokerSettings settings) {
        SecurityConfiguration users = new SecurityConfiguration();
        users.addUser(settings.username(), settings.password());
        users.addRole(settings.username(), PIPELINE_ROLE);
        return new ActiveMQJAASSecurityManager(InVMLoginModule.class.getName(), users);
    }

    private static void configurePersistence(EmbeddedBrokerSettings settings, Configuration artemisConfig) {
        artemisConfig.setPersistenceEnabled(settings.persistenceEnabled());

        if (settings.persistenceEnabled()) {
            String dataDir = settings.dataDirectory();
            File dataDirFile = new File(dataDir);

            if (!dataDirFile.exists() && !dataDirFile.mkdirs()) {
                throw new RuntimeException("Cannot create data directory: " + dataDirFile.getAbsolutePath());
            }

            if (!dataDirFile.canWrite()) {
                throw new RuntimeException("Data directory is not writable: " + dataDirFile.getAbsolutePath());
            }

            artemisConfig.setJournalDirectory(dataDir + "/journal");
            artemisConfig.setBindingsDirectory(dataDir + "/bindings");
            artemisConfig.setLargeMessagesDirectory(dataDir + "/largemessages");
            artemisConfig.setPagingDirectory(dataDir + "/paging");

            // The broker locks its data directory; while another broker holds the lock, it waits
            // this long and then fails rather than waiting without end
            artemisConfig.setJournalLockAcquisitionTimeout(settings.dataDirectoryLockTimeoutMs());

            // Forcing a write means that the sender or consumer waits until the journal record,
            // or the body of a large message, is on the disk. A broker that does not force them
            // still writes to disk rather than to memory; a failure of the machine can then
            // leave the newest records missing or the body of a large message truncated.
            boolean force = settings.forceWritesToDisk();
            artemisConfig.setJournalSyncNonTransactional(force);
            artemisConfig.setJournalSyncTransactional(force);
            artemisConfig.setJournalDatasync(force);
            artemisConfig.setLargeMessageSync(force);
        }
    }

    /**
     * Configures where the broker accepts connections: from its own process under its InVM
     * server-ID, and from the network where the settings name an interface and a port.
     *
     * @param settings the broker's settings
     * @param artemisConfig the Artemis configuration to modify
     * @throws Exception if Artemis rejects the network address
     */
    private static void configureTransport(EmbeddedBrokerSettings settings, Configuration artemisConfig)
            throws Exception {
        Map<String, Object> params = new HashMap<>();
        params.put(TransportConstants.SERVER_ID_PROP_NAME, settings.serverId());
        artemisConfig.addAcceptorConfiguration(
            new TransportConfiguration(InVMAcceptorFactory.class.getName(), params));
        EmbeddedBrokerSettings.Network network = settings.network();
        if (network != null) {
            // An IPv6 address stands in brackets in a URI, or its colons are read as the port's
            String host = network.host().contains(":") && !network.host().startsWith("[")
                ? "[" + network.host() + "]" : network.host();
            artemisConfig.addAcceptorConfiguration("network", "tcp://" + host + ":" + network.port());
            log.debug("Broker (server-id={}): accepts network connections on {}:{}",
                settings.serverId(), network.host(), network.port());
        }
        artemisConfig.setJMXManagementEnabled(false);
    }

    /**
     * Has the broker accept only connections that log in, and grants the role of its one user
     * every permission on every address.
     *
     * @param artemisConfig the Artemis configuration to modify
     */
    private static void configureSecurity(Configuration artemisConfig) {
        artemisConfig.setSecurityEnabled(true);
        artemisConfig.putSecurityRoles("#", Set.of(
            new Role(PIPELINE_ROLE, true, true, true, true, true, true, true, true, true, true, false, false)));
    }

    private static void configureDiskUsage(EmbeddedBrokerSettings settings, Configuration artemisConfig) {
        int maxDiskUsage = settings.maxDiskUsage();
        artemisConfig.setMaxDiskUsage(maxDiskUsage);

        if (maxDiskUsage == -1) {
            log.debug("Artemis global max-disk-usage is disabled. The broker will use all available disk space.");
        } else {
            log.debug("Artemis global max-disk-usage is set to {}%", maxDiskUsage);
        }
    }

    /**
     * Configures journal retention for a broker that has it.
     *
     * @param settings      the broker's settings
     * @param artemisConfig the Artemis configuration to modify
     */
    private static void configureJournalRetention(EmbeddedBrokerSettings settings, Configuration artemisConfig) {
        EmbeddedBrokerSettings.JournalRetention retention = settings.journalRetention();
        if (retention == null) {
            log.debug("Broker (server-id={}): Journal retention DISABLED (standard JMS behavior)", settings.serverId());
            return;
        }

        File retentionDirFile = new File(retention.directory());
        if (!retentionDirFile.exists() && !retentionDirFile.mkdirs()) {
            throw new RuntimeException(
                "Cannot create journal retention directory: "
                + retentionDirFile.getAbsolutePath());
        }

        artemisConfig.setJournalRetentionDirectory(retention.directory());

        if (retention.maxAgeMs() > 0) {
            artemisConfig.setJournalRetentionPeriod(TimeUnit.MILLISECONDS, retention.maxAgeMs());
        }

        if (retention.maxSizeBytes() > 0) {
            artemisConfig.setJournalRetentionMaxBytes(retention.maxSizeBytes());
        }

        log.debug("Broker (server-id={}): Journal retention enabled: directory={}, max-age={}, max-size={}",
            settings.serverId(), retention.directory(),
            retention.maxAgeMs() == 0 ? "unlimited" : retention.maxAgeMs() + "ms",
            retention.maxSizeBytes() == 0 ? "unlimited" : retention.maxSizeBytes());
    }

    /**
     * Sets the one rule that holds for every address of a broker. A queue or a topic sets the others
     * for its own address.
     *
     * @param artemisConfig the Artemis configuration to modify
     */
    private static void configureAddressSettings(Configuration artemisConfig) {
        // A message leaves the broker only when a consumer acknowledges it. Artemis would by
        // itself give a message up after some deliveries and, with no queue bound to a dead
        // letter address, delete it; a queue or topic of the pipeline promises its consumers
        // redelivery until they acknowledge. Whether to give a message up is theirs to decide.
        artemisConfig.addAddressSetting("#", new AddressSettings().setMaxDeliveryAttempts(NEVER_GIVE_UP));
    }
}
