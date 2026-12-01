package org.evochora.datapipeline.resources.analytics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

import org.evochora.datapipeline.api.analytics.TableDescription;
import org.evochora.datapipeline.api.analytics.TableKind;
import org.evochora.datapipeline.api.memory.MemoryEstimate;
import org.evochora.datapipeline.api.resources.IResource;
import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.api.resources.analytics.AnalyticsParquet;
import org.evochora.datapipeline.api.resources.database.dto.TickRange;
import org.evochora.datapipeline.resources.analytics.wrappers.MonitoredAnalyticsDataWriter;
import org.evochora.junit.extensions.logging.ExpectLog;
import org.evochora.junit.extensions.logging.LogLevel;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import com.typesafe.config.ConfigFactory;

/**
 * Tests of {@link DuckDbAnalyticsResource} that need the database or its directories in files:
 * what survives closing, which settings the database runs with, what the store clears when it
 * opens, and what the store reports about itself. The contract of the interfaces is tested on a database in memory by
 * {@link DuckDbAnalyticsResourceTest}.
 */
@Tag("integration")
@ExtendWith(LogWatchExtension.class)
class DuckDbAnalyticsResourceFileIntegrationTest {

    private static final String RUN = "20260101-00000000-aaaaaaaa-0000-0000-0000-000000000001";

    @TempDir
    Path dir;

    private DuckDbAnalyticsResource open(Path file, Map<String, Object> more) {
        Map<String, Object> options = AnalyticsStoreOptions.duckDb(file.toString(), dir.resolve("tmp"));
        options.putAll(more);
        return new DuckDbAnalyticsResource("analytics-store", ConfigFactory.parseMap(options));
    }

    private static TableDescription vitals() {
        return new TableDescription("vitals", "Living organisms.", TableKind.TIME_SERIES, 10,
            List.of(
                new TableDescription.Column("tick", "BIGINT", false, "The recorded tick."),
                new TableDescription.Column("alive", "INTEGER", false, "Organisms alive at the tick.")));
    }

    private static String setting(Path file, String name) throws SQLException {
        // Joins the database the store holds open, as a connection of the same process does
        try (Connection connection = DriverManager.getConnection("jdbc:duckdb:" + file);
             Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("SELECT current_setting('" + name + "')")) {
            result.next();
            return result.getString(1);
        }
    }

    /** How DuckDB shows a memory limit given in the notation of the configuration. */
    private static String memoryLimitAsDuckDbShowsIt(String size) throws SQLException {
        try (Connection connection = DriverManager.getConnection("jdbc:duckdb:");
             Statement statement = connection.createStatement()) {
            statement.execute("SET memory_limit = '" + size + "'");
            try (ResultSet result = statement.executeQuery("SELECT current_setting('memory_limit')")) {
                result.next();
                return result.getString(1);
            }
        }
    }

    @Test
    void theSpaceOfARemovedRunIsUsedAgain() throws Exception {
        Path file = dir.resolve("analytics.duckdb");
        int rows = 200_000;
        java.util.Random random = new java.util.Random(1);
        List<Object[]> written = new java.util.ArrayList<>(rows);
        for (int i = 0; i < rows; i++) {
            written.add(new Object[] {i * 10L, random.nextInt()});
        }
        try (DuckDbAnalyticsResource store = open(file, Map.of())) {
            store.describeTable(RUN, vitals(), List.of());
            store.replaceRows(RUN, "vitals", List.of(new TickRange(0, rows * 10L - 1)), written);
        }
        long withTheRun = Files.size(file);

        try (DuckDbAnalyticsResource store = open(file, Map.of())) {
            store.deleteRun(RUN);
            assertThat(store.listRunIds()).isEmpty();

            // The same rows again take the room the removed run left, so the file does not grow by them
            store.describeTable(RUN, vitals(), List.of());
            store.replaceRows(RUN, "vitals", List.of(new TickRange(0, rows * 10L - 1)), written);
        }
        assertThat(Files.size(file)).isLessThan(withTheRun + withTheRun / 4);
    }

