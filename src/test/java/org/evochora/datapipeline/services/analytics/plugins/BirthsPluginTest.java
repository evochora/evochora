package org.evochora.datapipeline.services.analytics.plugins;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.evochora.datapipeline.api.analytics.SchemaColumn;
import org.evochora.datapipeline.api.analytics.SchemaRows;
import org.evochora.datapipeline.TestMetadataHelper;
import org.evochora.datapipeline.api.analytics.ColumnType;
import org.evochora.datapipeline.api.analytics.IAnalyticsContext;
import org.evochora.datapipeline.api.analytics.ManifestEntry;
import org.evochora.datapipeline.api.analytics.TableSchema;
import org.evochora.datapipeline.api.analytics.TableKind;
import org.evochora.datapipeline.api.contracts.MutationEvent;
import org.evochora.datapipeline.api.contracts.OrganismState;
import org.evochora.datapipeline.api.contracts.SimulationMetadata;
import org.evochora.datapipeline.api.contracts.SimulationPlugin;
import org.evochora.datapipeline.api.contracts.TickData;
import org.evochora.datapipeline.api.memory.EstimateAssumptions;
import org.evochora.datapipeline.api.memory.ObjectLayout;
import org.evochora.datapipeline.api.memory.SimulationParameters;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.ConfigFactory;

/**
 * Unit tests for {@link BirthsPlugin}.
 * <p>
 * The run records every tenth tick, so a state of the recording at tick 1000 is a newborn of it if
 * it was born after tick 990. Every recording built here holds the parent of its newborns, which is
 * where their {@code parent_birth_tick} comes from.
 */
@Tag("unit")
class BirthsPluginTest {

    private static final int WIDTH = 64;
    private static final int HEIGHT = 64;
    private static final int RECORDING_INTERVAL = 10;
    private static final long RECORDING = 1000L;
    private static final int PARENT_ID = 1;
    private static final long PARENT_BIRTH_TICK = 700L;
    private static final long PARENT_GENOME = 0x5678L;
    private static final int GENERATION = 4;

    /** Where the variation stands in a row. */
    private static final int VARIATION = 8;

    /**
     * The classes a birth of the run is sorted into: those every run has, and one per birth handler,
     * of which two are entries of one class and one comes from outside Evochora.
     */
    private static final List<String> VARIATION_CLASSES = List.of("unchanged", "bodiless", "no_event", "multiple",
        "plugin_mild-substitution", "plugin_transposition", "plugin_harsh-substitution");

    private BirthsPlugin plugin;

    @BeforeEach
    void setUp() {
        plugin = new BirthsPlugin("births", ConfigFactory.empty());
        plugin.initialize(context());
    }

    @Test
    void theTableIsAListOfEvents() {
        assertThat(plugin.getSchema().getKind()).isEqualTo(TableKind.EVENTS);
    }

    @Test
    void schemaNamesTheTenValuesOfABirthInTheOrderARowCarriesThem() {
        TableSchema schema = plugin.getSchema();

        assertThat(SchemaColumn.of(schema))
            .extracting(SchemaColumn::name)
            .containsExactly("tick", "birth_tick", "organism_id", "parent_id", "parent_birth_tick",
                "generation", "genome_hash", "parent_genome_hash", "variation", "label_mask");
        assertThat(SchemaColumn.of(schema))
            .extracting(SchemaColumn::type)
            .containsExactly(ColumnType.BIGINT, ColumnType.BIGINT, ColumnType.INTEGER,
                ColumnType.INTEGER, ColumnType.BIGINT, ColumnType.INTEGER, ColumnType.BIGINT,
                ColumnType.BIGINT, ColumnType.VARCHAR, ColumnType.INTEGER);
    }

    @Test
    void aRowCarriesEveryValueOfOneBirth() {
        List<Object[]> rows = rowsOf(recordingOf(newborn(7)
            .setGenomeHash(0x1234L)
            .addBirthMutations(mutationBy("mild-substitution"))
            .setBirthLabelMask(0x80050)));

        assertThat(rows).hasSize(1);
        assertThat(rows.get(0)).containsExactly(
            RECORDING,
            RECORDING - 2,
            7,
            PARENT_ID,
            PARENT_BIRTH_TICK,
            GENERATION,
            0x1234L,
            PARENT_GENOME,
            "plugin_mild-substitution",
            0x80050);
    }

