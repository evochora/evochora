package org.evochora.cli.commands.node;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Optional;

import org.evochora.cli.spi.CommandConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link NodeCommandOptions} reads every option of the command {@code node}, takes none
 * for granted, rejects an option it does not know, reads the entry of {@code resources} the option
 * {@code storage} names and no other entry, takes the blocks {@code profiles} and {@code node} as a
 * whole, and checks what can be checked of them, of the switches, of the commands and of
 * {@code help-order}.
 */
@Tag("unit")
class NodeCommandOptionsTest {

    private static final String OWNER = "Command 'node'";

    private static final Config COMPLETE = ConfigFactory.parseString("""
        resources { "any.storage" { className = "a.Storage", options { rootDirectory = "/x" } } }
        storage = "any.storage"
        profiles { sparse { sampling-interval = 10 }, dense { sampling-interval = 250 } }
        node { processes { http { className = "a.Process" } } }
        show-welcome-message = false
        switches {
          recording { description = "The recording", sets = "shared.run.recording", choices { sparse { a = 1 }, dense { a = 2 } } }
          name { description = "The name", sets = "shared.run.name" }
          quiet { description = "Quietly", sets = "logging.default-level", value = "WARN" }
          gone = null
        }
        commands {
          show { description = "Shows", switches = [], settings { shared.run.pipeline = [] } }
          run { description = "Runs", switches = [recording, name, quiet] }
          check { description = "Checks", switches = [name] }
        }
        help-order = [run, show]
        """);

    @Test
    void readsEveryOption() {
        NodeCommandOptions options = NodeCommandOptions.fromConfig(OWNER, COMPLETE);

        assertThat(options.storage().name()).isEqualTo("any.storage");
        assertThat(options.storage().className()).isEqualTo("a.Storage");
        assertThat(options.storage().options().getString("rootDirectory")).isEqualTo("/x");
        assertThat(options.resources().definition("any.storage")).hasValue(options.storage());
        assertThat(options.profiles().root().keySet()).containsExactlyInAnyOrder("sparse", "dense");
        assertThat(options.node().getString("processes.http.className")).isEqualTo("a.Process");
        assertThat(options.showWelcomeMessage()).isFalse();
    }

    @Test
    void readsTheSwitchesWithTheirKindsAndLeavesOutAnEntrySetToNull() {
        NodeCommandOptions options = NodeCommandOptions.fromConfig(OWNER, COMPLETE);

        assertThat(options.switches().keySet()).containsExactlyInAnyOrder("recording", "name", "quiet");
        NodeCommandOptions.SwitchEntry recording = options.switches().get("recording");
        assertThat(recording.description()).isEqualTo("The recording");
        assertThat(recording.sets()).isEqualTo("shared.run.recording");
        assertThat(recording.choices()).hasValue(List.of("dense", "sparse"));
        assertThat(recording.value()).isEmpty();
        assertThat(options.switches().get("name").choices()).isEmpty();
        assertThat(options.switches().get("name").value()).isEmpty();
        assertThat(options.switches().get("quiet").value()).hasValueSatisfying(value -> assertThat(value.unwrapped()).isEqualTo("WARN"));
    }

