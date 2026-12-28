package org.evochora.datapipeline.services.analytics.plugins;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.evochora.datapipeline.api.analytics.SchemaColumn;
import org.evochora.datapipeline.api.analytics.SchemaRows;
import org.evochora.datapipeline.api.analytics.ManifestEntry;
import org.evochora.datapipeline.api.contracts.OrganismState;
import org.evochora.datapipeline.api.contracts.TickData;
import org.evochora.runtime.isa.Instruction;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.ConfigFactory;

@Tag("unit")
class InstructionUsagePluginTest {

    private InstructionUsagePlugin plugin;

    @BeforeEach
    void setUp() {
        plugin = new InstructionUsagePlugin("instructions", ConfigFactory.parseString(
            "analysis-interval = 1, failures-metric-id = instruction_failures"));
        plugin.initialize(null);
    }

    @Test
    void testSchema_IsCreatedDynamically() {
        // We know from Instruction.java that there are at least these families
        assertThat(SchemaColumn.of(plugin.getSchema()).stream().map(c -> c.name()))
            .contains("tick", "arithmetic", "controlflow", "data", "failure_count");
    }

    @Test
    void testExtractRows_CountsFamiliesAndFailuresCorrectly() {
        // Use the new public API to get a valid opcode
        Instruction.InstructionInfo addrInfo = Instruction.getInstructionSetInfo().stream()
            .filter(info -> info.name().equals("ADDR")).findFirst().orElseThrow();
        Instruction.InstructionInfo jmpiInfo = Instruction.getInstructionSetInfo().stream()
            .filter(info -> info.name().equals("JMPI")).findFirst().orElseThrow();

        TickData tick = TickData.newBuilder()
            .setTickNumber(123L)
            .addOrganisms(OrganismState.newBuilder()
                .setInstructionOpcodeId(addrInfo.opcodeId())
                .setInstructionFailed(false))
            .addOrganisms(OrganismState.newBuilder()
                .setInstructionOpcodeId(addrInfo.opcodeId())
                .setInstructionFailed(true))  // 1 failed arithmetic
            .addOrganisms(OrganismState.newBuilder()
                .setInstructionOpcodeId(jmpiInfo.opcodeId())
                .setInstructionFailed(false))
            .addOrganisms(OrganismState.newBuilder()) // 1 with no instruction (not counted)
            .build();

        List<Object[]> rows = rowsOf(tick);
        assertThat(rows).hasSize(1);

        Object[] row = rows.get(0);

        List<String> columnNames = SchemaColumn.of(plugin.getSchema()).stream().map(c -> c.name()).collect(Collectors.toList());
        int tickIndex = columnNames.indexOf("tick");
        int arithIndex = columnNames.indexOf("arithmetic");
        int cfIndex = columnNames.indexOf("controlflow");
        int dataIndex = columnNames.indexOf("data");
        int failureIndex = columnNames.indexOf("failure_count");

        assertThat(row[tickIndex]).isEqualTo(123L);
        assertThat(row[arithIndex]).isEqualTo(2);
        assertThat(row[cfIndex]).isEqualTo(1);
        assertThat(row[dataIndex]).isEqualTo(0);
        assertThat(row[failureIndex]).isEqualTo(1);  // 1 of 3 instructions failed
    }

    @Test
    void theFailuresBelowTheSharesComeFromTheirOwnTableAtTheChartsResolution() {
        ManifestEntry entry = plugin.getManifestEntry();

        assertThat(entry.companions).hasSize(1);
        ManifestEntry.Companion failures = entry.companions.get(0);
        assertThat(failures.tableId()).isEqualTo("instruction_failures");
        assertThat(failures.followsResolution()).isTrue();
        // Grouping by text is left to the chart: the browser's DuckDB does not survive it
        assertThat(failures.query()).doesNotContainIgnoringCase("group by");
        assertThat(entry.outputColumns).contains("bucket_size");
        assertThat(entry.generatedQuery).contains("AS bucket_size");

        @SuppressWarnings("unchecked")
        Map<String, Object> lower = (Map<String, Object>) entry.visualization.config.get("lower");
        assertThat(lower)
            .containsEntry("metric", "instruction_failures")
            .containsEntry("group", "instruction")
            .containsEntry("detail", "reason")
            .containsEntry("value", "count")
            .containsEntry("bucketSize", "bucket_size");
    }

    @Test
    void theFailuresTableCanBeRenamed() {
        InstructionUsagePlugin renamed = new InstructionUsagePlugin("instructions", ConfigFactory.parseMap(
            Map.of("analysis-interval", 1, "failures-metric-id", "fails")));

        ManifestEntry entry = renamed.getManifestEntry();

        @SuppressWarnings("unchecked")
        Map<String, Object> lower = (Map<String, Object>) entry.visualization.config.get("lower");
        assertThat(entry.companions.get(0).tableId()).isEqualTo("fails");
        assertThat(lower).containsEntry("metric", "fails");
    }

    /** Extracts the rows of a recording and holds them against the plugin's schema. */
    private List<Object[]> rowsOf(TickData tick) {
        List<Object[]> rows = plugin.extractRows(tick);
        SchemaRows.assertRowsMatch(plugin.getSchema(), rows);
        return rows;
    }
}
