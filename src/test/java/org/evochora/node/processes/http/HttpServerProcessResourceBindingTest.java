package org.evochora.node.processes.http;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Map;

import org.evochora.datapipeline.ServiceManager;
import org.evochora.datapipeline.api.resources.database.IDatabaseReaderProvider;
import org.evochora.node.spi.ProcessStartException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.ConfigFactory;

/**
 * Tests that a resource binding of {@link HttpServerProcess} that cannot be made ends the start of
 * the node, with a message that names the process, the resource, the interface and the reason: a
 * start gives a complete node or none.
 */
@Tag("unit")
class HttpServerProcessResourceBindingTest {

    @Test
    void aResourceTheServiceManagerCannotGiveEndsTheStart() {
        ServiceManager serviceManager = mock(ServiceManager.class);
        when(serviceManager.getResource(eq("index-database"), any()))
            .thenThrow(new IllegalArgumentException("Resource 'index-database' is not built in this node"));

        assertThatThrownBy(() -> new HttpServerProcess("http", Map.of("serviceManager", serviceManager),
                ConfigFactory.parseString("resourceBindings { \"" + IDatabaseReaderProvider.class.getName()
                    + "\" = \"index-database\" }\nroutes {}")))
            .isInstanceOf(ProcessStartException.class)
            .hasMessage("process 'http': resource 'index-database' cannot be bound to "
                + IDatabaseReaderProvider.class.getName() + ": Resource 'index-database' is not built in this node");
    }

    @Test
    void anInterfaceThatIsNotFoundEndsTheStart() {
        assertThatThrownBy(() -> new HttpServerProcess("http", Map.of("serviceManager", mock(ServiceManager.class)),
                ConfigFactory.parseString("resourceBindings { \"org.example.NoInterface\" = \"index-database\" }\nroutes {}")))
            .isInstanceOf(ProcessStartException.class)
            .hasMessage("process 'http': resource 'index-database' cannot be bound to org.example.NoInterface: "
                + "the interface is not found");
    }
}
