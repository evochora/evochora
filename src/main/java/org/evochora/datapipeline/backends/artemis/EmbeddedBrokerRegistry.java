package org.evochora.datapipeline.backends.artemis;

import java.util.concurrent.atomic.AtomicReference;
import java.util.ArrayList;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.concurrent.ConcurrentHashMap;

import org.apache.activemq.artemis.core.server.ActiveMQLockAcquisitionTimeoutException;
import org.apache.activemq.artemis.core.server.embedded.EmbeddedActiveMQ;
import org.apache.activemq.artemis.core.settings.impl.AddressSettings;
import org.evochora.util.CauseChain;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.typesafe.config.Config;

import ch.qos.logback.classic.Level;

/**
 * Registry of the embedded ActiveMQ Artemis brokers running in this JVM: it starts them, stops
 * them and knows which ones run.
 * <p>
 * Several brokers can run side by side, each identified by a unique InVM server-ID
 * ({@code vm://0}, {@code vm://1}, and so on). This allows different broker configurations —
 * for example one broker for topics with journal retention and another for queues without it.
 * What a broker is started with is built by {@link EmbeddedBrokerConfiguration}.
 * <p>
 * A broker is started in two steps: {@link #readOptions(String, Config)} reads and checks its
 * options, so that a fault in them is found before anything starts, and
 * {@link #ensureStarted(EmbeddedBrokerDefinition)} starts it with what was read.
 * <p>
 * A queue or topic resource does not reach a broker through this class. It connects to it, in
 * this JVM as from another machine, and asks it what it needs over that connection. The one
 * exception is the memory limits of an address ({@link #addressMemoryLimits(int, String)}), which
 * the memory estimate reads here, without a connection, from a broker of this JVM.
 * <p>
 * Starting and stopping a broker as part of a node's process lifecycle is not this class's
 * concern.
 * <p>
 * <strong>Brokers of another node:</strong> when a resource connects to a broker outside this
 * JVM ({@code broker-url = "tcp://..."}), no instance is registered here.
 * {@link #parseInVmServerId(String)} yields {@code -1} for such URLs.
 * <p>
 * <strong>Thread Safety:</strong>
 * <ul>
 *   <li>{@code brokerLock}: Synchronizes broker startup and shutdown</li>
 *   <li>{@code brokerRegistry}: ConcurrentHashMap for lock-free reads</li>
 * </ul>
 */
public final class EmbeddedBrokerRegistry {

    private static final Logger log = LoggerFactory.getLogger(EmbeddedBrokerRegistry.class);

    /** Registry of running broker instances, keyed by InVM server-ID. */
    private static final ConcurrentHashMap<Integer, EmbeddedActiveMQ> brokerRegistry = new ConcurrentHashMap<>();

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
     * The memory limits an address has in force at a broker: how many bytes of messages it holds
     * in memory before it pages them to disk, and how many bytes one queue of the address reads
     * back from those pages at a time.
     *
     * @param maxSizeBytes the bytes of messages the address holds in memory before it pages
     * @param maxReadPageBytes the bytes one queue of the address reads back from its pages at a time
     */
    public record AddressMemoryLimits(long maxSizeBytes, long maxReadPageBytes) {
    }

