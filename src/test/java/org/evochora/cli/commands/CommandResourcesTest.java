package org.evochora.cli.commands;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.evochora.cli.spi.CommandConfigurationException;
import org.evochora.datapipeline.api.resources.RecordingResource;
import org.evochora.datapipeline.api.resources.ResourceDefinition;
import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link CommandResources} reads the one entry of the setting {@code resources} a command
 * names and no other, reports an entry that cannot be read as a fault of the configuration, and
 * describes a name it does not define with the names it does define.
 */
@Tag("unit")
class CommandResourcesTest {

    private static final String OWNER = "Command 'inspect'";

    private static final CommandResources RESOURCES = CommandResources.read(ConfigReader.namedWithoutKeyCheck(OWNER,
        ConfigFactory.parseString("""
            resources {
              "a.storage" { class-name = "org.evochora.datapipeline.api.resources.RecordingResource", settings { rootDirectory = "/x" } }
              other { class-name = "org.evochora.datapipeline.api.resources.RecordingResource", settings { rootDirectory = "/y" } }
              faulty { colour = red }
              wrong-type { class-name = "a.Storage", settings = 3 }
            }
            """)), "resources");

    @Test
    void readsTheEntryOfTheNameItIsAskedFor() {
        assertThat(RESOURCES.definition("a.storage")).hasValueSatisfying(definition -> {
            assertThat(definition.name()).isEqualTo("a.storage");
            assertThat(definition.build(RecordingResource.class).settings().getString("rootDirectory")).isEqualTo("/x");
        });
        assertThat(RESOURCES.definition("absent")).isEmpty();
    }

    @Test
    void anEntryThatCannotBeReadIsAFaultOfTheConfigurationOfTheCommand() {
        assertThatThrownBy(() -> RESOURCES.definition("faulty"))
            .isInstanceOf(CommandConfigurationException.class)
            .hasMessageStartingWith("Resource 'faulty': unknown setting 'colour'. Known settings: ");
        assertThatThrownBy(() -> RESOURCES.definition("wrong-type"))
            .isInstanceOf(CommandConfigurationException.class)
            .hasMessage("Resource 'wrong-type': setting 'settings' must be a block, but was 3");
    }

    @Test
    void aSettingThatNamesNoEntryIsNamed() {
        ResourceDefinition other = RESOURCES.required("storage", "other");
        assertThat(other.name()).isEqualTo("other");
        assertThat(other.build(RecordingResource.class).settings().getString("rootDirectory")).isEqualTo("/y");
        assertThatThrownBy(() -> RESOURCES.required("storage", "absent"))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage(OWNER + ": setting 'storage' names 'absent', which is no entry of 'resources'");
    }

    @Test
    void anUnknownNameIsDescribedWithTheNamesThatAreConfigured() {
        assertThat(RESOURCES.unknown("c"))
            .isEqualTo("Resource 'c' is not configured in the setting resources of the command; configured: "
                + "a.storage, faulty, other, wrong-type.");
        assertThat(CommandResources.read(
                ConfigReader.namedWithoutKeyCheck(OWNER, ConfigFactory.parseString("resources {}")), "resources").unknown("c"))
            .isEqualTo("Resource 'c' is not configured in the setting resources of the command; configured: none.");
    }
}
