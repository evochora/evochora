package org.evochora.node.processes.h2;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * The settings of the H2 console and the H2 TCP server, as {@link H2ConsoleProcess.Settings} and
 * {@link H2TcpServerProcess.Settings} read them: every setting is required, a key a process does not know is
 * rejected, and the TCP server takes only the URL of an H2 database file. A process whose settings
 * have a fault is not built; the exception names the setting. The URL is what both tell a client to
 * connect with.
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

    @Test
    void theConsoleReadsEverySetting() {
        H2ConsoleProcess.Settings settings = new H2ConsoleProcess.Settings(ConfigReader.ofEntryWithoutKeyCheck(CONSOLE));

        assertThat(settings.port).isEqualTo(8082);
        assertThat(settings.allowOthers).isTrue();
        assertThat(settings.useSsl).isTrue();
        assertThat(settings.trace).isTrue();
        assertThat(settings.jdbcUrl).isEqualTo("jdbc:h2:/data/indexdb;MODE=PostgreSQL");
        assertThat(settings.username).isEqualTo("sa");
        assertThat(settings.password).isEmpty();
        assertThat(settings.reachableFromNetwork).isTrue();
    }

    @Test
    void theTcpServerReadsEverySettingAndThePathOfTheDatabaseFile() {
        H2TcpServerProcess.Settings settings =
            new H2TcpServerProcess.Settings(ConfigReader.ofEntryWithoutKeyCheck(TCP_SERVER));

        assertThat(settings.tcpPort).isEqualTo(9092);
        assertThat(settings.tcpAllowOthers).isTrue();
        assertThat(settings.databasePath).isEqualTo("/data/indexdb");
        assertThat(settings.reachableFromNetwork).isTrue();
    }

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
