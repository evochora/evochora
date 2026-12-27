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
 * Records what the mutation plugins did to each newborn, one row per changed molecule.
 * <p>
 * <strong>What it is for.</strong> Without it, what a mutation did has to be reconstructed by
 * diffing a child's body against its parent's, which needs both bodies recorded and produces
 * heuristics rather than facts. With the writes themselves in a table, a mutation class against
 * fate is a join, and the births whose genome changed without any plugin event are what remains
 * when the recorded events are subtracted - the copy channel, which no reconstruction names.
 * <p>
 * <strong>Relative positions.</strong> A mutation an ancestor received sits at the same offset from
 * every descendant's origin, so an offset is what makes the events of a lineage comparable at all.
 * The offset is taken along the shortest way around the world, by the rule the genome hash is built
 * with, so that the positions of a row and of the hash it carries agree.
 * <p>
 * <strong>Why it must see every recording.</strong> The engine writes an organism's events with the
 * first recording after its birth and drops them afterwards. A plugin that skips that recording
 * does not see the events later - it never sees them. The plugin therefore reads every recorded
 * tick and has no setting {@code analysis-interval}.
 * <p>
 * An event without cells changed no molecule and therefore produces no row.
 */
public class MutationEventsPlugin extends AbstractAnalyticsPlugin {

    /**
     * The settings of a {@link MutationEventsPlugin}, read from its {@code settings} block.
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

    /** Molecules a newborn's mutations are assumed to change: a median duplication. */
    private static final int MOLECULES_PER_NEWBORN = 17;

    private static final TableSchema SCHEMA = TableSchema.builder(
            "What the mutation plugins wrote into each newborn, molecule by molecule. One row per "
            + "molecule a mutation changed; a mutation that changed no molecule has no row.")
        .column("tick", ColumnType.BIGINT,
            "The recorded tick that reported the mutation, the first one after the birth.")
        .column("birth_tick", ColumnType.BIGINT, "Tick at which the newborn was born.")
        .column("organism_id", ColumnType.INTEGER, "Id of the newborn that received the mutation.")
        .column("parent_id", ColumnType.INTEGER, "Id of the organism the newborn was replicated from.")
        .column("genome_hash", ColumnType.BIGINT,
            "Hash of the newborn's genome at its birth, after the mutation, a signed 64-bit number.")
        .column("parent_genome_hash", ColumnType.BIGINT, "Hash of the parent's genome at this birth.")
        .column("event_index", ColumnType.INTEGER,
            "Number of the mutation among the mutations of this birth, counted from 0 in the order "
            + "the plugins reported them. Rows with the same organism_id and event_index are the "
            + "molecules of one mutation.")
        .column("plugin_class", ColumnType.VARCHAR, "Class name of the mutation plugin that wrote the molecule.")
        .column("kind", ColumnType.VARCHAR, "What that plugin calls the mutation, such as duplication.")
        .column("position", ColumnType.VARCHAR,
            "Where the molecule sits, as its offset from the origin of the newborn, written as a "
            + "JSON list such as [13,4].")
        .column("old_value", ColumnType.INTEGER,
            "The molecule before the write, as the one number that holds its type and its value.")
        .column("new_value", ColumnType.INTEGER, "The molecule after the write, in the same form.")
        .kind(TableKind.EVENTS)
        .build();

    /**
     * Turns the flat index of a written cell into an offset from the newborn's origin. Derived once
     * from the run metadata; {@code null} until a context carrying metadata has been supplied.
     */
    private RelativeCellPositions positions;

    /**
     * Creates the plugin.
     *
     * @param metricId the metric id of the plugin
     * @param settings the settings of the plugin, as {@link Settings} reads them
     * @throws org.evochora.util.InvalidConfigurationException if a setting is unknown or of the wrong type
     */
    public MutationEventsPlugin(String metricId, Config settings) {
        this(metricId, new Settings(ConfigReader.ofEntry(settings, Settings.KEYS)));
    }

    private MutationEventsPlugin(String metricId, Settings settings) {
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
        }
    }

    @Override
    public TableSchema getSchema() {
        return SCHEMA;
    }

    /**
     * {@inheritDoc}
     * <p>
     * Writes one row per molecule the mutation plugins changed at a birth reported in this
     * recording. Returns no row when the recording carries no event with cells, which for a run
     * past its early growth is the common case.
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
                for (int i = 0; i < event.getCellsCount(); i++) {
                    if (rows == null) {
                        rows = new ArrayList<>();
                    }
                    rows.add(new Object[] {
                        tick.getTickNumber(),
                        org.getBirthTick(),
                        org.getOrganismId(),
                        org.hasParentId() ? org.getParentId() : null,
                        org.getGenomeHash(),
                        org.hasParentGenomeHash() ? org.getParentGenomeHash() : null,
                        eventIndex,
                        event.getPluginClass(),
                        event.getKind(),
                        relativePosition(event.getCells(i), org),
                        event.getOldValues(i),
                        event.getNewValues(i)
                    });
                }
                eventIndex++;
            }
        }
        return rows == null ? Collections.emptyList() : rows;
    }

    /**
     * Renders a cell's position relative to the organism's own origin as a JSON list.
     *
     * @param flatIndex the cell's absolute flat index, as the reporting plugin held it
     * @param org the organism the event belongs to, for its initial position
     * @return the offset per dimension, for example {@code [13,4]}
     * @throws IllegalStateException if the plugin has no world to convert the index in, or the
     *         organism states an origin that does not fit that world
     */
    private String relativePosition(int flatIndex, OrganismState org) {
        if (positions == null) {
            throw new IllegalStateException("Metric '" + metricId + "': the world shape is "
                + "unavailable because the plugin was initialized without an analytics context.");
        }
        return positions.jsonOffsetOf(flatIndex, org);
    }

    /**
     * {@inheritDoc}
     * <p>
     * The table has no chart of its own. What it holds are individual writes, and a curve over
     * them would be a count of mutations, which the birth and genome metrics already carry. What
     * the table is for is being read as a whole, joined against the lineage by genome hash.
     */
    @Override
    public ManifestEntry getManifestEntry() {
        return null;
    }

    /**
     * {@inheritDoc}
     * <p>
     * Bounded by the organisms that come into being in the span, each counted as a newborn whose mutations
     * changed the molecules of a median duplication.
     */
    @Override
    public long maxRowsIn(SimulationParameters params, long ticks) {
        return Math.multiplyExact(params.maxOrganismsBornIn(ticks), (long) MOLECULES_PER_NEWBORN);
    }
}
