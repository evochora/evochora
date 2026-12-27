package org.evochora.cli.commands.inspect;

import org.evochora.cli.commands.CommandRun;
import org.evochora.cli.commands.TestCommandContext;
import org.evochora.datapipeline.api.contracts.TickData;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import static org.junit.jupiter.api.Assertions.assertEquals;

@Tag("unit")
class InspectStorageSubcommandTest {

    @Test
    void theJsonFormatWritesTheTickInProtobufsJsonForm() {
        TickData tick = TickData.newBuilder().setSimulationRunId("run").setTickNumber(42).build();

        JsonObject json = JsonParser.parseString(InspectStorageSubcommand.tickAsJson(tick)).getAsJsonObject();

        assertEquals(42, json.get("tickNumber").getAsLong());
        assertEquals("run", json.get("simulationRunId").getAsString());
    }

    @Test
    void anUnknownFormatIsRejectedAsAnInvalidCommandLine() {
        InspectCommand inspect = new InspectCommand(TestCommandContext.withSettings("inspect", """
            resources { tick-storage { class-name = "a.Storage", settings {} } }
            storage = "tick-storage"
            """));

        int exitCode = CommandRun.of(inspect, "storage", "-r", "run", "-t", "1", "-f", "xml").exitCode();

        assertEquals(2, exitCode);
    }
}
