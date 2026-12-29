package org.evochora.cli.commands.cleanup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import org.evochora.datapipeline.api.analytics.ManifestEntry;
import org.evochora.datapipeline.api.analytics.TableDescription;
import org.evochora.datapipeline.api.analytics.TableKind;
import org.evochora.datapipeline.resources.analytics.AnalyticsStoreSettings;
import org.evochora.datapipeline.resources.analytics.DuckDbAnalyticsResource;
import org.evochora.datapipeline.resources.storage.FileSystemStorageConfigs;
import org.evochora.datapipeline.resources.storage.FileSystemStorageResource;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.evochora.datapipeline.api.resources.IResourceInitializer;
import org.evochora.datapipeline.api.resources.IRunCleanup;
import org.evochora.datapipeline.api.resources.RecordingResource;
import org.evochora.datapipeline.api.resources.ResourceBuildException;
import org.evochora.datapipeline.api.resources.analytics.IAnalyticsDataWriter;
import org.evochora.datapipeline.api.resources.database.dto.TickRange;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import com.typesafe.config.ConfigValueFactory;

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
            AnalyticsStoreSettings.duckDb(database().toString(), dir.resolve("tmp"))));
    }

    private static TableDescription vitals() {
        return new TableDescription("vitals", "Living organisms.", TableKind.TIME_SERIES, 10,
            List.of(new TableDescription.Column("tick", "BIGINT", false, "The recorded tick.")));
    }

    /**
     * The resources of the pipeline the command is given: the analytics store, and the storage, a
     * resource that holds no analytics data, under {@code storage} in the directory of the test.
     */
    private Config resources() {
        return ConfigFactory.parseMap(Map.of(
            "analytics-store", Map.of(
                "class-name", DuckDbAnalyticsResource.class.getName(),
                "settings", AnalyticsStoreSettings.duckDb(database().toString(), dir.resolve("tmp")))))
            .withValue("tick-storage", ConfigFactory.empty()
                .withValue("class-name", ConfigValueFactory.fromAnyRef(FileSystemStorageResource.class.getName()))
                .withValue("settings", FileSystemStorageConfigs.settings(dir.resolve("storage")).root())
                .root());
    }

    /** The database the command is pointed at; it is not asked to clean it. */
    private Config databaseBlock() {
        return ConfigFactory.parseMap(Map.of(
            "jdbc-url", "jdbc:h2:" + dir.resolve("database").resolve("indexdb"),
            "username", "sa",
            "password", ""));
    }

    /** The cleanup on the given resources, with its settings read as the command reads them. */
    private CleanupService service(Config resources) {
        CleanupCommandSettings settings = CleanupCommandSettings.fromConfig("Command 'cleanup'", ConfigFactory.empty()
            .withValue("resources", resources.root())
            .withValue("storage", ConfigValueFactory.fromAnyRef("tick-storage"))
            .withValue("data-directory", ConfigValueFactory.fromAnyRef(dir.toString()))
            .withValue("database", databaseBlock().root()));
        return new CleanupService(settings.resources(), settings.definitions(), settings.storage(), "Test storage", settings.dataDirectory(),
            settings.database());
    }

    private CleanupService.CleanupResult cleanup(boolean force, StringWriter output) throws Exception {
        return service(resources())
            .cleanup(OLD_RUN, false, true, false, false, true, force, new PrintWriter(output));
    }

    @Test
    void aRunOfTheAnalyticsStoreIsListedAndRemovedOnlyWithForce() throws Exception {
        try (DuckDbAnalyticsResource store = store()) {
            store.describeTable(OLD_RUN, vitals(), List.of());
            store.describeTable(NEW_RUN, vitals(), List.of());
        }
        Files.createDirectories(dir.resolve("storage").resolve("runs").resolve(OLD_RUN));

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
        assertThat(dir.resolve("storage").resolve("runs").resolve(OLD_RUN)).doesNotExist();
    }

    @Test
    void aResourceWhoseClassIsNotFoundIsReportedWithTheMessageOfAResourceThatCannotBeBuilt() {
        Config resources = ConfigFactory.parseString("missing { class-name = org.example.NoResource, settings {} }")
            .withFallback(resources());

        assertThatThrownBy(() -> service(resources)
                .cleanup(OLD_RUN, false, false, false, false, true, false, new PrintWriter(new StringWriter())))
            .isInstanceOf(ResourceBuildException.class)
            .hasMessage("Resource 'missing': setting 'class-name' names 'org.example.NoResource', which is not found");
    }

    /** An analytics store that holds nothing and records that it was closed. */
    public static class CloseRecordingStore extends RecordingResource implements IAnalyticsDataWriter, IRunCleanup, AutoCloseable {
        static final List<String> CLOSED = new CopyOnWriteArrayList<>();

        public CloseRecordingStore(String name, Config settings) {
            super(name, settings);
        }

        @Override
        public void describeTable(String runId, TableDescription table, List<ManifestEntry> cards) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void replaceRows(String runId, String tableId, List<TickRange> tickRanges, List<Object[]> rows) {
            throw new UnsupportedOperationException();
        }

        @Override
        public String getLocation() {
            return "nowhere";
        }

        @Override
        public List<String> listRunIds() {
            return List.of();
        }

        @Override
        public void deleteRun(String runId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void close() {
            CLOSED.add(getResourceName());
        }
    }

    @Test
    void anAnalyticsResourceBuiltBeforeOneThatCannotBeBuiltIsClosed() {
        CloseRecordingStore.CLOSED.clear();
        Config resources = ConfigFactory.parseString("analytics-store.class-name = \"" + CloseRecordingStore.class.getName()
                + "\", missing { class-name = org.example.NoResource, settings {} }")
            .withFallback(resources());

        assertThatThrownBy(() -> service(resources)
                .cleanup(OLD_RUN, false, false, false, false, true, false, new PrintWriter(new StringWriter())))
            .isInstanceOf(ResourceBuildException.class);
        assertThat(CloseRecordingStore.CLOSED).containsExactly("analytics-store");
    }

    /** An initializer that fails when it runs. */
    public static class FailingInitializer implements IResourceInitializer {
        @Override
        public void initialize(Config settings) {
            throw new IllegalStateException("test-induced initializer failure");
        }
    }

    /** The initializer runs before the class is loaded: its failure is reported, and not the missing class. */
    @Test
    void theInitializerOfAResourceRunsBeforeItsClassIsLoaded() {
        Config resources = ConfigFactory.parseString("missing { class-name = org.example.NoResource, settings {}, init { class-name = \""
                + FailingInitializer.class.getName() + "\", settings {} } }")
            .withFallback(resources());

        assertThatThrownBy(() -> service(resources)
                .cleanup(OLD_RUN, false, false, false, false, true, false, new PrintWriter(new StringWriter())))
            .isInstanceOf(ResourceBuildException.class)
            .hasMessage("Resource 'missing': initializer: test-induced initializer failure");
    }

    @Test
    void withoutAnAnalyticsResourceTheAreaSaysThatNoneIsConfigured() throws Exception {
        Config resources = resources().withoutPath("analytics-store");
        StringWriter output = new StringWriter();

        CleanupService.CleanupResult result = service(resources)
            .cleanup(OLD_RUN, false, false, false, false, true, true, new PrintWriter(output));

        assertThat(result.analytics()).isEmpty();
        assertThat(output.toString()).contains("Analytics (none configured):");
    }
}
