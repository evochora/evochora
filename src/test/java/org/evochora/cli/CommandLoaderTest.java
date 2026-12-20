package org.evochora.cli;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.concurrent.Callable;

import org.evochora.cli.spi.CommandConfigurationException;
import org.evochora.cli.spi.ICommand;
import org.evochora.cli.spi.ICommandContext;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

import picocli.CommandLine;
import picocli.CommandLine.Command;

/**
 * Tests that the {@link CommandLoader} builds the commands the entries of a block
 * {@code commandline} name, registers each under the name of its entry in the order of the help,
 * and reports a fault naming the entry and the class. The block is written in each test, and the
 * commands are classes of the test sources.
 */
@Tag("unit")
class CommandLoaderTest {

    /** The root command the loader registers the commands with. */
    @Command(name = "root")
    static class Root implements Callable<Integer> {
        @Override
        public Integer call() {
            return 0;
        }
    }

    /** A command without the constructor that takes an {@link ICommandContext}. */
    @Command(name = "lacking")
    public static class WithoutContextConstructor implements ICommand {
        @Override
        public Integer call() {
            return 0;
        }
    }

    private static String probe(String name, String greeting) {
        return name + " { className = \"" + ProbeCommand.class.getName() + "\", options { greeting = " + greeting + " } }";
    }

    private static Config commandline(String commands, String helpOrder) {
        return ConfigFactory.parseString("commands { " + commands + " }\nhelp-order = " + helpOrder);
    }

    /** Gives every entry a context with its name and options; nothing lays settings over them here. */
    private static ICommandContext context(String name, Config options) {
        return new ICommandContext() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public Config options() {
                return options;
            }

            @Override
            public String optionsPath() {
                return "commandline." + CommandLineOptions.optionsPathOf(name);
            }

            @Override
            public Config optionsWith(Config overrides) {
                throw new UnsupportedOperationException("no settings are laid over the options in these tests");
            }

            @Override
            public boolean consoleReadByPeople() {
                return true;
            }
        };
    }

    private static CommandLine load(Config commandline) {
        CommandLine root = new CommandLine(new Root());
        new CommandLoader(commandline, CommandLoaderTest::context).registerCommands(root);
        return root;
    }

    @Test
    void aCommandIsRegisteredUnderTheNameOfItsEntryAndReceivesItsOptions() {
        CommandLine root = load(commandline(probe("renamed", "hello"), "[renamed]"));

        CommandLine renamed = root.getSubcommands().get("renamed");
        assertThat(renamed.getCommandName()).isEqualTo("renamed");
        StringWriter out = new StringWriter();
        root.setOut(new PrintWriter(out, true));
        assertThat(root.execute("renamed")).isZero();
        assertThat(out.toString()).isEqualTo("greeting=hello" + System.lineSeparator());
        assertThat(root.getSubcommands()).doesNotContainKey("probe");
    }

    @Test
    void theCommandsFollowTheHelpOrderThenTheOthersAlphabeticallyThenHelp() {
        CommandLine root = load(commandline(
            probe("alpha", "a") + "\n" + probe("zeta", "z") + "\n" + probe("mid", "m") + "\n" + probe("beta", "b"),
            "[zeta, beta]"));

        assertThat(root.getSubcommands().keySet()).containsExactly("zeta", "beta", "alpha", "mid", "help");
    }

    @Test
    void aNameInHelpOrderWithoutAnEntryIsAFault() {
        assertThatThrownBy(() -> load(commandline(probe("alpha", "a"), "[alpha, omega]")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("Command line: setting 'help-order' names 'omega', which has no entry under commands");
    }

    @Test
    void aNameTwiceInHelpOrderIsAFault() {
        assertThatThrownBy(() -> load(commandline(probe("alpha", "a"), "[alpha, alpha]")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Command line: setting 'help-order' names 'alpha' twice");
    }

    @Test
    void anUnknownClassIsAFault() {
        assertThatThrownBy(() -> load(commandline("broken { className = \"org.evochora.NoSuchCommand\", options {} }", "[]")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Command 'broken' (org.evochora.NoSuchCommand) cannot be loaded: the class is not found");
    }

    @Test
    void aClassThatIsNoCommandIsAFault() {
        assertThatThrownBy(() -> load(commandline("text { className = \"java.lang.String\", options {} }", "[]")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Command 'text' (java.lang.String) is no command: the class does not implement "
                + ICommand.class.getName());
    }

    @Test
    void aClassWithoutTheConstructorIsAFault() {
        String className = WithoutContextConstructor.class.getName();

        assertThatThrownBy(() -> load(commandline("lacking { className = \"" + className + "\", options {} }", "[]")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Command 'lacking' (" + className + ") cannot be built: the class has no public constructor"
                + " that takes an " + ICommandContext.class.getName());
    }

    @Test
    void aKeyAnEntryDoesNotKnowIsAFault() {
        assertThatThrownBy(() -> load(commandline(
                "probe { className = \"" + ProbeCommand.class.getName() + "\", options { greeting = hi }, description = x }",
                "[]")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("Command 'probe': unknown setting 'description' (");
    }

    @Test
    void anEntryWithoutOptionsIsAFault() {
        assertThatThrownBy(() -> load(commandline("probe { className = \"" + ProbeCommand.class.getName() + "\" }", "[]")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Command 'probe': setting 'options' is missing");
    }

    @Test
    void aCommandWhoseOptionsAreFaultyReportsItsFault() {
        assertThatThrownBy(() -> load(commandline(
                "probe { className = \"" + ProbeCommand.class.getName() + "\", options { salutation = hi } }", "[]")))
            .isInstanceOf(CommandConfigurationException.class)
            .hasMessageStartingWith("Command 'probe': unknown setting 'salutation' (");
    }

    @Test
    void theOptionsOfAnEntryAreReadAsTheLoaderReadsThem() {
        Config commandline = commandline(probe("probe", "hello"), "[probe]");

        assertThat(CommandLoader.optionsOf(commandline, "probe").getString("greeting")).isEqualTo("hello");
        assertThatThrownBy(() -> CommandLoader.optionsOf(commandline, "other"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Command line: setting 'commands.other' is missing");
    }
}