    /**
     * Reads the memory limits a running embedded broker has in force for an address, as its
     * address settings give them, defaults included.
     * <p>
     * <b>Thread Safety:</b> Lock-free read via ConcurrentHashMap; the broker answers from its own
     * settings, without a connection.
     *
     * @param serverId the InVM server-ID of the broker
     * @param address the name of the address at the broker
     * @return the limits in force for the address
     * @throws IllegalStateException if no broker with that server-ID runs in this JVM
     */
    public static AddressMemoryLimits addressMemoryLimits(int serverId, String address) {
        EmbeddedActiveMQ broker = brokerRegistry.get(serverId);
        if (broker == null) {
            throw new IllegalStateException("No embedded broker with server-id=" + serverId + " runs in this JVM");
        }
        AddressSettings settings = broker.getActiveMQServer().getAddressSettingsRepository().getMatch(address);
        return new AddressMemoryLimits(settings.getMaxSizeBytes(), settings.getMaxReadPageBytes());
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
     * external broker: it would skip the check that its InVM broker has been started, and fail
     * later on the connection with a message that does not name the cause. Artemis does not
     * catch the typo either; its connection factory accepts {@code vm://abc}. Note that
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
     * Reads and checks the options of a broker, as {@link EmbeddedBrokerOptions} describes them,
     * without starting it. The result is what {@link #ensureStarted(EmbeddedBrokerDefinition)}
     * starts the broker with.
     *
     * @param owner the owner the messages name, such as the process that starts the broker
     * @param config the broker's options
     * @return the definition of the broker
     * @throws IllegalArgumentException if an option is missing or unknown, or the options do not fit
     *                                  together; the message names the owner and the option
     * @throws com.typesafe.config.ConfigException.WrongType if an option has the wrong type
     */
    public static EmbeddedBrokerDefinition readOptions(String owner, Config config) {
        return new EmbeddedBrokerDefinition(EmbeddedBrokerOptions.fromConfig(owner, config));
    }

    /**
     * Starts an embedded broker from its definition.
     * <p>
     * Idempotent: if a broker with the same server-ID is already running, it is left as it is. In
     * production this is called by the node process that owns the broker; tests may call it
     * directly to start one without a process lifecycle.
     *
     * @param definition the definition of the broker, from {@link #readOptions(String, Config)}
     * @return the InVM server-ID of the broker
     * @throws BrokerDataDirectoryInUseException if another broker holds the data directory after the
     *                                           broker has waited for it as long as its options
     *                                           say; the broker has been stopped again
     * @throws RuntimeException if the broker cannot be started for any other cause
     */
    public static int ensureStarted(EmbeddedBrokerDefinition definition) {
        EmbeddedBrokerOptions options = definition.options();
        int id = options.serverId();

        synchronized (brokerLock) {
            if (brokerRegistry.containsKey(id)) {
                return id;
            }

            try {
                configureLogging();

                log.debug("Starting Embedded ActiveMQ Artemis Broker (server-id={})...", id);

                EmbeddedActiveMQ broker = new EmbeddedActiveMQ();
                broker.setConfiguration(EmbeddedBrokerConfiguration.of(options));
                broker.setSecurityManager(EmbeddedBrokerConfiguration.loginOf(options));
                // Artemis does not throw what goes wrong while the broker activates, such as a
                // network port that is taken; it tells its listeners and returns from start()
                AtomicReference<Exception> activationFailure = new AtomicReference<>();
                broker.createActiveMQServer();
                broker.getActiveMQServer().registerActivationFailureListener(activationFailure::set);
                broker.start();
                if (activationFailure.get() != null) {
                    stopAfterFailedActivation(broker, activationFailure.get());
                    if (CauseChain.find(activationFailure.get(), ActiveMQLockAcquisitionTimeoutException.class) != null) {
                        throw new BrokerDataDirectoryInUseException(options.dataDirectory(), activationFailure.get());
                    }
                    throw activationFailure.get();
                }

                brokerRegistry.put(id, broker);
                log.debug("Embedded ActiveMQ Artemis Broker (server-id={}) started successfully.", id);
                return id;

            } catch (BrokerDataDirectoryInUseException e) {
                // A known cause: whoever started the broker reports it
                throw e;
            } catch (Exception e) {
                log.error("Failed to start Embedded Artemis Broker (server-id={})", id);
                throw new RuntimeException("Failed to start Embedded Artemis Broker (server-id=" + id + ")", e);
            }
        }
    }

    private static void stopAfterFailedActivation(EmbeddedActiveMQ broker, Exception failure) {
        try {
            broker.stop();
        } catch (Exception stopping) {
            failure.addSuppressed(stopping);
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
                log.debug("Stopping Embedded ActiveMQ Artemis Broker (server-id={})...", serverId);
                broker.stop();
                brokerRegistry.remove(serverId);
                log.debug("Embedded ActiveMQ Artemis Broker (server-id={}) stopped.", serverId);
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
