package org.evochora.node.processes.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import java.io.IOException;
import java.net.BindException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.Map;

import org.evochora.datapipeline.ServiceManager;
import org.evochora.junit.extensions.logging.ExpectLog;
import org.evochora.junit.extensions.logging.LogLevel;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.evochora.node.spi.ProcessStartException;
import org.evochora.util.CauseChain;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link HttpServerProcess} ends the start of the node when its port cannot be opened
 * because it is in use, with a message that names the process, the port and the reason the
 * operating system gave.
 * <p>
 * Integration test: it holds a free port the operating system names on the address the server is
 * configured for, and starts the server on it.
 */
@Tag("integration")
@ExtendWith(LogWatchExtension.class)
class HttpServerProcessPortInUseTest {

    @Test
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Failed to start Javalin")
    void endsTheStartWhenItsPortIsInUse() throws IOException {
        try (ServerSocket held = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
            int port = held.getLocalPort();
            HttpServerProcess process = new HttpServerProcess("http", Map.of("serviceManager", mock(ServiceManager.class)),
                ConfigFactory.parseString("network { host = \"127.0.0.1\", port = " + port + " }\nroutes {}"));

            assertThatThrownBy(process::start)
                .isInstanceOf(ProcessStartException.class)
                .satisfies(e -> assertThat(e).hasMessage("process 'http': cannot open port " + port + ": "
                    + CauseChain.find(e, BindException.class).getMessage()));
        }
    }
}
