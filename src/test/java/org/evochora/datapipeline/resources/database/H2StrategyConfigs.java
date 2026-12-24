package org.evochora.datapipeline.resources.database;

import java.nio.file.Path;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import com.typesafe.config.ConfigValueFactory;

/**
 * Builds the blocks of the two storage strategies for a test that opens an {@link H2Database}, which
 * requires both: the strategies and the number of files per directory the project ships, and no
 * compression. A test lays its own settings of the database, and any other value of a strategy, over
 * these blocks with {@link Config#withFallback}.
 */
public final class H2StrategyConfigs {

    private static final Config WITHOUT_CHUNK_DIRECTORY = ConfigFactory.parseString("""
        h2EnvironmentStrategy {
          class-name = "org.evochora.datapipeline.resources.database.h2.RowPerChunkStrategy"
          settings {
            max-files-per-directory = 10000
            compression { enabled = false }
          }
        }
        h2OrganismStrategy {
          class-name = "org.evochora.datapipeline.resources.database.h2.SingleBlobOrgStrategy"
          settings { compression { enabled = false } }
        }
        """);

    private H2StrategyConfigs() {
    }

    /**
     * Returns the blocks of both strategies, complete.
     *
     * @param chunkDirectory the directory below which the environment chunks are stored
     * @return the blocks {@code h2EnvironmentStrategy} and {@code h2OrganismStrategy}
     */
    public static Config strategies(Path chunkDirectory) {
        return WITHOUT_CHUNK_DIRECTORY.withValue("h2EnvironmentStrategy.settings.chunk-directory",
            ConfigValueFactory.fromAnyRef(chunkDirectory.toString()));
    }

    /**
     * Returns the blocks of both strategies for a test that writes no environment chunk: the chunk
     * directory they name does not exist and is not created.
     *
     * @return the blocks {@code h2EnvironmentStrategy} and {@code h2OrganismStrategy}
     */
    public static Config strategiesWithoutChunks() {
        return strategies(Path.of(System.getProperty("java.io.tmpdir"), "evochora-test-without-chunks"));
    }
}
