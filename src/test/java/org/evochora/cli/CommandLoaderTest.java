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

    /** A command that carries no annotation of PicoCLI. */
    public static class WithoutAnnotations implements ICommand {
        public WithoutAnnotations(ICommandContext context) {
            // Nothing to set up
        }

        @Override
        public Integer call() {
            return 0;
        }
    }

    private static String probe(String name, String greeting) {
        return name + " { class-name = \"" + ProbeCommand.class.getName() + "\", settings { greeting = " + greeting + " } }";
    }

    private static Config commandline(String commands, String helpOrder) {
        return ConfigFactory.parseString("commands { " + commands + " }\nhelp-order = " + helpOrder);
    }

    /**
     * Gives every entry a context with its name and settings; nothing lays overrides over them
     * here.
     */
    private static ICommandContext context(String name, Config settings) {
        return new ICommandContext() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public Config settings() {
                return settings;
            }

            @Override
            public String settingsPath() {
                return "commandline." + CommandLoader.settingsPathOf(name);
            }

            @Override
            public Config settingsWith(Config overrides) {
                throw new UnsupportedOperationException("no overrides are laid over the settings in these tests");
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
    void aCommandIsRegisteredUnderTheNameOfItsEntryAndReceivesItsSettings() {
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
            .isInstanceOf(CommandConfigurationException.class)
            .hasMessageStartingWith("Command line: setting 'help-order' names 'omega', which has no entry under commands");
    }

    @Test
    void aNameTwiceInHelpOrderIsAFault() {
        assertThatThrownBy(() -> load(commandline(probe("alpha", "a"), "[alpha, alpha]")))
            .isInstanceOf(CommandConfigurationException.class)
            .hasMessage("Command line: setting 'help-order' names 'alpha' twice");
    }

    @Test
    void anUnknownClassIsAFault() {
        assertThatThrownBy(() -> load(commandline("broken { class-name = \"org.evochora.NoSuchCommand\", settings {} }", "[]")))
            .isInstanceOf(CommandConfigurationException.class)
            .hasMessage("Command 'broken': setting 'class-name' names 'org.evochora.NoSuchCommand', which is not found");
    }

    @Test
    void aClassThatIsNoCommandIsAFault() {
        assertThatThrownBy(() -> load(commandline("text { class-name = \"java.lang.String\", settings {} }", "[]")))
            .isInstanceOf(CommandConfigurationException.class)
            .hasMessage("Command 'text': setting 'class-name' names 'java.lang.String', which does not implement "
                + ICommand.class.getName());
    }

    @Test
    void aClassWithoutTheConstructorIsADefectOfTheClassAndNoFaultOfTheEntry() {
        String className = WithoutContextConstructor.class.getName();

        assertThatThrownBy(() -> load(commandline("lacking { class-name = \"" + className + "\", settings {} }", "[]")))
            .isExactlyInstanceOf(IllegalStateException.class)
            .hasMessageContaining(className)
            .hasCauseInstanceOf(NoSuchMethodException.class);
    }

    @Test
    void aClassThatIsNoCommandOfPicoCliIsAFault() {
        String className = WithoutAnnotations.class.getName();

        assertThatThrownBy(() -> load(commandline("bare { class-name = \"" + className + "\", settings {} }", "[]")))
            .isInstanceOf(CommandConfigurationException.class)
            .hasMessageStartingWith("Command 'bare': class " + className + " is no command of PicoCLI: ");
    }

    @Test
    void anIllegalArgumentOfAConstructorIsPassedOnAndIsNoFaultOfTheEntry() {
        assertThatThrownBy(() -> load(commandline(
                "faulty { class-name = \"" + DefectiveCommand.class.getName() + "\", settings {} }", "[]")))
            .isExactlyInstanceOf(IllegalArgumentException.class)
            .hasMessage(DefectiveCommand.DEFECT);
    }

    @Test
    void aKeyAnEntryDoesNotKnowIsAFault() {
        assertThatThrownBy(() -> load(commandline(
                "probe { class-name = \"" + ProbeCommand.class.getName() + "\", settings { greeting = hi }, description = x }",
                "[]")))
            .isInstanceOf(CommandConfigurationException.class)
            .hasMessageStartingWith("Command 'probe': unknown setting 'description'. Known settings: ");
    }

    @Test
    void anEntryWithoutSettingsIsReadAsOneWithEmptySettings() {
        assertThatThrownBy(() -> load(commandline("probe { class-name = \"" + ProbeCommand.class.getName() + "\" }", "[]")))
            .isInstanceOf(CommandConfigurationException.class)
            .hasMessage("Command 'probe': setting 'greeting' is missing");
    }

    @Test
    void aCommandWhoseSettingsAreFaultyReportsItsFault() {
        assertThatThrownBy(() -> load(commandline(
                "probe { class-name = \"" + ProbeCommand.class.getName() + "\", settings { salutation = hi } }", "[]")))
            .isInstanceOf(CommandConfigurationException.class)
            .hasMessageStartingWith("Command 'probe': unknown setting 'salutation'. Known settings: ");
    }

    @Test
    void theSettingsOfAnEntryAreReadAsTheLoaderReadsThem() {
        Config commandline = commandline(probe("probe", "hello"), "[probe]");

        assertThat(CommandLoader.settingsOf(commandline, "probe").getString("greeting")).isEqualTo("hello");
        assertThatThrownBy(() -> CommandLoader.settingsOf(commandline, "other"))
            .isInstanceOf(CommandConfigurationException.class)
            .hasMessage("Command line: setting 'commands.other' is missing");
    }
}
