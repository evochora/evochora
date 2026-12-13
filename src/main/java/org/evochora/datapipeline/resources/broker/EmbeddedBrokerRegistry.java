package org.evochora.datapipeline.resources.broker;

import java.io.File;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import org.apache.activemq.artemis.api.core.TransportConfiguration;
import org.apache.activemq.artemis.core.remoting.impl.invm.TransportConstants;
import org.apache.activemq.artemis.core.config.Configuration;
import org.apache.activemq.artemis.core.config.impl.ConfigurationImpl;
import org.apache.activemq.artemis.core.config.impl.SecurityConfiguration;
import org.apache.activemq.artemis.core.remoting.impl.invm.InVMAcceptorFactory;
import org.apache.activemq.artemis.core.security.Role;
import org.apache.activemq.artemis.spi.core.security.ActiveMQJAASSecurityManager;
import org.apache.activemq.artemis.spi.core.security.jaas.InVMLoginModule;
import org.apache.activemq.artemis.core.server.ActiveMQServer;
import org.apache.activemq.artemis.core.server.embedded.EmbeddedActiveMQ;
import org.apache.activemq.artemis.core.settings.impl.AddressFullMessagePolicy;
import org.apache.activemq.artemis.core.settings.impl.AddressSettings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.typesafe.config.Config;

import ch.qos.logback.classic.Level;

/**
 * Registry and configuration of the embedded ActiveMQ Artemis brokers running in this JVM.
 * <p>
 * Several brokers can run side by side, each identified by a unique InVM server-ID
 * ({@code vm://0}, {@code vm://1}, and so on). This allows different broker configurations —
 * for example one broker for topics with journal retention and another for queues without it.
 * Running instances are held in a static registry keyed by server-ID and reached via
 * {@link #getServer(int)} for management operations such as queue settings, replay triggers and
 * address queries.
 * <p>
 * Starting and stopping a broker as part of a node's process lifecycle is not this class's
 * concern; it only owns the brokers themselves and the Artemis configuration they are built from.
 * <p>
 * <strong>External brokers:</strong> when a resource connects to a broker outside this JVM
 * ({@code brokerUrl = "tcp://..."}), no instance is registered here and {@link #getServer(int)}
 * returns {@code null}. {@link #parseInVmServerId(String)} yields {@code -1} for such URLs.
 * <p>
 * <strong>Thread Safety:</strong>
 * <ul>
 *   <li>{@code brokerLock}: Synchronizes broker startup and shutdown</li>
 *   <li>{@code brokerRegistry}: ConcurrentHashMap for lock-free reads</li>
 * </ul>
 */
public final class EmbeddedBrokerRegistry {

    private static final Logger log = LoggerFactory.getLogger(EmbeddedBrokerRegistry.class);

    /** The role of the one user a broker knows; it is granted every permission on every address. */
    private static final String PIPELINE_ROLE = "pipeline";

    /** Registry of running broker instances, keyed by InVM server-ID. */
    private static final ConcurrentHashMap<Integer, EmbeddedActiveMQ> brokerRegistry = new ConcurrentHashMap<>();

    /** The value of Artemis' max delivery attempts that stands for no limit. */
    private static final int NEVER_GIVE_UP = 0;

    /** Synchronizes broker startup and shutdown to prevent races. */
    private static final Object brokerLock = new Object();

    /** Not instantiable: this class holds only static broker state. */
    private EmbeddedBrokerRegistry() {
    }

    /**
     * Returns whether an embedded broker with the given server-ID has been started.
     * <p>
     * <b>Thread Safety:</b> Lock-free read via ConcurrentHashMap.
     *
     * @param serverId the InVM server-ID to check
     * @return true if the broker is running
     */
    public static boolean isBrokerStarted(int serverId) {
        return brokerRegistry.containsKey(serverId);
    }

    /**
     * Returns the embedded Artemis server instance for the given server-ID.
     * <p>
     * Used by resources to query queue existence, trigger replay, or configure
     * address-specific settings at runtime.
     * <p>
     * <b>Thread Safety:</b> Safe to call from any thread.
     *
     * @param serverId the InVM server-ID of the broker
     * @return the ActiveMQServer, or null if the broker is not started or uses external transport
     */
    public static ActiveMQServer getServer(int serverId) {
        EmbeddedActiveMQ broker = brokerRegistry.get(serverId);
        if (broker != null) {
            return broker.getActiveMQServer();
        }
        return null;
    }

