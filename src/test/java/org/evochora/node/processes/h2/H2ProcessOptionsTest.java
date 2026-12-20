package org.evochora.node.processes.h2;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;

import org.evochora.node.spi.ProcessStartException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * The options of the H2 console and the H2 TCP server, as {@link H2ConsoleOptions} and
 * {@link H2TcpServerOptions} read them: every option is required, a key a process does not know is
 * rejected, and the TCP server takes only the URL of an H2 database file. A fault of the options
 * ends the start of the node with a {@link ProcessStartException} that names the setting. The URL is what both tell
 * a client to connect with.
 */
@Tag("unit")
class H2ProcessOptionsTest {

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
    void theConsoleReadsEveryOption() {
        H2ConsoleOptions options = H2ConsoleOptions.fromConfig("process 'h2-console'", CONSOLE);

        assertThat(options).isEqualTo(new H2ConsoleOptions(8082, true, true, true,
            "jdbc:h2:/data/indexdb;MODE=PostgreSQL", "sa", "", true));
    }

    @Test
    void theTcpServerReadsEveryOptionAndThePathOfTheDatabaseFile() {
        H2TcpServerOptions options = H2TcpServerOptions.fromConfig("process 'h2-tcp-server'", TCP_SERVER);

        assertThat(options).isEqualTo(new H2TcpServerOptions(9092, true, "/data/indexdb", true));
    }

    @ParameterizedTest
    @ValueSource(strings = {"network", "network.port", "allow-others", "use-ssl", "trace", "database",
        "database.jdbc-url", "database.username", "database.password", "database.reachable-from-network"})
    void theConsoleRequiresEveryOption(String option) {
        assertThatThrownBy(() -> new H2ConsoleProcess("h2-console", Map.of(), CONSOLE.withoutPath(option)))
            .isInstanceOf(ProcessStartException.class)
            .hasMessage("process 'h2-console': setting '" + option + "' is missing");
    }

    @ParameterizedTest
    @ValueSource(strings = {"tcp-port", "tcp-allow-others", "database", "database.jdbc-url",
        "database.reachable-from-network"})
    void theTcpServerRequiresEveryOption(String option) {
        assertThatThrownBy(() -> new H2TcpServerProcess("h2-tcp-server", Map.of(), TCP_SERVER.withoutPath(option)))
            .isInstanceOf(ProcessStartException.class)
            .hasMessage("process 'h2-tcp-server': setting '" + option + "' is missing");
    }

    @Test
    void theTcpServerRejectsAUrlThatIsNoH2Url() {
        Config options = ConfigFactory.parseString("database.jdbc-url = \"jdbc:postgresql://host/db\"")
            .withFallback(TCP_SERVER);

        assertThatThrownBy(() -> new H2TcpServerProcess("h2-tcp-server", Map.of(), options))
            .isInstanceOf(ProcessStartException.class)
            .hasMessage("process 'h2-tcp-server': setting 'database.jdbc-url' is no H2 URL: jdbc:postgresql://host/db");
    }

    @Test
    void anOptionOfTheWrongTypeEndsTheStartNamingTheProcessAndTheSetting() {
        Config wrong = ConfigFactory.parseString("tcp-port = many").withFallback(TCP_SERVER);

        assertThatThrownBy(() -> new H2TcpServerProcess("h2-tcp-server", Map.of(), wrong))
            .isInstanceOf(ProcessStartException.class)
            .hasMessageStartingWith("process 'h2-tcp-server': ")
            .hasMessageContaining("tcp-port");
    }

    /** Whether a process runs is said by the startup sequence of the node, not by an option. */
    @Test
    void theOptionEnabledIsRejectedAsAnUnknownKey() {
        Config disabled = ConfigFactory.parseMap(Map.of("enabled", false));

        assertThatThrownBy(() -> new H2TcpServerProcess("h2-tcp-server", Map.of(), disabled.withFallback(TCP_SERVER)))
            .isInstanceOf(ProcessStartException.class)
            .hasMessageStartingWith("process 'h2-tcp-server': unknown setting 'enabled'");
        assertThatThrownBy(() -> new H2ConsoleProcess("h2-console", Map.of(), disabled.withFallback(CONSOLE)))
            .isInstanceOf(ProcessStartException.class)
            .hasMessageStartingWith("process 'h2-console': unknown setting 'enabled'");
    }

    @Test
    void anUnknownKeyOfTheDatabaseBlockIsRejected() {
        Config whole = ConfigFactory.parseString("database.jdbcUrl = \"jdbc:h2:/x\"").withFallback(TCP_SERVER);

        assertThatThrownBy(() -> new H2TcpServerProcess("h2-tcp-server", Map.of(), whole))
            .isInstanceOf(ProcessStartException.class)
            .hasMessageStartingWith("process 'h2-tcp-server': unknown setting 'database.jdbcUrl'");
    }
}
