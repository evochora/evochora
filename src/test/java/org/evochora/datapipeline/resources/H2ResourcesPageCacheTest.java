package org.evochora.datapipeline.resources;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import org.evochora.datapipeline.api.contracts.BatchInfo;
import org.evochora.datapipeline.api.memory.MemoryEstimate;
import org.evochora.datapipeline.resources.database.H2Database;
import org.evochora.datapipeline.resources.database.H2DatabaseConfigs;
import org.evochora.datapipeline.resources.topics.H2TopicConfigs;
import org.evochora.datapipeline.resources.topics.H2TopicResource;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * The page cache of H2 as the two H2 resources set it: each from its own setting
 * {@code cache-size}, each without the other, and with one size where both open the same file.
 * <p>
 * The databases lie in files in a temporary directory, the only kind that has a page cache. Each
 * test closes its resources at its end; closing a resource shuts its database down.
 */
@Tag("integration")
@ExtendWith(LogWatchExtension.class)
class H2ResourcesPageCacheTest {

    private static final int ROWS = 500;

    @TempDir
    Path directory;

    private H2Database database;
    private H2TopicResource<BatchInfo> topic;

    @AfterEach
    void closeResources() throws Exception {
        if (topic != null) {
            topic.close();
        }
        if (database != null) {
            database.close();
        }
    }

    @Test
    @DisplayName("A database whose URL names CACHE_SIZE is refused")
    void databaseRefusesTheSizeInItsUrl() {
        assertThatThrownBy(() -> new H2Database("index-database",
                ConfigFactory.parseString("jdbc-url = \"" + url("one") + ";CACHE_SIZE=65536\"")
                    .withFallback(H2DatabaseConfigs.settingsWithoutChunks())))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("cache-size");
    }

    @Test
    @DisplayName("A topic whose URL names CACHE_SIZE is refused")
    void topicRefusesTheSizeInItsUrl() {
        assertThatThrownBy(() -> new H2TopicResource<BatchInfo>("batch-topic",
                ConfigFactory.parseString("jdbc-url = \"" + url("one") + ";CACHE_SIZE=65536\"")
                    .withFallback(H2TopicConfigs.settings())))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("cache-size");
    }

    @Test
    @DisplayName("A topic sets its size without a database, and a database without a topic")
    void eachResourceWorksWithoutTheOther() throws SQLException {
        topic = new H2TopicResource<>("batch-topic", topicSettings("topic-only", "cache-size = 32MiB"));
        database = new H2Database("index-database", databaseSettings("database-only", "cache-size = 64MiB"));

        assertThat(megabytesInForce("topic-only")).isEqualTo(32);
        assertThat(megabytesInForce("database-only")).isEqualTo(64);
        assertThat(topic.isHealthy()).isTrue();
        assertThat(database.isHealthy()).isTrue();
    }

    @Test
    @DisplayName("A topic on the file of a database with the same size sets nothing, and the cache stays filled")
    void oneFileWithOneSize() throws SQLException {
        database = new H2Database("index-database", databaseSettings("shared", "cache-size = 64MiB"));
        try (Connection connection = DriverManager.getConnection(url("shared"), "sa", "")) {
            fillAndReadTwice(connection);
            assertThat(cacheHitRatio(connection)).isPositive();

            topic = new H2TopicResource<>("batch-topic", topicSettings("shared", "cache-size = 64MiB"));

            assertThat(cacheHitRatio(connection)).isPositive();
        }
    }

