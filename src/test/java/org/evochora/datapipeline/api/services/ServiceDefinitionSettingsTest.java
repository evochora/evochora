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
              writer { class-name = "a.Writer", settings {}, resources {} }
              engine {
                class-name = "an.Engine"
                settings { interval = 5 }
                resources { output = "queue-out:ticks?window=5", input = commands, "a.port" = other, gone = null }
              }
              gone = null
            }
            """);

        assertThat(services.keySet()).containsExactly("engine", "writer");
        Map<String, String> bindings = new ServiceDefinition("engine", services.get("engine")).bindings();
        assertThat(bindings.keySet()).as("a binding set to null is not bound")
            .containsExactly("a.port", "input", "output");
        assertThat(bindings).isEqualTo(
            Map.of("a.port", "other", "input", "commands", "output", "queue-out:ticks?window=5"));
        assertThat(new ServiceDefinition("writer", services.get("writer")).bindings()).isEmpty();
    }

    @Test
    void anEntryThatCannotBeReadIsNamedWithTheSetting() {
        assertThatThrownBy(() -> readAll("services.x { settings {}, resources {} }"))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Service 'x': setting 'class-name' is missing");
        assertThatThrownBy(() -> readAll("services.x { class-name = a.X, resources {} }"))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Service 'x': setting 'settings' is missing");
        assertThatThrownBy(() -> readAll("services.x { class-name = a.X, settings {} }"))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Service 'x': setting 'resources' is missing");
        assertThatThrownBy(() -> readAll("services.x { class-name = a.X, settings {}, resources { input = [a] } }"))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Service 'x': setting 'resources.input' must be a string, but was a list");
        assertThatThrownBy(() -> readAll("services.x { class-name = a.X, settings {}, resources {}, init {} }"))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Service 'x': unknown setting 'init'. Known settings: class-name, resources, settings");
    }
}
