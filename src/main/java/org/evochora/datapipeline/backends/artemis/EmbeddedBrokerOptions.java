package org.evochora.datapipeline.backends.artemis;

import org.evochora.util.ConfigReader;

import com.typesafe.config.Config;

/**
 * The options of an embedded broker, read and checked once before the broker starts.
 * <p>
 * {@link #fromConfig(String, Config)} reads every option the broker uses; a missing option, or
 * options that do not fit together, fail there with a message that names the owner it is given,
 * such as the process that starts the broker, and the option. The
 * options that only a persistent broker or only a broker with journal retention uses are read
 * only for such a broker.
 * <p>
 * <strong>Thread Safety:</strong> immutable.
 *
 * @param serverId the InVM server-ID the broker is reached under
 * @param username the one user the broker knows, as whom every connection logs in
 * @param password that user's password
 * @param network where the broker accepts connections from other processes and machines; null
 *                when it accepts none
 * @param persistenceEnabled whether the broker keeps its messages in journal files
 * @param dataDirectory the directory of the journal files; null exactly when
 *                      {@code persistenceEnabled} is false
 * @param dataDirectoryLockTimeoutMs the milliseconds the broker waits for the lock on its data
 *                                   directory while another broker holds it, at least 1; 0 when
 *                                   {@code persistenceEnabled} is false, where nothing is locked
 * @param forceWritesToDisk whether the broker waits until a message is on the disk before it
 *                          confirms it; false when {@code persistenceEnabled} is false, where
 *                          nothing is written
 * @param maxDiskUsage the share of the disk, in percent, at which the broker stops accepting
 *                     messages; -1 for no limit
 * @param journalRetention how the broker keeps messages after they were acknowledged; null when it
 *                         keeps none
 * @param addressSettings the settings every address of the broker starts with
 */