    /**
     * Parses the InVM server-ID from a broker URL.
     * <p>
     * For {@code vm://0} returns 0, for {@code vm://1} returns 1, etc. Transport parameters after
     * the ID are permitted, as Artemis permits them: {@code vm://0?connectionsAllowed=2} is 0.
     * For external broker URLs (e.g. {@code tcp://...}) returns -1.
     * <p>
     * An InVM URL that carries no usable ID is rejected rather than answered with -1. That value
     * means "not an InVM URL", so a typo would otherwise make a resource believe it talks to an
     * external broker: it would skip its address settings, run without a byte limit, and leave
     * messages from an earlier run in the queue — all without a word above debug level. Artemis does
     * not catch the typo either; its connection factory accepts {@code vm://abc}. Note that
     * {@code vm://-1} is rejected as well, since it would parse straight onto the sentinel.
     * <p>
     * The ID is read the way Artemis reads it, as the host component of the URI, so that the ID
     * looked up in this registry cannot diverge from the one a connection is made with.
     *
     * @param brokerUrl the broker URL to parse
     * @return the InVM server-ID, or -1 if not an InVM URL
     * @throws IllegalArgumentException if the URL is an InVM URL without a usable server-ID
     */
    public static int parseInVmServerId(String brokerUrl) {
        if (brokerUrl == null || !brokerUrl.startsWith("vm://")) {
            return -1;
        }
        String host;
        try {
            host = new URI(brokerUrl).getHost();
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("Broker URL '" + brokerUrl + "' is not a valid URI.", e);
        }
        int serverId;
        try {
            serverId = Integer.parseInt(host);
        } catch (NumberFormatException | NullPointerException e) {
            throw new IllegalArgumentException("Broker URL '" + brokerUrl
                + "' names no InVM server-ID. Expected the form 'vm://<id>' with a non-negative id.");
        }
        if (serverId < 0) {
            throw new IllegalArgumentException("Broker URL '" + brokerUrl
                + "' names a negative InVM server-ID. Expected the form 'vm://<id>' with a non-negative id.");
        }
        return serverId;
    }

    /**
     * Starts an embedded broker with the given options.
     * <p>
     * The options are read and checked first, as {@link EmbeddedBrokerOptions} describes them.
     * Idempotent: if a broker with the same server-ID is already running, it is left as it is. In
     * production this is called by the node process that owns the broker; tests may call it
     * directly to start one without a process lifecycle.
     *
     * @param config the broker's options
     * @return the InVM server-ID of the broker
     * @throws IllegalArgumentException if an option is missing or the options do not fit together
     * @throws RuntimeException if the broker cannot be started
     */
    public static int ensureStarted(Config config) {
        EmbeddedBrokerOptions options = EmbeddedBrokerOptions.fromConfig(config);
        int id = options.serverId();

        synchronized (brokerLock) {
            if (brokerRegistry.containsKey(id)) {
                return id;
            }

            try {
                configureLogging();

                log.debug("Starting Embedded ActiveMQ Artemis Broker (serverId={})...", id);

                Configuration artemisConfig = new ConfigurationImpl();

                configurePersistence(options, artemisConfig);
                configureTransport(options, artemisConfig);
                configureDiskUsage(options, artemisConfig);
                configureJournalRetention(options, artemisConfig);
                configureAddressSettings(options.addressSettings(), artemisConfig);

                EmbeddedActiveMQ broker = new EmbeddedActiveMQ();
                broker.setConfiguration(artemisConfig);
                broker.setSecurityManager(configureLogin(options, artemisConfig));
                broker.start();

                brokerRegistry.put(id, broker);
                log.debug("Embedded ActiveMQ Artemis Broker (serverId={}) started successfully.", id);
                return id;

            } catch (Exception e) {
                log.error("Failed to start Embedded Artemis Broker (serverId={})", id);
                throw new RuntimeException("Failed to start Embedded Artemis Broker (serverId=" + id + ")", e);
            }
        }
    }

    /**
     * Gracefully stops the embedded broker with the given server-ID.
     * <p>
     * Safe to call when the broker is already stopped (no-op).
     *
     * @param serverId the InVM server-ID of the broker to stop
     * @throws Exception if broker shutdown fails
     */
    public static void stopBroker(int serverId) throws Exception {
        synchronized (brokerLock) {
            // The broker leaves the registry only once it has actually stopped. Removing it first
            // would make a failed shutdown look like a free server ID, and the next startup would
            // then collide with a broker that still holds it.
            EmbeddedActiveMQ broker = brokerRegistry.get(serverId);
            if (broker != null) {
                log.debug("Stopping Embedded ActiveMQ Artemis Broker (serverId={})...", serverId);
                broker.stop();
                brokerRegistry.remove(serverId);
                log.debug("Embedded ActiveMQ Artemis Broker (serverId={}) stopped.", serverId);
            }
        }
    }

