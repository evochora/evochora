package org.evochora.datapipeline.services.analytics.plugins;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;

import org.evochora.datapipeline.api.analytics.SchemaRows;
import org.evochora.datapipeline.api.analytics.ColumnType;
import org.evochora.datapipeline.api.analytics.ManifestEntry;
import org.evochora.datapipeline.api.analytics.TableSchema;
import org.evochora.datapipeline.api.contracts.OrganismState;
import org.evochora.datapipeline.api.contracts.TickData;
import org.evochora.datapipeline.api.memory.MemoryEstimate;
import org.evochora.datapipeline.api.memory.EstimateAssumptions;
import org.evochora.datapipeline.api.memory.ObjectLayout;
import org.evochora.datapipeline.api.memory.SimulationParameters;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.ConfigFactory;

/**
 * Unit tests for GenomePopulationPlugin.
 * <p>
 * The table is the population side of the clade view, so the tests pin what counts as a carrier
 * and that no genome is dropped in favour of another.
 */
@Tag("unit")
class GenomePopulationPluginTest {

    private GenomePopulationPlugin plugin;

    @BeforeEach
    void setUp() {
        plugin = new GenomePopulationPlugin();
        plugin.configure("genome_population", ConfigFactory.parseString(
            "analysis-interval = 1, lineage-metric-id = genome_lineage, mutation-summary-metric-id = mutation_summary"));
        plugin.initialize(null);
    }

    @Test
    void schemaCarriesTheGenomeAndItsCarriers() {
        TableSchema schema = plugin.getSchema();

        assertThat(schema.getColumnCount()).isEqualTo(3);
        assertThat(schema.getColumns().get(0).name()).isEqualTo("tick");
        assertThat(schema.getColumns().get(0).type()).isEqualTo(ColumnType.BIGINT);
        assertThat(schema.getColumns().get(1).name()).isEqualTo("genome_hash");
        assertThat(schema.getColumns().get(1).type()).isEqualTo(ColumnType.BIGINT);
        assertThat(schema.getColumns().get(2).name()).isEqualTo("count");
        assertThat(schema.getColumns().get(2).type()).isEqualTo(ColumnType.INTEGER);
    }

    @Test
    void everyLivingGenomeGetsARow() {
        TickData tick = TickData.newBuilder()
            .setTickNumber(1000)
            .addOrganisms(alive(1, 0xAAAA))
            .addOrganisms(alive(2, 0xAAAA))
            .addOrganisms(alive(3, 0xBBBB))
            .build();

        List<Object[]> rows = rowsOf(tick);

        assertThat(rows).hasSize(2);
        assertThat(rows).allSatisfy(row -> assertThat(row[0]).isEqualTo(1000L));
        assertThat(rows).extracting(row -> row[1]).containsExactlyInAnyOrder(0xAAAAL, 0xBBBBL);
        assertThat(rows).extracting(row -> row[2]).containsExactlyInAnyOrder(2, 1);
    }

    @Test
    void noGenomeIsDroppedInFavourOfAnother() {
        // A ranking would keep the large ones; a clade is only complete with all of its members
        TickData.Builder builder = TickData.newBuilder().setTickNumber(1000);
        for (int i = 0; i < 200; i++) {
            builder.addOrganisms(alive(i, 1000 + i));
        }

        assertThat(rowsOf(builder.build())).hasSize(200);
    }

    @Test
    void theDeadAreNoLongerPopulation() {
        // They appear once in the recording after their death and must not be counted there
        TickData tick = TickData.newBuilder()
            .setTickNumber(1000)
            .addOrganisms(alive(1, 0xAAAA))
            .addOrganisms(alive(2, 0xAAAA).toBuilder().setIsDead(true).build())
            .build();

        Object[] row = rowsOf(tick).get(0);

        assertThat(row[2]).isEqualTo(1);
    }

    @Test
    void anOrganismWithoutAGenomeIsNoCarrier() {
        TickData tick = TickData.newBuilder()
            .setTickNumber(1000)
            .addOrganisms(alive(1, 0))
            .addOrganisms(alive(2, 0xAAAA))
            .build();

        List<Object[]> rows = rowsOf(tick);

        assertThat(rows).hasSize(1);
        assertThat(rows.get(0)[1]).isEqualTo(0xAAAAL);
    }

    @Test
    void anExtinctPopulationProducesNoRow() {
        // A zero row would claim a genome is alive with no carriers
        TickData tick = TickData.newBuilder().setTickNumber(1000).build();

        assertThat(rowsOf(tick)).isEmpty();
    }

    @Test
    void countsDoNotCarryOverBetweenRecordings() {
        TickData first = TickData.newBuilder()
            .setTickNumber(1000)
            .addOrganisms(alive(1, 0xAAAA))
            .addOrganisms(alive(2, 0xAAAA))
            .build();
        TickData second = TickData.newBuilder()
            .setTickNumber(2000)
            .addOrganisms(alive(1, 0xAAAA))
            .build();

        rowsOf(first);
        List<Object[]> rows = rowsOf(second);

        assertThat(rows).hasSize(1);
        assertThat(rows.get(0)[2]).isEqualTo(1);
    }

