package org.evochora.datapipeline.resources.storage;

import java.nio.file.Path;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import com.typesafe.config.ConfigRenderOptions;
import com.typesafe.config.ConfigValueFactory;

/**
 * Builds the settings of a {@link FileSystemStorageResource} for a test, which requires every one of
 * them: the given root directory, the folder levels, the metrics window and the wait for an entry
 * the project ships, creation of a missing storage, and no compression. A test that needs another
 * value lays it over these settings with {@link Config#withFallback}.
 */
public final class FileSystemStorageConfigs {

    private static final Config WITHOUT_ROOT_DIRECTORY = ConfigFactory.parseString("""
        folder-structure { levels = [100000000, 100000] }
        metrics-window-seconds = 30
        compression { enabled = false }
        name-entry-timeout-ms = 5000
        create-if-missing = true
        """);

    private FileSystemStorageConfigs() {
    }

    /**
     * Returns complete settings of a storage under the given directory.
     *
     * @param rootDirectory the root directory of the storage; absolute
     * @return the settings
     */
    public static Config settings(Path rootDirectory) {
        return WITHOUT_ROOT_DIRECTORY.withValue("root-directory",
            ConfigValueFactory.fromAnyRef(rootDirectory.toString()));
    }

    /**
     * Returns every setting of a storage but its root directory, for a test that sets the root
     * directory itself.
     *
     * @return the settings without {@code root-directory}
     */
    public static Config settingsWithoutRootDirectory() {
        return WITHOUT_ROOT_DIRECTORY;
    }

    /**
     * Returns complete settings of a storage under the given directory as a HOCON object, for a
     * test that writes its configuration as text, as in {@code settings = <block>}.
     *
     * @param rootDirectory the root directory of the storage; absolute
     * @return the settings as a HOCON object, braces included
     */
    public static String block(Path rootDirectory) {
        return settings(rootDirectory).root().render(ConfigRenderOptions.concise());
    }
}