    @Test
    void everyNewbornOfTheRecordingGetsItsOwnRow() {
        TickData tick = TickData.newBuilder()
            .setTickNumber(RECORDING)
            .addOrganisms(parent())
            .addOrganisms(newborn(7).setGenomeHash(PARENT_GENOME))
            .addOrganisms(newborn(8).setGenomeHash(0x1234L))
            .build();

        List<Object[]> rows = rowsOf(tick);

        assertThat(rows).hasSize(2);
        assertThat(rows.get(0)[2]).isEqualTo(7);
        assertThat(rows.get(1)[2]).isEqualTo(8);
    }

    @Test
    void theVariationNamesWhatMadeTheGenomeWhatItIs() {
        assertThat(variationOf(newborn(7).setGenomeHash(PARENT_GENOME)))
            .isEqualTo("unchanged");
        assertThat(variationOf(newborn(7).setGenomeHash(0L)))
            .isEqualTo("bodiless");
        assertThat(variationOf(newborn(7).setGenomeHash(0x1234L)))
            .isEqualTo("no_event");
        assertThat(variationOf(newborn(7).setGenomeHash(0x1234L)
                .addBirthMutations(mutationBy("harsh-substitution"))
                .addBirthMutations(mutationBy("harsh-substitution"))))
            .isEqualTo("plugin_harsh-substitution");
        assertThat(variationOf(newborn(7).setGenomeHash(0x1234L)
                .addBirthMutations(mutationBy("mild-substitution"))
                .addBirthMutations(mutationBy("harsh-substitution"))))
            .isEqualTo("multiple");
    }

    @Test
    void theVariationNamesAlsoAPluginTheMetadataDoNotList() {
        assertThat(variationOf(newborn(7).setGenomeHash(0x1234L).addBirthMutations(mutationBy("unlisted"))))
            .isEqualTo("plugin_unlisted");
    }

    @Test
    void theCardReadsTheClassOfABirthAsItsPositionInTheClassesAndAnUnknownOneAsMinusOne() throws SQLException {
        String query = plugin.getManifestEntry().companions.get(0).query().replace("{table}", "births");
        try (Connection connection = DriverManager.getConnection("jdbc:duckdb:");
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE births AS SELECT * FROM (VALUES (1, 0, 10, 1, 'unchanged'), "
                + "(1, 0, 11, 1, 'plugin_harsh-substitution'), (1, 0, 12, 1, 'plugin_unlisted'), (0, NULL, 1, NULL, NULL)) "
                + "AS rows(birth_tick, parent_birth_tick, organism_id, parent_id, variation)");
            Map<Integer, Integer> classes = new HashMap<>();
            try (ResultSet rows = statement.executeQuery(query)) {
                while (rows.next()) {
                    classes.put(rows.getInt("organism_id"), rows.getInt("variation"));
                }
            }
            assertThat(classes).containsExactlyInAnyOrderEntriesOf(
                Map.of(10, 0, 11, VARIATION_CLASSES.indexOf("plugin_harsh-substitution"), 12, -1));
        }
    }

    @Test
    void withoutARunTheClassesOfItsBirthsAreUnknown() {
        BirthsPlugin uninitialized = new BirthsPlugin("births", ConfigFactory.empty());

        assertThatThrownBy(uninitialized::getManifestEntry)
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("classes of the births");
    }

    @Test
    void aFounderGetsARowWithoutAParent() {
        // The first recording of a run: the founder was placed at the tick the run started at
        TickData tick = TickData.newBuilder()
            .setTickNumber(0)
            .addOrganisms(OrganismState.newBuilder()
                .setOrganismId(PARENT_ID)
                .setBirthTick(0)
                .setGenomeHash(PARENT_GENOME))
            .build();

        List<Object[]> rows = rowsOf(tick);

        assertThat(rows).hasSize(1);
        assertThat(rows.get(0)).containsExactly(
            0L, 0L, PARENT_ID, null, null, 0, PARENT_GENOME, null, null, 0);
    }

