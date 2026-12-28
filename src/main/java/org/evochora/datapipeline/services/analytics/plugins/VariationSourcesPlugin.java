package org.evochora.datapipeline.services.analytics.plugins;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.evochora.datapipeline.api.analytics.AbstractAnalyticsPlugin;
import org.evochora.datapipeline.api.analytics.Aggregation;
import org.evochora.datapipeline.api.analytics.ColumnType;
import org.evochora.datapipeline.api.analytics.IAnalyticsContext;
import org.evochora.datapipeline.api.analytics.ManifestEntry;
import org.evochora.datapipeline.api.analytics.TableSchema;
import org.evochora.datapipeline.api.analytics.VisualizationHint;
import org.evochora.datapipeline.api.contracts.OrganismState;
import org.evochora.datapipeline.api.contracts.TickData;
import org.evochora.datapipeline.api.memory.MemoryEstimate;
import org.evochora.datapipeline.api.memory.SimulationParameters;
import org.evochora.util.ConfigReader;

import com.typesafe.config.Config;

/**
 * Counts a recording's births by what made each newborn's genome what it is, one row per recording.
 * <p>
 * <strong>How a birth is sorted.</strong> {@link BirthVariation} decides, and the columns follow
 * the classes of the run in their order: the four every run has, then one per birth handler. Every
 * birth counts in exactly one column, so the counts of a row add up to the births of that recording.
 * <p>
 * Which plugins met at a birth counted under {@code multiple} is not in these rows;
 * {@code mutation_summary} holds every single event and answers that.
 * <p>
 * <strong>What it is for.</strong> The copy channel is invisible in every other curve: nothing
 * persisted says that a genome changed without a mutation plugin doing it, and it can only be
 * found as the remainder the plugins do not explain. Here it is a band of its own, with its
 * episodes, next to the bands of the plugins.
 * <p>
 * <strong>Which states are births.</strong> A newborn is a state that has a parent and was born
 * after the previous recording. Recordings lie on a fixed grid that a pause or a resume does not
 * shift, so the rule needs no memory of earlier ticks: the first recording of a run sees only
 * founders, which have no parent and are not births, and the first recording after a resume sees
 * exactly the births since the checkpoint. Newborns that died before the recording are in it as
 * dead states and count like the others - a birth happened either way.
 * <p>
 * <strong>Why it must see every recording.</strong> A birth appears as a newborn in exactly one
 * recording, and an organism's mutation events are written with that recording and dropped
 * afterwards. A plugin that skips it does not see those births later - it never sees them. The
 * plugin therefore reads every recorded tick and has no setting {@code analysis-interval}.
 * <p>
 * <strong>What a row of a tick range holds.</strong> The counts are declared
 * {@link Aggregation#SUM}, so a row that stands for a tick range adds up the recordings of the
 * range instead of keeping one of them: at every tick interval the rows hold all the births of the
 * run, and only the width of a row's range grows. The chart's query sums the loaded rows into time
 * buckets in the same way, so that a bar carries the births of a window and not of one
 * recording.
 * <p>
 * A recording without births produces no row: a row of zeros would read as a recording whose
 * births came from nowhere rather than as one that had none.
 * <p>
 * <strong>The second card.</strong> "Mutation Success" asks what a mutation was worth: how often a
 * birth that only a given plugin changed founds a line that goes on, measured against the births no
 * mutation plugin touched, which stand at 1. A plugin that stays far below the others is a cliff -
 * its mutations are made and the lines they make end. None of that is in these rows: it is derived in
 * the browser from the births table, one row per birth, which the card reads as a companion under
 * the metric named by {@code births-metric-id}. Without a births plugin configured under that name
 * the card has nothing to read and cannot be drawn.
 */
public class VariationSourcesPlugin extends AbstractAnalyticsPlugin {

    /**
     * The settings of a {@link VariationSourcesPlugin}, read from its {@code settings} block.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    private static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys(AbstractAnalyticsPlugin.Settings.KEYS);
        private static final String BIRTHS_METRIC_ID = KEYS.add("births-metric-id");

        /** The metric holding the single births the success of the plugins is counted over. */
        private final String birthsMetricId;

        /** The settings every analytics plugin has. */
        private final AbstractAnalyticsPlugin.Settings base;

