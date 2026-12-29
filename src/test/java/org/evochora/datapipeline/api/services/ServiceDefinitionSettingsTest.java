package org.evochora.datapipeline.api.services;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;

import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link ServiceDefinition.Settings} reads the entries of a block of services, and that a
 * fault of an entry names the service and the setting.
 */
@Tag("unit")
class ServiceDefinitionSettingsTest {

    private static Map<String, ServiceDefinition.Settings> readAll(String services) {
        return ServiceDefinition.Settings.readAll(
            ConfigReader.namedWithoutKeyCheck("Pipeline", ConfigFactory.parseString(services)), "services");
    }

    @Test
    void readsEveryEntryOfABlockInAlphabeticalOrderAndLeavesOutAnEntrySetToNull() {
        Map<String, ServiceDefinition.Settings> services = readAll("""
            services {
              writer { class-name = "a.Writer" }
              engine {
                class-name = "an.Engine"
                settings { interval = 5 }
                resources { output { resource = ticks }, gone = null }
              }
              gone = null
            }
            """);

        assertThat(services.keySet()).containsExactly("engine", "writer");
        assertThat(new ServiceDefinition("engine", services.get("engine")).resources())
            .as("the block is held as it stands")
            .isEqualTo(ConfigFactory.parseString("output { resource = ticks }, gone = null"));
        assertThat(new ServiceDefinition("writer", services.get("writer")).resources().isEmpty()).isTrue();
    }

    @Test
    void anEntryThatCannotBeReadIsNamedWithTheSetting() {
        assertThatThrownBy(() -> readAll("services.x { settings {}, resources {} }"))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Service 'x': setting 'class-name' is missing");
        assertThatThrownBy(() -> readAll("services.x { class-name = a.X, settings = 1 }"))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Service 'x': setting 'settings' must be a block, but was 1");
        assertThatThrownBy(() -> readAll("services.x { class-name = a.X, resources = [a] }"))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Service 'x': setting 'resources' must be a block, but was a list");
        assertThatThrownBy(() -> readAll("services.x { class-name = a.X, settings {}, resources {}, init {} }"))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Service 'x': unknown setting 'init'. Known settings: class-name, resources, settings");
    }
}