    @Test
    void aFounderOfAnEarlierRecordingGetsNoSecondRow() {
        TickData tick = TickData.newBuilder()
            .setTickNumber(RECORDING)
            .addOrganisms(parent())
            .build();

        assertThat(rowsOf(tick)).isEmpty();
    }

    @Test
    void aFounderAndItsChildOfTheSameRecordingBothGetARow() {
        // A child born before the first recording after the run's start
        TickData tick = TickData.newBuilder()
            .setTickNumber(0)
            .addOrganisms(OrganismState.newBuilder()
                .setOrganismId(PARENT_ID)
                .setBirthTick(0)
                .setGenomeHash(PARENT_GENOME))
            .addOrganisms(OrganismState.newBuilder()
                .setOrganismId(7)
                .setBirthTick(0)
                .setParentId(PARENT_ID)
                .setParentGenomeHash(PARENT_GENOME)
                .setGenomeHash(PARENT_GENOME)
                .setGeneration(1))
            .build();

        List<Object[]> rows = rowsOf(tick);

        assertThat(rows).hasSize(2);
        assertThat(rows.get(0)[3]).as("the founder's parent").isNull();
        assertThat(rows.get(1)).containsExactly(
            0L, 0L, 7, PARENT_ID, 0L, 1, PARENT_GENOME, PARENT_GENOME,
            "unchanged",
            0);
    }

    @Test
    void aStateBornBeforeThePreviousRecordingIsNoNewbornOfThisOne() {
        // Born exactly at the previous recording, where it already got its row
        TickData tick = recordingOf(newborn(7)
            .setBirthTick(RECORDING - RECORDING_INTERVAL)
            .setGenomeHash(0x1234L));

        assertThat(rowsOf(tick)).isEmpty();
    }

    @Test
    void aNewbornThatDiedBeforeTheRecordingStillGetsItsRow() {
        // A birth happened either way, and the row is the only place it is ever written
        TickData tick = recordingOf(newborn(7)
            .setGenomeHash(0x1234L)
            .setIsDead(true)
            .setDeathTick(RECORDING - 2));

        assertThat(rowsOf(tick))
            .singleElement()
            .satisfies(row -> assertThat(row[1]).isEqualTo(RECORDING - 2));
    }

    @Test
    void withoutAContextTheWindowOfARecordingIsUnknown() {
        BirthsPlugin uninitialized = new BirthsPlugin("births", ConfigFactory.empty());
        uninitialized.initialize(null);

        assertThatThrownBy(() -> uninitialized.extractRows(TickData.newBuilder().build()))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("previous recorded tick");
    }

    @Test
    void theCardDerivesItsSeriesFromTheWholeTableReadColumnWise() {
        ManifestEntry entry = plugin.getManifestEntry();

        assertThat(entry.id).isEqualTo("births");
        assertThat(entry.name).isEqualTo("Generation Time");
        assertThat(entry.visualization.type).isEqualTo("band-chart");
        // Everything drawn is derived, so the card names no query of its own
        assertThat(entry.generatedQuery).isNull();
        // The columns the card draws are the ones the derivation produces, over the births table it
        // names, whose classes it resolves through the list given here
        assertThat(entry.visualization.config)
            .containsEntry("derived", "generation-time")
            .containsEntry("birthsMetric", "births")
            .containsEntry("variationClasses", VARIATION_CLASSES)
            .containsEntry("y", List.of("p10", "p25", "p50", "p75", "p90"))
            .containsEntry("yFormat", "integer")
            .containsEntry("yLabel", "Ticks")
            .containsEntry("y2", List.of("newborns_that_found_a_line"))
            .containsEntry("y2Format", "percent")
            .containsEntry("y2Label", "Share of newborns that found a line");
        assertThat(entry.companions).singleElement().satisfies(companion -> {
            assertThat(companion.tableId()).isEqualTo("births");
            assertThat(companion.columnar()).isTrue();
            assertThat(companion.followsResolution()).isFalse();
            // Only what the derivation reads: a genome hash needs all 64 bits, and a query that
            // sorts a result carrying one fails in the browser's DuckDB
            assertThat(companion.query())
                .contains("parent_birth_tick")
                .contains("variation")
                .doesNotContain("genome_hash")
                .doesNotContain("ORDER BY")
                // The card is about replications, and a founder was not replicated
                .contains("WHERE parent_id IS NOT NULL");
        });
    }

