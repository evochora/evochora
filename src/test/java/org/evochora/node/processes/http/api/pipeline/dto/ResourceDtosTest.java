package org.evochora.node.processes.http.api.pipeline.dto;

import static org.assertj.core.api.Assertions.assertThat;

import org.evochora.datapipeline.api.resources.IWrappedResource;
import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.api.resources.queues.IInputQueueResource;
import org.evochora.datapipeline.api.services.ResourceBinding;
import org.evochora.datapipeline.resources.queues.MonitoredQueueConsumer;
import org.evochora.datapipeline.resources.queues.NullQueue;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.ConfigFactory;

/**
 * Tests what the status API says of a resource and of the object a port is bound to: each is named by
 * the full name of its class.
 */
@Tag("unit")
class ResourceDtosTest {

    private final NullQueue<String> queue = new NullQueue<>("ticks", ConfigFactory.parseString("metrics-window-seconds = 30"));

    @Test
    void aBindingIsReportedWithTheClassOfTheBoundObject() {
        ResourceContext context = new ResourceContext("reader", "input", IInputQueueResource.class, "ticks", ConfigFactory.empty());
        IWrappedResource bound = queue.getWrappedResource(context).orElseThrow();

        ResourceBindingDto dto = ResourceBindingDto.from(new ResourceBinding(context, bound));

        assertThat(dto.type()).isEqualTo(MonitoredQueueConsumer.class.getName());
        assertThat(dto.portName()).isEqualTo("input");
        assertThat(dto.resourceName()).isEqualTo("ticks");
        assertThat(dto.healthy()).isTrue();
    }

    @Test
    void aResourceIsReportedWithItsClass() {
        assertThat(ResourceStatusDto.from("ticks", queue).type()).isEqualTo(NullQueue.class.getName());
    }
}
