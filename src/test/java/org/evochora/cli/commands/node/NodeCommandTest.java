package org.evochora.cli.commands.node;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.PrintWriter;
import java.io.StringWriter;

import org.evochora.cli.commands.CommandRun;
import org.evochora.cli.commands.TestCommandContext;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import picocli.CommandLine;

/**
 * Smoke tests for the {@code node} command group: which subcommands it carries, what its usage
 * text names, how it answers a call without a subcommand, and when it prints the welcome message.
 */
@Tag("unit")
class NodeCommandTest {

    /** Options of the node command for these tests; the storage is defined but never built. */
    static final String OPTIONS = """
        resources { tick-storage { className = "a.Storage" } }
        storage = "tick-storage"
        profiles { sparse { samplingInterval = 10 }, sampled { samplingInterval = 2 } }
        node { processes { } }
        show-welcome-message = true
        """;

    private static NodeCommand command(String options) {
        return new NodeCommand(TestCommandContext.withOptions("node", options));
    }

    @Test
    void nodeCarriesAllFourSubcommands() {
        CommandLine nodeCommand = new CommandLine(command(OPTIONS));

        assertThat(nodeCommand.getSubcommands()).containsKeys("run", "resume", "fork", "show");
    }

    @Test
    void usageListsAllFourSubcommands() {
        CommandRun run = CommandRun.of(command(OPTIONS), "--help");

        String output = run.out() + run.err();
        assertThat(output).contains("run").contains("resume").contains("fork").contains("show");
    }

    @Test
    void withoutASubcommandTheCallIsWrong() {
        CommandRun run = CommandRun.of(command(OPTIONS));

        assertThat(run.exitCode()).isEqualTo(2);
        assertThat(run.err()).contains("Missing required subcommand").contains("resume");
    }

    @Test
    void theWelcomeMessageIsPrintedWhereTheOptionAndTheConsoleAskForIt() {
        assertThat(welcome(TestCommandContext.withOptions("node", OPTIONS))).contains("Welcome to...");
        assertThat(welcome(TestCommandContext.withOptions("node", OPTIONS).readByMachine())).isEmpty();
        assertThat(welcome(TestCommandContext.withOptions("node",
            OPTIONS.replace("show-welcome-message = true", "show-welcome-message = false")))).isEmpty();
    }

    /** What the command prints as its welcome message, through the output PicoCLI gives it. */
    private static String welcome(TestCommandContext context) {
        NodeCommand command = new NodeCommand(context);
        StringWriter out = new StringWriter();
        new CommandLine(command).setOut(new PrintWriter(out, true));
        command.showWelcomeMessage();
        return out.toString();
    }
}
