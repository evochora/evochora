package org.evochora.cli.commands.cleanup;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.evochora.datapipeline.api.analytics.TableDescription;
import org.evochora.datapipeline.api.analytics.TableKind;
import org.evochora.datapipeline.resources.analytics.AnalyticsStoreOptions;
import org.evochora.datapipeline.resources.analytics.DuckDbAnalyticsResource;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * The cleanup removes the analytics data of a run from the analytics store, beside the storage it
 * cleans as before.
 */
@Tag("integration")
@ExtendWith(LogWatchExtension.class)
class AnalyticsCleanerTest {

    private static final String OLD_RUN = "20260101-00000000-aaaaaaaa-0000-0000-0000-000000000001";
    private static final String NEW_RUN = "20260202-00000000-aaaaaaaa-0000-0000-0000-000000000002";

    @TempDir
    Path dir;

    private Path database() {
        return dir.resolve("analytics").resolve("analytics.duckdb");
    }

    private DuckDbAnalyticsResource store() {
        return new DuckDbAnalyticsResource("analytics-store", ConfigFactory.parseMap(
            AnalyticsStoreOptions.duckDb(database().toString(), dir.resolve("tmp"))));
    }

    private static TableDescription vitals() {
        return new TableDescription("vitals", "Living organisms.", TableKind.TIME_SERIES, 10,
            List.of(new TableDescription.Column("tick", "BIGINT", false, "The recorded tick.")));
    }

    /**
     * The configuration of the command: a storage directory, a database and topics that it is not
     * asked to clean, the analytics store, and a resource that holds no analytics data, configured
     * so that building it would fail.
     */
    private Config config() {
        return ConfigFactory.parseMap(Map.of(
            "shared.data-directory", dir.toString(),
            "shared.database.jdbcUrl", "jdbc:h2:" + dir.resolve("database").resolve("indexdb"),
            "shared.database.username", "sa",
            "shared.database.password", "",
            "node.processes.topic-broker.options.data-directory", dir.resolve("topic").toString(),
            "pipeline.resources.analytics-store", Map.of(
                "className", DuckDbAnalyticsResource.class.getName(),
                "options", AnalyticsStoreOptions.duckDb(database().toString(), dir.resolve("tmp"))),
            "pipeline.resources.tick-storage", Map.of(
                "className", "org.evochora.datapipeline.resources.storage.FileSystemStorageResource",
                "options", Map.of())));
    }

    private CleanupService.CleanupResult cleanup(boolean force, StringWriter output) throws Exception {
        return new CleanupService(config()).cleanup(OLD_RUN, false, true, false, false, true, force,
            new PrintWriter(output));
    }

    @Test
    void aRunOfTheAnalyticsStoreIsListedAndRemovedOnlyWithForce() throws Exception {
        try (DuckDbAnalyticsResource store = store()) {
            store.describeTable(OLD_RUN, vitals(), List.of());
            store.describeTable(NEW_RUN, vitals(), List.of());
        }
        Files.createDirectories(dir.resolve("storage").resolve(OLD_RUN));

        StringWriter preview = new StringWriter();
        CleanupService.CleanupResult previewed = cleanup(false, preview);

        assertThat(preview.toString()).contains("analytics.duckdb):")
            .contains("KEEP   " + NEW_RUN).contains("DELETE " + OLD_RUN).doesNotContain("tick-storage");
        assertThat(previewed.analytics()).containsOnlyKeys("analytics-store");
        assertThat(previewed.analytics().get("analytics-store")).isEqualTo(new CleanupService.AreaStats(1, 1));
        assertThat(previewed.storage()).isEqualTo(new CleanupService.AreaStats(0, 1));
        try (DuckDbAnalyticsResource store = store()) {
            assertThat(store.listRunIds()).containsExactlyInAnyOrder(OLD_RUN, NEW_RUN);
        }

        StringWriter execution = new StringWriter();
        cleanup(true, execution);

        assertThat(execution.toString()).contains("DELETE " + OLD_RUN + " (deleted)");
        try (DuckDbAnalyticsResource store = store()) {
            assertThat(store.listRunIds()).containsExactly(NEW_RUN);
        }
        assertThat(dir.resolve("storage").resolve(OLD_RUN)).doesNotExist();
    }

    @Test
    void withoutAnAnalyticsResourceTheAreaSaysThatNoneIsConfigured() throws Exception {
        Config config = config().withoutPath("pipeline.resources.analytics-store");
        StringWriter output = new StringWriter();

        CleanupService.CleanupResult result = new CleanupService(config)
            .cleanup(OLD_RUN, false, false, false, false, true, true, new PrintWriter(output));

        assertThat(result.analytics()).isEmpty();
        assertThat(output.toString()).contains("Analytics (none configured):");
    }
}
