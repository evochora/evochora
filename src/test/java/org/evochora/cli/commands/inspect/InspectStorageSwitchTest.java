package org.evochora.cli.commands.inspect;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.evochora.cli.commands.CommandRun;
import org.evochora.cli.commands.TestCommandContext;
import org.evochora.datapipeline.resources.storage.FileSystemStorageConfigs;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The storage {@code inspect storage} reads is the one {@code --storage} names, or else the one the
 * command's setting {@code storage} names. The storage of the setting cannot be built, and the
 * other one lies in a temporary directory and holds no run, so which one was read shows in the
 * error. A third entry of {@code resources} cannot be read at all, and the command never reads it.
 */
@Tag("integration")
class InspectStorageSwitchTest {

    @TempDir
    Path dir;

    @Test
    void withoutStorageTheStorageOfTheSettingIsRead() throws IOException {
        CommandRun run = CommandRun.of(command(), "storage", "-r", "no-run", "-t", "1");

        assertThat(run.exitCode()).isEqualTo(1);
        assertThat(run.err()).contains("Command 'inspect', setting 'storage': "
                + "Resource 'unbuildable-storage': setting 'class-name' names 'org.evochora.NoSuchStorage', which is not found");
    }

    @Test
    void aStorageThatCannotBeBuiltIsReportedInOneLineWithoutAStackTrace() throws IOException {
        CommandRun run = CommandRun.of(command(), "storage", "-r", "no-run", "-t", "1");

        assertThat(run.exitCode()).isEqualTo(1);
        assertThat(run.err().strip())
            .isEqualTo("Command 'inspect', setting 'storage': "
                + "Resource 'unbuildable-storage': setting 'class-name' names 'org.evochora.NoSuchStorage', which is not found");
    }

    @Test
    void storageNamesTheStorageThatIsRead() throws IOException {
        CommandRun run = CommandRun.of(command(), "storage", "-r", "no-run", "-t", "1", "--storage", "other-storage");

        assertThat(run.exitCode()).isEqualTo(1);
        assertThat(run.err()).contains("Metadata not found for run no-run").doesNotContain("unbuildable-storage");
    }

    @Test
    void aStorageOfTheSettingWithoutTheInterfaceIsReportedWithTheSettingThatNamesIt() throws IOException {
        CommandRun run = CommandRun.of(command("any-queue"), "storage", "-r", "no-run", "-t", "1");

        assertThat(run.exitCode()).isEqualTo(1);
        assertThat(run.err().strip()).isEqualTo(
            "Command 'inspect', setting 'storage': Resource 'any-queue': does not implement IBatchStorageRead");
    }

    @Test
    void aStorageOfTheCallWithoutTheInterfaceIsReportedWithTheSwitch() throws IOException {
        CommandRun run = CommandRun.of(command(), "storage", "-r", "no-run", "-t", "1", "--storage", "any-queue");

        assertThat(run.exitCode()).isEqualTo(1);
        assertThat(run.err().strip()).isEqualTo("--storage: Resource 'any-queue': does not implement IBatchStorageRead");
    }

    @Test
    void aStorageThatLacksASettingIsReportedWithWhereItsNameComesFrom() throws IOException {
        CommandRun run = CommandRun.of(command("incomplete-storage"), "storage", "-r", "no-run", "-t", "1");

        assertThat(run.exitCode()).isEqualTo(1);
        assertThat(run.err().strip()).isEqualTo("Command 'inspect', setting 'storage': Resource 'incomplete-storage': "
            + "setting 'root-directory' is missing");
    }

    private InspectCommand command() throws IOException {
        return command("unbuildable-storage");
    }

    private InspectCommand command(String storage) throws IOException {
        String storageSettings = FileSystemStorageConfigs.block(Files.createDirectories(dir.resolve("storage")));
        return new InspectCommand(TestCommandContext.withSettings("inspect", """
            resources {
              any-queue { class-name = "org.evochora.datapipeline.resources.queues.NullQueue", settings {} }
              incomplete-storage {
                class-name = "org.evochora.datapipeline.resources.storage.FileSystemStorageResource", settings {}
              }
              unbuildable-storage { class-name = "org.evochora.NoSuchStorage", settings {} }
              faulty-entry-never-read { colour = red }
              other-storage {
                class-name = "org.evochora.datapipeline.resources.storage.FileSystemStorageResource"
                settings = %s
              }
            }
            storage = "%s"
            """.formatted(storageSettings, storage)));
    }
}