    /**
     * Resets all broker state for testing purposes only.
     * <p>
     * Stops all running brokers and clears the registry.
     * <p>
     * <strong>WARNING:</strong> This method is intended exclusively for test cleanup.
     * Calling it in production will corrupt all active connections and sessions.
     *
     * @throws Exception if broker shutdown fails
     */
    public static void resetForTesting() throws Exception {
        synchronized (brokerLock) {
            for (int id : new ArrayList<>(brokerRegistry.keySet())) {
                EmbeddedActiveMQ broker = brokerRegistry.get(id);
                if (broker != null) {
                    broker.stop();
                    brokerRegistry.remove(id);
                }
            }
        }
    }

    // =========================================================================
    // Configuration helpers
    // =========================================================================

    private static void configurePersistence(EmbeddedBrokerOptions options, Configuration artemisConfig) {
        artemisConfig.setPersistenceEnabled(options.persistenceEnabled());

        if (options.persistenceEnabled()) {
            String dataDir = options.dataDirectory();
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

            // Forcing a write means that the sender or consumer waits until the journal record,
            // or the body of a large message, is on the disk. A broker that does not force them
            // still writes to disk rather than to memory; a failure of the machine can then
            // leave the newest records missing or the body of a large message truncated.
            boolean force = options.forceWritesToDisk();
            artemisConfig.setJournalSyncNonTransactional(force);
            artemisConfig.setJournalSyncTransactional(force);
            artemisConfig.setJournalDatasync(force);
            artemisConfig.setLargeMessageSync(force);
        }
    }

    /**
     * Configures where the broker accepts connections: from its own process under its InVM
     * server-ID, and from the network where the options name an interface and a port.
     *
     * @param options the broker's options
     * @param artemisConfig the Artemis configuration to modify
     * @throws Exception if Artemis rejects the network address
     */
    private static void configureTransport(EmbeddedBrokerOptions options, Configuration artemisConfig)
            throws Exception {
        Map<String, Object> params = new HashMap<>();
        params.put(TransportConstants.SERVER_ID_PROP_NAME, options.serverId());
        artemisConfig.addAcceptorConfiguration(
            new TransportConfiguration(InVMAcceptorFactory.class.getName(), params));
        EmbeddedBrokerOptions.Network network = options.network();
        if (network != null) {
            artemisConfig.addAcceptorConfiguration("network", "tcp://" + network.host() + ":" + network.port());
            log.debug("Broker (serverId={}): accepts network connections on {}:{}",
                options.serverId(), network.host(), network.port());
        }
        artemisConfig.setJMXManagementEnabled(false);
    }

    /**
     * Has the broker accept only connections that log in as the one user its options name. That
     * user may do everything on every address; the broker knows no other user.
     *
     * @param options the broker's options
     * @param artemisConfig the Artemis configuration to modify
     * @return the security manager that knows the user, for the broker to start with
     */
    private static ActiveMQJAASSecurityManager configureLogin(EmbeddedBrokerOptions options,
                                                              Configuration artemisConfig) {
        artemisConfig.setSecurityEnabled(true);
        artemisConfig.putSecurityRoles("#", Set.of(
            new Role(PIPELINE_ROLE, true, true, true, true, true, true, true, true, true, true)));
        SecurityConfiguration users = new SecurityConfiguration();
        users.addUser(options.username(), options.password());
        users.addRole(options.username(), PIPELINE_ROLE);
        return new ActiveMQJAASSecurityManager(InVMLoginModule.class.getName(), users);
    }

    private static void configureDiskUsage(EmbeddedBrokerOptions options, Configuration artemisConfig) {
        int maxDiskUsage = options.maxDiskUsage();
        artemisConfig.setMaxDiskUsage(maxDiskUsage);

        if (maxDiskUsage == -1) {
            log.debug("Artemis global maxDiskUsage is disabled. The broker will use all available disk space.");
        } else {
            log.debug("Artemis global maxDiskUsage is set to {}%", maxDiskUsage);
        }
    }

