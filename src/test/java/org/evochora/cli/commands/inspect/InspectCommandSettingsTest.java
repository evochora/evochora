package org.evochora.cli.commands.inspect;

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
 * Tests that {@link InspectCommandSettings} reads every setting of the command {@code inspect},
 * takes none for granted, rejects a setting it does not know, and reads the entry of
 * {@code resources} the setting {@code storage} names and no other entry.
 */
@Tag("unit")
class InspectCommandSettingsTest {

    private static final String OWNER = "Command 'inspect'";

    private static final Config COMPLETE = ConfigFactory.parseString("""
        resources { any-storage { class-name = "a.Storage", settings { rootDirectory = "/x" } } }
        storage = "any-storage"
        """);

    @Test
    void readsEverySetting() {
        InspectCommandSettings settings = InspectCommandSettings.fromConfig(OWNER, COMPLETE);

        assertThat(settings.storage().name()).isEqualTo("any-storage");
        assertThat(settings.storage().className().name()).isEqualTo("a.Storage");
        assertThat(settings.storage().settings().getString("rootDirectory")).isEqualTo("/x");
        assertThat(settings.resources().definition("any-storage")).hasValueSatisfying(definition -> {
            assertThat(definition.name()).isEqualTo(settings.storage().name());
            assertThat(definition.className().name()).isEqualTo(settings.storage().className().name());
            assertThat(definition.settings()).isEqualTo(settings.storage().settings());
            assertThat(definition.initializer()).isEmpty();
        });
    }

    @Test
    void readsOnlyTheEntryOfTheStorageAndNoOtherEntryOfTheResources() {
        InspectCommandSettings settings = InspectCommandSettings.fromConfig(OWNER,
            ConfigFactory.parseString("resources.faulty { unknownKey = 1 }").withFallback(COMPLETE));

        assertThat(settings.storage().name()).isEqualTo("any-storage");
    }

    @Test
    void anEntryOfTheStorageThatCannotBeReadIsNamedWithTheResource() {
        assertThatThrownBy(() -> InspectCommandSettings.fromConfig(OWNER, COMPLETE.withoutPath("resources.any-storage.settings")))
            .isInstanceOf(CommandConfigurationException.class)
            .hasMessage("Resource 'any-storage': setting 'settings' is missing");
    }

    @ParameterizedTest
    @ValueSource(strings = {"resources", "storage"})
    void aMissingSettingIsNamed(String setting) {
        assertThatThrownBy(() -> InspectCommandSettings.fromConfig(OWNER, COMPLETE.withoutPath(setting)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith(OWNER + ": setting '");
    }

    @Test
    void anUnknownSettingIsNamed() {
        assertThatThrownBy(() -> InspectCommandSettings.fromConfig(OWNER,
                ConfigFactory.parseString("profiles {}").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith(OWNER + ": unknown setting 'profiles'. Known settings: ");
    }

    @Test
    void aStorageThatIsNoResourceIsNamed() {
        assertThatThrownBy(() -> InspectCommandSettings.fromConfig(OWNER,
                ConfigFactory.parseString("storage = other").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage(OWNER + ": setting 'storage' names 'other', which is no entry of 'resources'");
    }
}
