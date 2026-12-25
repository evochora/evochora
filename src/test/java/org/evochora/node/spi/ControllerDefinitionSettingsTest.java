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
 * Tests that {@link ControllerDefinition.Settings} reads the entries of a block of controllers, and
 * that a fault of an entry names the controller and the setting.
 */
@Tag("unit")
class ControllerDefinitionSettingsTest {

    private static Map<String, ControllerDefinition.Settings> readAll(String controllers) {
        return ControllerDefinition.Settings.readAll(
            ConfigReader.namedWithoutKeyCheck("Server", ConfigFactory.parseString(controllers)), "controllers");
    }

    @Test
    void readsEveryEntryOfABlockInAlphabeticalOrderAndLeavesOutAnEntrySetToNull() {
        Map<String, ControllerDefinition.Settings> controllers = readAll("""
            controllers {
              ticks { class-name = "a.Ticks", path = "/ticks", settings { size = 1 } }
              runs { class-name = "a.Runs", path = "/runs/", settings {} }
              gone = null
            }
            """);

        assertThat(controllers.keySet()).containsExactly("runs", "ticks");
        assertThat(controllers.get("runs").path).isEqualTo("/runs/");
        ControllerDefinition.Settings ticks = controllers.get("ticks");
        assertThat(ticks.className.name()).isEqualTo("a.Ticks");
        assertThat(ticks.path).isEqualTo("/ticks");
        assertThat(ticks.settings.getInt("size")).isEqualTo(1);
    }

    @Test
    void anEntryThatCannotBeReadIsNamedWithTheSetting() {
        assertRejected("{ path = /x, settings {} }", "controller 'x': setting 'class-name' is missing");
        assertRejected("{ class-name = a.X, settings {} }", "controller 'x': setting 'path' is missing");
        assertRejected("{ class-name = a.X, path = /x }", "controller 'x': setting 'settings' is missing");
        assertRejected("{ class-name = a.X, path = /x, settings = 5 }",
            "controller 'x': setting 'settings' must be a block, but was 5");
        assertRejected("{ class-name = a.X, path = api, settings {} }",
            "controller 'x': setting 'path' must begin with '/', but was api");
        assertRejected("{ class-name = a.X, path = /x, settings {}, enabled = true }",
            "controller 'x': unknown setting 'enabled'. Known settings: class-name, path, settings");
        assertRejected("= 5", "controller 'x': the entry must be a block, but was 5");
    }

    private static void assertRejected(String entry, String message) {
        assertThatThrownBy(() -> readAll("controllers.x " + entry))
            .isExactlyInstanceOf(InvalidConfigurationException.class).hasMessage(message);
    }
}
