package org.evochora.datapipeline.services.analytics.plugins;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.evochora.datapipeline.api.analytics.AbstractAnalyticsPlugin;
import org.evochora.datapipeline.api.analytics.ColumnType;
import org.evochora.datapipeline.api.analytics.IAnalyticsContext;
import org.evochora.datapipeline.api.analytics.ManifestEntry;
import org.evochora.datapipeline.api.analytics.TableKind;
import org.evochora.datapipeline.api.analytics.TableSchema;
import org.evochora.datapipeline.api.contracts.MutationEvent;
import org.evochora.datapipeline.api.contracts.OrganismState;
import org.evochora.datapipeline.api.contracts.TickData;
import org.evochora.datapipeline.api.memory.SimulationParameters;
import org.evochora.datapipeline.utils.MetadataConfigHelper;
import org.evochora.util.ConfigReader;

import com.typesafe.config.Config;

/**
 * Records what the mutation plugins did to each newborn, one row per event.
 * <p>
 * <strong>Why beside the per-molecule table.</strong> Asking what founded a genome is asking about
 * events, not about molecules, and the answer has to be found in the browser, where a hash
 * aggregation over an unsorted column fails beyond a few thousand rows. Condensing the writes of a
 * run into events at read time is exactly that aggregation; condensing them while writing costs one
 * row per event instead of one per written molecule, which is what makes the table small enough to
 * be read whole. A plugin has one schema and one metric id, so the condensed form is a table of its
 * own, over the same events the per-molecule table reads.
 * <p>
 * <strong>The smallest position.</strong> One position stands for an event that wrote a chain of
 * cells, and the smallest offset is the one that does not depend on which end the plugin walked
 * from: it is the same cell whichever direction the newborn faced.
 * <p>
 * <strong>Why it must see every recording.</strong> The engine writes an organism's events with the
 * first recording after its birth and drops them afterwards. A plugin that skips that recording
 * does not see the events later - it never sees them. The plugin therefore reads every recorded
 * tick and has no setting {@code analysis-interval}.
 * <p>
 * An event without cells - the label mask, which changes every label by the same amount and no
 * molecule of its own - keeps its row with a cell count of zero, so that what a birth reported is
 * complete and a consumer decides for itself what counts as a cause.
 */
public class MutationSummaryPlugin extends AbstractAnalyticsPlugin {

    /**
     * The settings of a {@link MutationSummaryPlugin}, read from its {@code settings} block.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    private static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys(AbstractAnalyticsPlugin.Settings.KEYS);

        /** The settings every analytics plugin has. */
        private final AbstractAnalyticsPlugin.Settings base;

