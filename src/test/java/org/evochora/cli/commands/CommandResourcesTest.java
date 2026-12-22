package org.evochora.cli.commands;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.evochora.cli.spi.CommandConfigurationException;
import org.evochora.util.ConfigReader;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link CommandResources} reads the one entry of the setting {@code resources} a command
 * names and no other, reports an entry that cannot be read as a fault of the command's configuration,
 * and describes a name it does not define with the names it does define.
 */
@Tag("unit")
class CommandResourcesTest {

    private static final String OWNER = "Command 'inspect'";

    private static final CommandResources RESOURCES = CommandResources.read(new ConfigReader(OWNER,
        ConfigFactory.parseString("""
            resources {
              "a.storage" { className = "a.Storage", settings { rootDirectory = "/x" } }
              other { className = "b.Storage", settings {} }
              faulty { colour = red }
              wrong-type { className = "a.Storage", settings = 3 }
            }
            """)), OWNER, "resources");

    @Test
    void readsTheEntryOfTheNameItIsAskedFor() {
        assertThat(RESOURCES.definition("a.storage")).hasValueSatisfying(definition -> {
            assertThat(definition.name()).isEqualTo("a.storage");
            assertThat(definition.className()).isEqualTo("a.Storage");
            assertThat(definition.settings().getString("rootDirectory")).isEqualTo("/x");
        });
        assertThat(RESOURCES.definition("absent")).isEmpty();
    }

    @Test
    void anEntryThatCannotBeReadIsAFaultOfTheConfigurationOfTheCommand() {
        assertThatThrownBy(() -> RESOURCES.definition("faulty"))
            .isInstanceOf(CommandConfigurationException.class)
            .hasMessageStartingWith(OWNER + ", resource 'faulty': unknown setting 'colour' (");
        assertThatThrownBy(() -> RESOURCES.definition("wrong-type"))
            .isInstanceOf(CommandConfigurationException.class)
            .hasMessageStartingWith(OWNER + ": ")
            .hasMessageContaining("settings");
    }

    @Test
    void aSettingThatNamesNoEntryIsNamed() {
        assertThat(RESOURCES.required("storage", "other").className()).isEqualTo("b.Storage");
        assertThatThrownBy(() -> RESOURCES.required("storage", "absent"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage(OWNER + ": setting 'storage' names 'absent', which is no entry of 'resources'");
    }

    @Test
    void anUnknownNameIsDescribedWithTheNamesThatAreConfigured() {
        assertThat(RESOURCES.unknown("c"))
            .isEqualTo("Resource 'c' is not configured in the setting resources of the command; configured: "
                + "a.storage, faulty, other, wrong-type.");
        assertThat(CommandResources.read(new ConfigReader(OWNER, ConfigFactory.parseString("resources {}")), OWNER,
                "resources").unknown("c"))
            .isEqualTo("Resource 'c' is not configured in the setting resources of the command; configured: none.");
    }
}
