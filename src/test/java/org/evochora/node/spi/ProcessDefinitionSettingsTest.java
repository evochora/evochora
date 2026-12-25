package org.evochora.node.spi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;

import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link ProcessDefinition.Settings} reads the entries of a block of processes, and that a
 * fault of an entry names the process and the setting.
 */
@Tag("unit")
class ProcessDefinitionSettingsTest {

    private static Map<String, ProcessDefinition.Settings> readAll(String processes) {
        return ProcessDefinition.Settings.readAll(
            ConfigReader.namedWithoutKeyCheck("Node", ConfigFactory.parseString(processes)), "processes");
    }

    @Test
    void readsEveryEntryOfABlockInAlphabeticalOrderAndLeavesOutAnEntrySetToNull() {
        Map<String, ProcessDefinition.Settings> processes = readAll("""
            processes {
              http {
                class-name = "a.Http"
                settings { host = "localhost" }
                require { service-manager = pipeline, "a.name" = broker, gone = null }
              }
              broker { class-name = "a.Broker", settings { port = 1 } }
              gone = null
            }
            """);

        assertThat(processes.keySet()).containsExactly("broker", "http");
        ProcessDefinition.Settings broker = processes.get("broker");
        assertThat(broker.className.name()).isEqualTo("a.Broker");
        assertThat(broker.settings.getInt("port")).isEqualTo(1);
        assertThat(broker.requires).isEmpty();
        ProcessDefinition.Settings http = processes.get("http");
        assertThat(http.settings.getString("host")).isEqualTo("localhost");
        assertThat(http.requires.keySet()).as("a name set to null is not required")
            .containsExactly("a.name", "service-manager");
        assertThat(http.requires).isEqualTo(Map.of("a.name", "broker", "service-manager", "pipeline"));
    }

    @Test
    void anEntryThatCannotBeReadIsNamedWithTheSetting() {
        assertThatThrownBy(() -> readAll("processes.x { settings {} }"))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Process 'x': setting 'class-name' is missing");
        assertThatThrownBy(() -> readAll("processes.x { class-name = a.X }"))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Process 'x': setting 'settings' is missing");
        assertThatThrownBy(() -> readAll("processes.x { class-name = a.X, settings {}, require { y = [z] } }"))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Process 'x': setting 'require.y' must be a string, but was a list");
        assertThatThrownBy(() -> readAll("processes.x { class-name = a.X, settings {}, enabled = true }"))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Process 'x': unknown setting 'enabled'. Known settings: class-name, require, settings");
    }
}
