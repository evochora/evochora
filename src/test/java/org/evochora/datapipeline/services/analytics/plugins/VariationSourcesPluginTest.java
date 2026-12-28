package org.evochora.datapipeline.services.analytics.plugins;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.evochora.datapipeline.api.analytics.SchemaColumn;
import org.evochora.datapipeline.api.analytics.SchemaRows;
import org.evochora.datapipeline.TestMetadataHelper;
import org.evochora.datapipeline.api.analytics.Aggregation;
import org.evochora.datapipeline.api.analytics.ColumnType;
import org.evochora.datapipeline.api.analytics.IAnalyticsContext;
import org.evochora.datapipeline.api.analytics.ManifestEntry;
import org.evochora.datapipeline.api.analytics.TableSchema;
import org.evochora.datapipeline.api.contracts.MutationEvent;
import org.evochora.datapipeline.api.contracts.OrganismState;
import org.evochora.datapipeline.api.contracts.SimulationMetadata;
import org.evochora.datapipeline.api.contracts.SimulationPlugin;
import org.evochora.datapipeline.api.contracts.TickData;
import org.evochora.datapipeline.api.memory.EstimateAssumptions;
import org.evochora.datapipeline.api.memory.ObjectLayout;
import org.evochora.datapipeline.api.memory.SimulationParameters;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.ConfigFactory;

/**
 * Unit tests for {@link VariationSourcesPlugin}.
 * <p>
 * The run records every tenth tick, so a state of the recording at tick 1000 is a newborn of it if
 * it was born after tick 990.
 */
@Tag("unit")
class VariationSourcesPluginTest {

    private static final int WIDTH = 64;
    private static final int HEIGHT = 64;
    private static final int RECORDING_INTERVAL = 10;
    private static final long RECORDING = 1000L;
    private static final long PARENT_GENOME = 0x5678L;

    /** The birth handlers of the run: two entries of one class and one from outside Evochora. */
    private static final List<String> BIRTH_HANDLERS = List.of("mild-substitution", "transposition", "harsh-substitution");

    /** The classes of the births only one birth handler changed. */
    private static final List<String> PLUGIN_CLASSES = BIRTH_HANDLERS.stream().map(name -> "plugin_" + name).toList();

    /** The count columns a row carries after the tick, in the order they are expected in. */
    private static final List<String> COUNT_COLUMNS = Stream.concat(
        Stream.of("unchanged", "bodiless", "no_event", "multiple"), PLUGIN_CLASSES.stream()).toList();

    private VariationSourcesPlugin plugin;

    @BeforeEach
    void setUp() {
        plugin = new VariationSourcesPlugin("variation_sources", ConfigFactory.parseString("births-metric-id = births"));
        plugin.initialize(context());
    }

    @Test
    void schemaCarriesTheRecordingAndOneCountPerSource() {
        TableSchema schema = plugin.getSchema();

        List<SchemaColumn> columns = SchemaColumn.of(schema);
        assertThat(SchemaColumn.of(schema)).hasSize(COUNT_COLUMNS.size() + 1);
        assertThat(columns.get(0).name()).isEqualTo("tick");
        assertThat(columns.get(0).type()).isEqualTo(ColumnType.BIGINT);
        assertThat(columns.subList(1, columns.size()))
            .extracting(SchemaColumn::name)
            .containsExactlyElementsOf(COUNT_COLUMNS);
        assertThat(columns.subList(1, columns.size()))
            .extracting(SchemaColumn::type)
            .containsOnly(ColumnType.INTEGER);
    }

    @Test
    void theCountsAreSummedOverATickRangeAndTheTickIsSampled() {
        // Births happen between two recordings, so a row that stands for a tick range has to add
        // the recordings of the range; the tick names the row and is taken from its first row
        List<SchemaColumn> columns = SchemaColumn.of(plugin.getSchema());

        assertThat(columns.get(0).aggregation()).isEqualTo(Aggregation.SAMPLE);
        assertThat(columns.subList(1, columns.size()))
            .extracting(SchemaColumn::aggregation)
            .containsOnly(Aggregation.SUM);
    }

    @Test
    void aRowCarriesTheRecordingItCounts() {
        List<Object[]> rows = rowsOf(recordingOf(newborn(7).setGenomeHash(0x1234L)));

        assertThat(rows).singleElement()
            .satisfies(row -> assertThat(row[0]).isEqualTo(RECORDING));
    }