    @Test
    void whatWasWrittenIsThereAfterTheStoreWasClosedAndOpenedAgain() throws Exception {
        Path file = dir.resolve("analytics.duckdb");
        try (DuckDbAnalyticsResource store = open(file, Map.of())) {
            store.describeTable(RUN, vitals(), List.of());
            store.replaceRows(RUN, "vitals", List.of(new TickRange(0, 49)),
                List.of(new Object[] {0L, 5}, new Object[] {10L, 6}));
        }
        assertThat(file.resolveSibling("analytics.duckdb.wal")).as("the log folded into the file").doesNotExist();

        try (DuckDbAnalyticsResource store = open(file, Map.of())) {
            assertThat(store.readCatalog(RUN).tables()).containsExactly(vitals());
            assertThat(store.tickRange(RUN)).contains(new TickRange(0, 10));
            try (AnalyticsParquet answer = store.readParquet(RUN, "vitals", null, null, null)) {
                assertThat(answer.rowCount()).isEqualTo(2);
            }
        }
    }

    @Test
    void theDatabaseRunsWithTheConfiguredMemoryLimitAndThreads() throws Exception {
        Path file = dir.resolve("analytics.duckdb");
        DuckDbAnalyticsResource store = open(file, Map.of("memoryLimit", "64MB", "threads", 2));
        try {
            assertThat(setting(file, "memory_limit")).isEqualTo(memoryLimitAsDuckDbShowsIt("64MB"));
            assertThat(setting(file, "threads")).isEqualTo("2");
        } finally {
            store.close();
        }
    }

    @Test
    void aMissingOptionIsRefusedWithItsName() {
        for (String option : List.of("database", "tempDirectory", "memoryLimit", "maxConcurrentReads", "threads",
                "metricsWindowSeconds", "maxRetries", "retryBackoffMs")) {
            Map<String, Object> options = AnalyticsStoreOptions.duckDb(dir.resolve("analytics.duckdb").toString(),
                dir.resolve("tmp"));
            options.remove(option);

            assertThatThrownBy(() -> new DuckDbAnalyticsResource("analytics-store", ConfigFactory.parseMap(options)))
                .as(option).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("analytics-store").hasMessageContaining(option);
        }
    }