    @Test
    void theChartReadsTheLineageAndTheMutationsAlongsideTheCounts() {
        ManifestEntry entry = plugin.getManifestEntries().get(0);

        assertThat(entry.id).isEqualTo("genome_clades");
        assertThat(entry.tableId).isEqualTo("genome_population");
        assertThat(entry.visualization.type).isEqualTo("clade-area-chart");
        assertThat(entry.companions).hasSize(2);
        assertThat(entry.companions.get(0).tableId()).isEqualTo("genome_lineage");
        assertThat(entry.companions.get(0).query()).contains("parent_genome_hash");
        assertThat(entry.companions.get(1).tableId()).isEqualTo("mutation_summary");
    }

    @Test
    void theChartFindsAFoundingMutationFromTheColumnsItAsksFor() {
        // The founding mutation of a genome is what its first carrier received, and the chart
        // picks that carrier itself - so the birth and the organism it is decided by have to be
        // in the answer, next to what the band shows of the event
        String query = plugin.getManifestEntry().companions.get(1).query();

        assertThat(query)
            .contains("birth_tick")
            .contains("organism_id")
            .contains("event_index")
            .contains("kind")
            .doesNotContain("plugin_class")
            .contains("cell_count")
            .contains("position");
    }

    @Test
    void neitherCompanionIsCondensedByItsQuery() {
        // Grouping by genome hash is a hash aggregation over an unsorted column, which the
        // browser's DuckDB build fails at beyond a few thousand rows. The chart picks the
        // earliest edge and the first carrier of a genome itself, so the queries have nothing
        // to condense.
        for (ManifestEntry.Companion companion : plugin.getManifestEntry().companions) {
            assertThat(companion.query())
                .doesNotContainIgnoringCase("group by")
                .doesNotContainIgnoringCase("min(");
        }
    }

    @Test
    void genomeHashesLeaveAsTextInEveryQuery() {
        // 64 bits do not survive a JavaScript number: two genomes would silently become one
        ManifestEntry entry = plugin.getManifestEntry();

        assertThat(entry.generatedQuery).contains("genome_hash::VARCHAR");
        assertThat(entry.companions.get(0).query())
            .contains("genome_hash::VARCHAR")
            .contains("parent_genome_hash::VARCHAR");
        assertThat(entry.companions.get(1).query()).contains("genome_hash::VARCHAR");
    }

    @Test
    void theChartIsToldWhichCompanionIsWhich() {
        // The chart reads its companions by metric id, so it does not depend on the order the
        // manifest lists them in
        ManifestEntry entry = plugin.getManifestEntry();

        assertThat(entry.visualization.config.get("lineageMetric")).isEqualTo("genome_lineage");
        assertThat(entry.visualization.config.get("causeMetric")).isEqualTo("mutation_summary");
    }

    @Test
    void theCompanionMetricsCanBeNamedInConfiguration() {
        GenomePopulationPlugin configured = new GenomePopulationPlugin();
        configured.configure("genome_population", ConfigFactory.parseMap(Map.of(
            "analysis-interval", 1,
            "lineage-metric-id", "other_lineage",
            "mutation-summary-metric-id", "other_summary")));

        ManifestEntry entry = configured.getManifestEntry();

        assertThat(entry.companions.get(0).tableId()).isEqualTo("other_lineage");
        assertThat(entry.companions.get(1).tableId()).isEqualTo("other_summary");
        assertThat(entry.visualization.config.get("lineageMetric")).isEqualTo("other_lineage");
        assertThat(entry.visualization.config.get("causeMetric")).isEqualTo("other_summary");
    }

    @Test
    void aCompanionMetricCannotBeNamedEmpty() {
        GenomePopulationPlugin configured = new GenomePopulationPlugin();

        assertThatThrownBy(() -> configured.configure("genome_population", ConfigFactory.parseMap(Map.of(
                "analysis-interval", 1,
                "lineage-metric-id", "genome_lineage",
                "mutation-summary-metric-id", "  "))))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageContaining("mutation-summary-metric-id");
    }

    @Test
    void memoryIsBoundedByTheOrganismLimit() {
        SimulationParameters params = new SimulationParameters(new int[] {100, 100}, 1, 10, 50, 50,
                new EstimateAssumptions(0.1, 1.0, 0.1, 2, 8, 2, 1, 10_000, 20_000), ObjectLayout.COMPRESSED_REFERENCES);

        List<MemoryEstimate> estimates = plugin.estimateWorstCaseMemory(params);

        assertThat(estimates).hasSize(1);
        assertThat(estimates.get(0).estimatedBytes()).isEqualTo(1000L * 24);
    }

    private OrganismState alive(int id, long genomeHash) {
        return OrganismState.newBuilder()
            .setOrganismId(id)
            .setGenomeHash(genomeHash)
            .build();
    }

    @Test
    void everyRecordedTickHoldsAtMostOneGenomePerOrganism() {
        // A run recording every tick: ten recorded ticks in ten ticks, each with at most 50 genomes
        assertThat(plugin.maxRowsIn(new SimulationParameters(new int[] {32, 32}, 1, 5, 10, 1,
                new EstimateAssumptions(50 / 1024.0, 1.0, 0.1, 2, 8, 2, 1, 10_000, 20_000), ObjectLayout.COMPRESSED_REFERENCES), 10))
            .isEqualTo(10L * 50);
    }

    /** Extracts the rows of a recording and holds them against the plugin's schema. */
    private List<Object[]> rowsOf(TickData tick) {
        List<Object[]> rows = plugin.extractRows(tick);
        SchemaRows.assertRowsMatch(plugin.getSchema(), rows);
        return rows;
    }
}
