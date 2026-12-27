package org.evochora.datapipeline.services.analytics.plugins;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.evochora.datapipeline.api.analytics.AbstractAnalyticsPlugin;
import org.evochora.datapipeline.api.analytics.ColumnType;
import org.evochora.datapipeline.api.analytics.ManifestEntry;
import org.evochora.datapipeline.api.analytics.TableKind;
import org.evochora.datapipeline.api.analytics.TableSchema;
import org.evochora.datapipeline.api.contracts.OrganismState;
import org.evochora.datapipeline.api.contracts.TickData;
import org.evochora.datapipeline.api.memory.SimulationParameters;
import org.evochora.util.ConfigReader;

import com.typesafe.config.Config;

/**
 * Records which genome descends from which, so that the lineage of a run can be reconstructed
 * without asking a running node about individual organisms.
 * <p>
 * <strong>What it is for.</strong> A selective sweep is one genome's descendants displacing
 * everything else. Seeing it requires knowing who descends from whom - which no aggregate curve
 * shows, and which no population count carries: with no edge written down, the only way back to
 * it is following organisms one at a time.
 * <p>
 * <strong>Why a row per birth window rather than per living organism.</strong> Writing every
 * living genome at every recording would repeat the same edge thousands of times. Instead only
 * organisms born since the previous recording are considered: every organism falls into exactly
 * one such window, so every genome is written when it first appears, and the table stays roughly
 * as large as the number of genomes the run produced.
 * <p>
 * That reasoning is why this plugin reads every recorded tick rather than following the analysis
 * interval of the recording profile - a skipped recording would drop a whole birth window, and the
 * genomes born in it would be missing from the tree, not merely late. Dead organisms are read as
 * well: a genome whose carriers all died within one window would otherwise never be recorded.
 * <p>
 * A child carrying its parent's genome unchanged produces no row: that is one genome appearing
 * again, not a descent between two, and an edge from a genome to itself would make it its own
 * ancestor. Rows therefore appear where a genome is new, which is what a tree of descent is made
 * of.
 * <p>
 * <strong>A list of events, every recorded tick.</strong> Both follow from the same thing: a
 * lineage is a structure, not a quantity. Leaving rows out does not coarsen it, it removes edges
 * and turns descendants into roots. The table is therefore read with all its rows, and the plugin
 * reads every recorded tick and has no setting {@code analysis-interval}.
 * <p>
 * Organisms without genome molecules are not genomes and get no row. They can still be a parent:
 * their children are written with a parent genome of 0, which the reconstruction has to treat as a
 * root rather than as a founder.
 */
public class GenomeLineagePlugin extends AbstractAnalyticsPlugin {

    /**
     * The settings of a {@link GenomeLineagePlugin}, read from its {@code settings} block.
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

    private static final TableSchema SCHEMA = TableSchema.builder(
            "Which genome arose from which. One row per recorded tick, genome and parent genome, "
            + "wherever organisms born since the previous recorded tick carry a genome their parent "
            + "did not. A genome that arises again later has a row each time, so it can have more "
            + "than one.")
        .column("tick", ColumnType.BIGINT, "The recorded tick that reported the newborns.")
        .column("genome_hash", ColumnType.BIGINT,
            "Hash of the genome that arose, a signed 64-bit number. Equal hashes are equal genomes.")
        .column("parent_genome_hash", ColumnType.BIGINT,
            "Hash of the genome it arose from. Empty for the genome of an ancestor, an organism the "
            + "run started with, and 0 when the parent had no genome.")
        .column("first_birth_tick", ColumnType.BIGINT,
            "The earliest birth among the newborns of this row, as a tick.")
        .kind(TableKind.EVENTS)
        .build();

    /** One genome and the genome it arose from; {@code parentGenome} is null for a founder. */
    private record Edge(long genome, Long parentGenome) { }

    /** Reused across ticks; holds the earliest birth per edge seen in the current recording. */
    private final Map<Edge, Long> edgesInTick = new LinkedHashMap<>();

    /**
     * Creates the plugin.
     *
     * @param metricId the metric id of the plugin
     * @param settings the settings of the plugin, as {@link Settings} reads them
     * @throws org.evochora.util.InvalidConfigurationException if a setting is unknown or of the wrong type
     */
    public GenomeLineagePlugin(String metricId, Config settings) {
        this(metricId, new Settings(ConfigReader.ofEntry(settings, Settings.KEYS)));
    }

    private GenomeLineagePlugin(String metricId, Settings settings) {
        super(metricId, EVERY_RECORDED_TICK, settings.base);
    }

    @Override
    public TableSchema getSchema() {
        return SCHEMA;
    }

    /**
     * {@inheritDoc}
     * <p>
     * Reports the genomes of the organisms born since the previous recording. Returns no row when
     * none were born, which for a run past its early growth is the common case.
     */
    @Override
    public List<Object[]> extractRows(TickData tick) {
        long bornAfter = tick.getTickNumber() - getTickInterval();
        edgesInTick.clear();

        for (OrganismState org : tick.getOrganismsList()) {
            if (org.getGenomeHash() == 0L || org.getBirthTick() <= bornAfter) {
                continue;
            }
            // A child that carries its parent's genome unchanged - the common case - is the same
            // genome, not a descent between two. Written as an edge it would make the genome its
            // own ancestor and it could never be a root of the tree.
            if (org.hasParentGenomeHash() && org.getParentGenomeHash() == org.getGenomeHash()) {
                continue;
            }
            Edge edge = new Edge(org.getGenomeHash(),
                org.hasParentGenomeHash() ? org.getParentGenomeHash() : null);
            edgesInTick.merge(edge, org.getBirthTick(), Math::min);
        }

        if (edgesInTick.isEmpty()) {
            return Collections.emptyList();
        }

        List<Object[]> rows = new ArrayList<>(edgesInTick.size());
        for (Map.Entry<Edge, Long> entry : edgesInTick.entrySet()) {
            rows.add(new Object[] {
                tick.getTickNumber(),
                entry.getKey().genome(),
                entry.getKey().parentGenome(),
                entry.getValue()
            });
        }
        return rows;
    }

    /**
     * {@inheritDoc}
     * <p>
     * The table has no chart of its own. Counting its rows per recording would show how many
     * genomes appeared for the first time, which the genome diversity chart already carries as the
     * running total of genomes ever seen. What the table is for is being read as a whole: it is
     * the tree the clade view groups the population by.
     */
    @Override
    public ManifestEntry getManifestEntry() {
        return null;
    }

    /**
     * {@inheritDoc}
     * <p>
     * Bounded by the organisms that come into being in the span, since a row stands for a new genome of at least one newborn.
     */
    @Override
    public long maxRowsIn(SimulationParameters params, long ticks) {
        return params.maxOrganismsBornIn(ticks);
    }
}