record EmbeddedBrokerOptions(int serverId, String username, String password, Network network,
                             boolean persistenceEnabled, String dataDirectory,
                             int dataDirectoryLockTimeoutMs, boolean forceWritesToDisk, int maxDiskUsage,
                             JournalRetention journalRetention, AddressSettings addressSettings) {

    private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
    private static final String SERVER_ID = KEYS.add("server-id");
    private static final String USERNAME = KEYS.add("username");
    private static final String PASSWORD = KEYS.add("password");
    private static final String PERSISTENCE_ENABLED = KEYS.add("persistence-enabled");
    private static final String DATA_DIRECTORY = KEYS.add("data-directory");
    private static final String DATA_DIRECTORY_LOCK_TIMEOUT_MS = KEYS.add("data-directory-lock-timeout-ms");
    private static final String FORCE_WRITES_TO_DISK = KEYS.add("force-writes-to-disk");
    private static final String MAX_DISK_USAGE = KEYS.add("max-disk-usage");
    private static final String NETWORK = KEYS.add("network");
    private static final String JOURNAL_RETENTION = KEYS.add("journal-retention");
    private static final String ADDRESS_SETTINGS = KEYS.add("address-settings");

    /**
     * Reads and checks the options of a broker.
     *
     * @param owner the owner the messages name, such as the process that starts the broker
     * @param config the broker's options
     * @return the options as read
     * @throws IllegalArgumentException if an option is missing or unknown, if journal retention or the
     *                                  network is enabled for a broker without persistence or
     *                                  for one that does not force its writes to disk, or if
     *                                  the wait for the lock on the data directory or the memory
     *                                  limit of an address is below 1; the message names the
     *                                  owner and the option
     * @throws com.typesafe.config.ConfigException.WrongType if an option has the wrong type
     */
    static EmbeddedBrokerOptions fromConfig(String owner, Config config) {
        ConfigReader reader = new ConfigReader(owner, config, KEYS);
        int serverId = reader.requiredInt(SERVER_ID);

        boolean persistenceEnabled = reader.requiredBoolean(PERSISTENCE_ENABLED);
        String dataDirectory = persistenceEnabled ? reader.requiredString(DATA_DIRECTORY) : null;
        int dataDirectoryLockTimeoutMs = persistenceEnabled ? reader.requiredInt(DATA_DIRECTORY_LOCK_TIMEOUT_MS, 1) : 0;
        boolean forceWritesToDisk = persistenceEnabled && reader.requiredBoolean(FORCE_WRITES_TO_DISK);
        JournalRetention journalRetention = JournalRetention.read(reader);
        if (journalRetention != null && !persistenceEnabled) {
            // Starting without retention instead would lose data silently and late: only much
            // later would a newly added consumer group receive nothing but new messages, because
            // the history it should replay was never kept.
            throw new IllegalArgumentException(owner + ": "
                + JournalRetention.ENABLED_PATH + "=true requires " + PERSISTENCE_ENABLED + "=true "
                + "(broker " + SERVER_ID + "=" + serverId + "). Retention keeps the message history "
                + "that new consumer groups replay; without persistence there is none.");
        }

        if (journalRetention != null && !forceWritesToDisk) {
            throw new IllegalArgumentException(owner + ": "
                + JournalRetention.ENABLED_PATH + "=true requires " + FORCE_WRITES_TO_DISK + "=true "
                + "(broker " + SERVER_ID + "=" + serverId + "). A consumer group that joins later replays the "
                + "kept messages; a message lost when the machine fails would be missing from them.");
        }

        Network network = Network.read(reader);
        if (network != null && !persistenceEnabled) {
            throw new IllegalArgumentException(owner + ": "
                + Network.ENABLED_PATH + "=true requires " + PERSISTENCE_ENABLED + "=true "
                + "(broker " + SERVER_ID + "=" + serverId + "). A node that uses the broker over the network goes on "
                + "running when the broker's node restarts; without persistence the messages the broker held are gone.");
        }
        if (network != null && !forceWritesToDisk) {
            throw new IllegalArgumentException(owner + ": "
                + Network.ENABLED_PATH + "=true requires " + FORCE_WRITES_TO_DISK + "=true "
                + "(broker " + SERVER_ID + "=" + serverId + "). A node that uses the broker over the network goes on "
                + "running when the broker's machine fails; a message the broker confirmed and had not yet "
                + "written would be missing, and nobody sends it again.");
        }

        AddressSettings addressSettings = AddressSettings.read(reader);
        if (addressSettings.maxSizeBytes() < 1) {
            // Artemis takes -1 for an address without a limit, whose memory nothing bounds
            throw new IllegalArgumentException(owner + ": "
                + AddressSettings.MAX_SIZE_BYTES_PATH + " must be at least 1, but was " + addressSettings.maxSizeBytes()
                + " (broker " + SERVER_ID + "=" + serverId + "). An address holds messages in memory up to this limit "
                + "and pages the rest to disk; without a limit its memory is not bounded.");
        }

        return new EmbeddedBrokerOptions(serverId, reader.requiredString(USERNAME), reader.requiredString(PASSWORD),
            network, persistenceEnabled, dataDirectory, dataDirectoryLockTimeoutMs, forceWritesToDisk,
            reader.requiredInt(MAX_DISK_USAGE), journalRetention, addressSettings);
    }

    /**
     * Where a broker accepts connections from other processes and machines, beside those from its
     * own process: the {@code network} block.
     *
     * @param host the address of the network interface the broker listens on
     * @param port the port it listens on
     */
    record Network(String host, int port) {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
        private static final String ENABLED = KEYS.add("enabled");
        private static final String HOST = KEYS.add("host");
        private static final String PORT = KEYS.add("port");
        private static final String ENABLED_PATH = NETWORK + "." + ENABLED;

        private static Network read(ConfigReader reader) {
            ConfigReader block = reader.block(NETWORK, KEYS);
            if (!block.requiredBoolean(ENABLED)) {
                return null;
            }
            return new Network(block.requiredString(HOST), block.requiredInt(PORT));
        }
    }

    /**
     * How a broker keeps messages after they were acknowledged, so that a consumer group that
     * joins later can replay them: the {@code journal-retention} block.
     *
     * @param directory the directory the kept messages are written to
     * @param periodDays the days a message is kept; 0 for no limit
     * @param maxBytes the bytes the kept messages may take; 0 for no limit
     */
    record JournalRetention(String directory, int periodDays, long maxBytes) {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
        private static final String ENABLED = KEYS.add("enabled");
        private static final String DIRECTORY = KEYS.add("directory");
        private static final String PERIOD_DAYS = KEYS.add("period-days");
        private static final String MAX_BYTES = KEYS.add("max-bytes");
        private static final String ENABLED_PATH = JOURNAL_RETENTION + "." + ENABLED;

        private static JournalRetention read(ConfigReader reader) {
            ConfigReader block = reader.block(JOURNAL_RETENTION, KEYS);
            if (!block.requiredBoolean(ENABLED)) {
                return null;
            }
            return new JournalRetention(block.requiredString(DIRECTORY), block.requiredInt(PERIOD_DAYS),
                block.requiredLong(MAX_BYTES));
        }
    }

    /**
     * The settings every address of a broker starts with: the {@code address-settings} block. A
     * queue or topic may replace them for its own address.
     *
     * @param redeliveryDelayMs the milliseconds before a message that was not acknowledged is
     *                          delivered again
     * @param redeliveryMultiplier the factor the delay grows by with every further delivery
     * @param maxRedeliveryDelayMs the milliseconds the delay grows to at most
     * @param maxSizeBytes the bytes of messages an address holds in memory before it pages to
     *                     disk; at least 1, since an address without a limit is rejected
     * @param pageSizeBytes the bytes of one page file
     */
    record AddressSettings(long redeliveryDelayMs, double redeliveryMultiplier, long maxRedeliveryDelayMs,
                           long maxSizeBytes, int pageSizeBytes) {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
        private static final String REDELIVERY_DELAY_MS = KEYS.add("redelivery-delay-ms");
        private static final String REDELIVERY_MULTIPLIER = KEYS.add("redelivery-multiplier");
        private static final String MAX_REDELIVERY_DELAY_MS = KEYS.add("max-redelivery-delay-ms");
        private static final String MAX_SIZE_BYTES = KEYS.add("max-size-bytes");
        private static final String PAGE_SIZE_BYTES = KEYS.add("page-size-bytes");
        private static final String MAX_SIZE_BYTES_PATH = ADDRESS_SETTINGS + "." + MAX_SIZE_BYTES;

        private static AddressSettings read(ConfigReader reader) {
            ConfigReader block = reader.block(ADDRESS_SETTINGS, KEYS);
            return new AddressSettings(
                block.requiredLong(REDELIVERY_DELAY_MS),
                block.requiredDouble(REDELIVERY_MULTIPLIER),
                block.requiredLong(MAX_REDELIVERY_DELAY_MS),
                block.requiredLong(MAX_SIZE_BYTES),
                block.requiredInt(PAGE_SIZE_BYTES));
        }
    }
}