    @Test
    void readsTheCommandsInTheOrderOfTheHelpThenTheOthersAlphabetically() {
        NodeCommandOptions options = NodeCommandOptions.fromConfig(OWNER, COMPLETE);

        assertThat(options.commands()).extracting(NodeCommandOptions.CommandEntry::name).containsExactly("run", "show", "check");
        NodeCommandOptions.CommandEntry run = options.commands().get(0);
        assertThat(run.description()).isEqualTo("Runs");
        assertThat(run.switches()).containsExactly("recording", "name", "quiet");
        assertThat(run.settings()).isEqualTo(Optional.empty());
        assertThat(options.commands().get(1).settings()).hasValueSatisfying(
            settings -> assertThat(settings.getList("shared.run.pipeline")).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"resources", "storage", "profiles", "node", "show-welcome-message", "switches", "commands", "help-order"})
    void aMissingOptionIsNamed(String option) {
        assertThatThrownBy(() -> NodeCommandOptions.fromConfig(OWNER, COMPLETE.withoutPath(option)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith(OWNER + ": setting '" + option + "'");
    }

    @Test
    void anUnknownOptionIsNamed() {
        assertThatThrownBy(() -> NodeCommandOptions.fromConfig(OWNER,
                ConfigFactory.parseString("environment {}").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith(OWNER + ": unknown setting 'environment' (");
    }

    @Test
    void aStorageThatIsNoResourceIsNamed() {
        assertThatThrownBy(() -> NodeCommandOptions.fromConfig(OWNER,
                ConfigFactory.parseString("storage = other").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage(OWNER + ": setting 'storage' names 'other', which is no entry of 'resources'");
    }

    @Test
    void readsOnlyTheEntryOfTheStorageAndNoOtherEntryOfTheResources() {
        NodeCommandOptions options = NodeCommandOptions.fromConfig(OWNER,
            ConfigFactory.parseString("resources.faulty { unknownKey = 1 }").withFallback(COMPLETE));

        assertThat(options.storage().name()).isEqualTo("any.storage");
    }

    @Test
    void anEntryOfTheStorageThatCannotBeReadIsNamedWithTheResource() {
        assertThatThrownBy(() -> NodeCommandOptions.fromConfig(OWNER,
                COMPLETE.withoutPath("resources.\"any.storage\".options")))
            .isInstanceOf(CommandConfigurationException.class)
            .hasMessage(OWNER + ", resource 'any.storage': setting 'options' is missing");
    }

    @Test
    void aNodeWithoutProcessesIsNamed() {
        assertThatThrownBy(() -> NodeCommandOptions.fromConfig(OWNER, COMPLETE.withoutPath("node.processes")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage(OWNER + ": setting 'node.processes' is missing");
    }

    @ParameterizedTest
    @ValueSource(strings = {"description", "sets"})
    void aMissingSettingOfASwitchIsNamedWithTheSwitch(String setting) {
        assertThatThrownBy(() -> read(COMPLETE.withoutPath("switches.name." + setting)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage(OWNER + ", switch 'name': setting '" + setting + "' is missing");
    }

    @Test
    void anUnknownSettingOfASwitchIsNamedWithTheSwitch() {
        assertThatThrownBy(() -> read("switches.name.default = x"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith(OWNER + ", switch 'name': unknown setting 'default' (");
    }

    @Test
    void aSwitchWhoseSetsIsNoPathIsNamed() {
        assertThatThrownBy(() -> read("switches.name.sets = \"shared..name\""))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith(OWNER + ", switch 'name': setting 'sets' is no path of a setting: ");
    }

    @Test
    void aSwitchWithChoicesAndAValueIsNamedWithTheReason() {
        assertThatThrownBy(() -> read("switches.recording.value = sparse"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage(OWNER + ", switch 'recording': settings 'choices' and 'value' exclude each other:"
                + " the value a switch sets comes either from the entry the call chooses or is fixed");
    }

    @Test
    void aSwitchWithoutAnyChoiceIsNamed() {
        assertThatThrownBy(() -> read("switches.recording.choices = null\nswitches.recording.choices {}"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage(OWNER + ", switch 'recording': setting 'choices' holds no entry");
    }

    @Test
    void choicesThatAreNoBlockAreNamed() {
        assertThatThrownBy(() -> read("switches.recording.choices = [sparse, dense]"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage(OWNER + ", switch 'recording': setting 'choices' must be a block of named entries, but is list");
    }

    @ParameterizedTest
    @ValueSource(strings = {"Name", "with_underscore", "help", "version"})
    void aSwitchWhoseNameIsNotAllowedIsNamed(String name) {
        assertThatThrownBy(() -> read("switches.\"" + name + "\" { description = x, sets = y }"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage(OWNER + ", switch '" + name + "': the name of a switch consists of lower-case letters,"
                + " digits and hyphens and is none of help, version");
    }

    @ParameterizedTest
    @ValueSource(strings = {"description", "switches"})
    void aMissingSettingOfACommandIsNamedWithTheCommand(String setting) {
        assertThatThrownBy(() -> read(COMPLETE.withoutPath("commands.run." + setting)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage(OWNER + ", command 'run': setting '" + setting + "' is missing");
    }

    @Test
    void anUnknownSettingOfACommandIsNamedWithTheCommand() {
        assertThatThrownBy(() -> read("commands.run.className = x"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith(OWNER + ", command 'run': unknown setting 'className' (");
    }

    @Test
    void aCommandThatNamesASwitchWithoutAnEntryIsNamed() {
        assertThatThrownBy(() -> read("commands.run.switches = [recording, gone]"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage(OWNER + ", command 'run': setting 'switches' names 'gone', which has no entry under switches."
                + " Entries: name, quiet, recording");
    }

    @Test
    void aCommandThatNamesASwitchTwiceIsNamed() {
        assertThatThrownBy(() -> read("commands.run.switches = [name, recording, name]"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage(OWNER + ", command 'run': setting 'switches' names 'name' twice");
    }

    @ParameterizedTest
    @ValueSource(strings = {"resume", "fork", "help"})
    void aCommandWithTheNameOfAnotherCommandOfTheNodeIsNamed(String name) {
        assertThatThrownBy(() -> read("commands." + name + " { description = x, switches = [] }"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage(OWNER + ", command '" + name + "': the name of a command is none of fork, help, resume");
    }

    @Test
    void aNameInHelpOrderWithoutAnEntryIsNamed() {
        assertThatThrownBy(() -> read("help-order = [run, stop]"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage(OWNER + ": setting 'help-order' names 'stop', which has no entry under commands."
                + " Entries: check, run, show");
    }

    @Test
    void aNameTwiceInHelpOrderIsNamed() {
        assertThatThrownBy(() -> read("help-order = [run, show, run]"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage(OWNER + ": setting 'help-order' names 'run' twice");
    }

    /** Reads the options with the given lines laid over the complete ones. */
    private static NodeCommandOptions read(String lines) {
        return read(ConfigFactory.parseString(lines).withFallback(COMPLETE));
    }

    private static NodeCommandOptions read(Config options) {
        return NodeCommandOptions.fromConfig(OWNER, options);
    }
}
