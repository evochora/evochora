package org.evochora.node.processes.h2;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import org.evochora.util.InvalidConfigurationException;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * The settings of the {@link H2ConsoleProcess} and the {@link H2TcpServerProcess}: every setting is
 * required, a key a process does not know is rejected, and the TCP server takes only the URL of an H2
 * database file. A process whose settings have a fault is not built; the exception names the setting.
 */
@Tag("unit")
class H2ProcessSettingsTest {

    private static final Config CONSOLE = ConfigFactory.parseString("""
        network { port = 8082 }
        allow-others = true
        use-ssl = true
        trace = true
        database {
          jdbc-url = "jdbc:h2:/data/indexdb;MODE=PostgreSQL"
          username = "sa"
          password = ""
          reachable-from-network = true
        }
        """);

    private static final Config TCP_SERVER = ConfigFactory.parseString("""
        tcp-port = 9092
        tcp-allow-others = true
        database {
          jdbc-url = "jdbc:h2:/data/indexdb;MODE=PostgreSQL"
          reachable-from-network = true
        }
        """);

    @ParameterizedTest
    @ValueSource(strings = {"network", "network.port", "allow-others", "use-ssl", "trace", "database",
        "database.jdbc-url", "database.username", "database.password", "database.reachable-from-network"})
    void theConsoleRequiresEverySetting(String setting) {
        assertThatThrownBy(() -> new H2ConsoleProcess("h2-console", Map.of(), CONSOLE.withoutPath(setting)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting '" + setting + "' is missing");
    }

    @ParameterizedTest
    @ValueSource(strings = {"tcp-port", "tcp-allow-others", "database", "database.jdbc-url",
        "database.reachable-from-network"})
    void theTcpServerRequiresEverySetting(String setting) {
        assertThatThrownBy(() -> new H2TcpServerProcess("h2-tcp-server", Map.of(), TCP_SERVER.withoutPath(setting)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting '" + setting + "' is missing");
    }

    @Test
    void theTcpServerRejectsAUrlThatIsNoH2Url() {
        Config settings = ConfigFactory.parseString("database.jdbc-url = \"jdbc:postgresql://host/db\"")
            .withFallback(TCP_SERVER);

        assertThatThrownBy(() -> new H2TcpServerProcess("h2-tcp-server", Map.of(), settings))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'database.jdbc-url' is no H2 URL: jdbc:postgresql://host/db");
    }

    @Test
    void aSettingOfTheWrongTypeIsRejectedNamingTheSetting() {
        Config wrong = ConfigFactory.parseString("tcp-port = many").withFallback(TCP_SERVER);

        assertThatThrownBy(() -> new H2TcpServerProcess("h2-tcp-server", Map.of(), wrong))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'tcp-port' must be an integer, but was \"many\"");
    }

    /** Whether a process runs is said by the startup sequence of the node, not by a setting. */
    @Test
    void theSettingEnabledIsRejectedAsAnUnknownKey() {
        Config disabled = ConfigFactory.parseMap(Map.of("enabled", false));

        assertThatThrownBy(() -> new H2TcpServerProcess("h2-tcp-server", Map.of(), disabled.withFallback(TCP_SERVER)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("unknown setting 'enabled'");
        assertThatThrownBy(() -> new H2ConsoleProcess("h2-console", Map.of(), disabled.withFallback(CONSOLE)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("unknown setting 'enabled'");
    }

    @Test
    void anUnknownKeyOfTheDatabaseBlockIsRejected() {
        Config whole = ConfigFactory.parseString("database.jdbcUrl = \"jdbc:h2:/x\"").withFallback(TCP_SERVER);

        assertThatThrownBy(() -> new H2TcpServerProcess("h2-tcp-server", Map.of(), whole))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("unknown setting 'database.jdbcUrl'");
    }
}