    @Test
    void aGenomeEqualToTheParentsIsCopiedUnchanged() {
        assertThat(birthsOf(newborn(7).setGenomeHash(PARENT_GENOME)))
            .containsExactly(Map.entry("unchanged", 1));
    }

    @Test
    void aNewbornWithoutAGenomeIsBodiless() {
        assertThat(birthsOf(newborn(7).setGenomeHash(0L)))
            .containsExactly(Map.entry("bodiless", 1));
    }

    @Test
    void aNewbornWithoutAGenomeIsBodilessEvenWhenTheParentHadNoneEither() {
        // Both hashes are 0 and therefore equal, but there is no genome that could have been
        // copied unchanged - what the birth produced is a child without a body
        assertThat(birthsOf(newborn(7).setGenomeHash(0L).setParentGenomeHash(0L)))
            .containsExactly(Map.entry("bodiless", 1));
    }

    @Test
    void aChangedGenomeThatNoPluginClaimsIsTheCopyChannel() {
        assertThat(birthsOf(newborn(7).setGenomeHash(0x1234L)))
            .containsExactly(Map.entry("no_event", 1));
    }

    @Test
    void aBirthOnePluginChangedCountsUnderThatPlugin() {
        assertThat(birthsOf(newborn(7).setGenomeHash(0x1234L)
                .addBirthMutations(mutationBy("mild-substitution"))))
            .containsExactly(Map.entry("plugin_mild-substitution", 1));
    }

    @Test
    void twoMutationsByOnePluginAreStillThatPlugin() {
        assertThat(birthsOf(newborn(7).setGenomeHash(0x1234L)
                .addBirthMutations(mutationBy("harsh-substitution"))
                .addBirthMutations(mutationBy("harsh-substitution"))))
            .containsExactly(Map.entry("plugin_harsh-substitution", 1));
    }

    @Test
    void aBirthTwoPluginsChangedCountsUnderMultipleEvenIfTheyAreOfOneClass() {
        assertThat(birthsOf(newborn(7).setGenomeHash(0x1234L)
                .addBirthMutations(mutationBy("harsh-substitution"))
                .addBirthMutations(mutationBy("mild-substitution"))))
            .containsExactly(Map.entry("multiple", 1));
    }

    @Test
    void theBirthsOfARecordingAreSummedIntoOneRow() {
        TickData tick = TickData.newBuilder()
            .setTickNumber(RECORDING)
            .addOrganisms(newborn(7).setGenomeHash(PARENT_GENOME))
            .addOrganisms(newborn(8).setGenomeHash(PARENT_GENOME))
            .addOrganisms(newborn(9).setGenomeHash(0x1234L)
                .addBirthMutations(mutationBy("mild-substitution")))
            .addOrganisms(newborn(10).setGenomeHash(0x9999L)
                .addBirthMutations(mutationBy("transposition"))
                .addBirthMutations(mutationBy("harsh-substitution")))
            .build();

        List<Object[]> rows = rowsOf(tick);

        assertThat(rows).hasSize(1);
        assertThat(countsOf(rows.get(0))).containsExactly(
            Map.entry("unchanged", 2),
            Map.entry("multiple", 1),
            Map.entry("plugin_mild-substitution", 1));
    }

    @Test
    void aFounderIsNoBirth() {
        TickData tick = TickData.newBuilder()
            .setTickNumber(RECORDING)
            .addOrganisms(OrganismState.newBuilder()
                .setOrganismId(1)
                .setBirthTick(RECORDING - 1)
                .setGenomeHash(0x1234L))
            .build();

        assertThat(rowsOf(tick)).isEmpty();
    }

    @Test
    void aStateBornBeforeThePreviousRecordingIsNoNewbornOfThisOne() {
        // Born exactly at the previous recording, where it was already counted
        TickData tick = TickData.newBuilder()
            .setTickNumber(RECORDING)
            .addOrganisms(newborn(7).setBirthTick(RECORDING - RECORDING_INTERVAL)
                .setGenomeHash(0x1234L))
            .build();

        assertThat(rowsOf(tick)).isEmpty();
    }

