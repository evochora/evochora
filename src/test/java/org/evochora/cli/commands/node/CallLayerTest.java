package org.evochora.cli.commands.node;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import com.typesafe.config.ConfigValueType;

/**
 * Tests that {@link CallLayer} lays the overrides of a command and the switches a call gives over a
 * configuration as {@code --set} with the same settings would: each kind of switch, two switches in
 * the order given, the overrides of a command of every kind of value, and an override of a command
 * that refers to a setting the same call changes.
 * <p>
 * The configuration is a small one of the test: a few settings under {@code shared} and the settings
 * of the command {@code node} at the path the command line keeps them at.
 */
@Tag("unit")
class CallLayerTest {

    private static final String SETTINGS_PATH = "commandline.commands.node.settings";

    private static final Config BASE = ConfigFactory.parseString("""
        shared {
          presets {
            recordings { sparse { interval = 100, batch = 1 }, dense { interval = 5, batch = 5 } }
            environments { S { size = 2 }, L { size = 8 } }
          }
          run {
            environment = ${shared.presets.environments.S} { topology = "TORUS" }
            recording = ${shared.presets.recordings.sparse}
            name = "unnamed"
            quiet = false
          }
        }
        commandline.commands.node.settings {
          resources { s { class-name = "a.Storage", settings {} } }
          storage = "s"
          profiles {}
          node { processes {} }
          show-welcome-message = false
          switches {
            recording { description = "r", sets = "shared.run.recording", choices = ${shared.presets.recordings} }
            environment { description = "e", sets = "shared.run.environment", choices = ${shared.presets.environments} }
            name { description = "n", sets = "shared.run.name" }
            alias { description = "a", sets = "shared.run.name" }
            until { description = "u", sets = "shared.run.until" }
            quiet { description = "q", sets = "shared.run.quiet", value = true }
          }
          commands {
            run { description = "r", switches = [recording, environment, name, alias, until, quiet] }
            sized {
              description = "s"
              switches = [environment]
              overrides {
                shared.run.label = "text"
                shared.run.list = [a, b]
                shared.run.nothing = null
                shared.run."odd.key" = 1
                shared.run.empty {}
                shared.run.size = ${shared.run.environment.size}
              }
            }
          }
          help-order = []
        }
        """);

    private static final NodeCommandSettings SETTINGS =
        NodeCommandSettings.fromConfig("Command 'node'", BASE.resolve().getConfig(SETTINGS_PATH));

    @Test
    void aChoiceIsLaidOverTheSettingAndMergesWithWhatLiesBelow() {
        Config call = call("run", given("recording", "dense"), given("environment", "L"));

        assertThat(call.getInt("shared.run.recording.interval")).isEqualTo(5);
        assertThat(call.getInt("shared.run.recording.batch")).isEqualTo(5);
        assertThat(call.getInt("shared.run.environment.size")).isEqualTo(8);
        assertThat(call.getString("shared.run.environment.topology")).isEqualTo("TORUS");
    }

    @Test
    void aReferenceGivenWithASwitchIsResolvedAndAQuotedOneIsSetAsText() {
        assertThat(call("run", given("name", "${shared.run.quiet}")).getBoolean("shared.run.name")).isFalse();
        assertThat(call("run", given("name", "\"${shared.run.quiet}\"")).getString("shared.run.name"))
            .isEqualTo("${shared.run.quiet}");
    }

    @Test
    void aSwitchWithAValueSetsItsValue() {
        assertThat(call("run", given("quiet", null)).getBoolean("shared.run.quiet")).isTrue();
    }

    @Test
    void ofTwoSwitchesThatSetOneSettingTheOneGivenLaterRanks() {
        assertThat(call("run", given("name", "first"), given("alias", "second")).getString("shared.run.name"))
            .isEqualTo("second");
        assertThat(call("run", given("alias", "second"), given("name", "first")).getString("shared.run.name"))
            .isEqualTo("first");
    }

