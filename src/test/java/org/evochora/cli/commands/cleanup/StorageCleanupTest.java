package org.evochora.cli.commands.cleanup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;

import org.evochora.datapipeline.api.contracts.SimulationMetadata;
import org.evochora.cli.spi.CommandConfigurationException;
import org.evochora.datapipeline.api.resources.ResourceBuildException;
import org.evochora.datapipeline.resources.storage.FileSystemStorageConfigs;
import org.evochora.datapipeline.resources.storage.FileSystemStorageResource;
import org.evochora.datapipeline.utils.RunIds;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import com.typesafe.config.ConfigValueFactory;

/**
 * The cleanup lists and removes the runs of the storage through the storage resource its setting
 * {@code storage} names, and builds that resource only when the storage is among the areas it
 * cleans.
 */
@Tag("integration")
@ExtendWith(LogWatchExtension.class)
class StorageCleanupTest {

    private static final String OLD_RUN = RunIds.of(Instant.parse("2026-01-01T00:00:00Z"), "old-run");
    private static final String NEW_RUN = RunIds.of(Instant.parse("2026-02-02T00:00:00Z"), "new-run");

    @TempDir
    Path dir;

    private Path storageDirectory() {
        return dir.resolve("storage");
    }

    /** The storage resource the command is given, under {@code storage} in the directory of the test. */
    private Config storageEntry(Config settings) {
        return ConfigFactory.empty()
            .withValue("class-name", ConfigValueFactory.fromAnyRef(FileSystemStorageResource.class.getName()))
            .withValue("settings", settings.root());
    }

    /** The cleanup on the given storage entry, with its settings read as the command reads them. */
    private CleanupService service(Config storageEntry) {
        CleanupCommandSettings settings = CleanupCommandSettings.fromConfig("Command 'cleanup'", ConfigFactory.empty()
            .withValue("resources", ConfigFactory.empty().withValue("tick-storage", storageEntry.root()).root())
            .withValue("storage", ConfigValueFactory.fromAnyRef("tick-storage"))
            .withValue("data-directory", ConfigValueFactory.fromAnyRef(dir.toString()))
            .withValue("database", ConfigFactory.parseMap(Map.of(
                "jdbc-url", "jdbc:h2:" + dir.resolve("database").resolve("indexdb"),
                "username", "sa",
                "password", "")).root()));
        return new CleanupService(settings.resources(), settings.definitions(), settings.storage(), "Test storage",
            settings.dataDirectory(), settings.database());
    }

    private CleanupService.CleanupResult cleanStorage(String deletePattern, boolean force, StringWriter output)
            throws Exception {
        return service(storageEntry(FileSystemStorageConfigs.settings(storageDirectory())))
            .cleanup(deletePattern, false, true, false, false, false, force, new PrintWriter(output));
    }

    @Test
    void theRunsOfTheStorageAreListedAndRemovedWithTheEntriesOfTheirNamesOnlyWithForce() throws Exception {
        FileSystemStorageResource storage = new FileSystemStorageResource("tick-storage",
            FileSystemStorageConfigs.settings(storageDirectory()));
        storage.writeMetadata(SimulationMetadata.newBuilder().setSimulationRunId(OLD_RUN).setInitialSeed(1).build());
        storage.writeMetadata(SimulationMetadata.newBuilder().setSimulationRunId(NEW_RUN).setInitialSeed(1).build());
        storage.enterRunId("old-run", OLD_RUN);

        StringWriter preview = new StringWriter();
        CleanupService.CleanupResult previewed = cleanStorage(OLD_RUN, false, preview);

        assertThat(preview.toString()).contains("Storage (" + storageDirectory() + "):")
            .contains("KEEP   " + NEW_RUN).contains("DELETE " + OLD_RUN).doesNotContain("(deleted)");
        assertThat(previewed.storage()).isEqualTo(new CleanupService.AreaStats(1, 1));
        assertThat(storage.listRunIds()).containsExactlyInAnyOrder(OLD_RUN, NEW_RUN);

        StringWriter execution = new StringWriter();
        CleanupService.CleanupResult executed = cleanStorage(OLD_RUN, true, execution);

        assertThat(execution.toString()).contains("DELETE " + OLD_RUN + " (deleted)");
        assertThat(executed.storage()).isEqualTo(new CleanupService.AreaStats(1, 1));
        assertThat(storage.listRunIds()).containsExactly(NEW_RUN);
        assertThat(storage.findRunId("old-run")).isEmpty();
    }

    @Test
    void aStorageWhoseDirectoryDoesNotExistHoldsNoRunAndIsNotCreated() throws Exception {
        StringWriter output = new StringWriter();

        CleanupService.CleanupResult result = cleanStorage("*", true, output);

        assertThat(result.storage()).isEqualTo(new CleanupService.AreaStats(0, 0));
        assertThat(output.toString()).contains("Storage (" + storageDirectory() + "):");
        assertThat(storageDirectory()).doesNotExist();
    }

    @Test
    void theStorageIsNotBuiltWhenOnlyAnotherAreaIsCleaned() throws Exception {
        // Settings the storage cannot be built with: building it fails
        CleanupService service = service(storageEntry(ConfigFactory.empty()));

        CleanupService.CleanupResult result = service
            .cleanup("*", false, false, false, false, true, false, new PrintWriter(new StringWriter()));

        assertThat(result.storage()).isNull();
        assertThatThrownBy(() -> service
                .cleanup("*", false, true, false, false, false, false, new PrintWriter(new StringWriter())))
            .as("the storage is built when it is cleaned")
            .isInstanceOf(CommandConfigurationException.class)
            .hasMessageStartingWith("Test storage: Resource 'tick-storage': setting '")
            .hasCauseInstanceOf(ResourceBuildException.class);
    }
}
