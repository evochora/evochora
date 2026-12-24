package org.evochora.datapipeline.api.resources;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;

import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link ResourceDefinition.Settings} reads the entries of a block of resources, all of
 * them or the one of a given name and no other, and that a fault of an entry names the resource and
 * the setting.
 */
@Tag("unit")
class ResourceDefinitionSettingsTest {

    private static final String OWNER = "Command 'inspect'";

    @Test
    void readsEveryEntryOfABlockInAlphabeticalOrderAndLeavesOutAnEntrySetToNull() {
        ConfigReader reader = ConfigReader.namedWithoutKeyCheck(OWNER, ConfigFactory.parseString("""
            resources {
              storage { class-name = "a.Storage", settings { rootDirectory = "/x" } }
              database {
                class-name = "a.Database"
                settings {}
                init { class-name = "an.Initializer", settings { directory = "/tmp" } }
              }
              gone = null
            }
            """));

        Map<String, ResourceDefinition.Settings> resources = ResourceDefinition.Settings.readAll(reader, "resources");

        assertThat(resources.keySet()).containsExactly("database", "storage");
        ResourceDefinition.Settings database = resources.get("database");
        assertThat(database.className.name()).isEqualTo("a.Database");
        assertThat(database.settings.isEmpty()).isTrue();
        assertThat(database.initializer).hasValueSatisfying(initializer -> {
            assertThat(initializer.className.name()).isEqualTo("an.Initializer");
            assertThat(initializer.settings.getString("directory")).isEqualTo("/tmp");
        });
        ResourceDefinition.Settings storage = resources.get("storage");
        assertThat(storage.className.name()).isEqualTo("a.Storage");
        assertThat(storage.settings.getString("rootDirectory")).isEqualTo("/x");
        assertThat(storage.initializer).isEmpty();
    }

    @Test
    void readsTheOneEntryOfAGivenNameAndNoOther() {
        ConfigReader reader = ConfigReader.namedWithoutKeyCheck(OWNER, ConfigFactory.parseString("""
            resources {
              "a.storage" { class-name = "a.Storage", settings {} }
              faulty { colour = red }
              gone = null
            }
            """));

        assertThat(ResourceDefinition.Settings.read(reader, "resources", "a.storage"))
            .hasValueSatisfying(settings -> assertThat(settings.className.name()).isEqualTo("a.Storage"));
        assertThat(ResourceDefinition.Settings.read(reader, "resources", "absent")).isEmpty();
        assertThat(ResourceDefinition.Settings.read(reader, "resources", "gone")).isEmpty();
    }

    @Test
    void anEntryThatCannotBeReadIsNamedAsTheResourceIsWhenItIsBuilt() {
        ConfigReader reader = ConfigReader.namedWithoutKeyCheck(OWNER, ConfigFactory.parseString("""
            resources {
              noSettings { class-name = "a.Storage" }
              unknownKey { class-name = "a.Storage", settings {}, colour = red }
              initWithoutClass { class-name = "a.Storage", settings {}, init { settings {} } }
            }
            """));

        assertThatThrownBy(() -> ResourceDefinition.Settings.read(reader, "resources", "noSettings"))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Resource 'noSettings': setting 'settings' is missing");
        assertThatThrownBy(() -> ResourceDefinition.Settings.read(reader, "resources", "unknownKey"))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("Resource 'unknownKey': unknown setting 'colour'. Known settings: ");
        assertThatThrownBy(() -> ResourceDefinition.Settings.read(reader, "resources", "initWithoutClass"))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Resource 'initWithoutClass': setting 'init.class-name' is missing");
    }
}