    @Test
    void aNewbornThatDiedBeforeTheRecordingStillCounts() {
        assertThat(birthsOf(newborn(7).setGenomeHash(0x1234L)
                .addBirthMutations(mutationBy("mild-substitution"))
                .setIsDead(true)
                .setDeathTick(RECORDING - 2)))
            .containsExactly(Map.entry("plugin_mild-substitution", 1));
    }

    @Test
    void aRecordingWithoutBirthsProducesNoRow() {
        TickData tick = TickData.newBuilder()
            .setTickNumber(RECORDING)
            .addOrganisms(newborn(7).setBirthTick(500L).setGenomeHash(0x1234L))
            .build();

        assertThat(rowsOf(tick)).isEmpty();
    }

    @Test
    void withoutAContextTheWindowOfARecordingIsUnknown() {
        VariationSourcesPlugin uninitialized = new VariationSourcesPlugin("variation_sources", ConfigFactory.parseString("births-metric-id = births"));
        uninitialized.initialize(null);

        assertThatThrownBy(() -> uninitialized.extractRows(TickData.newBuilder().build()))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("previous recorded tick");
    }

    @Test
    void theChartStacksTheBirthsOfARecordingAsCounts() {
        ManifestEntry entry = plugin.getManifestEntry();

        assertThat(entry.id).isEqualTo("variation_sources");
        assertThat(entry.name).isEqualTo("Variation Sources");
        assertThat(entry.description)
            .isEqualTo("Births per time window, by what changed the genome at birth.");
        assertThat(entry.visualization.type).isEqualTo("stacked-bar-chart");
        assertThat(entry.visualization.config)
            .containsEntry("x", "tick")
            .containsEntry("y", COUNT_COLUMNS)
            .containsEntry("yLabel", "Births")
            .containsEntry("yFormat", "integer")
            // Bars carrying births, not shares of them
            .doesNotContainKey("yAxisMode");
    }

    @Test
    void samplingIntervalCannotBeConfigured() {
        // The value follows from what the metric is, so a configuration file stating it would be
        // a second place to hold it - and the place that wins when the two disagree
        assertThatThrownBy(() -> new VariationSourcesPlugin("m", ConfigFactory.parseMap(
                Map.of("births-metric-id", "births", "analysis-interval", 10))))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("unknown setting 'analysis-interval'")
            .hasMessageEndingWith("Known settings: births-metric-id, max-data-points");
    }

    @Test
    void theChartSumsTheRecordingsOverTimeBuckets() {
        ManifestEntry entry = plugin.getManifestEntry();

        assertThat(entry.outputColumns).startsWith("tick").containsAll(COUNT_COLUMNS);
        // A bar covers one window of the stretch the card draws, so that choosing a coarser
        // resolution widens the bars rather than shortening the stretch
        for (String column : COUNT_COLUMNS) {
            assertThat(entry.generatedQuery).contains("SUM(rows.\"" + column + "\")");
        }
        assertThat(entry.generatedQuery)
            .contains("{buckets}").contains("{interval}").contains("{from}").contains("{to}")
            .contains("GROUP BY windows.window_tick");
    }

