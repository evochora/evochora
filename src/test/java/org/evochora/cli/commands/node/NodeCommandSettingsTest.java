package org.evochora.cli.commands.node;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Optional;

import org.evochora.cli.spi.CommandConfigurationException;
import org.evochora.datapipeline.api.resources.RecordingResource;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link NodeCommandSettings} reads every setting of the command {@code node}, takes
 * none for granted, rejects a setting it does not know, reads the entry of {@code resources} the
 * setting {@code storage} names and no other entry, takes the blocks {@code profiles} and
 * {@code node} as a whole, and checks what can be checked of them, of the switches, of the commands
 * and of {@code help-order}.
 */
@Tag("unit")
class NodeCommandSettingsTest {

    private static final String OWNER = "Command 'node'";

    private static final Config COMPLETE = ConfigFactory.parseString("""
        resources { "any.storage" { class-name = "org.evochora.datapipeline.api.resources.RecordingResource", settings { rootDirectory = "/x" } } }
        storage = "any.storage"
        profiles { sparse { sampling-interval = 10 }, dense { sampling-interval = 250 } }
        node { processes { http { class-name = "a.Process" } } }
        show-welcome-message = false
        switches {
          recording { description = "The recording", sets = "shared.run.recording", choices { sparse { a = 1 }, dense { a = 2 } } }
          name { description = "The name", sets = "shared.run.name" }
          quiet { description = "Quietly", sets = "logging.default-level", value = "WARN" }
          gone = null
        }
        commands {
          show { description = "Shows", switches = [], overrides { shared.run.pipeline = [] } }
          run { description = "Runs", switches = [recording, name, quiet] }
          check { description = "Checks", switches = [name] }
        }
        help-order = [run, show]
        """);

    @Test
    void readsEverySetting() {
        NodeCommandSettings settings = NodeCommandSettings.fromConfig(OWNER, COMPLETE);

        assertThat(settings.storage().name()).isEqualTo("any.storage");
        RecordingResource storage = settings.storage().build(RecordingResource.class);
        assertThat(storage.settings().getString("rootDirectory")).isEqualTo("/x");
        assertThat(settings.resources().definition("any.storage")).hasValueSatisfying(definition -> {
            assertThat(definition.name()).isEqualTo(settings.storage().name());
            assertThat(definition.build(RecordingResource.class).settings()).isEqualTo(storage.settings());
        });
        assertThat(settings.profiles().root().keySet()).containsExactlyInAnyOrder("sparse", "dense");
        assertThat(settings.node().getString("processes.http.class-name")).isEqualTo("a.Process");
        assertThat(settings.showWelcomeMessage()).isFalse();
    }

    @Test
    void readsTheSwitchesWithTheirKindsAndLeavesOutAnEntrySetToNull() {
        NodeCommandSettings settings = NodeCommandSettings.fromConfig(OWNER, COMPLETE);

        assertThat(settings.switches().keySet()).containsExactlyInAnyOrder("recording", "name", "quiet");
        NodeCommandSettings.SwitchEntry recording = settings.switches().get("recording");
        assertThat(recording.description()).isEqualTo("The recording");
        assertThat(recording.sets()).isEqualTo("shared.run.recording");
        assertThat(recording.choices()).hasValue(List.of("dense", "sparse"));
        assertThat(recording.value()).isEmpty();
        assertThat(settings.switches().get("name").choices()).isEmpty();
        assertThat(settings.switches().get("name").value()).isEmpty();
        assertThat(settings.switches().get("quiet").value()).hasValueSatisfying(value -> assertThat(value.unwrapped()).isEqualTo("WARN"));
    }

