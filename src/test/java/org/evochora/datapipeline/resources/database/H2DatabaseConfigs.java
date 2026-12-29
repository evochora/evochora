package org.evochora.datapipeline.resources.database;

import java.nio.file.Path;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import com.typesafe.config.ConfigValueFactory;

/**
 * Builds the settings of an {@link H2Database} for a test that opens one: every setting the database
 * requires except its address, with a small connection pool, the strategies the project ships and no
 * compression. A test lays the address, and any other value it is about, over these settings with
 * {@link Config#withFallback}.
 */
public final class H2DatabaseConfigs {

    private static final Config WITHOUT_CHUNK_DIRECTORY = ConfigFactory.parseString("""
        username = "sa"
        password = ""
        max-pool-size = 10
        min-idle = 1
        metrics-window-seconds = 30
        metadata-cache-size = 10
        reader-connection-warning-threshold-ms = 30000
        environment-strategy {
          class-name = "org.evochora.datapipeline.resources.database.h2.RowPerChunkStrategy"
          settings {
            max-files-per-directory = 10000
            compression { enabled = false }
          }
        }
        organism-strategy {
          class-name = "org.evochora.datapipeline.resources.database.h2.SingleBlobOrgStrategy"
          settings { compression { enabled = false } }
        }
        """);

    private H2DatabaseConfigs() {
    }

    /**
     * Returns the settings, complete but for the address.
     *
     * @param chunkDirectory the directory below which the environment chunks are stored
     * @return the settings without {@code jdbc-url}
     */
    public static Config settings(Path chunkDirectory) {
        return WITHOUT_CHUNK_DIRECTORY.withValue("environment-strategy.settings.chunk-directory",
            ConfigValueFactory.fromAnyRef(chunkDirectory.toString()));
    }

    /**
     * Returns the settings for a test that writes no environment chunk: the chunk
     * directory they name does not exist and is not created.
     *
     * @return the settings without {@code jdbc-url}
     */
    public static Config settingsWithoutChunks() {
        return settings(Path.of(System.getProperty("java.io.tmpdir"), "evochora-test-without-chunks"));
    }
}
