package org.evochora.cli.commands.cleanup;

import static org.assertj.core.api.Assertions.assertThat;

import org.evochora.cli.commands.CommandRun;
import org.evochora.cli.commands.TestCommandContext;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import picocli.CommandLine;

/**
 * Smoke tests for the cleanup command.
 * Tests command parsing and validation.
 * <p>
 * The command is built from settings of the test; none of the calls here reaches the data directory
 * or the database they name, nor builds the storage, whose class does not exist.
 */
@Tag("unit")
public class CleanupCommandTest {

    private static final String SETTINGS = """
        resources { tick-storage { class-name = "org.example.NoStorage", settings { } } }
        storage = "tick-storage"
        data-directory = "/no/such/directory"
        database { jdbc-url = "jdbc:h2:mem:cleanup-command-test", username = "sa", password = "" }
        """;

    private static CleanupCommand command() {
        return new CleanupCommand(TestCommandContext.withSettings("cleanup", SETTINGS));
    }

    @Test
    void testCommandParses() {
        CommandLine cmdLine = new CommandLine(command());

        assertThat(cmdLine.getCommandName()).isEqualTo("cleanup");
    }

    @Test
    void testHelpOutput() {
        CommandRun run = CommandRun.of(command(), "--help");

        String output = run.out() + run.err();
        assertThat(output).contains("cleanup");
        assertThat(output).contains("--keep");
        assertThat(output).contains("--delete");
        assertThat(output).contains("--force");
        assertThat(output).contains("--compact");
        assertThat(output).contains("--analytics");
    }

    @Test
    void testRequiresPatternOrCompact() {
        // Run without any pattern - a wrong call
        CommandRun run = CommandRun.of(command());

        assertThat(run.exitCode()).isEqualTo(2);
        assertThat(run.err()).contains("--keep").contains("--delete").contains("--compact");
    }

    @Test
    void compactWithoutForceOnlyPreviews() {
        CommandRun run = CommandRun.of(command(), "--compact");

        assertThat(run.exitCode()).isEqualTo(0);
        assertThat(run.out()).contains("Would compact the database").doesNotContain("Compacting");
    }

    @Test
    void testMutuallyExclusivePatterns() {
        // Both --keep and --delete should fail
        CommandRun run = CommandRun.of(command(), "--keep", "run-*", "--delete", "run-*");

        assertThat(run.exitCode()).isNotEqualTo(0);
    }

    /** {@code cleanup} has no switch that names a storage, so its name always comes from the setting. */
    @Test
    void aStorageWithoutTheInterfaceIsReportedWithTheSettingThatNamesIt() {
        CommandRun run = CommandRun.of(new CleanupCommand(TestCommandContext.withSettings("cleanup", """
            resources { any-queue { class-name = "org.evochora.datapipeline.resources.queues.NullQueue", settings {} } }
            storage = any-queue
            data-directory = "/no/such/directory"
            database { jdbc-url = "jdbc:h2:mem:unused", username = sa, password = "" }
            """)), "--delete", "x", "--storage");

        assertThat(run.exitCode()).isEqualTo(1);
        assertThat(run.err().strip()).isEqualTo(
            "Error: Command 'cleanup', setting 'storage': Resource 'any-queue': does not implement IRunCleanup");
    }
}
