package org.evochora.cli.commands.cleanup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.evochora.datapipeline.api.resources.RecordingResource;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link CleanupCommandSettings} reads every setting of the command {@code cleanup},
 * takes none for granted, rejects a setting it does not know, reads every entry of
 * {@code resources} as a definition of a resource, takes the entry {@code storage} names as the
 * storage, and takes {@code resources} and {@code database} as a whole.
 */
@Tag("unit")
class CleanupCommandSettingsTest {

    private static final String OWNER = "Command 'cleanup'";

    private static final Config COMPLETE = ConfigFactory.parseString("""
        resources { any-storage { class-name = "org.evochora.datapipeline.api.resources.RecordingResource", settings { rootDirectory = "/x" } } }
        storage = "any-storage"
        data-directory = "/data"
        database { jdbc-url = "jdbc:h2:/data/db", username = "sa", password = "", max-pool-size = 3 }
        """);

    @Test
    void readsEverySetting() {
        CleanupCommandSettings settings = CleanupCommandSettings.fromConfig(OWNER, COMPLETE);

        assertThat(settings.resources().getString("any-storage.class-name")).isEqualTo(RecordingResource.class.getName());
        assertThat(settings.definitions()).singleElement().satisfies(definition -> {
            assertThat(definition.name()).isEqualTo("any-storage");
            assertThat(definition.build(RecordingResource.class).settings().getString("rootDirectory")).isEqualTo("/x");
        });
        assertThat(settings.storage().name()).isEqualTo("any-storage");
        assertThat(settings.storage().build(RecordingResource.class).settings().getString("rootDirectory")).isEqualTo("/x");
        assertThat(settings.dataDirectory()).isEqualTo("/data");
        assertThat(settings.database().getString("jdbc-url")).isEqualTo("jdbc:h2:/data/db");
        assertThat(settings.database().getInt("max-pool-size")).isEqualTo(3);
    }

    @Test
    void anEntryOfTheResourcesThatCannotBeReadIsNamedWithTheResource() {
        assertThatThrownBy(() -> CleanupCommandSettings.fromConfig(OWNER, COMPLETE.withoutPath("resources.any-storage.class-name")))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Resource 'any-storage': setting 'class-name' is missing");
    }

    @ParameterizedTest
    @ValueSource(strings = {"resources", "storage", "data-directory", "database"})
    void aMissingSettingIsNamed(String setting) {
        assertThatThrownBy(() -> CleanupCommandSettings.fromConfig(OWNER, COMPLETE.withoutPath(setting)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage(OWNER + ": setting '" + setting + "' is missing");
    }

    @Test
    void anUnknownSettingIsNamed() {
        assertThatThrownBy(() -> CleanupCommandSettings.fromConfig(OWNER,
                ConfigFactory.parseString("storage-directory = x").withFallback(COMPLETE)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith(OWNER + ": unknown setting 'storage-directory'. Known settings: ");
    }

    @Test
    void aStorageThatIsNoEntryOfTheResourcesIsNamed() {
        assertThatThrownBy(() -> CleanupCommandSettings.fromConfig(OWNER,
                ConfigFactory.parseString("storage = other-storage").withFallback(COMPLETE)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage(OWNER + ": setting 'storage' names 'other-storage', which is no entry of 'resources'");
    }
}
