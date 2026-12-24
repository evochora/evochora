package org.evochora.node.processes.pipeline;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;

import org.evochora.datapipeline.PipelineStartException;
import org.evochora.node.spi.ProcessStartException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link ServiceManagerProcess} ends the start of the node for a pipeline that cannot
 * start for a known cause, with the message of the pipeline unchanged.
 */
@Tag("unit")
class ServiceManagerProcessTest {

    @Test
    void aPipelineThatCannotStartForAKnownCauseEndsTheStartOfTheNodeWithItsMessage() {
        assertThatThrownBy(() -> new ServiceManagerProcess("pipeline", Map.of(), ConfigFactory.parseString("""
                startup { auto-start = false, sequence = [], excluded-resources = [] }
                resources { missing { class-name = "org.example.NoResource", settings {} } }
                services {}
                """)))
            .isInstanceOf(ProcessStartException.class)
            .hasMessage("Resource 'missing': setting 'class-name' names 'org.example.NoResource', which is not found")
            .hasCauseInstanceOf(PipelineStartException.class);
    }
}
