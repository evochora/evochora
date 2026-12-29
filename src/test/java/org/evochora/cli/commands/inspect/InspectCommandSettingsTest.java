package org.evochora.cli.commands.inspect;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
 * Tests that {@link InspectCommandSettings} reads every setting of the command {@code inspect},
 * takes none for granted, rejects a setting it does not know, and reads the entry of
 * {@code resources} the setting {@code storage} names and no other entry.
 */
@Tag("unit")
class InspectCommandSettingsTest {

    private static final String OWNER = "Command 'inspect'";

    private static final Config COMPLETE = ConfigFactory.parseString("""
        resources { any-storage { class-name = "org.evochora.datapipeline.api.resources.RecordingResource", settings { rootDirectory = "/x" } } }
        storage = "any-storage"
        """);

    @Test
    void readsEverySetting() {
        InspectCommandSettings settings = InspectCommandSettings.fromConfig(OWNER, COMPLETE);

        assertThat(settings.storage().name()).isEqualTo("any-storage");
        RecordingResource storage = settings.storage().build(RecordingResource.class);
        assertThat(storage.settings().getString("rootDirectory")).isEqualTo("/x");
        assertThat(settings.resources().definition("any-storage")).hasValueSatisfying(definition -> {
            assertThat(definition.name()).isEqualTo(settings.storage().name());
            assertThat(definition.build(RecordingResource.class).settings()).isEqualTo(storage.settings());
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
        assertThatThrownBy(() -> InspectCommandSettings.fromConfig(OWNER, COMPLETE.withoutPath("resources.any-storage.class-name")))
            .isInstanceOf(CommandConfigurationException.class)
            .hasMessage("Resource 'any-storage': setting 'class-name' is missing");
    }

    @ParameterizedTest
    @ValueSource(strings = {"resources", "storage"})
    void aMissingSettingIsNamed(String setting) {
        assertThatThrownBy(() -> InspectCommandSettings.fromConfig(OWNER, COMPLETE.withoutPath(setting)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith(OWNER + ": setting '");
    }

    @Test
    void anUnknownSettingIsNamed() {
        assertThatThrownBy(() -> InspectCommandSettings.fromConfig(OWNER,
                ConfigFactory.parseString("profiles {}").withFallback(COMPLETE)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith(OWNER + ": unknown setting 'profiles'. Known settings: ");
    }

    @Test
    void aStorageThatIsNoResourceIsNamed() {
        assertThatThrownBy(() -> InspectCommandSettings.fromConfig(OWNER,
                ConfigFactory.parseString("storage = other").withFallback(COMPLETE)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage(OWNER + ": setting 'storage' names 'other', which is no entry of 'resources'");
    }
}