        /**
         * Reads the settings from the block of the plugin.
         *
         * @param reader the reader of the block
         * @throws org.evochora.util.InvalidConfigurationException if a setting is of the wrong type; the message names
         *                                       the setting
         */
        private Settings(ConfigReader reader) {
            base = new AbstractAnalyticsPlugin.Settings(reader);
        }
    }

    /** Mutations a newborn is assumed to carry: one, and the label mask beside it. */
    private static final int EVENTS_PER_NEWBORN = 2;

    private static final TableSchema SCHEMA = TableSchema.builder(
            "What the mutation plugins did to each newborn. One row per mutation, also for one that "
            + "changed no molecule.")
        .column("tick", ColumnType.BIGINT,
            "The recorded tick that reported the mutation, the first one after the birth.")
        .column("birth_tick", ColumnType.BIGINT, "Tick at which the newborn was born.")
        .column("organism_id", ColumnType.INTEGER, "Id of the newborn that received the mutation.")
        .column("genome_hash", ColumnType.BIGINT,
            "Hash of the newborn's genome at its birth, after the mutation, a signed 64-bit number.")
        .column("parent_genome_hash", ColumnType.BIGINT, "Hash of the parent's genome at this birth.")
        .column("event_index", ColumnType.INTEGER,
            "Number of the mutation among the mutations of this birth, counted from 0 in the order "
            + "the plugins reported them.")
        .column("plugin_class", ColumnType.VARCHAR, "Class name of the mutation plugin that made the mutation.")
        .column("kind", ColumnType.VARCHAR, "What that plugin calls the mutation, such as duplication.")
        .column("cell_count", ColumnType.INTEGER, "Molecules the mutation wrote, 0 for one that wrote none.")
        .column("position", ColumnType.VARCHAR,
            "Where the mutation wrote: the smallest offset of its molecules from the origin of the "
            + "newborn, written as a JSON list such as [13,4], and [] for a mutation that wrote none.")
        .column("dv", ColumnType.VARCHAR,
            "The direction vector of the newborn when the mutation was made, written as a JSON list.")
        .column("params", ColumnType.VARCHAR,
            "The numbers the plugin gives for a mutation of this kind, written as a JSON list. "
            + "What they mean is documented with the plugin.")
        .kind(TableKind.EVENTS)
        .build();

    /**
     * The position an event without cells carries: it wrote nowhere, so it names no place. It is
     * the empty JSON list, so that the column casts to a list in every row.
     */
    private static final String NO_POSITION = "[]";

    /**
     * Turns the flat index of a written cell into an offset from the newborn's origin. Derived once
     * from the run metadata; {@code null} until a context carrying metadata has been supplied.
     */
    private RelativeCellPositions positions;

    /** Holds the smallest offset seen while walking an event's cells. */
    private int[] smallest;

    /** Holds the offset of the cell being compared against it. */
    private int[] candidate;

    /**
     * Creates the plugin.
     *
     * @param metricId the metric id of the plugin
     * @param settings the settings of the plugin, as {@link Settings} reads them
     * @throws org.evochora.util.InvalidConfigurationException if a setting is unknown or of the wrong type
     */
    public MutationSummaryPlugin(String metricId, Config settings) {
        this(metricId, new Settings(ConfigReader.ofEntry(settings, Settings.KEYS)));
    }

    private MutationSummaryPlugin(String metricId, Settings settings) {
        super(metricId, EVERY_RECORDED_TICK, settings.base);
    }

    /**
     * {@inheritDoc}
     * <p>
     * Derives the world shape and topology from the run metadata, which every relative position
     * this metric writes is computed with.
     */
    @Override
    public void initialize(IAnalyticsContext context) {
        super.initialize(context);
        if (context != null) {
            this.positions = new RelativeCellPositions(metricId,
                MetadataConfigHelper.environmentProperties(context.getMetadata()));
            this.smallest = new int[positions.dimensions()];
            this.candidate = new int[positions.dimensions()];
        }
    }

    @Override
    public TableSchema getSchema() {
        return SCHEMA;
    }

    /**
     * {@inheritDoc}
     * <p>
     * Writes one row per event the mutation plugins reported at a birth in this recording. Returns
     * no row when the recording carries no event at all, which for a run past its early growth is
     * the common case.
     *
     * @throws IllegalStateException if the plugin was initialized without an analytics context,
     *         since the world shape a position is computed with would then be unknown
     */
    @Override
    public List<Object[]> extractRows(TickData tick) {
        List<Object[]> rows = null;
        for (OrganismState org : tick.getOrganismsList()) {
            int eventIndex = 0;
            for (MutationEvent event : org.getBirthMutationsList()) {
                if (rows == null) {
                    rows = new ArrayList<>();
                }
                rows.add(new Object[] {
                    tick.getTickNumber(),
                    org.getBirthTick(),
                    org.getOrganismId(),
                    org.getGenomeHash(),
                    org.hasParentGenomeHash() ? org.getParentGenomeHash() : null,
                    eventIndex,
                    event.getPluginClass(),
                    event.getKind(),
                    event.getCellsCount(),
                    smallestPosition(event, org),
                    RelativeCellPositions.asJsonList(event.getDvList()),
                    RelativeCellPositions.asJsonList(event.getParamsList())
                });
                eventIndex++;
            }
        }
        return rows == null ? Collections.emptyList() : rows;
    }

    /**
     * Renders the smallest of an event's cell positions as a JSON list.
     * <p>
     * Smallest is meant component by component, in the order the components have: the offsets are
     * compared like words, so the one cell an event is named by follows from the positions alone.
     *
     * @param event the event to place, with the cells as the reporting plugin held them
     * @param org the organism the event belongs to, for its initial position
     * @return the smallest offset per dimension, for example {@code [13,4]}, or an empty list for
     *         an event that wrote no cell
     * @throws IllegalStateException if the plugin has no world to convert the indices in, or the
     *         organism states an origin that does not fit that world
     */
    private String smallestPosition(MutationEvent event, OrganismState org) {
        if (event.getCellsCount() == 0) {
            return NO_POSITION;
        }
        if (positions == null) {
            throw new IllegalStateException("Metric '" + metricId + "': the world shape is "
                + "unavailable because the plugin was initialized without an analytics context.");
        }
        positions.offsetsOf(event.getCells(0), org, smallest);
        for (int i = 1; i < event.getCellsCount(); i++) {
            positions.offsetsOf(event.getCells(i), org, candidate);
            if (isBefore(candidate, smallest)) {
                System.arraycopy(candidate, 0, smallest, 0, smallest.length);
            }
        }
        return RelativeCellPositions.asJsonList(smallest);
    }

    /**
     * Compares two offsets component by component, in the order the components have.
     *
     * @param left the offset to place
     * @param right the offset to place it against
     * @return whether {@code left} comes before {@code right}
     */
    private static boolean isBefore(int[] left, int[] right) {
        for (int d = 0; d < left.length; d++) {
            if (left[d] != right[d]) {
                return left[d] < right[d];
            }
        }
        return false;
    }

    /**
     * {@inheritDoc}
     * <p>
     * The table has no chart of its own. Counting its rows per recording would show how many
     * mutations were applied, which the variation the population metrics carry already implies.
     * What the table is for is being read next to another one: the clade view names a band's
     * founding mutation from it.
     */
    @Override
    public ManifestEntry getManifestEntry() {
        return null;
    }

    /**
     * {@inheritDoc}
     * <p>
     * Bounded by the organisms that come into being in the span, each counted as a newborn with one mutation
     * and the label mask beside it.
     */
    @Override
    public long maxRowsIn(SimulationParameters params, long ticks) {
        return Math.multiplyExact(params.maxOrganismsBornIn(ticks), (long) EVENTS_PER_NEWBORN);
    }
}
