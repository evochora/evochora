package org.evochora.cli.commands.inspect;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.evochora.cli.commands.CommandRun;
import org.evochora.cli.commands.TestCommandContext;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The storage {@code inspect storage} reads is the one {@code --storage} names, or else the one the
 * command's option {@code storage} names. The storage of the option cannot be built, and the other
 * one lies in a temporary directory and holds no run, so which one was read shows in the error.
 */
@Tag("integration")
class InspectStorageSwitchTest {

    @TempDir
    Path dir;

    @Test
    void withoutStorageTheStorageOfTheOptionIsRead() throws IOException {
        CommandRun run = CommandRun.of(command(), "storage", "-r", "no-run", "-t", "1");

        assertThat(run.exitCode()).isEqualTo(1);
        assertThat(run.err()).contains("Failed to create resource 'unbuildable-storage'");
    }

    @Test
    void storageNamesTheStorageThatIsRead() throws IOException {
        CommandRun run = CommandRun.of(command(), "storage", "-r", "no-run", "-t", "1", "--storage", "other-storage");

        assertThat(run.exitCode()).isEqualTo(1);
        assertThat(run.err()).contains("Metadata not found for run no-run").doesNotContain("unbuildable-storage");
    }

    private InspectCommand command() throws IOException {
        String directory = Files.createDirectories(dir.resolve("storage")).toString().replace("\\", "/");
        return new InspectCommand(TestCommandContext.withOptions("inspect", """
            resources {
              unbuildable-storage { className = "org.evochora.NoSuchStorage" }
              other-storage {
                className = "org.evochora.datapipeline.resources.storage.FileSystemStorageResource"
                options { rootDirectory = "%s" }
              }
            }
            storage = "unbuildable-storage"
            """.formatted(directory)));
    }
}
