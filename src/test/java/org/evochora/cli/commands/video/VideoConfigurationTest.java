package org.evochora.cli.commands.video;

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
 * The video commands read the storage the settings of the command {@code video} define: the one
 * {@code --storage} names, or else the one the setting {@code storage} names.
 */
@Tag("integration")
class VideoConfigurationTest {

    @TempDir
    Path dir;

    /**
     * The storage the renderer is pointed at exists only in the settings of the command: had the
     * renderer read anything else, it would not find the storage instead of finding no run in it.
     */
    @Test
    void aVideoCommandReadsTheConfigurationTheRootCommandNames() throws Exception {
        CommandRun run = CommandRun.of(command(), "exact", "--storage", "video-test-storage");

        assertThat(run.exitCode()).isEqualTo(1);
        assertThat(run.err())
            .contains("No simulation runs found.")
            .doesNotContain("not configured");
    }

    /**
     * The storage of the setting cannot be built, so reading it shows in the error, with the
     * message of the resource that cannot be built.
     */
    @Test
    void withoutStorageAVideoCommandReadsTheStorageOfTheSetting() throws Exception {
        CommandRun run = CommandRun.of(command(), "exact");

        assertThat(run.exitCode()).isEqualTo(1);
        assertThat(run.err()).contains("Command 'video', setting 'storage': "
            + "Resource 'unbuildable-storage': setting 'class-name' names 'org.evochora.NoSuchStorage', which is not found");
    }

    @Test
    void aStorageWithoutTheInterfaceIsReportedWithWhereItsNameComesFrom() throws Exception {
        CommandRun ofTheSetting = CommandRun.of(command("any-queue"), "exact");

        assertThat(ofTheSetting.exitCode()).isEqualTo(1);
        assertThat(ofTheSetting.err()).contains(
            "Command 'video', setting 'storage': Resource 'any-queue': does not implement IBatchStorageRead");

        CommandRun ofTheCall = CommandRun.of(command(), "exact", "--storage", "any-queue");

        assertThat(ofTheCall.exitCode()).isEqualTo(1);
        assertThat(ofTheCall.err()).contains("--storage: Resource 'any-queue': does not implement IBatchStorageRead");
    }

    private RenderVideoCommand command() throws IOException {
        return command("unbuildable-storage");
    }

    private RenderVideoCommand command(String storage) throws IOException {
        String storageSettings = FileSystemStorageConfigs.block(Files.createDirectories(dir.resolve("storage")));
        return new RenderVideoCommand(TestCommandContext.withSettings("video", """
            resources {
              any-queue { class-name = "org.evochora.datapipeline.resources.queues.NullQueue", settings {} }
              unbuildable-storage { class-name = "org.evochora.NoSuchStorage", settings {} }
              faulty-entry-never-read { colour = red }
              video-test-storage {
                class-name = "org.evochora.datapipeline.resources.storage.FileSystemStorageResource"
                settings = %s
              }
            }
            storage = "%s"
            """.formatted(storageSettings, storage)));
    }
}
