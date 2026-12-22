package org.evochora.cli.commands.node;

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
 * The storage in which {@code node resume} and {@code node fork} look for a run is the one
 * {@code --storage} names, or else the one the setting {@code storage} names. The storage of the
 * setting holds no run, so each call ends at the lookup, before a node is built; a name the setting
 * {@code resources} does not define is a wrong call. Only the entry of the storage is read: an entry
 * of {@code resources} that cannot be read at all never stops a call that does not name it.
 */
@Tag("integration")
class NodeStorageSwitchTest {

    @TempDir
    Path dir;

    @Test
    void resumeWithoutStorageLooksInTheStorageOfTheSetting() throws IOException {
        CommandRun run = CommandRun.of(nodeCommand(), "resume");

        assertThat(run.exitCode()).isEqualTo(1);
        assertThat(run.err()).contains("Storage resource 'node-test-storage' holds no simulation run");
    }

    @Test
    void forkWithoutStorageLooksInTheStorageOfTheSetting() throws IOException {
        CommandRun run = CommandRun.of(nodeCommand(), "fork", "--from", "0", "--to", "10");

        assertThat(run.exitCode()).isEqualTo(1);
        assertThat(run.err()).contains("Storage resource 'node-test-storage' holds no simulation run");
    }

    @Test
    void resumeWithStorageLooksInTheStorageItNames() throws IOException {
        CommandRun run = CommandRun.of(nodeCommand(), "resume", "--storage", "other-storage");

        assertThat(run.exitCode()).isEqualTo(1);
        assertThat(run.err()).contains("Storage resource 'other-storage' holds no simulation run");
    }

    @Test
    void aStorageTheResourcesDoNotDefineIsAWrongCall() throws IOException {
        CommandRun run = CommandRun.of(nodeCommand(), "fork", "--from", "0", "--to", "10", "--storage", "missing");

        assertThat(run.exitCode()).isEqualTo(2);
        assertThat(run.err()).contains("--storage: Resource 'missing' is not configured")
            .contains("node-test-storage, other-storage");
    }

    @Test
    void aStorageThatCannotBeBuiltIsReportedByItsName() throws IOException {
        CommandRun run = CommandRun.of(nodeCommand(), "resume", "--storage", "unbuildable-storage");

        assertThat(run.exitCode()).isEqualTo(1);
        assertThat(run.err())
            .contains("resource 'unbuildable-storage' cannot be built: class org.evochora.NoSuchStorage is not found");
    }

    /**
     * A node command whose two storages lie in the temporary directory and hold no run, beside a
     * storage that cannot be built and an entry that cannot be read.
     */
    private NodeCommand nodeCommand() throws IOException {
        return new NodeCommand(TestCommandContext.withSettings("node", """
            resources {
              node-test-storage { className = "%1$s", settings = %2$s }
              other-storage { className = "%1$s", settings = %3$s }
              unbuildable-storage { className = "org.evochora.NoSuchStorage", settings {} }
              faulty-entry-never-read { colour = red }
            }
            storage = "node-test-storage"
            profiles { sparse {} }
            node { processes {} }
            show-welcome-message = false
            switches {}
            commands {}
            help-order = []
            """.formatted("org.evochora.datapipeline.resources.storage.FileSystemStorageResource",
                storageSettings("storage"), storageSettings("other"))));
    }

    private String storageSettings(String name) throws IOException {
        return FileSystemStorageConfigs.block(Files.createDirectories(dir.resolve(name)));
    }
}