    @Test
    void theOverridesOfACommandAreLaidOverWithEveryKindOfValue() {
        Config call = call("sized");

        assertThat(call.getString("shared.run.label")).isEqualTo("text");
        assertThat(call.getStringList("shared.run.list")).containsExactly("a", "b");
        assertThat(call.getIsNull("shared.run.nothing")).isTrue();
        assertThat(call.getInt("shared.run.\"odd.key\"")).isEqualTo(1);
        assertThat(call.getConfig("shared.run.empty").isEmpty()).isTrue();
    }

    @Test
    void anOverrideOfACommandThatRefersToAnotherSettingTakesTheValueTheSameCallGivesIt() {
        assertThat(call("sized").getInt("shared.run.size")).isEqualTo(2);
        assertThat(call("sized", given("environment", "L")).getInt("shared.run.size")).isEqualTo(8);
    }

    @Test
    void aSwitchSetsWhatSetWithTheSameSettingAndValueSets() {
        assertThat(call("run", given("recording", "dense")))
            .isEqualTo(set("shared.run.recording = ${shared.presets.recordings.dense}"));
        assertThat(call("run", given("environment", "L")))
            .isEqualTo(set("shared.run.environment = ${shared.presets.environments.L}"));
        assertThat(call("run", given("name", "alpha"))).isEqualTo(set("shared.run.name = alpha"));
        assertThat(call("run", given("quiet", null))).isEqualTo(set("shared.run.quiet = true"));
    }

    /**
     * What a call gives with a switch is read as the value of a line of a configuration file: a
     * number, a boolean, a list, a quoted text and a reference each set what {@code --set} sets.
     */
    @Test
    void theValueOfASwitchIsReadAsSetReadsIt() {
        assertThat(call("run", given("until", "1000000"))).isEqualTo(set("shared.run.until = 1000000"));
        assertThat(call("run", given("until", "1000000")).getValue("shared.run.until").valueType())
            .isEqualTo(ConfigValueType.NUMBER);
        assertThat(call("run", given("until", "true"))).isEqualTo(set("shared.run.until = true"));
        assertThat(call("run", given("until", "[256, 160]")).getIntList("shared.run.until")).containsExactly(256, 160);
        assertThat(call("run", given("until", "\"2026\"")).getValue("shared.run.until").valueType())
            .isEqualTo(ConfigValueType.STRING);
        assertThat(call("run", given("until", "my run")).getString("shared.run.until")).isEqualTo("my run");
        assertThat(call("run", given("until", "${shared.run.name}")).getString("shared.run.until")).isEqualTo("unnamed");
    }

    @Test
    void whatIsNoValueOfAConfigurationLineIsRejectedWithTheSwitchAndTheArgument() {
        assertThatThrownBy(() -> CallLayer.valueOf("until", "a,b"))
            .isInstanceOf(IllegalArgumentException.class).hasMessageStartingWith("'a,b' is no value of a configuration file: ");
        assertThatThrownBy(() -> CallLayer.valueOf("until", "null"))
            .isInstanceOf(IllegalArgumentException.class).hasMessage("'null' sets nothing");
        assertThatThrownBy(() -> CallLayer.valueOf("until", "1\nshared.run.name = x"))
            .isInstanceOf(IllegalArgumentException.class).hasMessageEndingWith("is more than one value");
    }

    /** A switch given with its argument, or without one where the argument is {@code null}. */
    private static CallLayer.GivenSwitch given(String name, String argument) {
        return new CallLayer.GivenSwitch(SETTINGS.switches().get(name), Optional.ofNullable(argument));
    }

    /** The configuration of a call of a command with the given switches, resolved. */
    private static Config call(String command, CallLayer.GivenSwitch... given) {
        NodeCommandSettings.CommandEntry entry = SETTINGS.commands().stream()
            .filter(candidate -> candidate.name().equals(command)).findFirst().orElseThrow();
        return CallLayer.build(SETTINGS_PATH, entry, new ArrayList<>(List.of(given))).withFallback(BASE).resolve();
    }

    /** The configuration with a line laid over it as {@code --set} lays it, resolved. */
    private static Config set(String line) {
        return ConfigFactory.parseString(line).withFallback(BASE).resolve();
    }
}
