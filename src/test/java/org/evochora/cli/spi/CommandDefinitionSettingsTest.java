package org.evochora.cli.spi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;

import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link CommandDefinition.Settings} reads the entries of a block of commands, that a fault
 * of an entry names the command and the setting, and that it gives the path of a command's settings.
 */
@Tag("unit")
class CommandDefinitionSettingsTest {

    private static Map<String, CommandDefinition.Settings> readAll(String commands) {
        return CommandDefinition.Settings.readAll(
            ConfigReader.namedWithoutKeyCheck("Command line", ConfigFactory.parseString(commands)), "commands");
    }

    @Test
    void readsEveryEntryOfABlockInAlphabeticalOrderAndLeavesOutAnEntrySetToNull() {
        Map<String, CommandDefinition.Settings> commands = readAll("""
            commands {
              video { class-name = "a.Video", settings {} }
              inspect { class-name = "an.Inspect", settings { storage = s } }
              gone = null
            }
            """);

        assertThat(commands.keySet()).containsExactly("inspect", "video");
        assertThat(commands.get("inspect").className.name()).isEqualTo("an.Inspect");
        assertThat(commands.get("inspect").settings.getString("storage")).isEqualTo("s");
    }

    @Test
    void anEntryThatCannotBeReadIsNamedWithTheSetting() {
        assertThatThrownBy(() -> readAll("commands.x { settings {} }"))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Command 'x': setting 'class-name' is missing");
        assertThatThrownBy(() -> readAll("commands.x { class-name = a.X }"))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Command 'x': setting 'settings' is missing");
        assertThatThrownBy(() -> readAll("commands.x { class-name = a.X, settings {}, resources {} }"))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Command 'x': unknown setting 'resources'. Known settings: class-name, settings");
    }

    @Test
    void thePathOfTheSettingsQuotesANameWhereItNeedsTo() {
        assertThat(CommandDefinition.Settings.settingsPathOf("commands", "node")).isEqualTo("commands.node.settings");
        assertThat(CommandDefinition.Settings.settingsPathOf("commands", "a.node"))
            .isEqualTo("commands.\"a.node\".settings");
    }
}
