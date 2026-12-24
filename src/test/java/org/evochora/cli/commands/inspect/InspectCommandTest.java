package org.evochora.cli.commands.inspect;

import static org.assertj.core.api.Assertions.assertThat;

import org.evochora.cli.commands.CommandRun;
import org.evochora.cli.commands.TestCommandContext;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import picocli.CommandLine;

/**
 * Smoke tests for the inspect command: its subcommand, its help, how it answers a call without a
 * subcommand, and a {@code --storage} that names no resource of the command's settings.
 */
@Tag("unit")
public class InspectCommandTest {

    /** Settings of the inspect command whose storage is defined but never built. */
    private static final String SETTINGS = """
        resources { tick-storage { class-name = "a.Storage", settings {} } }
        storage = "tick-storage"
        """;

    private static InspectCommand command(String settings) {
        return new InspectCommand(TestCommandContext.withSettings("inspect", settings));
    }

    @Test
    void testCommandParses() {
        CommandLine cmdLine = new CommandLine(command(SETTINGS));

        assertThat(cmdLine.getCommandName()).isEqualTo("inspect");
    }

    @Test
    void testHasStorageSubcommand() {
        CommandLine inspectCmd = new CommandLine(command(SETTINGS));

        assertThat(inspectCmd.getSubcommands()).containsKey("storage");
    }

    @Test
    void testHelpOutput() {
        CommandRun run = CommandRun.of(command(SETTINGS), "--help");

        String output = run.out() + run.err();
        assertThat(output).contains("inspect");
        assertThat(output).contains("storage");
    }

    @Test
    void testStorageSubcommandHelpOutput() {
        CommandRun run = CommandRun.of(command(SETTINGS), "storage", "--help");

        String output = run.out() + run.err();
        assertThat(output).contains("storage");
        assertThat(output).contains("--run");
    }

    @Test
    void withoutASubcommandTheCallIsWrong() {
        CommandRun run = CommandRun.of(command(SETTINGS));

        assertThat(run.exitCode()).isEqualTo(2);
        assertThat(run.err()).contains("Missing required subcommand");
    }

    @Test
    void aStorageTheResourcesDoNotDefineIsAWrongCall() {
        CommandRun run = CommandRun.of(command(SETTINGS), "storage", "-r", "no-run", "-t", "1", "--storage", "missing");

        assertThat(run.exitCode()).isEqualTo(2);
        assertThat(run.err()).contains("--storage: Resource 'missing' is not configured");
    }
}
