package org.evochora.datapipeline.resources.storage;

import java.io.File;

import org.evochora.datapipeline.utils.compression.CompressionCodecFactory;
import org.evochora.datapipeline.utils.compression.ICompressionCodec;
import org.evochora.datapipeline.utils.compression.NoneCodec;
import org.evochora.datapipeline.utils.paths.FolderLevels;
import org.evochora.util.ConfigReader;

import com.typesafe.config.Config;

/**
 * The settings of a {@link FileSystemStorageResource}, read from its {@code settings} block. Every
 * setting is required; the shipped values stand in {@code reference.conf}.
 *
 * @param rootDirectory the absolute directory below which the storage keeps its files
 * @param folderLevels the ticks per folder on each level below a run, outermost first
 * @param metricsWindowSeconds the seconds over which the throughput and latency metrics are
 *                             averaged, where a binding names no window of its own; at least 1
 * @param compression the codec a file is compressed with when it is written; the codec that
 *                    leaves the bytes as they are where compression is switched off
 * @param nameEntryTimeoutMs the milliseconds an entry found without content is waited for before it
 *                           counts as abandoned, and the milliseconds for which the entry of a name
 *                           that is gone or without content when it is read back is entered again;
 *                           at least 1
 * @param createIfMissing whether a binding for writing creates the storage where the root directory
 *                        does not hold one
 */
record FileSystemStorageSettings(File rootDirectory, FolderLevels folderLevels, int metricsWindowSeconds,
                                ICompressionCodec compression, int nameEntryTimeoutMs, boolean createIfMissing) {

    private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
    private static final String ROOT_DIRECTORY = KEYS.add("root-directory");
    private static final String FOLDER_STRUCTURE = KEYS.add("folder-structure");
    private static final String METRICS_WINDOW_SECONDS = KEYS.add("metrics-window-seconds");
    private static final String COMPRESSION = KEYS.add("compression");
    private static final String NAME_ENTRY_TIMEOUT_MS = KEYS.add("name-entry-timeout-ms");
    private static final String CREATE_IF_MISSING = KEYS.add("create-if-missing");

    private static final ConfigReader.Keys FOLDER_STRUCTURE_KEYS = new ConfigReader.Keys();
    private static final String FOLDER_STRUCTURE_LEVELS = FOLDER_STRUCTURE_KEYS.add("levels");

    private static final ConfigReader.Keys COMPRESSION_KEYS = new ConfigReader.Keys();
    private static final String COMPRESSION_ENABLED = COMPRESSION_KEYS.add("enabled");
    private static final String COMPRESSION_CODEC = COMPRESSION_KEYS.add("codec");
    private static final String COMPRESSION_LEVEL = COMPRESSION_KEYS.add("level");

    /**
     * Reads and checks the settings of a storage resource.
     *
     * @param resourceName the resource's name, for the messages
     * @param config the resource's settings
     * @return the settings as read
     * @throws IllegalArgumentException if a setting is missing or unknown, the root directory is not
     *                                  absolute, the folder levels break a rule of
     *                                  {@link FolderLevels#FolderLevels(String, java.util.List)}, the
     *                                  metrics window or the wait for an entry is below 1, or the
     *                                  codec or its level is not one a codec has; the message names
     *                                  the setting
     * @throws com.typesafe.config.ConfigException.WrongType if a setting has the wrong type
     */
    static FileSystemStorageSettings fromConfig(String resourceName, Config config) {
        ConfigReader reader = new ConfigReader("Storage resource '" + resourceName + "'", config, KEYS);
        return new FileSystemStorageSettings(readRootDirectory(reader, resourceName), readFolderLevels(reader),
            reader.requiredInt(METRICS_WINDOW_SECONDS, 1), readCompression(reader),
            reader.requiredInt(NAME_ENTRY_TIMEOUT_MS, 1), reader.requiredBoolean(CREATE_IF_MISSING));
    }

    private static File readRootDirectory(ConfigReader reader, String resourceName) {
        String path = reader.requiredString(ROOT_DIRECTORY);
        File rootDirectory = new File(path);
        if (!rootDirectory.isAbsolute()) {
            throw new IllegalArgumentException(
                ROOT_DIRECTORY + " must be an absolute path for resource '" + resourceName + "': " + path);
        }
        return rootDirectory;
    }

    private static FolderLevels readFolderLevels(ConfigReader reader) {
        ConfigReader folderStructure = reader.block(FOLDER_STRUCTURE, FOLDER_STRUCTURE_KEYS);
        return new FolderLevels(FOLDER_STRUCTURE + "." + FOLDER_STRUCTURE_LEVELS,
            folderStructure.requiredLongList(FOLDER_STRUCTURE_LEVELS));
    }

    private static ICompressionCodec readCompression(ConfigReader reader) {
        ConfigReader compression = reader.block(COMPRESSION, COMPRESSION_KEYS);
        if (!compression.requiredBoolean(COMPRESSION_ENABLED)) {
            return new NoneCodec();
        }
        return CompressionCodecFactory.create(
            compression.requiredString(COMPRESSION_CODEC), compression.requiredInt(COMPRESSION_LEVEL));
    }
}
