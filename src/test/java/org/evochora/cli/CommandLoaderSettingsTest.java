package org.evochora.cli;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.evochora.cli.spi.CommandConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that the {@link CommandLoader} takes no setting of the block {@code commandline} and of the entries
 * of its commands for granted, and rejects a setting it does not know.
 */
@Tag("unit")
class CommandLoaderSettingsTest {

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

    @ParameterizedTest
    @ValueSource(strings = {"commands", "help-order"})
    void aMissingSettingIsNamed(String setting) {
        assertThatThrownBy(() -> CommandLoader.settingsOf(COMPLETE.withoutPath(setting), "any-name"))
            .isInstanceOf(CommandConfigurationException.class)
            .hasMessage("Command line: setting '" + setting + "' is missing");
    }

    @Test
    void anUnknownSettingIsNamed() {
        assertThatThrownBy(() -> CommandLoader.settingsOf(
                ConfigFactory.parseString("resources {}").withFallback(COMPLETE), "any-name"))
            .isInstanceOf(CommandConfigurationException.class)
            .hasMessageStartingWith("Command line: unknown setting 'resources'. Known settings: ");
    }

    @Test
    void anEntryIsReadWithItsSettingsAsTheyStand() {
        Config settings = CommandLoader.settingsOf(withInspect(ENTRY), "inspect");

        assertThat(settings.getString("storage")).isEqualTo("s");
        assertThat(settings.getString("resources.r.class-name")).isEqualTo("a.Resource");
    }

    @ParameterizedTest
    @ValueSource(strings = {"class-name", "settings"})
    void aMissingSettingOfAnEntryIsNamedWithTheCommand(String setting) {
        assertThatThrownBy(() -> CommandLoader.settingsOf(withInspect(ENTRY.withoutPath(setting)), "inspect"))
            .isInstanceOf(CommandConfigurationException.class)
            .hasMessage("Command 'inspect': setting '" + setting + "' is missing");
    }

    @Test
    void anUnknownSettingOfAnEntryIsNamedWithTheCommand() {
        assertThatThrownBy(() -> CommandLoader.settingsOf(
                withInspect(ConfigFactory.parseString("resources {}").withFallback(ENTRY)), "inspect"))
            .isInstanceOf(CommandConfigurationException.class)
            .hasMessageStartingWith("Command 'inspect': unknown setting 'resources'. Known settings: ");
    }

    /** A block {@code commandline} whose one command is the given entry, under the name {@code inspect}. */
    private static Config withInspect(Config entry) {
        return ConfigFactory.parseString("help-order = []").withFallback(entry.atPath("commands.inspect"));
    }
}
