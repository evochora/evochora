package org.evochora.cli.commands.inspect;

import org.evochora.cli.commands.CommandRun;
import org.evochora.cli.commands.TestCommandContext;
import org.evochora.datapipeline.TestMetadataHelper;
import org.evochora.datapipeline.api.contracts.SimulationMetadata;
import org.evochora.datapipeline.api.contracts.TickData;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertEquals;

@Tag("unit")
public class InspectStorageSubcommandTest {

    @Test
    public void theJsonFormatWritesTheTickInProtobufsJsonForm() {
        TickData tick = TickData.newBuilder().setSimulationRunId("run").setTickNumber(42).build();

        JsonObject json = JsonParser.parseString(InspectStorageSubcommand.tickAsJson(tick)).getAsJsonObject();

        assertEquals(42, json.get("tickNumber").getAsLong());
        assertEquals("run", json.get("simulationRunId").getAsString());
    }

    @Test
    public void anUnknownFormatIsRejectedAsAnInvalidCommandLine() {
        InspectCommand inspect = new InspectCommand(TestCommandContext.withSettings("inspect", """
            resources { tick-storage { class-name = "a.Storage", settings {} } }
            storage = "tick-storage"
            """));

        int exitCode = CommandRun.of(inspect, "storage", "-r", "run", "-t", "1", "-f", "xml").exitCode();

        assertEquals(2, exitCode);
    }

    @Test
    public void testCalculateTotalCells_ThrowsException_WhenEnvironmentMissing() throws Exception {
        InspectStorageSubcommand command = new InspectStorageSubcommand();
        Method method = InspectStorageSubcommand.class.getDeclaredMethod("calculateTotalCells", SimulationMetadata.class);
        method.setAccessible(true);

        // Metadata without environment
        SimulationMetadata metadata = SimulationMetadata.newBuilder().build();

        try {
            method.invoke(command, metadata);
            throw new RuntimeException("Should have thrown exception");
        } catch (java.lang.reflect.InvocationTargetException e) {
            assertEquals(IllegalStateException.class, e.getCause().getClass());
            assertEquals("Simulation metadata is missing resolved config. Cannot calculate total cells for decoder.", e.getCause().getMessage());
        }
    }

    @Test
    public void testCalculateTotalCells_ThrowsException_WhenShapeEmpty() throws Exception {
        InspectStorageSubcommand command = new InspectStorageSubcommand();
        Method method = InspectStorageSubcommand.class.getDeclaredMethod("calculateTotalCells", SimulationMetadata.class);
        method.setAccessible(true);

        // Metadata with empty resolvedConfigJson (no environment shape)
        String emptyConfigJson = """
            {
                "environment": {
                    "shape": [],
                    "topology": "BOUND"
                },
                "sampling-interval": 1,
                "accumulated-delta-interval": 100,
                "snapshot-interval": 10,
                "chunk-interval": 1,
                "plugins": [],
                "organisms": [],
                "runtime": {
                    "organism": {
                        "max-energy": 32767,
                        "max-entropy": 8191,
                        "error-penalty-cost": 10
                    },
                    "thermodynamics": {
                        "default": {
                            "class-name": "org.evochora.runtime.thermodynamics.impl.UniversalThermodynamicPolicy",
                            "settings": {
                                "base-energy": 1,
                                "base-entropy": 1
                            }
                        },
                        "overrides": {
                            "instructions": {},
                            "families": {}
                        }
                    }
                }
            }
            """;
        SimulationMetadata metadata = SimulationMetadata.newBuilder()
                .setResolvedConfigJson(emptyConfigJson)
                .build();

        try {
            method.invoke(command, metadata);
            throw new RuntimeException("Should have thrown exception");
        } catch (java.lang.reflect.InvocationTargetException e) {
            assertEquals(IllegalStateException.class, e.getCause().getClass());
            assertEquals("Simulation metadata has empty environment shape. Cannot calculate total cells for decoder.", e.getCause().getMessage());
        }
    }

    @Test
    public void testCalculateTotalCells_ReturnsCorrectTotal_WhenShapePresent() throws Exception {
        InspectStorageSubcommand command = new InspectStorageSubcommand();
        Method method = InspectStorageSubcommand.class.getDeclaredMethod("calculateTotalCells", SimulationMetadata.class);
        method.setAccessible(true);

        // Metadata with environment and shape [10, 20] -> 200
        SimulationMetadata metadata = SimulationMetadata.newBuilder()
                .setResolvedConfigJson(TestMetadataHelper.builder()
                    .shape(10, 20)
                    .build())
                .build();

        int result = (int) method.invoke(command, metadata);
        assertEquals(200, result, "Should return product of dimensions");
    }
}
