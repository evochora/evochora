package org.evochora.datapipeline.services.analytics.plugins;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;

import org.evochora.datapipeline.api.analytics.SchemaRows;
import org.evochora.datapipeline.TestMetadataHelper;
import org.evochora.datapipeline.api.analytics.ColumnType;
import org.evochora.datapipeline.api.analytics.IAnalyticsContext;
import org.evochora.datapipeline.api.analytics.TableSchema;
import org.evochora.datapipeline.api.analytics.TableKind;
import org.evochora.datapipeline.api.contracts.MutationEvent;
import org.evochora.datapipeline.api.contracts.OrganismState;
import org.evochora.datapipeline.api.contracts.SimulationMetadata;
import org.evochora.datapipeline.api.contracts.TickData;
import org.evochora.datapipeline.api.contracts.Vector;
import org.evochora.datapipeline.api.memory.EstimateAssumptions;
import org.evochora.datapipeline.api.memory.ObjectLayout;
import org.evochora.datapipeline.api.memory.SimulationParameters;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.ConfigFactory;

/**
 * Unit tests for {@link MutationSummaryPlugin}.
 * <p>
 * The world is 64 by 64 and wraps, so a flat index is {@code first * 64 + second} in the row-major
 * numbering the cells are persisted by, and a position on the far side of the origin is reported as
 * a small negative offset rather than as nearly a world away.
 */
@Tag("unit")
class MutationSummaryPluginTest {

    private static final int WIDTH = 64;
    private static final int HEIGHT = 64;

    private MutationSummaryPlugin plugin;

    @BeforeEach
    void setUp() {
        plugin = new MutationSummaryPlugin("mutation_summary", ConfigFactory.empty());
        plugin.initialize(context(true));
    }

    @Test
    void theTableIsAListOfEvents() {
        assertThat(plugin.getSchema().getKind()).isEqualTo(TableKind.EVENTS);
    }

    @Test
    void schemaCarriesTheBirthTheEventAndWhereItWrote() {
        TableSchema schema = plugin.getSchema();

        assertThat(schema.getColumns()).hasSize(12);
        List<TableSchema.Column> columns = schema.getColumns();
        assertThat(columns.get(0).name()).isEqualTo("tick");
        assertThat(columns.get(0).type()).isEqualTo(ColumnType.BIGINT);
        assertThat(columns.get(1).name()).isEqualTo("birth_tick");
        assertThat(columns.get(1).type()).isEqualTo(ColumnType.BIGINT);
        assertThat(columns.get(2).name()).isEqualTo("organism_id");
        assertThat(columns.get(2).type()).isEqualTo(ColumnType.INTEGER);
        assertThat(columns.get(3).name()).isEqualTo("genome_hash");
        assertThat(columns.get(3).type()).isEqualTo(ColumnType.BIGINT);
        assertThat(columns.get(4).name()).isEqualTo("parent_genome_hash");
        assertThat(columns.get(5).name()).isEqualTo("event_index");
        assertThat(columns.get(5).type()).isEqualTo(ColumnType.INTEGER);
        assertThat(columns.get(6).name()).isEqualTo("plugin_class");
        assertThat(columns.get(6).type()).isEqualTo(ColumnType.VARCHAR);
        assertThat(columns.get(7).name()).isEqualTo("kind");
        assertThat(columns.get(8).name()).isEqualTo("cell_count");
        assertThat(columns.get(8).type()).isEqualTo(ColumnType.INTEGER);
        assertThat(columns.get(9).name()).isEqualTo("position");
        assertThat(columns.get(9).type()).isEqualTo(ColumnType.VARCHAR);
        assertThat(columns.get(10).name()).isEqualTo("dv");
        assertThat(columns.get(10).type()).isEqualTo(ColumnType.VARCHAR);
        assertThat(columns.get(11).name()).isEqualTo("params");
        assertThat(columns.get(11).type()).isEqualTo(ColumnType.VARCHAR);
    }

    @Test
    void oneRowPerEventWhateverItWrote() {
        MutationEvent duplication = MutationEvent.newBuilder()
            .setPluginClass("org.example.Duplication")
            .setKind("duplication")
            .addCells(flat(13, 4)).addOldValues(0).addNewValues(11)
            .addCells(flat(14, 4)).addOldValues(0).addNewValues(12)
            .addCells(flat(15, 4)).addOldValues(0).addNewValues(13)
            .addParams(64L)
            .addDv(1).addDv(0)
            .build();
        TickData tick = TickData.newBuilder()
            .setTickNumber(1000)
            .addOrganisms(newborn(7, 990, 0, 0).toBuilder()
                .addBirthMutations(duplication)
                .build())
            .build();

        List<Object[]> rows = rowsOf(tick);

        assertThat(rows).hasSize(1);
        Object[] row = rows.get(0);
        assertThat(row[0]).isEqualTo(1000L);
        assertThat(row[1]).isEqualTo(990L);
        assertThat(row[2]).isEqualTo(7);
        assertThat(row[5]).as("the event's ordinal within this birth").isEqualTo(0);
        assertThat(row[6]).isEqualTo("org.example.Duplication");
        assertThat(row[7]).isEqualTo("duplication");
        assertThat(row[8]).isEqualTo(3);
        assertThat(row[9]).isEqualTo("[13,4]");
        assertThat(row[10]).isEqualTo("[1,0]");
        assertThat(row[11]).isEqualTo("[64]");
    }