    @Test
    void theQueryDrawsAsManyWindowsAsTheCardAsksAndKeepsEveryBirth() throws java.sql.SQLException {
        // The card says which stretch it draws, and the browser may not drop a row of counts to fit
        // it: the windows have to start where the stretch starts and end with it, however the width
        // of one divides the ticks between
        String query = plugin.getManifestEntry().generatedQuery.replace("{table}", "sources")
            .replace("{from}", "260000").replace("{to}", "27790000").replace("{interval}", "1");
        try (java.sql.Connection connection = java.sql.DriverManager.getConnection("jdbc:duckdb:");
             java.sql.Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE sources (tick BIGINT, " + COUNT_COLUMNS.stream()
                .map(column -> "\"" + column + "\" BIGINT").collect(java.util.stream.Collectors.joining(", "))
                + ")");
            for (long tick = 260_000; tick <= 27_790_000; tick += 10_000) {
                statement.execute("INSERT INTO sources VALUES (" + tick + ", "
                    + "1, 0, 0, 0, 0, 0, 0)");
            }
            for (int windows : new int[] {85, 64, 42, 21, 10, 2, 1}) {
                try (java.sql.ResultSet rows = statement.executeQuery(
                        "SELECT COUNT(*) AS windows, SUM(unchanged) AS births FROM ("
                        + query.replace("{buckets}", String.valueOf(windows)) + ")")) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getInt("windows")).isEqualTo(windows);
                    assertThat(rows.getLong("births")).isEqualTo(2754);
                }
            }
        }
    }

    @Test
    void theWindowsSpanTheStretchTheCardDrawsAndCountNothingOutsideIt()
            throws java.sql.SQLException {
        // Every card of the analyzer shows the same stretch. A table whose rows end earlier would
        // make a query that took the stretch from its own rows end earlier than the card beside
        // it; and a row outside the stretch must not be counted into the window at the edge
        String query = plugin.getManifestEntry().generatedQuery.replace("{table}", "sources")
            .replace("{from}", "1000").replace("{to}", "11000").replace("{buckets}", "10")
            .replace("{interval}", "1");
        try (java.sql.Connection connection = java.sql.DriverManager.getConnection("jdbc:duckdb:");
             java.sql.Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE sources (tick BIGINT, " + COUNT_COLUMNS.stream()
                .map(column -> "\"" + column + "\" BIGINT").collect(java.util.stream.Collectors.joining(", "))
                + ")");
            // Rows that end halfway through the stretch, one before it and one past it
            for (long tick : new long[] {0, 1000, 3000, 5000, 20000}) {
                statement.execute("INSERT INTO sources VALUES (" + tick
                    + ", 1, 0, 0, 0, 0, 0, 0)");
            }
            try (java.sql.ResultSet rows = statement.executeQuery(
                    "SELECT MIN(tick) AS first_window, MAX(tick) AS last_window, "
                    + "SUM(unchanged) AS births FROM (" + query + ")")) {
                assertThat(rows.next()).isTrue();
                // The windows are 1000 ticks wide and start where the stretch does, whatever the
                // rows hold; the last one is the tenth
                assertThat(rows.getLong("first_window")).isEqualTo(1000L);
                assertThat(rows.getLong("last_window")).isEqualTo(10000L);
                // The recordings at 0 and at 20000 lie outside the stretch and are not counted
                assertThat(rows.getLong("births")).isEqualTo(3L);
            }
        }
    }

    @Test
    void everyRecordedTickIsRead() {
        assertThat(plugin.getAnalysisInterval()).isEqualTo(1);
    }

    @Test
    void theTableCarriesTwoCards() {
        assertThat(plugin.getManifestEntries())
            .extracting(entry -> entry.id)
            .containsExactly("variation_sources", "mutation_success");
    }

    @Test
    void theSecondCardReadsNothingOfThisMetricsOwnFiles() {
        ManifestEntry success = mutationSuccess(plugin);

        assertThat(success.tableId).isEqualTo("variation_sources");
        assertThat(success.name).isEqualTo("Mutation Success");
        // The card draws only what it derives from the births table, so it reads nothing of this
        // plugin's own files - naming them would cost a pass over every one of them for nothing
        assertThat(success.generatedQuery).isNull();
    }

    @Test
    void theSecondCardDerivesItsSeriesFromTheBirthsReadColumnWise() {
        ManifestEntry success = mutationSuccess(plugin);

        assertThat(success.visualization.type).isEqualTo("band-chart");
        assertThat(success.visualization.config)
            .containsEntry("derived", "mutation-success")
            // The derivation reads the births under this name and resolves their classes through
            // the list given here
            .containsEntry("birthsMetric", "births")
            .containsEntry("variationClasses", COUNT_COLUMNS)
            // A ratio is read on a scale where a half and a double are the same step away from one
            .containsEntry("ratioScale", true)
            // The value is held against the births no plugin touched, which is one by definition
            .containsEntry("reference", 1);
        // One band per birth handler: the range the value could as well be, with the value in the middle
        assertThat(bandsOf(success).keySet()).containsExactlyElementsOf(PLUGIN_CLASSES);
        for (String name : PLUGIN_CLASSES) {
            assertThat(bandsOf(success).get(name))
                .isEqualTo(List.of(name + "_low", name, name + "_high"));
        }
        assertThat(groupsOf(success)).extracting(group -> group.get("label")).containsExactlyElementsOf(BIRTH_HANDLERS);
        assertThat(success.companions).singleElement().satisfies(companion -> {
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

    @Test
    void theBirthsTableCanBeConfiguredUnderAnotherName() {
        VariationSourcesPlugin renamed = new VariationSourcesPlugin("variation_sources", ConfigFactory.parseMap(Map.of(
            "births-metric-id", "life_table")));
        renamed.initialize(context());

        assertThat(mutationSuccess(renamed).companions).singleElement()
            .satisfies(companion -> assertThat(companion.tableId()).isEqualTo("life_table"));
    }

    @Test
    void aBirthsTableWithoutANameIsRefused() {
        // The card would look for a table under no name and show nothing
        assertThatThrownBy(() -> new VariationSourcesPlugin("variation_sources", ConfigFactory.parseMap(
                Map.of("births-metric-id", "  "))))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageContaining("births-metric-id");
    }

    @Test
    void theCountsSayThatTheyMayNotBeDropped() {
        // The common part of an entry, this among it, is filled in where the plugin hands its
        // entries over
        ManifestEntry entry = plugin.getManifestEntries().get(0);

        // The browser thins rows to fit a card; a count dropped with its row would make the card
        // say that fewer were born than were, so the entry names the columns that are counts
        assertThat(entry.summedColumns).containsExactlyElementsOf(COUNT_COLUMNS);
    }

    @Test
    void aPluginsSeriesIsLabelledWithTheNameOfThePlugin() {
        assertThat(plugin.getManifestEntry().visualization.config).containsEntry("labels", Map.of(
            "plugin_mild-substitution", "mild-substitution",
            "plugin_transposition", "transposition",
            "plugin_harsh-substitution", "harsh-substitution"));
    }

    @Test
    void theClassesTakeTheColoursOfThePaletteInTheirOrderAndAPluginHasTheSameOnBothCards() {
        List<ManifestEntry> entries = plugin.getManifestEntries();

        Map<String, String> colors = colorsOf(entries.get(0));
        assertThat(colors.keySet()).containsExactlyElementsOf(COUNT_COLUMNS);
        assertThat(colors.values()).containsExactly(
            "#4a9eff", "#a0e0a0", "#ffb366", "#dda0dd", "#87ceeb", "#ffd700", "#ff6b6b");
        assertThat(groupsOf(entries.get(1))).allSatisfy(group ->
            assertThat(group.get("color")).isEqualTo(colors.get(group.get("name"))));
    }

    @Test
    void aRunWithMoreClassesThanColoursBeginsThePaletteAnew() {
        List<String> seven = List.of("a", "b", "c", "d", "e", "f", "g");
        plugin.initialize(context(seven));

        Map<String, String> colors = colorsOf(plugin.getManifestEntry());
        assertThat(colors.get("plugin_f")).isEqualTo("#c79ecf");
        assertThat(colors.get("plugin_g")).isEqualTo("#4a9eff");
    }

    @Test
    void aRunWithoutBirthHandlersHasTheClassesEveryRunHasAndNoBand() {
        plugin.initialize(context(List.of()));

        assertThat(plugin.getSchema().summedColumnNames()).containsExactly("unchanged", "bodiless", "no_event", "multiple");
        assertThat(groupsOf(mutationSuccess(plugin))).isEmpty();
    }

    @Test
    void aBirthChangedByAPluginTheMetadataDoNotListIsRefused() {
        TickData tick = recordingOf(newborn(7).setGenomeHash(0x1234L).addBirthMutations(mutationBy("unlisted")));

        assertThatThrownBy(() -> plugin.extractRows(tick))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("Metric 'variation_sources': organism 7, reported at tick 1000, was changed by the plugin "
                + "'unlisted', which the metadata of the run do not list as a birth handler.");
    }

    @Test
    void theSchemaNeedsTheRunAndTheTypesOfItsColumnsOnlyTheNumberOfBirthHandlers() {
        VariationSourcesPlugin uninitialized = new VariationSourcesPlugin("variation_sources", ConfigFactory.parseString("births-metric-id = births"));

        assertThat(uninitialized.needsRunForSchema()).isTrue();
        assertThatThrownBy(uninitialized::getSchema)
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("schema is unavailable");
        SimulationParameters params = new SimulationParameters(new int[] {32, 32}, 1, 5, 10, 1,
            new EstimateAssumptions(50 / 1024.0, 1.0, 0.1, 2, 8, 2, 1, 10_000, 20_000), ObjectLayout.COMPRESSED_REFERENCES,
            BIRTH_HANDLERS.size());
        assertThat(uninitialized.columnTypes(params)).containsExactlyElementsOf(
            SchemaColumn.of(plugin.getSchema()).stream().map(SchemaColumn::type).toList());
    }

    /**
     * The colours one card gives its series, by series key.
     */
    @SuppressWarnings("unchecked")
    private static Map<String, String> colorsOf(ManifestEntry entry) {
        return (Map<String, String>) entry.visualization.config.get("colors");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> groupsOf(ManifestEntry entry) {
        List<Map<String, Object>> groups =
            (List<Map<String, Object>>) entry.visualization.config.get("groups");
        return groups == null ? List.of() : groups;
    }

    /**
     * The keys of every band group of a card, by the group's name.
     */
    @SuppressWarnings("unchecked")
    private static Map<String, List<String>> bandsOf(ManifestEntry entry) {
        Map<String, List<String>> bands = new java.util.LinkedHashMap<>();
        for (Map<String, Object> group : groupsOf(entry)) {
            bands.put((String) group.get("name"), (List<String>) group.get("y"));
        }
        return bands;
    }

    /**
     * The second of the plugin's cards, the one derived from the births table.
     */
    private static ManifestEntry mutationSuccess(VariationSourcesPlugin plugin) {
        List<ManifestEntry> entries = plugin.getManifestEntries();
        assertThat(entries).hasSize(2);
        return entries.get(1);
    }

    /**
     * The counts of a recording holding exactly these newborns, zeros left out.
     */
    private Map<String, Integer> birthsOf(OrganismState.Builder newborn) {
        List<Object[]> rows = rowsOf(recordingOf(newborn));
        assertThat(rows).hasSize(1);
        return countsOf(rows.get(0));
    }

    /**
     * The count columns of one row that carry a birth, by column name and in column order.
     */
    private static Map<String, Integer> countsOf(Object[] row) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (int i = 0; i < COUNT_COLUMNS.size(); i++) {
            int births = (Integer) row[i + 1];
            if (births > 0) {
                counts.put(COUNT_COLUMNS.get(i), births);
            }
        }
        return counts;
    }

    /**
     * The recording at {@link #RECORDING} holding exactly this one state.
     */
    private static TickData recordingOf(OrganismState.Builder organism) {
        return TickData.newBuilder()
            .setTickNumber(RECORDING)
            .addOrganisms(organism)
            .build();
    }

    /**
     * A state born within the window of the recording at {@link #RECORDING}, with a parent whose
     * genome is {@link #PARENT_GENOME}.
     */
    private static OrganismState.Builder newborn(int id) {
        return OrganismState.newBuilder()
            .setOrganismId(id)
            .setBirthTick(RECORDING - 2)
            .setParentId(1)
            .setParentGenomeHash(PARENT_GENOME);
    }

    /**
     * A mutation the plugin of the given name made; only the name matters here.
     */
    private static MutationEvent mutationBy(String plugin) {
        return MutationEvent.newBuilder().setPlugin(plugin).addCells(0).addOldValues(0).addNewValues(1).build();
    }

    private static IAnalyticsContext context() {
        return context(BIRTH_HANDLERS);
    }

    /** A run with a plugin that is no birth handler and with birth handlers of the given names. */
    private static IAnalyticsContext context(List<String> birthHandlers) {
        SimulationMetadata metadata = SimulationMetadata.newBuilder()
            .setSimulationRunId("test-run")
            .setResolvedConfigJson(TestMetadataHelper.createResolvedConfigJson(
                WIDTH, HEIGHT, true, RECORDING_INTERVAL))
            .addPlugins(SimulationPlugin.newBuilder().setName("solar-energy").addInterfaces("ITickPlugin"))
            .addAllPlugins(birthHandlers.stream().map(name ->
                SimulationPlugin.newBuilder().setName(name).addInterfaces("IBirthHandler").build()).toList())
            .build();
        return new IAnalyticsContext() {
            @Override public SimulationMetadata getMetadata() { return metadata; }
            @Override public String getRunId() { return "test-run"; }
        };
    }

    /** Extracts the rows of a recording and holds them against the plugin's schema. */
    private List<Object[]> rowsOf(TickData tick) {
        List<Object[]> rows = plugin.extractRows(tick);
        SchemaRows.assertRowsMatch(plugin.getSchema(), rows);
        return rows;
    }
}
