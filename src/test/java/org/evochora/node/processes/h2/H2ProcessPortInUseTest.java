package org.evochora.node.processes.h2;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.BindException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.Map;
import java.util.UUID;

import org.evochora.junit.extensions.logging.ExpectLog;
import org.evochora.junit.extensions.logging.FailOnLog;
import org.evochora.junit.extensions.logging.LogLevel;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.evochora.node.spi.ProcessStartException;
import org.evochora.util.CauseChain;
import org.h2.engine.SysProperties;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import com.typesafe.config.ConfigFactory;

/**
 * Tests that the H2 console and the H2 TCP server end the start of the node when their port cannot
 * be opened because it is in use, with a message that names the process, the port and the reason
 * the operating system gave, and that the TCP server, once it has opened its port, names the URL a
 * client connects with.
 * <p>
 * Integration test: each test of a port in use holds a free port the operating system names and starts the process
 * on it. The port is held on the address H2 opens its ports on in this JVM, which H2 reads once,
 * when it is first used, so that the two collide on every operating system. The database is
 * declared reachable from the network, so that the process leaves that address as it is.
 */
@Tag("integration")
@ExtendWith(LogWatchExtension.class)
class H2ProcessPortInUseTest {

    @Test
    void theTcpServerEndsTheStartWhenItsPortIsInUse() throws IOException {
        try (ServerSocket held = holdAFreePort()) {
            int port = held.getLocalPort();
            H2TcpServerProcess process = new H2TcpServerProcess("h2-tcp-server", Map.of(), ConfigFactory.parseString(
                "tcp-port = " + port + "\ntcp-allow-others = false\n" + database("")));

            assertThatThrownBy(process::start)
                .isInstanceOf(ProcessStartException.class)
                .satisfies(e -> assertThat(e).hasMessage("cannot open port " + port + ": "
                    + CauseChain.find(e, BindException.class).getMessage()));
        }
    }

    @Test
    void theConsoleEndsTheStartWhenItsPortIsInUse() throws IOException {
        try (ServerSocket held = holdAFreePort()) {
            int port = held.getLocalPort();
            H2ConsoleProcess process = new H2ConsoleProcess("h2-console", Map.of(), ConfigFactory.parseString(
                "network { port = " + port + " }\nallow-others = false\nuse-ssl = false\ntrace = false\n"
                    + database("username = \"sa\", password = \"\", ")));

            assertThatThrownBy(process::start)
                .isInstanceOf(ProcessStartException.class)
                .satisfies(e -> assertThat(e).hasMessage("cannot open port " + port + ": "
                    + CauseChain.find(e, BindException.class).getMessage()));
        }
    }

    /** The path in the URL is what follows {@code jdbc:h2:} in the setting, without the parameters. */
    @Test
    @FailOnLog(level = LogLevel.INFO)
    @ExpectLog(level = LogLevel.INFO,
        messagePattern = "H2 TCP server: jdbc:h2:tcp://localhost:0//data/indexdb \\(localhost only\\)")
    void theTcpServerNamesTheUrlOfTheDatabaseFileWithoutItsParameters() {
        H2TcpServerProcess process = new H2TcpServerProcess("h2-tcp-server", Map.of(), ConfigFactory.parseString("""
            tcp-port = 0
            tcp-allow-others = false
            database { jdbc-url = "jdbc:h2:/data/indexdb;MODE=PostgreSQL", reachable-from-network = true }
            """));

        process.start();
        process.stop();
    }

    /**
     * The settings of an in-memory database that may be reached from the network.
     *
     * @param credentials the settings of the login a process needs, each followed by a comma, or
     *                    nothing for a process that needs none
     */
    private static String database(String credentials) {
        return "database { " + credentials + "jdbc-url = \"jdbc:h2:mem:" + UUID.randomUUID()
            + "\", reachable-from-network = true }";
    }

    /** Holds a free port on the address H2 opens its ports on: the one it was told, or every address. */
    private static ServerSocket holdAFreePort() throws IOException {
        String bindAddress = SysProperties.BIND_ADDRESS;
        InetAddress address = bindAddress == null || bindAddress.isEmpty() ? null : InetAddress.getByName(bindAddress);
        return new ServerSocket(0, 50, address);
    }
}