        /**
         * Reads the settings from the block of the plugin.
         *
         * @param reader the reader of the block
         * @throws org.evochora.util.InvalidConfigurationException if a setting is missing or of the wrong type, or the
         *                                       name of another metric is empty; the message names the
         *                                       setting
         */
        private Settings(ConfigReader reader) {
            birthsMetricId = otherMetricId(reader, BIRTHS_METRIC_ID,
                "the single births the success of the plugins is counted over");
            base = new AbstractAnalyticsPlugin.Settings(reader);
        }
    }

    /**
     * The palette of the analyzer. A class takes the colour at its position in the run's list, so a
     * plugin reads the same on either card, and a run with more classes begins the palette anew.
     */
    private static final List<String> PALETTE = List.of(
        "#4a9eff", "#a0e0a0", "#ffb366", "#dda0dd", "#87ceeb",
        "#ffd700", "#ff6b6b", "#98d8c8", "#f08080", "#c79ecf");

    /** Metric holding the single births the success of the plugins is counted over. */
    private final String birthsMetricId;

    /** Tells the recorded tick before the one at hand; null until a run has been supplied. */
    private PreviousRecordedTick previousRecordedTick;

    /**
     * The birth handlers of the run by their names, in the order they act in; null until a run has
     * been supplied.
     */
    private List<String> birthHandlers;

    /**
     * The classes a birth of the run is sorted into, which are the count columns in the order they
     * follow the tick in a row and stack in the chart; null until a run has been supplied.
     */
    private List<String> classes;

    /** The schema of the table for the run; null until a run has been supplied. */
    private TableSchema schema;

    /**
     * Describes the table for the run: its tick, the fixed classes and one column per birth handler.
     *
     * @return the schema
     */
    private TableSchema buildSchema() {
        TableSchema.Builder builder = TableSchema.builder(
                "Births by how the newborn's genome came about. One row per recorded tick that "
                + "reports births; every birth counts in exactly one column. A row that stands for a "
                + "tick range adds up the births of the range, so the rows hold all births of the "
                + "run at every tick interval and the births of a range are the sum of its rows.")
            .column("tick", ColumnType.BIGINT, "The recorded tick the row describes.");
        for (String name : BirthVariation.FIXED_CLASSES) {
            count(builder, name, BirthVariation.meaningOf(name));
        }
        for (String plugin : birthHandlers) {
            count(builder, BirthVariation.classOfPlugin(plugin),
                "only the plugin '" + plugin + "' changed the genome");
        }
        return builder.build();
    }

    /**
     * Adds the column of a class. Births are events between two recordings, not a state at one of
     * them: a row of a tick range has to add the recordings of the range, or it would show a part of
     * them.
     */
    private static void count(TableSchema.Builder builder, String name, String meaning) {
        builder.column(name, ColumnType.INTEGER, Aggregation.SUM,
            "Births since the previous row where " + meaning + ".");
    }

    /**
     * Creates the plugin.
     *
     * @param metricId the metric id of the plugin
     * @param settings the settings of the plugin, as {@link Settings} reads them
     * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, unknown or of the wrong type, or the
     *                                       name of another metric is empty
     */
    public VariationSourcesPlugin(String metricId, Config settings) {
        this(metricId, new Settings(ConfigReader.ofEntry(settings, Settings.KEYS)));
    }

    private VariationSourcesPlugin(String metricId, Settings settings) {
        super(metricId, EVERY_RECORDED_TICK, settings.base);
        this.birthsMetricId = settings.birthsMetricId;
    }

    /**
     * {@inheritDoc}
     * <p>
     * Reads the run's recording interval, which is the window a newborn's birth tick has to fall
     * into, and its birth handlers, which the columns of the table follow.
     */
    @Override
    public void initialize(IAnalyticsContext context) {
        super.initialize(context);
        if (context != null) {
            this.previousRecordedTick = new PreviousRecordedTick(context.getMetadata());
            this.birthHandlers = BirthVariation.birthHandlersOf(context.getMetadata());
            this.classes = BirthVariation.classesOf(context.getMetadata());
            this.schema = buildSchema();
        }
    }

    /**
     * {@inheritDoc}
     * <p>
     * The table has a column for each birth handler of the run.
     */
    @Override
    public boolean needsRunForSchema() {
        return true;
    }

    /** {@inheritDoc} */
    @Override
    public TableSchema getSchema() {
        if (schema == null) {
            throw new IllegalStateException("Metric '" + metricId + "': the schema is unavailable because "
                + "the plugin was initialized without an analytics context.");
        }
        return schema;
    }

    /** {@inheritDoc} */
    @Override
    public List<ColumnType> columnTypes(SimulationParameters params) {
        List<ColumnType> types = new ArrayList<>();
        types.add(ColumnType.BIGINT);
        types.addAll(Collections.nCopies(BirthVariation.FIXED_CLASSES.size() + params.birthHandlers(),
            ColumnType.INTEGER));
        return types;
    }

    /**
     * {@inheritDoc}
     * <p>
     * Counts the births this recording reports into the column each belongs to. Returns no row
     * when nobody was born.
     *
     * @throws IllegalStateException if the plugin was initialized without an analytics context,
     *         since the window a birth belongs to would then be unknown, or if a birth was changed
     *         by a plugin the metadata of the run do not list as a birth handler
     */
    @Override
    public List<Object[]> extractRows(TickData tick) {
        if (previousRecordedTick == null) {
            throw new IllegalStateException("Metric '" + metricId + "': the previous recorded tick is "
                + "unknown because the plugin was initialized without an analytics context.");
        }

        int[] births = new int[classes.size()];
        int total = 0;
        long previousRecording = previousRecordedTick.of(tick.getTickNumber());
        for (OrganismState org : tick.getOrganismsList()) {
            if (!org.hasParentId() || org.getBirthTick() <= previousRecording) {
                continue;
            }
            String variation = BirthVariation.classify(org);
            int column = classes.indexOf(variation);
            if (column < 0) {
                // Only the class of a plugin can be missing, and then its plugin made the mutations
                throw new IllegalStateException("Metric '" + metricId + "': organism " + org.getOrganismId()
                    + ", reported at tick " + tick.getTickNumber() + ", was changed by the plugin '"
                    + org.getBirthMutations(0).getPlugin() + "', which the metadata of the run do not list as "
                    + "a birth handler.");
            }
            births[column]++;
            total++;
        }

        if (total == 0) {
            return Collections.emptyList();
        }

        Object[] row = new Object[births.length + 1];
        row[0] = tick.getTickNumber();
        for (int i = 0; i < births.length; i++) {
            row[i + 1] = births[i];
        }
        return Collections.singletonList(row);
    }

    /**
     * {@inheritDoc}
     * <p>
     * The bars carry the births themselves, not their shares. Recording is sparse enough that a
     * bar stands on a handful of births, where a share turns single births into a jumping band of
     * halves and thirds; the height of the bar says how much the bar is worth, and an episode of
     * the copy channel is a block of its own whatever the population does around it.
     *
     * @throws IllegalStateException if the plugin was initialized without an analytics context,
     *         since the birth handlers of the run would then be unknown
     */
    @Override
    public ManifestEntry getManifestEntry() {
        List<String> columns = getSchema().summedColumnNames();
        Map<String, String> labels = new LinkedHashMap<>();
        for (String plugin : birthHandlers) {
            labels.put(BirthVariation.classOfPlugin(plugin), plugin);
        }
        Map<String, String> colors = new LinkedHashMap<>();
        for (String column : columns) {
            colors.put(column, colorOf(column));
        }

        ManifestEntry entry = new ManifestEntry();
        entry.id = metricId;
        entry.name = "Variation Sources";
        entry.description = "Births per time window, by what changed the genome at birth.";

        entry.generatedQuery = windowSumQuery(columns);
        List<String> outputColumns = new ArrayList<>();
        outputColumns.add("tick");
        outputColumns.addAll(columns);
        entry.outputColumns = outputColumns;

        entry.visualization = VisualizationHint.chart("stacked-bar-chart", "tick")
            .with("y", columns)
            .with("labels", labels)
            .with("yLabel", "Births")
            .with("yFormat", "integer")
            .with("colors", colors);

        return entry;
    }

    /**
     * The colour of a class of the run, on either card.
     *
     * @param name the name of the class
     * @return its hex colour
     */
    private String colorOf(String name) {
        return PALETTE.get(classes.indexOf(name) % PALETTE.size());
    }

    /**
     * {@inheritDoc}
     * <p>
     * The counts of this table carry the first card; the second one is drawn from the births table
     * alone and stands here because it asks the same question of the same classes.
     */
    @Override
    public List<ManifestEntry> getManifestEntries() {
        ManifestEntry sources = getManifestEntry();
        ManifestEntry success = mutationSuccessEntry();
        applyCommonConfig(sources);
        applyCommonConfig(success);
        return List.of(sources, success);
    }

    /**
     * Describes the card that measures what the mutations of a plugin were worth.
     * <p>
     * The card draws no series this table holds. Whether a birth founded a line that goes on is a
     * question about single births and their descendants, which exists only across the rows of the
     * births table and over the whole run, so the browser derives the series from that table, read
     * column by column and unfiltered. The entry therefore names no query of its own: reading this
     * plugin's table for the card would cost a second read of it and give the card nothing it
     * draws.
     * <p>
     * {@code ratioScale} asks for the axis a ratio is read on: a half and a double are the same
     * step away from one, and a window whose few births leave a wide interval would otherwise
     * stretch the axis until every later difference is a flat line. The scale stays linear close
     * to zero, so a plugin whose births founded no line at all keeps its place on it.
     * <p>
     * {@code birthsMetric} names that table for the derivation, and {@code variationClasses} lets
     * the browser resolve a class name to the number {@link BirthVariation#birthsQuery} gives it, so
     * that the order of the classes is stated once. {@code groups} names the classes the card draws.
     *
     * @return the manifest entry of the mutation success card
     */
    private ManifestEntry mutationSuccessEntry() {
        ManifestEntry entry = new ManifestEntry();
        entry.id = "mutation_success";
        entry.name = "Mutation Success";
        entry.description = "How often a birth founds a line that goes on, by the plugin that "
            + "changed it, against the births no mutation plugin touched (= 1).";

        entry.companions = List.of(new ManifestEntry.Companion(birthsMetricId,
            BirthVariation.birthsQuery(classes), false, true));

        entry.visualization = VisualizationHint.chart("band-chart", "tick")
            .with("derived", "mutation-success")
            .with("tooYoung", "tooYoung")
            .with("birthsMetric", birthsMetricId)
            .with("variationClasses", classes)
            .with("groups", successGroups())
            .with("yFormat", "decimal")
            .with("yLabel", "Success against no plugin mutation")
            .with("ratioScale", true)
            .with("bandLabel", "95% CI")
            .with("reference", 1)
            .with("referenceLabel", "No plugin mutation (= 1)");

        return entry;
    }

    /**
     * Describes the band of every birth handler: the range its value could as well be at the births
     * behind it, with the value in the middle.
     *
     * @return one band group per birth handler, named after its class and labelled with the name of the
     *         plugin, in the order the plugins act in
     */
    private List<Map<String, Object>> successGroups() {
        List<Map<String, Object>> groups = new ArrayList<>();
        for (String plugin : birthHandlers) {
            String name = BirthVariation.classOfPlugin(plugin);
            Map<String, Object> group = new LinkedHashMap<>();
            group.put("name", name);
            group.put("label", plugin);
            group.put("color", colorOf(name));
            group.put("y", List.of(name + "_low", name, name + "_high"));
            groups.add(group);
        }
        return groups;
    }

    /**
     * Builds the query the browser runs over the loaded rows: the births of one window, added up,
     * one row per window.
     * <p>
     * How many windows the card draws it fills in for {@code {buckets}}, and the stretch and the
     * ticks between the loaded rows for the placeholders {@link #windowSource()} reads; a window is
     * a whole number of the loaded rows' intervals wide.
     *
     * @param columns the columns to add up
     * @return the SQL with {@code {table}} standing for the loaded rows
     */
    private static String windowSumQuery(List<String> columns) {
        // A window the loaded rows hold no recording in carries no count at all: nothing was counted
        // there, which is not the same as nothing having happened. A zero would say the second
        String sums = columns.stream()
            .map(name -> "CASE WHEN COUNT(rows.tick) = 0 THEN NULL"
                + " ELSE COALESCE(SUM(rows.\"" + name + "\"), 0) END::BIGINT AS \"" + name + "\"")
            .collect(java.util.stream.Collectors.joining(",\n                "));
        return """
            WITH %s
            SELECT
                windows.window_tick AS tick,
                %s
            FROM windows LEFT JOIN window_rows rows
                ON rows.window_tick = windows.window_tick
            GROUP BY windows.window_tick
            ORDER BY tick
            """.formatted(windowSource(), sums);
    }

    @Override
    public List<MemoryEstimate> estimateWorstCaseMemory(SimulationParameters params) {
        // The births of a recording are counted into an array with a number per class and leave as one
        // row of the same width, whatever the population does, and nothing is kept between recordings.
        return Collections.emptyList();
    }
}
