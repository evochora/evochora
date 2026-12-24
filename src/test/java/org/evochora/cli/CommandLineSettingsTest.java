package org.evochora.cli;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link CommandLineSettings} reads the block {@code commandline} and the entries of its
 * commands, takes none of their settings for granted, rejects a setting it does not know, and puts
 * the commands in the order of the help.
 */
@Tag("unit")
class CommandLineSettingsTest {

    private static final Config COMPLETE = ConfigFactory.parseString("""
        commands {
            any-name { class-name = "a.Command", settings { storage = "s" } }
        }
        help-order = ["any-name"]
        """);

    private static final Config ENTRY = ConfigFactory.parseString("""
        class-name = "a.Command"
        settings { storage = "s", resources { r { class-name = "a.Resource" } } }
        """);

    @Test
    void readsEverySetting() {
        CommandLineSettings settings = CommandLineSettings.fromConfig(COMPLETE);

        assertThat(settings.commands().keySet()).containsExactly("any-name");
    }

    @ParameterizedTest
    @ValueSource(strings = {"commands", "help-order"})
    void aMissingSettingIsNamed(String setting) {
        assertThatThrownBy(() -> CommandLineSettings.fromConfig(COMPLETE.withoutPath(setting)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Command line: setting '" + setting + "' is missing");
    }

    @Test
    void anUnknownSettingIsNamed() {
        assertThatThrownBy(() -> CommandLineSettings.fromConfig(
                ConfigFactory.parseString("resources {}").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("Command line: unknown setting 'resources'. Known settings: ");
    }

    @Test
    void anEntryIsReadWithItsSettingsAsTheyStand() {
        CommandLineSettings.Entry entry = CommandLineSettings.fromConfig(withInspect(ENTRY)).commands().get("inspect");

        assertThat(entry.className().name()).isEqualTo("a.Command");
        assertThat(entry.settings().getString("storage")).isEqualTo("s");
        assertThat(entry.settings().getString("resources.r.class-name")).isEqualTo("a.Resource");
    }

    @ParameterizedTest
    @ValueSource(strings = {"class-name", "settings"})
    void aMissingSettingOfAnEntryIsNamedWithTheCommand(String setting) {
        assertThatThrownBy(() -> CommandLineSettings.fromConfig(withInspect(ENTRY.withoutPath(setting))))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Command 'inspect': setting '" + setting + "' is missing");
    }

    @Test
    void anUnknownSettingOfAnEntryIsNamedWithTheCommand() {
        assertThatThrownBy(() -> CommandLineSettings.fromConfig(
                withInspect(ConfigFactory.parseString("resources {}").withFallback(ENTRY))))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("Command 'inspect': unknown setting 'resources'. Known settings: ");
    }

    /** A block {@code commandline} whose one command is the given entry, under the name {@code inspect}. */
    private static Config withInspect(Config entry) {
        return ConfigFactory.parseString("help-order = []").withFallback(entry.atPath("commands.inspect"));
    }
}
