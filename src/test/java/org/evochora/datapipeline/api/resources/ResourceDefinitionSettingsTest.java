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

        assertThat(ResourceDefinition.Settings.read(reader, "resources", "a.storage")).isPresent();
        assertThat(ResourceDefinition.Settings.read(reader, "resources", "absent")).isEmpty();
        assertThat(ResourceDefinition.Settings.read(reader, "resources", "gone")).isEmpty();
    }

    @Test
    void anEntryThatCannotBeReadIsNamedAsTheResourceIsWhenItIsBuilt() {
        ConfigReader reader = ConfigReader.namedWithoutKeyCheck(OWNER, ConfigFactory.parseString("""
            resources {
              noBlock { class-name = "a.Storage", settings = 1 }
              unknownKey { class-name = "a.Storage", settings {}, colour = red }
              initWithoutClass { class-name = "a.Storage", settings {}, init { settings {} } }
            }
            """));

        assertThatThrownBy(() -> ResourceDefinition.Settings.read(reader, "resources", "noBlock"))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Resource 'noBlock': setting 'settings' must be a block, but was 1");
        assertThatThrownBy(() -> ResourceDefinition.Settings.read(reader, "resources", "unknownKey"))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("Resource 'unknownKey': unknown setting 'colour'. Known settings: ");
        assertThatThrownBy(() -> ResourceDefinition.Settings.read(reader, "resources", "initWithoutClass"))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Resource 'initWithoutClass': setting 'init.class-name' is missing");
    }
}
