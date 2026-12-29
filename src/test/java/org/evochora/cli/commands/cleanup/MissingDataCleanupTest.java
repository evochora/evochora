package org.evochora.cli.commands.cleanup;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

import org.evochora.datapipeline.backends.h2.H2SchemaUtil;
import org.evochora.datapipeline.resources.database.H2DatabaseConfigs;
import org.evochora.junit.extensions.logging.ExpectLog;
import org.evochora.junit.extensions.logging.LogLevel;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * A cleanup that is pointed at data that does not exist finds no runs and leaves the filesystem
 * as it found it: neither an empty database nor a broker journal appears. A database that exists
 * is read as before, and a run deleted from it takes its chunk files with it.
 */
@Tag("integration")
@ExtendWith(LogWatchExtension.class)
class MissingDataCleanupTest {

    @TempDir
    Path tempDir;

    @Test
    @ExpectLog(level = LogLevel.WARN, loggerPattern = ".*DatabaseCleaner.*",
               messagePattern = ".*Database does not exist.*")
    void databaseCleaner_createsNoDatabase() {
        Path databaseDir = tempDir.resolve("database");
        Config database = ConfigFactory.parseMap(Map.of(
            "jdbc-url", "jdbc:h2:" + databaseDir.resolve("indexdb").toAbsolutePath(),
            "username", "sa",
            "password", ""));
        DatabaseCleaner cleaner = new DatabaseCleaner(database, ConfigFactory.empty());
        StringWriter output = new StringWriter();

        assertThat(cleaner.listRunIds()).isEmpty();
        CleanupService.AreaStats stats = cleaner.cleanup(List.of(), List.of(), false, new PrintWriter(output));
        CompactionResult compaction = cleaner.compact();

        assertThat(stats.kept()).isZero();
        assertThat(stats.deleted()).isZero();
        assertThat(output.toString()).doesNotContain("ERROR");
        assertThat(compaction.success()).isFalse();
        assertThat(compaction.message()).contains("does not exist");
        assertThat(Files.exists(databaseDir)).as("no database may be created").isFalse();
    }

    @Test
    void databaseCleaner_findsTheRunsOfAnExistingDatabase() throws Exception {
        String jdbcUrl = "jdbc:h2:" + tempDir.resolve("database").resolve("indexdb").toAbsolutePath();
        try (Connection connection = DriverManager.getConnection(jdbcUrl, "sa", "");
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA \"SIM_20260117_22042059_D59177FC_1EBA_4CE8_85A6_36BD2032E3CB\"");
        }
        Config database = ConfigFactory.parseMap(Map.of(
            "jdbc-url", jdbcUrl,
            "username", "sa",
            "password", ""));

        assertThat(new DatabaseCleaner(database, ConfigFactory.empty()).listRunIds())
            .containsExactly("20260117-22042059-d59177fc-1eba-4ce8-85a6-36bd2032e3cb");
    }

    @Test
    void databaseCleaner_findsANamedRunByTheSchemaItsRunIdIsKeptIn() throws Exception {
        String runId = "20260117-22042059-my-run-2";
        String jdbcUrl = "jdbc:h2:" + tempDir.resolve("database").resolve("indexdb").toAbsolutePath();
        try (Connection connection = DriverManager.getConnection(jdbcUrl, "sa", "")) {
            H2SchemaUtil.setupRunSchema(connection, runId, (schemaConnection, schemaName) -> { });
        }
        Config database = ConfigFactory.parseMap(Map.of(
            "jdbc-url", jdbcUrl,
            "username", "sa",
            "password", ""));

        assertThat(new DatabaseCleaner(database, ConfigFactory.empty()).listRunIds()).containsExactly(runId);
    }

    @Test
    void databaseCleaner_deletesTheChunksOfARunWhereTheEnvironmentStrategyKeepsThem() throws Exception {
        String runId = "20260117-22042059-my-run-2";
        Path chunks = tempDir.resolve("env-chunks");
        String jdbcUrl = "jdbc:h2:" + tempDir.resolve("database").resolve("indexdb").toAbsolutePath();
        try (Connection connection = DriverManager.getConnection(jdbcUrl, "sa", "")) {
            H2SchemaUtil.setupRunSchema(connection, runId, (schemaConnection, schemaName) ->
                createChunkFile(chunks.resolve(schemaName)));
        }
        Config database = ConfigFactory.parseMap(Map.of(
            "jdbc-url", jdbcUrl,
            "username", "sa",
            "password", ""));
        Config resources = H2DatabaseConfigs.settings(chunks).atPath("index-database.settings");

        CleanupService.AreaStats stats = new DatabaseCleaner(database, resources)
            .cleanup(List.of(), List.of(runId), true, new PrintWriter(new StringWriter()));

        assertThat(stats.deleted()).isEqualTo(1);
        assertThat(chunks).isEmptyDirectory();
    }

    private static void createChunkFile(Path runDirectory) {
        try {
            Files.write(Files.createDirectories(runDirectory.resolve("0000")).resolve("chunk_0.pb"), new byte[] {1});
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Test
    @ExpectLog(level = LogLevel.WARN, loggerPattern = ".*TopicCleaner.*",
               messagePattern = ".*Topic directory does not exist.*")
    void topicCleaner_startsNoBroker() {
        Path topicDir = tempDir.resolve("topic");
        TopicCleaner cleaner = new TopicCleaner(tempDir.toAbsolutePath().toString());

        assertThat(cleaner.listRunIds()).isEmpty();
        CleanupService.AreaStats stats = cleaner.cleanup(List.of(), List.of(), false,
            new PrintWriter(new StringWriter()));

        assertThat(stats.kept()).isZero();
        assertThat(stats.deleted()).isZero();
        assertThat(Files.exists(topicDir)).as("no broker journal may be created").isFalse();
    }
}