    /**
     * Configures journal retention for a broker that has it.
     *
     * @param options       the broker's options
     * @param artemisConfig the Artemis configuration to modify
     */
    private static void configureJournalRetention(EmbeddedBrokerOptions options, Configuration artemisConfig) {
        EmbeddedBrokerOptions.JournalRetention retention = options.journalRetention();
        if (retention == null) {
            log.debug("Broker (serverId={}): Journal retention DISABLED (standard JMS behavior)", options.serverId());
            return;
        }

        File retentionDirFile = new File(retention.directory());
        if (!retentionDirFile.exists() && !retentionDirFile.mkdirs()) {
            throw new RuntimeException(
                "Cannot create journal retention directory: "
                + retentionDirFile.getAbsolutePath());
        }

        artemisConfig.setJournalRetentionDirectory(retention.directory());

        if (retention.periodDays() > 0) {
            artemisConfig.setJournalRetentionPeriod(TimeUnit.DAYS, retention.periodDays());
        }

        if (retention.maxBytes() > 0) {
            artemisConfig.setJournalRetentionMaxBytes(retention.maxBytes());
        }

        log.debug("Broker (serverId={}): Journal retention enabled: directory={}, periodDays={}, maxBytes={}",
            options.serverId(), retention.directory(),
            retention.periodDays() == 0 ? "unlimited" : retention.periodDays(),
            retention.maxBytes() == 0 ? "unlimited" : retention.maxBytes());
    }

    private static void configureAddressSettings(EmbeddedBrokerOptions.AddressSettings options,
                                                 Configuration artemisConfig) {
        AddressSettings addressSettings = new AddressSettings();

        addressSettings.setRedeliveryDelay(options.redeliveryDelayMs());
        addressSettings.setRedeliveryMultiplier(options.redeliveryMultiplier());
        addressSettings.setMaxRedeliveryDelay(options.maxRedeliveryDelayMs());
        // A message leaves the broker only when a consumer acknowledges it. Artemis would by
        // itself give a message up after some deliveries and, with no queue bound to a dead
        // letter address, delete it; a queue or topic of the pipeline promises its consumers
        // redelivery until they acknowledge. Whether to give a message up is theirs to decide.
        addressSettings.setMaxDeliveryAttempts(NEVER_GIVE_UP);

        // PAGE policy for topics (queues override per-address)
        addressSettings.setAddressFullMessagePolicy(AddressFullMessagePolicy.PAGE);

        addressSettings.setMaxSizeBytes(options.maxSizeBytes());
        addressSettings.setPageSizeBytes(options.pageSizeBytes());
        addressSettings.setRetroactiveMessageCount(-1);

        artemisConfig.addAddressSetting("#", addressSettings);

        log.debug("Artemis address settings: redelivery=[delay={}ms, multiplier={}, maxDelay={}ms]",
            options.redeliveryDelayMs(), options.redeliveryMultiplier(), options.maxRedeliveryDelayMs());
    }

    /**
     * Configures Artemis-related loggers to reduce noise.
     * <p>
     * Sets default log levels for Artemis loggers only if the user hasn't explicitly
     * configured them in the logging configuration.
     */
    private static void configureLogging() {
        ch.qos.logback.classic.Logger artemisLogger =
            (ch.qos.logback.classic.Logger) LoggerFactory.getLogger("org.apache.activemq.artemis");
        if (artemisLogger.getLevel() == null) {
            artemisLogger.setLevel(Level.WARN);
        }

        ch.qos.logback.classic.Logger serverLogger =
            (ch.qos.logback.classic.Logger) LoggerFactory.getLogger("org.apache.activemq.artemis.core.server");
        if (serverLogger.getLevel() == null) {
            serverLogger.setLevel(Level.OFF);
        }

        ch.qos.logback.classic.Logger auditBaseLogger =
            (ch.qos.logback.classic.Logger) LoggerFactory.getLogger("org.apache.activemq.audit.base");
        if (auditBaseLogger.getLevel() == null) {
            auditBaseLogger.setLevel(Level.OFF);
        }

        ch.qos.logback.classic.Logger auditMessageLogger =
            (ch.qos.logback.classic.Logger) LoggerFactory.getLogger("org.apache.activemq.audit.message");
        if (auditMessageLogger.getLevel() == null) {
            auditMessageLogger.setLevel(Level.OFF);
        }

        ch.qos.logback.classic.Logger auditResourceLogger =
            (ch.qos.logback.classic.Logger) LoggerFactory.getLogger("org.apache.activemq.audit.resource");
        if (auditResourceLogger.getLevel() == null) {
            auditResourceLogger.setLevel(Level.OFF);
        }
    }
}