    @Test
    void readsTheCommandsInTheOrderOfTheHelpThenTheOthersAlphabetically() {
        NodeCommandSettings settings = NodeCommandSettings.fromConfig(OWNER, COMPLETE);

        assertThat(settings.commands()).extracting(NodeCommandSettings.CommandEntry::name).containsExactly("run", "show", "check");
        NodeCommandSettings.CommandEntry run = settings.commands().get(0);
        assertThat(run.description()).isEqualTo("Runs");
        assertThat(run.switches()).containsExactly("recording", "name", "quiet");
        assertThat(run.overrides()).isEqualTo(Optional.empty());
        assertThat(settings.commands().get(1).overrides()).hasValueSatisfying(
            overrides -> assertThat(overrides.getList("shared.run.pipeline")).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"resources", "storage", "profiles", "node", "show-welcome-message", "switches", "commands", "help-order"})
    void aMissingSettingIsNamed(String setting) {
        assertThatThrownBy(() -> NodeCommandSettings.fromConfig(OWNER, COMPLETE.withoutPath(setting)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith(OWNER + ": setting '" + setting + "'");
    }

    @Test
    void anUnknownSettingIsNamed() {
        assertThatThrownBy(() -> NodeCommandSettings.fromConfig(OWNER,
                ConfigFactory.parseString("environment {}").withFallback(COMPLETE)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith(OWNER + ": unknown setting 'environment'. Known settings: ");
    }

    @Test
    void aStorageThatIsNoResourceIsNamed() {
        assertThatThrownBy(() -> NodeCommandSettings.fromConfig(OWNER,
                ConfigFactory.parseString("storage = other").withFallback(COMPLETE)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage(OWNER + ": setting 'storage' names 'other', which is no entry of 'resources'");
    }

    @Test
    void readsOnlyTheEntryOfTheStorageAndNoOtherEntryOfTheResources() {
        NodeCommandSettings settings = NodeCommandSettings.fromConfig(OWNER,
            ConfigFactory.parseString("resources.faulty { unknownKey = 1 }").withFallback(COMPLETE));

        assertThat(settings.storage().name()).isEqualTo("any.storage");
    }

    @Test
    void anEntryOfTheStorageThatCannotBeReadIsNamedWithTheResource() {
        assertThatThrownBy(() -> NodeCommandSettings.fromConfig(OWNER,
                COMPLETE.withoutPath("resources.\"any.storage\".class-name")))
            .isInstanceOf(CommandConfigurationException.class)
            .hasMessage("Resource 'any.storage': setting 'class-name' is missing");
    }

    @Test
    void aNodeWithoutProcessesIsNamed() {
        assertThatThrownBy(() -> NodeCommandSettings.fromConfig(OWNER, COMPLETE.withoutPath("node.processes")))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage(OWNER + ": setting 'node.processes' is missing");
    }

    @ParameterizedTest
    @ValueSource(strings = {"description", "sets"})
    void aMissingSettingOfASwitchIsNamedWithTheSwitch(String setting) {
        assertThatThrownBy(() -> read(COMPLETE.withoutPath("switches.name." + setting)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage(OWNER + ", switch 'name': setting '" + setting + "' is missing");
    }

    @Test
    void anUnknownSettingOfASwitchIsNamedWithTheSwitch() {
        assertThatThrownBy(() -> read("switches.name.default = x"))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith(OWNER + ", switch 'name': unknown setting 'default'. Known settings: ");
    }

    @Test
    void aSwitchWhoseSetsIsNoPathIsNamed() {
        assertThatThrownBy(() -> read("switches.name.sets = \"shared..name\""))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith(OWNER + ", switch 'name': setting 'sets' is no path of a setting: ");
    }

    @Test
    void aSwitchWithChoicesAndAValueIsNamedWithTheReason() {
        assertThatThrownBy(() -> read("switches.recording.value = sparse"))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage(OWNER + ", switch 'recording': setting 'value' excludes 'choices':"
                + " the value a switch sets comes either from the entry the call chooses or is fixed");
    }

    @Test
    void aSwitchWithoutAnyChoiceIsNamed() {
        assertThatThrownBy(() -> read("switches.recording.choices = null\nswitches.recording.choices {}"))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage(OWNER + ", switch 'recording': setting 'choices' holds no entry");
    }

    @Test
    void choicesThatAreNoBlockAreNamed() {
        assertThatThrownBy(() -> read("switches.recording.choices = [sparse, dense]"))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage(OWNER + ", switch 'recording': setting 'choices' must be a block of named entries, but was a list");
    }

    @ParameterizedTest
    @ValueSource(strings = {"Name", "with_underscore", "help", "version"})
    void aSwitchWhoseNameIsNotAllowedIsNamed(String name) {
        assertThatThrownBy(() -> read("switches.\"" + name + "\" { description = x, sets = y }"))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage(OWNER + ": setting 'switches." + name + "' is no name of a switch: it consists of lower-case letters,"
                + " digits and hyphens and is none of help, version");
    }

    @ParameterizedTest
    @ValueSource(strings = {"description", "switches"})
    void aMissingSettingOfACommandIsNamedWithTheCommand(String setting) {
        assertThatThrownBy(() -> read(COMPLETE.withoutPath("commands.run." + setting)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage(OWNER + ", command 'run': setting '" + setting + "' is missing");
    }

    @Test
    void anUnknownSettingOfACommandIsNamedWithTheCommand() {
        assertThatThrownBy(() -> read("commands.run.class-name = x"))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith(OWNER + ", command 'run': unknown setting 'class-name'. Known settings: ");
    }

    @Test
    void aCommandThatNamesASwitchWithoutAnEntryIsNamed() {
        assertThatThrownBy(() -> read("commands.run.switches = [recording, gone]"))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage(OWNER + ", command 'run': setting 'switches' names 'gone', which has no entry under switches."
                + " Entries: name, quiet, recording");
    }

    @Test
    void aCommandThatNamesASwitchTwiceIsNamed() {
        assertThatThrownBy(() -> read("commands.run.switches = [name, recording, name]"))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage(OWNER + ", command 'run': setting 'switches' names 'name' twice");
    }

    @ParameterizedTest
    @ValueSource(strings = {"resume", "fork", "help"})
    void aCommandWithTheNameOfAnotherCommandOfTheNodeIsNamed(String name) {
        assertThatThrownBy(() -> read("commands." + name + " { description = x, switches = [] }"))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage(OWNER + ": setting 'commands." + name + "' is no name of a command: it is none of fork, help, resume");
    }

    @Test
    void aNameInHelpOrderWithoutAnEntryIsNamed() {
        assertThatThrownBy(() -> read("help-order = [run, stop]"))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage(OWNER + ": setting 'help-order' names 'stop', which has no entry under commands."
                + " Entries: check, run, show");
    }

    @Test
    void aNameTwiceInHelpOrderIsNamed() {
        assertThatThrownBy(() -> read("help-order = [run, show, run]"))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage(OWNER + ": setting 'help-order' names 'run' twice");
    }

    /** Reads the settings with the given lines laid over the complete ones. */
    private static NodeCommandSettings read(String lines) {
        return read(ConfigFactory.parseString(lines).withFallback(COMPLETE));
    }

    private static NodeCommandSettings read(Config settings) {
        return NodeCommandSettings.fromConfig(OWNER, settings);
    }
}