    /**
     * The name of the class the one newborn of a recording is sorted into.
     */
    private String variationOf(OrganismState.Builder newborn) {
        List<Object[]> rows = rowsOf(recordingOf(newborn));
        assertThat(rows).hasSize(1);
        return (String) rows.get(0)[VARIATION];
    }

    /**
     * The recording at {@link #RECORDING} holding the parent and this one newborn.
     */
    private static TickData recordingOf(OrganismState.Builder newborn) {
        return TickData.newBuilder()
            .setTickNumber(RECORDING)
            .addOrganisms(parent())
            .addOrganisms(newborn)
            .build();
    }

    /**
     * The parent every newborn here is replicated from, a founder itself and still alive.
     */
    private static OrganismState.Builder parent() {
        return OrganismState.newBuilder()
            .setOrganismId(PARENT_ID)
            .setBirthTick(PARENT_BIRTH_TICK)
            .setGenomeHash(PARENT_GENOME);
    }

    /**
     * A state born within the window of the recording at {@link #RECORDING}, with
     * {@link #parent()} as its parent.
     */
    private static OrganismState.Builder newborn(int id) {
        return OrganismState.newBuilder()
            .setOrganismId(id)
            .setBirthTick(RECORDING - 2)
            .setParentId(PARENT_ID)
            .setParentGenomeHash(PARENT_GENOME)
            .setGeneration(GENERATION);
    }

    /**
     * A mutation the plugin of the given name made; only the name matters here.
     */
    private static MutationEvent mutationBy(String plugin) {
        return MutationEvent.newBuilder().setPlugin(plugin).addCells(0).addOldValues(0).addNewValues(1).build();
    }

    private IAnalyticsContext context() {
        SimulationMetadata metadata = SimulationMetadata.newBuilder()
            .setSimulationRunId("test-run")
            .setResolvedConfigJson(TestMetadataHelper.createResolvedConfigJson(
                WIDTH, HEIGHT, true, RECORDING_INTERVAL))
            .addPlugins(SimulationPlugin.newBuilder().setName("solar-energy").addInterfaces("ITickPlugin"))
            .addPlugins(SimulationPlugin.newBuilder().setName("mild-substitution").addInterfaces("IBirthHandler"))
            .addPlugins(SimulationPlugin.newBuilder().setName("transposition")
                .addInterfaces("ITickPlugin").addInterfaces("IBirthHandler"))
            .addPlugins(SimulationPlugin.newBuilder().setName("harsh-substitution").addInterfaces("IBirthHandler"))
            .build();
        return new IAnalyticsContext() {
            @Override public SimulationMetadata getMetadata() { return metadata; }
            @Override public String getRunId() { return "test-run"; }
        };
    }

    @Test
    void everyOrganismOfAGenerationCanBeANewbornOfIt() {
        // Within one generation at most every organism comes into being once, over two at most twice
        SimulationParameters params = new SimulationParameters(new int[] {32, 32}, 1, 5, 10, 1,
                new EstimateAssumptions(50 / 1024.0, 1.0, 0.1, 2, 8, 2, 1, 10_000, 20_000), ObjectLayout.COMPRESSED_REFERENCES, 0);
        long generation = params.estimatedGenerationTicks();
        assertThat(plugin.maxRowsIn(params, generation)).isEqualTo(50L);
        assertThat(plugin.maxRowsIn(params, generation + 1)).isEqualTo(2 * 50L);
    }

    /** Extracts the rows of a recording and holds them against the plugin's schema. */
    private List<Object[]> rowsOf(TickData tick) {
        List<Object[]> rows = plugin.extractRows(tick);
        SchemaRows.assertRowsMatch(plugin.getSchema(), rows);
        return rows;
    }
}
