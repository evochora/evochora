package org.evochora.cli.commands.node;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.List;

import org.evochora.cli.commands.CommandRun;
import org.evochora.cli.commands.TestCommandContext;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import picocli.CommandLine;

/**
 * Smoke tests for the {@code node} command group: which subcommands it carries, what its usage
 * text names, how it answers a call without a subcommand, when it prints the welcome message, how
 * the commands of its entries are built from the options, and that such a command lays its
 * settings and its switches over the configuration it reads its options from again.
 */
@Tag("unit")
class NodeCommandTest {

    /** Options of the node command for these tests; the storage is defined but never built. */
    static final String OPTIONS = """
        resources { tick-storage { className = "a.Storage", options {} } }
        storage = "tick-storage"
        profiles { sparse { sampling-interval = 10 }, full { sampling-interval = 1 } }
        node { processes { } }
        show-welcome-message = true
        switches {
          recording {
            description = "The recording profile the run is recorded with"
            sets = "shared.run.recording"
            choices { sparse { interval = 100 }, full { interval = 1 }, dense { interval = 5 } }
          }
          name { description = "The name of the run", sets = "shared.run.name" }
          quiet { description = "Logs only warnings", sets = "logging.default-level", value = "WARN" }
        }
        commands {
          show { description = "Shows the recorded runs", switches = [] }
          run { description = "Runs a simulation", switches = [recording, name, quiet] }
          check { description = "Checks the setup", switches = [name] }
        }
        help-order = [run, show]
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

    @Test
    void theHelpListsTheCommandsOfTheEntriesInTheOrderOfTheHelpThenResumeAndFork() {
        CommandRun run = CommandRun.of(command(OPTIONS), "--help");

        assertThat(run.exitCode()).isZero();
        List<String> commands = run.out().substring(run.out().indexOf("Commands:")).lines().skip(1)
            .takeWhile(line -> line.startsWith("  "))
            .map(String::strip)
            .toList();
        assertThat(commands).hasSize(5);
        assertThat(commands.get(0)).startsWith("run").endsWith("Runs a simulation");
        assertThat(commands.get(1)).startsWith("show").endsWith("Shows the recorded runs");
        assertThat(commands.get(2)).startsWith("check").endsWith("Checks the setup");
        assertThat(commands.get(3)).startsWith("resume");
        assertThat(commands.get(4)).startsWith("fork");
    }

    @Test
    void theHelpOfACommandListsItsSwitchesInTheOrderOfItsListWithTheirDescriptionsAndChoices() {
        CommandRun run = CommandRun.of(command(OPTIONS), "run", "--help");

        assertThat(run.exitCode()).isZero();
        String help = run.out();
        assertThat(help).contains("Runs a simulation")
            .contains("--recording=<recording>").contains("The recording profile the run is recorded with")
            .contains("One of: dense, full, sparse.")
            .contains("--name=<name>").contains("The name of the run")
            .contains("--quiet").doesNotContain("--quiet=").contains("Logs only warnings");
        String options = help.substring(help.indexOf("Runs a simulation"));
        assertThat(options.indexOf("--recording=")).isLessThan(options.indexOf("--name="));
        assertThat(options.indexOf("--name=")).isLessThan(options.indexOf("--quiet"));
    }

    @Test
    void aCommandWithoutSwitchesTakesNoOptionsButTheStandardOnes() {
        CommandLine show = new CommandLine(command(OPTIONS)).getSubcommands().get("show");

        assertThat(show.getCommandSpec().options())
            .filteredOn(option -> !option.usageHelp() && !option.versionHelp())
            .isEmpty();
    }

    @Test
    void aSwitchTheCommandDoesNotListIsAWrongCall() {
        CommandRun run = CommandRun.of(command(OPTIONS), "show", "--recording", "full");

        assertThat(run.exitCode()).isEqualTo(2);
        assertThat(run.err()).contains("Unknown option").contains("'--recording'").contains("Usage:");
    }

    @Test
    void aChoiceTheSwitchDoesNotHoldIsAWrongCall() {
        CommandRun run = CommandRun.of(command(OPTIONS), "run", "--recording", "medium");

        assertThat(run.exitCode()).isEqualTo(2);
        assertThat(run.err()).contains("Invalid value for option '--recording': 'medium' is not one of dense, full, sparse")
            .contains("Usage:");
    }

    @Test
    void aValueThatIsNoValueOfAConfigurationLineIsAWrongCall() {
        CommandRun run = CommandRun.of(command(OPTIONS), "run", "--name", "a,b");

        assertThat(run.exitCode()).isEqualTo(2);
        assertThat(run.err()).contains("Invalid value for option '--name': 'a,b' is no value of a configuration file")
            .contains("Usage:");
    }

    /**
     * A command of the test sets the option {@code storage} of the command {@code node} to a storage
     * that has no entry, and a switch sets it to another one: reading the options again with the
     * layer of the call fails for the storage the switch set, which ranks over the setting, before a
     * node is built.
     */
    @Test
    void aCommandOfItsOwnLaysItsSettingsAndItsSwitchesOverTheConfiguration() {
        String options = OPTIONS
            .replace("help-order = [run, show]", """
                help-order = [run, show]
                switches.where { description = "Where", sets = "commandline.commands.node.options.storage" }
                commands.elsewhere {
                  description = "Looks elsewhere"
                  switches = [where]
                  settings { commandline.commands.node.options.storage = "nowhere" }
                }
                """);

        CommandRun bySettings = CommandRun.of(command(options), "elsewhere");
        CommandRun bySwitch = CommandRun.of(command(options), "elsewhere", "--where", "somewhere");

        assertThat(bySettings.exitCode()).isEqualTo(1);
        assertThat(bySettings.err()).contains("Command 'node': setting 'storage' names 'nowhere', which is no entry of 'resources'");
        assertThat(bySwitch.exitCode()).isEqualTo(1);
        assertThat(bySwitch.err()).contains("Command 'node': setting 'storage' names 'somewhere', which is no entry of 'resources'");
    }
}
