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
import org.evochora.datapipeline.api.analytics.VisualizationHint;
import org.evochora.datapipeline.api.contracts.OrganismState;
import org.evochora.datapipeline.api.contracts.TickData;
import org.evochora.datapipeline.api.memory.SimulationParameters;
import org.evochora.util.ConfigReader;

import com.typesafe.config.Config;

/**
 * The deaths of a run: who died when and of what, one row per death.
 * <p>
 * <strong>What it is for.</strong> Together with the births table it is the life table of the run.
 * A birth row says where an organism came from, a death row when and why it ended, and the two are
 * joined by the organism. An organism with a birth row and no death row was alive at the last
 * recording the tables hold. Everything an organism carries since its birth - its parent, its
 * genome, its generation - stands in its birth row and is not repeated here.
 * <p>
 * <strong>Which states are deaths.</strong> The simulation writes a dead organism into the first
 * recording after its death and removes it afterwards, so every death is reported exactly once and
 * the rule needs no memory of earlier ticks. The moment of death is the tick the simulation wrote
 * down when it happened, which lies before the recording that reports it.
 * <p>
 * <strong>Causes.</strong> {@link DeathCause} reads the cause from the dead organism's state.
 * <p>
 * <strong>Why it must see every recording.</strong> A plugin that skips the recording a death is
 * reported in does not see that death later - it never sees it. The plugin therefore reads every
 * recorded tick and has no setting {@code analysis-interval}.
 * <p>
 * <strong>Why it is a list of events.</strong> A selection from a table of individual deaths is
 * not a coarser picture of the run's deaths but a different set of them: the organisms it leaves
 * out would read as still alive. The table is therefore read with all its rows.
 */
public class DeathsPlugin extends AbstractAnalyticsPlugin {

    /**
     * The settings of a {@link DeathsPlugin}, read from its {@code settings} block.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    private static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys(AbstractAnalyticsPlugin.Settings.KEYS);
        private static final String BIRTHS_METRIC_ID = KEYS.add("births-metric-id");

        /** The metric holding the births the card reads every lifetime's beginning from. */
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
                "the births the card reads every lifetime's beginning from");
            base = new AbstractAnalyticsPlugin.Settings(reader);
        }
    }

    private static final TableSchema SCHEMA = TableSchema.builder(
            "Every death of the run. One row per organism that died. Joined with the births table "
            + "by organism_id it gives each organism's whole life; an organism without a row here "
            + "was alive at the last recorded tick.")
        .column("tick", ColumnType.BIGINT, "The recorded tick that reported the death.")
        .column("organism_id", ColumnType.INTEGER,
            "The organism that died, the organism_id of its row in the births table.")
        .column("death_tick", ColumnType.BIGINT,
            "The tick the organism died at, which lies before the recorded tick that reported it.")
        .column("cause", ColumnType.INTEGER,
            "What the organism died of, as a number. " + DeathCause.numberedCauses())
        .kind(TableKind.EVENTS)
        .build();

    /** Reads the cause of a death; {@code null} until a run has been supplied. */
    private DeathCause deathCause;

    /** Metric holding the births the card reads every lifetime's beginning from. */
    private final String birthsMetricId;

    /**
     * Creates the plugin.
     *
     * @param metricId the metric id of the plugin
     * @param settings the settings of the plugin, as {@link Settings} reads them
     * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, unknown or of the wrong type, or the
     *                                       name of another metric is empty
     */
    public DeathsPlugin(String metricId, Config settings) {
        this(metricId, new Settings(ConfigReader.ofEntry(settings, Settings.KEYS)));
    }

    private DeathsPlugin(String metricId, Settings settings) {
        super(metricId, EVERY_RECORDED_TICK, settings.base);
        this.birthsMetricId = settings.birthsMetricId;
    }

    /**
     * {@inheritDoc}
     * <p>
     * Reads the run's entropy limit, which a death by entropy is recognized by.
     */
    @Override
    public void initialize(IAnalyticsContext context) {
        super.initialize(context);
        if (context != null) {
            this.deathCause = DeathCause.forRun(metricId, context);
        }
    }

    @Override
    public TableSchema getSchema() {
        return SCHEMA;
    }

    /**
     * {@inheritDoc}
     * <p>
     * Writes one row per organism this recording reports as dead. Returns no row when nobody died.
     *
     * @throws IllegalStateException if the plugin was initialized without an analytics context,
     *         since the limit a death by entropy is recognized by would then be unknown, if an
     *         organism is reported dead without a time of death, since leaving it out would make
     *         it read as alive, or if its state fits no cause of death
     */
    @Override
    public List<Object[]> extractRows(TickData tick) {
        if (deathCause == null) {
            throw new IllegalStateException("Metric '" + metricId + "': the cause of a death cannot "
                + "be read because the plugin was initialized without an analytics context.");
        }
        List<Object[]> rows = null;
        for (OrganismState org : tick.getOrganismsList()) {
            if (!org.getIsDead()) {
                continue;
            }
            if (!org.hasDeathTick()) {
                throw new IllegalStateException("Metric '" + metricId + "': organism "
                    + org.getOrganismId() + " is reported dead at tick " + tick.getTickNumber()
                    + " without a time of death");
            }
            if (rows == null) {
                rows = new ArrayList<>();
            }
            rows.add(new Object[] {
                tick.getTickNumber(),
                org.getOrganismId(),
                org.getDeathTick(),
                deathCause.of(org)
            });
        }
        return rows == null ? Collections.emptyList() : rows;
    }

    /**
     * {@inheritDoc}
     * <p>
     * The card draws no series this table holds. A lifetime is the distance from a birth to a
     * death, which stand in two tables, and its percentiles belong to all the deaths of a window
     * and not to those of one recording - percentiles cannot be added up over a tick range the
     * way counts can. So the browser derives the bands from the two tables themselves, read column
     * by column and over all their ticks, and the entry names no query.
     * <p>
     * The rows arrive in no particular order, since the derivation reads them as a set. The columns
     * named under {@code y} and {@code y2} are the ones the derivation produces, not columns of
     * this table.
     */
    @Override
    public ManifestEntry getManifestEntry() {
        ManifestEntry entry = new ManifestEntry();
        entry.id = metricId;
        entry.name = "Death Lifetimes";
        entry.description = "Lifetimes of the organisms that died, as percentiles, with the number "
            + "of deaths behind them. Percentiles collapsing onto one value mean many organisms "
            + "dying at exactly the same age.";

        entry.companions = List.of(
            new ManifestEntry.Companion(metricId,
                "SELECT organism_id, death_tick FROM {table}", false, true),
            new ManifestEntry.Companion(birthsMetricId,
                "SELECT organism_id, birth_tick FROM {table}", false, true));

        entry.visualization = VisualizationHint.chart("band-chart", "tick")
            .with("derived", "death-lifetimes")
            .with("deathsMetric", metricId)
            .with("birthsMetric", birthsMetricId)
            .with("y", List.of(
                "death_lifetime_p10", "death_lifetime_p25", "death_lifetime_p50",
                "death_lifetime_p75", "death_lifetime_p90"))
            .with("yLabel", "Lifetime at death")
            .with("yFormat", "integer")
            .with("y2", List.of("deaths"))
            .with("y2Label", "Deaths")
            .with("y2Format", "integer");

        return entry;
    }

    /**
     * {@inheritDoc}
     * <p>
     * Bounded by the organisms that come into being in the span, since no more organisms can die than came into being.
     */
    @Override
    public long maxRowsIn(SimulationParameters params, long ticks) {
        return params.maxOrganismsBornIn(ticks);
    }
}