    @Test
    void aRetryBackoffAboveTheLongestPauseIsRefused() {
        Map<String, Object> options = AnalyticsStoreOptions.duckDb(dir.resolve("analytics.duckdb").toString(),
            dir.resolve("tmp"));
        options.put("retryBackoffMs", DuckDbAnalyticsResource.MAX_RETRY_BACKOFF_MS + 1);

        assertThatThrownBy(() -> new DuckDbAnalyticsResource("analytics-store", ConfigFactory.parseMap(options)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("analytics-store").hasMessageContaining("retryBackoffMs")
            .hasMessageContaining(String.valueOf(DuckDbAnalyticsResource.MAX_RETRY_BACKOFF_MS + 1))
            .hasMessageContaining(String.valueOf(DuckDbAnalyticsResource.MAX_RETRY_BACKOFF_MS));
    }

    @Test
    void aMissingDirectoryOfTheFileIsCreated() throws Exception {
        Path file = dir.resolve("data").resolve("analytics").resolve("analytics.duckdb");

        try (DuckDbAnalyticsResource store = open(file, Map.of())) {
            store.describeTable(RUN, vitals(), List.of());
        }

        assertThat(file).exists();
    }

    @Test
    void theAnswersAStoreLeftInItsTemporaryDirectoryAreDeletedWhenItOpens() throws Exception {
        Path temp = Files.createDirectories(dir.resolve("tmp"));
        Path leftAnswer = Files.writeString(temp.resolve("answer-left-behind.parquet"), "PAR1");
        Path otherFile = Files.writeString(temp.resolve("notes.txt"), "kept");

        DuckDbAnalyticsResource store = open(dir.resolve("analytics.duckdb"), Map.of());
        try {
            assertThat(leftAnswer).doesNotExist();
            assertThat(otherFile).exists();
        } finally {
            store.close();
        }
    }

    @Test
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Analytics store 'analytics-store' cannot open the database .*")
    void aStoreThatCannotOpenItsDatabaseLeavesTheAnswersInItsTemporaryDirectory() throws Exception {
        Path temp = Files.createDirectories(dir.resolve("tmp"));
        Path answer = Files.writeString(temp.resolve("answer-of-the-store-that-runs.parquet"), "PAR1");
        Path noDatabase = Files.writeString(dir.resolve("analytics.duckdb"), "no database");

        assertThatThrownBy(() -> open(noDatabase, Map.of()))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("cannot open the database");

        assertThat(answer).exists();
    }

    @Test
    void closingTwiceIsClosingOnce() {
        DuckDbAnalyticsResource store = open(dir.resolve("analytics.duckdb"), Map.of());

        store.close();
        store.close();

        assertThat(store.isHealthy()).isTrue();
    }

    @Test
    void anIndexerGetsTheCountingWrapperAndNoOtherUseIsHandedOut() {
        try (DuckDbAnalyticsResource store = open(dir.resolve("analytics.duckdb"), Map.of())) {
            ResourceContext write = new ResourceContext("indexer", "analyticsOutput", "analytics-write",
                "analytics-store", Map.of());

            assertThat(store.getWrappedResource(write)).isInstanceOf(MonitoredAnalyticsDataWriter.class);
            assertThatThrownBy(() -> store.getWrappedResource(
                new ResourceContext("indexer", "analyticsOutput", null, "analytics-store", Map.of())))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> store.getWrappedResource(
                new ResourceContext("indexer", "analyticsOutput", "storage-read", "analytics-store", Map.of())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("storage-read");
        }
    }

    @Test
    void theStateIsTheSameForEveryUse() {
        try (DuckDbAnalyticsResource store = open(dir.resolve("analytics.duckdb"), Map.of())) {
            assertThat(store.getUsageState("analytics-write")).isEqualTo(IResource.UsageState.ACTIVE);
            assertThat(store.getUsageState(null)).isEqualTo(IResource.UsageState.ACTIVE);
        }
    }

    @Test
    void theMemoryEstimateIsTheMemoryLimitOutsideTheHeap() {
        try (DuckDbAnalyticsResource store = open(dir.resolve("analytics.duckdb"), Map.of("memoryLimit", "64MB"))) {
            List<MemoryEstimate> estimates = store.estimateWorstCaseMemory(null);

            assertThat(estimates).singleElement().satisfies(estimate -> {
                assertThat(estimate.componentName()).isEqualTo("analytics-store");
                assertThat(estimate.estimatedBytes()).isEqualTo(64_000_000L);
                assertThat(estimate.category()).isEqualTo(MemoryEstimate.Category.OUTSIDE_HEAP);
                assertThat(estimate.explanation()).contains("memory_limit").contains("outside the Java heap");
            });
        }
    }

    @Test
    void theMetricsComeFromCountersAndTheFileSystemAlone() throws Exception {
        Path file = dir.resolve("analytics.duckdb");
        DuckDbAnalyticsResource store = open(file, Map.of());
        store.describeTable(RUN, vitals(), List.of());
        store.replaceRows(RUN, "vitals", List.of(new TickRange(0, 49)), List.<Object[]>of(new Object[] {0L, 5}));
        try (AnalyticsParquet answer = store.readParquet(RUN, "vitals", null, null, null)) {
            answer.content().readAllBytes();
        }

        // A closed store has no connection left to run a statement on
        store.close();
        Map<String, Number> metrics = store.getMetrics();

        assertThat(metrics).containsEntry("rows_written", 1L).containsEntry("writes", 1L)
            .containsEntry("tick_ranges_replaced", 1L).containsEntry("reads", 1L).containsEntry("rows_read", 1L)
            .containsEntry("write_errors", 0L).containsEntry("read_errors", 0L)
            .containsKeys("write_latency_ms", "read_latency_ms");
        assertThat(metrics.get("database_file_bytes").longValue()).isEqualTo(Files.size(file)).isPositive();
    }

    @Test
    void theAnswerFileIsGoneOnceTheAnswerIsClosed() throws Exception {
        try (DuckDbAnalyticsResource store = open(dir.resolve("analytics.duckdb"), Map.of())) {
            store.describeTable(RUN, vitals(), List.of());

            try (AnalyticsParquet answer = store.readParquet(RUN, "vitals", null, null, null)) {
                assertThat(answer.rowCount()).isZero();
            }

            try (var files = Files.list(dir.resolve("tmp"))) {
                assertThat(files.filter(path -> path.getFileName().toString().endsWith(".parquet"))).isEmpty();
            }
        }
    }
}