    @Test
    void theAncestryOfTheNewbornIsOnEveryRow() {
        TickData tick = TickData.newBuilder()
            .setTickNumber(1000)
            .addOrganisms(newborn(7, 990, 0, 0).toBuilder()
                .setGenomeHash(0x1234L)
                .setParentGenomeHash(0x5678L)
                .addBirthMutations(substitution(flat(1, 0)))
                .build())
            .build();

        Object[] row = rowsOf(tick).get(0);

        assertThat(row[3]).isEqualTo(0x1234L);
        assertThat(row[4]).isEqualTo(0x5678L);
    }

    @Test
    void aFounderHasNoParentGenomeOnItsRows() {
        TickData tick = TickData.newBuilder()
            .setTickNumber(1000)
            .addOrganisms(newborn(7, 990, 0, 0).toBuilder()
                .addBirthMutations(substitution(flat(1, 0)))
                .build())
            .build();

        assertThat(rowsOf(tick).get(0)[4]).isNull();
    }

    @Test
    void thePositionIsTheSmallestOfTheEventsCells() {
        // Written in the order the plugin walked them, which is not the order they sort in
        MutationEvent walked = MutationEvent.newBuilder()
            .setPluginClass("org.example.Duplication")
            .setKind("duplication")
            .addCells(flat(15, 4)).addOldValues(0).addNewValues(11)
            .addCells(flat(13, 4)).addOldValues(0).addNewValues(12)
            .addCells(flat(14, 4)).addOldValues(0).addNewValues(13)
            .build();
        TickData tick = TickData.newBuilder()
            .setTickNumber(1000)
            .addOrganisms(newborn(7, 990, 0, 0).toBuilder().addBirthMutations(walked).build())
            .build();

        assertThat(rowsOf(tick).get(0)[9]).isEqualTo("[13,4]");
    }

    @Test
    void thePositionsAreComparedComponentByComponent() {
        // The second component decides only where the first is equal
        MutationEvent event = MutationEvent.newBuilder()
            .setPluginClass("org.example.Duplication")
            .setKind("duplication")
            .addCells(flat(13, 9)).addOldValues(0).addNewValues(11)
            .addCells(flat(12, 20)).addOldValues(0).addNewValues(12)
            .addCells(flat(12, 8)).addOldValues(0).addNewValues(13)
            .build();
        TickData tick = TickData.newBuilder()
            .setTickNumber(1000)
            .addOrganisms(newborn(7, 990, 0, 0).toBuilder().addBirthMutations(event).build())
            .build();

        assertThat(rowsOf(tick).get(0)[9]).isEqualTo("[12,8]");
    }

    @Test
    void aPositionIsAnOffsetFromTheOrganismsOwnOrigin() {
        TickData tick = TickData.newBuilder()
            .setTickNumber(1000)
            .addOrganisms(newborn(7, 990, 10, 20).toBuilder()
                .addBirthMutations(substitution(flat(23, 24)))
                .build())
            .build();

        assertThat(rowsOf(tick).get(0)[9]).isEqualTo("[13,4]");
    }

    @Test
    void aPositionBehindTheOriginTakesTheShortWayAroundTheWorld() {
        // Three cells before the origin in x, which the long way round would report as 61
        TickData tick = TickData.newBuilder()
            .setTickNumber(1000)
            .addOrganisms(newborn(7, 990, 2, 0).toBuilder()
                .addBirthMutations(substitution(flat(63, 0)))
                .build())
            .build();

        assertThat(rowsOf(tick).get(0)[9]).isEqualTo("[-3,0]");
    }

    @Test
    void anEventWithoutCellsKeepsItsRowAndNamesNoPlace() {
        MutationEvent probe = MutationEvent.newBuilder()
            .setPluginClass("org.example.Probe")
            .setKind("probe")
            .addParams(0x2AL)
            .addDv(1).addDv(0)
            .build();
        TickData tick = TickData.newBuilder()
            .setTickNumber(1000)
            .addOrganisms(newborn(7, 990, 0, 0).toBuilder().addBirthMutations(probe).build())
            .build();

        List<Object[]> rows = rowsOf(tick);

        assertThat(rows).hasSize(1);
        assertThat(rows.get(0)[7]).isEqualTo("probe");
        assertThat(rows.get(0)[8]).isEqualTo(0);
        assertThat(rows.get(0)[9]).isEqualTo("[]");
        assertThat(rows.get(0)[11]).isEqualTo("[42]");
    }

    @Test
    void aBirthThatOnlyRewroteItsLabelsProducesNoRow() {
        TickData tick = TickData.newBuilder()
            .setTickNumber(1000)
            .addOrganisms(newborn(7, 990, 0, 0).toBuilder().setBirthLabelMask(0x2A))
            .build();

        assertThat(rowsOf(tick)).isEmpty();
    }

