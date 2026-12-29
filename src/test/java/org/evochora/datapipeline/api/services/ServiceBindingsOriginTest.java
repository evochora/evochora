package org.evochora.datapipeline.api.services;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

import org.evochora.datapipeline.api.resources.IResource;
import org.evochora.datapipeline.api.resources.RecordingResource;
import org.evochora.datapipeline.api.resources.queues.IInputQueueResource;
import org.evochora.datapipeline.api.services.Ports.Port;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that every message about a binding from a file ends with the file and the line of what is wrong.
 */
@Tag("integration")
class ServiceBindingsOriginTest {

    private static final Ports PORTS = new Ports();
    private static final Port<IResource> TRACKER = PORTS.add("tracker", IResource.class);
    static {
        PORTS.add("input", IInputQueueResource.class);
    }

    @TempDir
    private Path dir;

    private static ServiceBindings bindings(Config block) {
        return new ServiceBindings("service", block,
            Map.of("tracker", new RecordingResource("tracker", ConfigFactory.empty())), Set.of("excluded"));
    }

    @Test
    void everyMessageEndsWithThePlace() throws IOException {
        Path file = Files.writeString(dir.resolve("run.conf"), """
            undefined.output {
              resource = missing
            }
            excluded.output { resource = excluded }
            unknown.output { resource = tracker }
            unoffered.input { resource = tracker }
            settings.tracker { resource = tracker, settings { a = 1 } }
            rule.tracker { resource = tracker }
            """);
        Config blocks = ConfigFactory.parseFile(file.toFile());

        assertThatThrownBy(() -> bindings(blocks.getConfig("undefined"))).hasMessageEndingWith(" (" + file + ": 2)");
        assertThatThrownBy(() -> bindings(blocks.getConfig("excluded")).requireBuiltResources())
            .hasMessageEndingWith(" (" + file + ": 4)");
        assertThatThrownBy(() -> bindings(blocks.getConfig("unknown")).bind(PORTS)).hasMessageEndingWith(" (" + file + ": 5)");
        assertThatThrownBy(() -> bindings(blocks.getConfig("unoffered")).bind(PORTS)).hasMessageEndingWith(" (" + file + ": 6)");
        assertThatThrownBy(() -> bindings(blocks.getConfig("settings")).bind(PORTS)).hasMessageEndingWith(" (" + file + ": 7)");
        assertThat(bindings(blocks.getConfig("rule")).bind(PORTS).invalid(TRACKER, "is wrong"))
            .hasMessage("setting 'resources.tracker' is wrong (" + file + ": 8)");
    }
}