    @Test
    @DisplayName("A topic that names another size for the file of a database is refused until the database is closed")
    void oneFileWithTwoSizes() throws Exception {
        database = new H2Database("index-database", databaseSettings("shared", "cache-size = 64MiB"));

        assertThatThrownBy(() -> new H2TopicResource<BatchInfo>("batch-topic", topicSettings("shared", "cache-size = 32MiB")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("sets cache-size = 32MiB and 'index-database' sets cache-size = 64MiB for database ");

        database.close();
        database = null;
        topic = new H2TopicResource<>("batch-topic", topicSettings("shared", "cache-size = 32MiB"));
        assertThat(megabytesInForce("shared")).isEqualTo(32);
    }

    @Test
    @DisplayName("A database that names another size for the file of a topic is refused")
    void oneFileWithTwoSizesTheOtherWayRound() {
        topic = new H2TopicResource<>("batch-topic", topicSettings("shared", "cache-size = 32MiB"));

        assertThatThrownBy(() -> new H2Database("index-database", databaseSettings("shared", "cache-size = 64MiB")))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("A database and a topic in different files keep their own sizes")
    void differentFilesAreIndependent() throws SQLException {
        database = new H2Database("index-database", databaseSettings("one", "cache-size = 64MiB"));
        topic = new H2TopicResource<>("batch-topic", topicSettings("other", "cache-size = 32MiB"));

        assertThat(megabytesInForce("one")).isEqualTo(64);
        assertThat(megabytesInForce("other")).isEqualTo(32);
    }

    @Test
    @DisplayName("The memory estimate of a database counts the page cache in force in full, also where a topic set it")
    void theEstimateCountsTheSizeInForce() {
        topic = new H2TopicResource<>("batch-topic", topicSettings("shared", "cache-size = 96MiB"));
        database = new H2Database("index-database", databaseSettings("shared", ""));

        MemoryEstimate estimate = database.estimateWorstCaseMemory(null).getFirst();
        assertThat(estimate.estimatedBytes()).isEqualTo((96L + 64) * 1024 * 1024);
        assertThat(estimate.explanation()).contains("page cache 96MB");
    }

    private String url(String file) {
        // Forward slashes: the URL is put into a quoted configuration string, where a backslash starts an escape
        String path = directory.resolve(file).toAbsolutePath().toString().replace("\\", "/");
        return "jdbc:h2:" + path + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
    }

    private Config settings(String file, String more) {
        return ConfigFactory.parseString(more).withFallback(ConfigFactory.parseString("jdbc-url = \"" + url(file) + "\""));
    }

    private Config topicSettings(String file, String more) {
        return settings(file, more).withFallback(H2TopicConfigs.settings());
    }

    private Config databaseSettings(String file, String more) {
        return settings(file, more).withFallback(H2DatabaseConfigs.settingsWithoutChunks());
    }

    private int megabytesInForce(String file) throws SQLException {
        try (Connection connection = DriverManager.getConnection(url(file), "sa", "")) {
            return Integer.parseInt(setting(connection, "info.CACHE_MAX_SIZE"));
        }
    }

    /** Writes rows to disk and reads each of them twice, so that the second reading hits the cache. */
    private static void fillAndReadTwice(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE rows_of_bytes (id INT PRIMARY KEY, bytes VARBINARY)");
        }
        try (PreparedStatement insert = connection.prepareStatement("INSERT INTO rows_of_bytes VALUES (?, ?)")) {
            byte[] bytes = new byte[4096];
            for (int id = 0; id < ROWS; id++) {
                insert.setInt(1, id);
                insert.setBytes(2, bytes);
                insert.addBatch();
            }
            insert.executeBatch();
        }
        try (Statement statement = connection.createStatement()) {
            statement.execute("CHECKPOINT");
        }
        for (int reading = 0; reading < 2; reading++) {
            try (PreparedStatement select = connection.prepareStatement("SELECT bytes FROM rows_of_bytes WHERE id = ?")) {
                for (int id = 0; id < ROWS; id++) {
                    select.setInt(1, id);
                    try (ResultSet result = select.executeQuery()) {
                        assertThat(result.next()).isTrue();
                    }
                }
            }
        }
    }

    private static int cacheHitRatio(Connection connection) throws SQLException {
        return Integer.parseInt(setting(connection, "info.CACHE_HIT_RATIO"));
    }

    private static String setting(Connection connection, String name) throws SQLException {
        try (PreparedStatement select = connection.prepareStatement(
                "SELECT SETTING_VALUE FROM INFORMATION_SCHEMA.SETTINGS WHERE SETTING_NAME = ?")) {
            select.setString(1, name);
            try (ResultSet result = select.executeQuery()) {
                assertThat(result.next()).isTrue();
                return result.getString(1);
            }
        }
    }
}
