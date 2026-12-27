package org.evochora.datapipeline.services.analytics.plugins;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.evochora.datapipeline.api.analytics.AbstractAnalyticsPlugin;
import org.evochora.datapipeline.api.analytics.ColumnType;
import org.evochora.datapipeline.api.analytics.ManifestEntry;
import org.evochora.datapipeline.api.analytics.TableSchema;
import org.evochora.datapipeline.api.contracts.OrganismState;
import org.evochora.datapipeline.api.contracts.TickData;
import org.evochora.datapipeline.api.memory.SimulationParameters;
import org.evochora.runtime.isa.Instruction;
import org.evochora.runtime.isa.Instruction.InstructionInfo;
import org.evochora.util.ConfigReader;

import com.typesafe.config.Config;

/**
 * Counts failed instructions by instruction and by the reason the runtime gave.
 * <p>
 * A recording holds the last instruction of each organism, so the counts are a sample of what
 * fails, in the same way the instruction usage chart samples what runs. An organism reports the
 * first failure of its tick.
 * <p>
 * The failure text carries values - a register id, a vector's dimensions - so one instruction can
 * fail with many different texts. The table keeps them as they are; condensing them is left to
 * whoever reads it.
 * <p>
 * The plugin is stateless: each row depends on its recording alone. It has no chart of its own;
 * the instruction usage chart reads it as a companion.
 */
public class InstructionFailuresPlugin extends AbstractAnalyticsPlugin {

    /**
     * The settings of an {@link InstructionFailuresPlugin}, read from its {@code settings} block.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    private static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys(AbstractAnalyticsPlugin.Settings.KEYS);
        private static final String ANALYSIS_INTERVAL = KEYS.add("analysis-interval");

        /** The plugin analyzes one recorded tick in this many; at least 1. */
        private final int analysisInterval;

        /** The settings every analytics plugin has. */
        private final AbstractAnalyticsPlugin.Settings base;

        /**
         * Reads the settings from the block of the plugin.
         *
         * @param reader the reader of the block
         * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, of the wrong type or out of
         *                                       its range; the message names the setting
         */
        private Settings(ConfigReader reader) {
            analysisInterval = reader.requiredInt(ANALYSIS_INTERVAL, 1);
            base = new AbstractAnalyticsPlugin.Settings(reader);
        }
    }

    private static final TableSchema SCHEMA = TableSchema.builder(
            "Failed instructions by instruction and reason. One row per recorded tick, instruction "
            + "and failure text. A recorded tick holds the one instruction each living organism "
            + "executed at it, so the rows are a sample of what fails.")
        .column("tick", ColumnType.BIGINT, "The recorded tick the row describes.")
        .column("instruction", ColumnType.VARCHAR, "Name of the instruction that failed.")
        .column("reason", ColumnType.VARCHAR,
            "The failure text as the simulation wrote it. It can contain values, such as a register, "
            + "so one instruction can fail with many texts.")
        .column("count", ColumnType.INTEGER,
            "Living organisms whose instruction failed this way at the tick.")
        .build();

    /** Instruction name per opcode. */
    private static final Map<Integer, String> OPCODE_TO_NAME = new HashMap<>();

    static {
        for (InstructionInfo info : Instruction.getInstructionSetInfo()) {
            OPCODE_TO_NAME.put(info.opcodeId(), info.name());
        }
    }

    /** One way an instruction failed. */
    private record Failure(String instruction, String reason) { }

    /** Reused across ticks; holds the failures of the current recording in first-seen order. */
    private final Map<Failure, Integer> failuresInTick = new LinkedHashMap<>();

    /**
     * Creates the plugin.
     *
     * @param metricId the metric id of the plugin
     * @param settings the settings of the plugin, as {@link Settings} reads them
     * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, unknown or out of its range
     */
    public InstructionFailuresPlugin(String metricId, Config settings) {
        this(metricId, new Settings(ConfigReader.ofEntry(settings, Settings.KEYS)));
    }

    private InstructionFailuresPlugin(String metricId, Settings settings) {
        super(metricId, settings.analysisInterval, settings.base);
    }

    @Override
    public TableSchema getSchema() {
        return SCHEMA;
    }

    /**
     * {@inheritDoc}
     * <p>
     * Returns one row per instruction and failure text seen in the recording, and no row when
     * nothing failed.
     */
    @Override
    public List<Object[]> extractRows(TickData tick) {
        failuresInTick.clear();
        for (OrganismState org : tick.getOrganismsList()) {
            if (org.getIsDead() || !org.getInstructionFailed() || !org.hasInstructionOpcodeId()) {
                continue;
            }
            int opcode = org.getInstructionOpcodeId();
            String name = OPCODE_TO_NAME.getOrDefault(opcode, "opcode " + opcode);
            failuresInTick.merge(new Failure(name, org.getFailureReason()), 1, Integer::sum);
        }

        List<Object[]> rows = new ArrayList<>(failuresInTick.size());
        for (Map.Entry<Failure, Integer> entry : failuresInTick.entrySet()) {
            rows.add(new Object[] {
                tick.getTickNumber(),
                entry.getKey().instruction(),
                entry.getKey().reason(),
                entry.getValue()
            });
        }
        return rows;
    }

    /**
     * {@inheritDoc}
     * <p>
     * The table has no chart of its own: the instruction usage chart shows it below its shares.
     */
    @Override
    public ManifestEntry getManifestEntry() {
        return null;
    }

    /**
     * {@inheritDoc}
     * <p>
     * One row per instruction and failure of at least one living organism, for every recorded tick of the span the plugin reads, bounded by the organisms one
     * recording reports.
     */
    @Override
    public long maxRowsIn(SimulationParameters params, long ticks) {
        return Math.multiplyExact(
            Math.ceilDiv(ticks, (long) params.samplingInterval() * getAnalysisInterval()),
            (long) params.worstCaseOrganismsPerTick());
    }
}
