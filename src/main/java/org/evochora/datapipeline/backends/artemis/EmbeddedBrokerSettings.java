package org.evochora.datapipeline.backends.artemis;

import org.evochora.util.ConfigReader;

import com.typesafe.config.Config;

/**
 * The settings of an embedded broker, read and checked once before the broker starts.
 * <p>
 * {@link #fromConfig(String, Config)} reads every setting the broker uses; a missing setting, or
 * settings that do not fit together, fail there with a message that names the owner it is given,
 * such as the process that starts the broker, and the setting. The
 * settings that only a persistent broker or only a broker with journal retention uses are read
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
 */
record EmbeddedBrokerSettings(int serverId, String username, String password, Network network,
                             boolean persistenceEnabled, String dataDirectory,
                             int dataDirectoryLockTimeoutMs, boolean forceWritesToDisk, int maxDiskUsage,
                             JournalRetention journalRetention) {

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

    /**
     * Reads and checks the settings of a broker.
     *
     * @param owner the owner the messages name, such as the process that starts the broker
     * @param config the broker's settings
     * @return the settings as read
     * @throws IllegalArgumentException if a setting is missing or unknown, if journal retention or the
     *                                  network is enabled for a broker without persistence or
     *                                  for one that does not force its writes to disk, or if
     *                                  the wait for the lock on the data directory is below 1;
     *                                  the message names the owner and the setting
     * @throws com.typesafe.config.ConfigException.WrongType if a setting has the wrong type
     */
    static EmbeddedBrokerSettings fromConfig(String owner, Config config) {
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

        return new EmbeddedBrokerSettings(serverId, reader.requiredString(USERNAME), reader.requiredString(PASSWORD),
            network, persistenceEnabled, dataDirectory, dataDirectoryLockTimeoutMs, forceWritesToDisk,
            reader.requiredInt(MAX_DISK_USAGE), journalRetention);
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
}
