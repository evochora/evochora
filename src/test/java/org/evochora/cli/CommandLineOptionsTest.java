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
 * Tests that {@link CommandLineOptions} reads the block {@code commandline} and the entries of its
 * commands, takes none of their settings for granted, and rejects a setting it does not know.
 */
@Tag("unit")
class CommandLineOptionsTest {

    private static final Config COMPLETE = ConfigFactory.parseString("""
        commands {
            any-name { className = "a.Command", options { storage = "s" } }
        }
        help-order = ["any-name"]
        """);

    private static final Config ENTRY = ConfigFactory.parseString("""
        className = "a.Command"
        options { storage = "s", resources { r { className = "a.Resource" } } }
        """);

    @Test
    void readsEveryOption() {
        CommandLineOptions options = CommandLineOptions.fromConfig(COMPLETE);

        assertThat(options.commands().root().keySet()).containsExactly("any-name");
        assertThat(options.helpOrder()).containsExactly("any-name");
    }

    @ParameterizedTest
    @ValueSource(strings = {"commands", "help-order"})
    void aMissingOptionIsNamed(String option) {
        assertThatThrownBy(() -> CommandLineOptions.fromConfig(COMPLETE.withoutPath(option)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Command line: setting '" + option + "' is missing");
    }

    @Test
    void anUnknownOptionIsNamed() {
        assertThatThrownBy(() -> CommandLineOptions.fromConfig(
                ConfigFactory.parseString("resources {}").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("Command line: unknown setting 'resources' (");
    }

    @Test
    void anEntryIsReadWithItsOptionsAsTheyStand() {
        CommandLineOptions.Entry entry = CommandLineOptions.Entry.fromConfig("inspect", ENTRY);

        assertThat(entry.className()).isEqualTo("a.Command");
        assertThat(entry.options().getString("storage")).isEqualTo("s");
        assertThat(entry.options().getString("resources.r.className")).isEqualTo("a.Resource");
    }

    @ParameterizedTest
    @ValueSource(strings = {"className", "options"})
    void aMissingSettingOfAnEntryIsNamedWithTheCommand(String setting) {
        assertThatThrownBy(() -> CommandLineOptions.Entry.fromConfig("inspect", ENTRY.withoutPath(setting)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Command 'inspect': setting '" + setting + "' is missing");
    }

    @Test
    void anUnknownSettingOfAnEntryIsNamedWithTheCommand() {
        assertThatThrownBy(() -> CommandLineOptions.Entry.fromConfig("inspect",
                ConfigFactory.parseString("resources {}").withFallback(ENTRY)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("Command 'inspect': unknown setting 'resources' (");
    }
}
