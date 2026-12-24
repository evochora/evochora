package org.evochora.datapipeline.services.analytics.plugins;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;

import org.evochora.datapipeline.api.analytics.SchemaRows;
import org.evochora.datapipeline.api.analytics.ManifestEntry;
import org.evochora.datapipeline.api.contracts.OrganismState;
import org.evochora.datapipeline.api.contracts.TickData;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Unit tests for GenerationDepthPlugin.
 * <p>
 * The depth of an organism is read from the organism, which has carried it since birth. The tests
 * pin that each row depends on its tick alone - the property that makes the metric survive an
 * indexer restart and several indexers sharing the work.
 */
@Tag("unit")
class GenerationDepthPluginTest {

    private GenerationDepthPlugin plugin;

    @BeforeEach
    void setUp() {
        plugin = new GenerationDepthPlugin();
        Config config = ConfigFactory.parseString(
            "analysis-interval = 1, population-metric-id = genome_population, lineage-metric-id = genome_lineage");
        plugin.configure("depth", config);
        plugin.initialize(null);
    }

    @Test
    void reportsMaximumAndAverageOfTheLivingOrganisms() {
        TickData tick = createTick(100, organism(1, 0), organism(2, 1), organism(3, 2));

        Object[] row = rowsOf(tick).get(0);

        assertThat(row[0]).isEqualTo(100L);
        assertThat(row[1]).isEqualTo(2);              // max_depth
        assertThat(row[2]).isEqualTo(1.0);            // avg_depth: (0 + 1 + 2) / 3
    }

    @Test
    void deadOrganismsDoNotCount() {
        TickData tick = createTick(100, organism(1, 0), dead(2, 9));

        Object[] row = rowsOf(tick).get(0);

        assertThat(row[1]).isEqualTo(0);
        assertThat(row[2]).isEqualTo(0.0);
    }

    @Test
    void anEmptyPopulationReportsZero() {
        Object[] row = rowsOf(createTick(100)).get(0);

        assertThat(row[1]).isEqualTo(0);
        assertThat(row[2]).isEqualTo(0.0);
    }

    @Test
    void aTickIsReadWithoutHavingSeenTheOnesBeforeIt() {
        // The point of the metric: a deep organism reports its depth even when this plugin never
        // saw its ancestors - after a restart, or because another instance processed them
        TickData tick = createTick(5_000_000, organism(42, 137));

        Object[] row = rowsOf(tick).get(0);

        assertThat(row[1]).isEqualTo(137);
        assertThat(row[2]).isEqualTo(137.0);
    }

    @Test
    void theSameTickYieldsTheSameRowRegardlessOfWhatCameBefore() {
        TickData earlier = createTick(100, organism(1, 0), organism(2, 1));
        TickData target = createTick(200, organism(3, 7), organism(4, 9));

        Object[] withHistory = rowsOf(target).get(0);
        rowsOf(earlier);
        Object[] afterOtherTicks = rowsOf(target).get(0);

        assertThat(afterOtherTicks).isEqualTo(withHistory);
    }

    private TickData createTick(long tickNumber, OrganismState... organisms) {
        TickData.Builder builder = TickData.newBuilder().setTickNumber(tickNumber);
        for (OrganismState organism : organisms) {
            builder.addOrganisms(organism);
        }
        return builder.build();
    }

    private OrganismState organism(int id, int generation) {
        return OrganismState.newBuilder()
            .setOrganismId(id)
            .setGeneration(generation)
            .build();
    }

    private OrganismState dead(int id, int generation) {
        return OrganismState.newBuilder()
            .setOrganismId(id)
            .setGeneration(generation)
            .setIsDead(true)
            .build();
    }

    /** Kept so the plugin's row shape stays pinned. */
    @Test
    void everyRowCarriesTickMaximumAndAverage() {
        List<Object[]> rows = rowsOf(createTick(1, organism(1, 3)));

        assertThat(rows).hasSize(1);
        assertThat(rows.get(0)).hasSize(3);
    }

    @Test
    void theChartReadsTheGenomePopulationAtItsLevelAndTheLineageWhole() {
        ManifestEntry entry = plugin.getManifestEntry();

        assertThat(entry.companions).hasSize(2);
        ManifestEntry.Companion population = entry.companions.get(0);
        ManifestEntry.Companion lineage = entry.companions.get(1);
        assertThat(population.tableId()).isEqualTo("genome_population");
        assertThat(population.followsResolution()).isTrue();
        assertThat(lineage.tableId()).isEqualTo("genome_lineage");
        assertThat(lineage.followsResolution()).isFalse();
        // 64-bit hashes do not survive a JavaScript number
        assertThat(population.query()).contains("genome_hash::VARCHAR");
        assertThat(lineage.query()).contains("genome_hash::VARCHAR", "parent_genome_hash::VARCHAR");
        assertThat(entry.visualization.config)
            .containsEntry("derivedY2", "genome-depth")
            .containsEntry("populationMetric", "genome_population")
            .containsEntry("lineageMetric", "genome_lineage");
    }

    @Test
    void theCompanionMetricsCanBeRenamed() {
        GenerationDepthPlugin renamed = new GenerationDepthPlugin();
        renamed.configure("depth", ConfigFactory.parseMap(Map.of("analysis-interval", 1,
            "population-metric-id", "pop", "lineage-metric-id", "lin")));

        ManifestEntry entry = renamed.getManifestEntry();

        assertThat(entry.companions).extracting(ManifestEntry.Companion::tableId)
            .containsExactly("pop", "lin");
        assertThat(entry.visualization.config)
            .containsEntry("populationMetric", "pop")
            .containsEntry("lineageMetric", "lin");
    }

    @Test
    void anEmptyCompanionMetricIsRefused() {
        GenerationDepthPlugin empty = new GenerationDepthPlugin();

        assertThatThrownBy(() -> empty.configure("depth", ConfigFactory.parseMap(
                Map.of("analysis-interval", 1, "population-metric-id", "genome_population", "lineage-metric-id", " "))))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageContaining("lineage-metric-id");
    }

    /** Extracts the rows of a recording and holds them against the plugin's schema. */
    private List<Object[]> rowsOf(TickData tick) {
        List<Object[]> rows = plugin.extractRows(tick);
        SchemaRows.assertRowsMatch(plugin.getSchema(), rows);
        return rows;
    }
}