    @Test
    void anEventWithoutParametersWritesAnEmptyList() {
        TickData tick = TickData.newBuilder()
            .setTickNumber(1000)
            .addOrganisms(newborn(7, 990, 0, 0).toBuilder()
                .addBirthMutations(substitution(flat(1, 0)))
                .build())
            .build();

        Object[] row = rowsOf(tick).get(0);

        assertThat(row[10]).isEqualTo("[1,0]");
        assertThat(row[11]).isEqualTo("[]");
    }

    @Test
    void theEventsOfOneBirthAreNumberedInPluginOrder() {
        TickData tick = TickData.newBuilder()
            .setTickNumber(1000)
            .addOrganisms(newborn(7, 990, 0, 0).toBuilder()
                .addBirthMutations(substitution(flat(1, 0)))
                .addBirthMutations(substitution(flat(2, 0)))
                .build())
            .build();

        List<Object[]> rows = rowsOf(tick);

        assertThat(rows).hasSize(2);
        assertThat(rows.get(0)[5]).isEqualTo(0);
        assertThat(rows.get(1)[5]).isEqualTo(1);
    }

    @Test
    void aRecordingWithoutEventsProducesNoRow() {
        TickData tick = TickData.newBuilder()
            .setTickNumber(1000)
            .addOrganisms(newborn(7, 990, 0, 0))
            .build();

        assertThat(rowsOf(tick)).isEmpty();
    }

    @Test
    void theTableHasNoChartOfItsOwn() {
        assertThat(plugin.getManifestEntry()).isNull();
        assertThat(plugin.getManifestEntries()).isEmpty();
    }

    @Test
    void samplingIntervalCannotBeConfigured() {
        // The value follows from what the metric is, so a configuration file stating it would be
        // a second place to hold it - and the place that wins when the two disagree
        assertThatThrownBy(() -> new MutationSummaryPlugin("m", ConfigFactory.parseMap(
                Map.of("analysis-interval", 10))))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("unknown setting 'analysis-interval'")
            .hasMessageEndingWith("Known settings: max-data-points");
    }

    @Test
    void everyRecordedTickIsRead() {
        assertThat(plugin.getAnalysisInterval()).isEqualTo(1);
    }

    @Test
    void theRowsOfARecordingAreBoundedByTheOrganismLimitAndHeldByTheIndexer() {
        SimulationParameters params = new SimulationParameters(new int[] {100, 100}, 1, 10, 50, 50,
                new EstimateAssumptions(0.1, 1.0, 0.1, 2, 8, 2, 1, 10_000, 20_000), ObjectLayout.COMPRESSED_REFERENCES);

        // The indexer counts the rows it holds from this bound; the plugin keeps nothing of its own
        assertThat(plugin.maxRowsIn(params, params.estimatedGenerationTicks())).isEqualTo(1000L);
        assertThat(plugin.estimateWorstCaseMemory(params)).isEmpty();
    }

    /**
     * The row-major flat index of a coordinate in this world: the first component runs over whole
     * rows of the second.
     */
    private static int flat(int first, int second) {
        return first * HEIGHT + second;
    }

    private static MutationEvent substitution(int cell) {
        return MutationEvent.newBuilder()
            .setPluginClass("org.example.Substitution")
            .setKind("substitution")
            .addCells(cell).addOldValues(100).addNewValues(200)
            .addDv(1).addDv(0)
            .build();
    }

    private static OrganismState newborn(int id, long birthTick, int originX, int originY) {
        return OrganismState.newBuilder()
            .setOrganismId(id)
            .setBirthTick(birthTick)
            .setInitialPosition(Vector.newBuilder().addComponents(originX).addComponents(originY))
            .build();
    }

    private IAnalyticsContext context(boolean toroidal) {
        SimulationMetadata metadata = SimulationMetadata.newBuilder()
            .setSimulationRunId("test-run")
            .setResolvedConfigJson(
                TestMetadataHelper.createResolvedConfigJson(WIDTH, HEIGHT, toroidal, 10))
            .build();
        return new IAnalyticsContext() {
            @Override public SimulationMetadata getMetadata() { return metadata; }
            @Override public String getRunId() { return "test-run"; }
        };
    }

    @Test
    void aGenerationIsBoundedByOneEventOnEveryOrganism() {
        SimulationParameters params = new SimulationParameters(new int[] {32, 32}, 1, 5, 10, 1,
                new EstimateAssumptions(50 / 1024.0, 1.0, 0.1, 2, 8, 2, 1, 10_000, 20_000), ObjectLayout.COMPRESSED_REFERENCES);
        assertThat(plugin.maxRowsIn(params, params.estimatedGenerationTicks())).isEqualTo(50L);
    }

    /** Extracts the rows of a recording and holds them against the plugin's schema. */
    private List<Object[]> rowsOf(TickData tick) {
        List<Object[]> rows = plugin.extractRows(tick);
        SchemaRows.assertRowsMatch(plugin.getSchema(), rows);
        return rows;
    }
}
