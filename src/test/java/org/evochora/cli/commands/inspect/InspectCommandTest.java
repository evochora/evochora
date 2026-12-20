package org.evochora.cli.commands.inspect;

import static org.assertj.core.api.Assertions.assertThat;

import org.evochora.cli.commands.CommandRun;
import org.evochora.cli.commands.TestCommandContext;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import picocli.CommandLine;

/**
 * Smoke tests for the inspect command: its subcommand, its help, how it answers a call without a
 * subcommand, and a {@code --storage} that names no resource of the command's options.
 */
@Tag("unit")
public class InspectCommandTest {

    /** Options of the inspect command whose storage is defined but never built. */
    private static final String OPTIONS = """
        resources { tick-storage { className = "a.Storage", options {} } }
        storage = "tick-storage"
        """;

    private static InspectCommand command(String options) {
        return new InspectCommand(TestCommandContext.withOptions("inspect", options));
    }

    @Test
    void testCommandParses() {
        CommandLine cmdLine = new CommandLine(command(OPTIONS));

        assertThat(cmdLine.getCommandName()).isEqualTo("inspect");
    }

    @Test
    void testHasStorageSubcommand() {
        CommandLine inspectCmd = new CommandLine(command(OPTIONS));

        assertThat(inspectCmd.getSubcommands()).containsKey("storage");
    }

    @Test
    void testHelpOutput() {
        CommandRun run = CommandRun.of(command(OPTIONS), "--help");

        String output = run.out() + run.err();
        assertThat(output).contains("inspect");
        assertThat(output).contains("storage");
    }

    @Test
    void testStorageSubcommandHelpOutput() {
        CommandRun run = CommandRun.of(command(OPTIONS), "storage", "--help");

        String output = run.out() + run.err();
        assertThat(output).contains("storage");
        assertThat(output).contains("--run");
    }

    @Test
    void withoutASubcommandTheCallIsWrong() {
        CommandRun run = CommandRun.of(command(OPTIONS));

        assertThat(run.exitCode()).isEqualTo(2);
        assertThat(run.err()).contains("Missing required subcommand");
    }

    @Test
    void aStorageTheResourcesDoNotDefineIsAWrongCall() {
        CommandRun run = CommandRun.of(command(OPTIONS), "storage", "-r", "no-run", "-t", "1", "--storage", "missing");

        assertThat(run.exitCode()).isEqualTo(2);
        assertThat(run.err()).contains("--storage: Resource 'missing' is not configured");
    }
}
