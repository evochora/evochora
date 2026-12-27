package org.evochora.datapipeline.api.memory;

import java.util.Optional;

import org.evochora.util.ConfigReader;

/**
 * What the memory estimate assumes about a run: the settings in the {@value #BLOCK} block of the
 * simulation engine, which size the estimate without limiting the simulation.
 * <p>
 * Each value is an assumption a run can exceed; the engine reports the first recorded tick at
 * which a run exceeds one of those it can observe. The averages are taken over all organisms of a
 * recorded tick.
 * <p>
 * <strong>Thread Safety:</strong> immutable.
 *
 * @param organismDensityFactor Organisms per cell of the environment.
 * @param cellOccupancy Share of the environment's cells that hold a molecule or an owner.
 * @param cellChangesPerOrganismTick Cells one organism changes per tick.
 * @param avgCallStackDepth Average call frames of an organism.
 * @param avgPersistentStateProcedures Average procedures whose static registers an organism keeps.
 * @param avgDataStackDepth Average entries on an organism's data stack.
 * @param avgLocationStackDepth Average entries on an organism's location stack.
 * @param generationTicks The fewest ticks in which a population replaces itself.
 * @param maxCellsPerOrganism The most cells one organism owns.
 */
public record EstimateAssumptions(
    double organismDensityFactor,
    double cellOccupancy,
    double cellChangesPerOrganismTick,
    double avgCallStackDepth,
    double avgPersistentStateProcedures,
    double avgDataStackDepth,
    double avgLocationStackDepth,
    long generationTicks,
    int maxCellsPerOrganism
) {

    /** The key of the block in the settings of the simulation engine that holds the assumptions. */
    public static final String BLOCK = "memory-estimate";
    /** The path of {@link #organismDensityFactor()} in the settings of the simulation engine. */
    public static final String ORGANISM_DENSITY_FACTOR = BLOCK + "." + Settings.ORGANISM_DENSITY_FACTOR;
    /** The path of {@link #cellOccupancy()} in the settings of the simulation engine. */
    public static final String CELL_OCCUPANCY = BLOCK + "." + Settings.CELL_OCCUPANCY;
    /** The path of {@link #cellChangesPerOrganismTick()} in the settings of the simulation engine. */
    public static final String CELL_CHANGES_PER_ORGANISM_TICK = BLOCK + "." + Settings.CELL_CHANGES_PER_ORGANISM_TICK;
    /** The path of {@link #avgCallStackDepth()} in the settings of the simulation engine. */
    public static final String AVG_CALL_STACK_DEPTH = BLOCK + "." + Settings.AVG_CALL_STACK_DEPTH;
    /** The path of {@link #avgPersistentStateProcedures()} in the settings of the simulation engine. */
    public static final String AVG_PERSISTENT_STATE_PROCEDURES = BLOCK + "." + Settings.AVG_PERSISTENT_STATE_PROCEDURES;
    /** The path of {@link #avgDataStackDepth()} in the settings of the simulation engine. */
    public static final String AVG_DATA_STACK_DEPTH = BLOCK + "." + Settings.AVG_DATA_STACK_DEPTH;
    /** The path of {@link #avgLocationStackDepth()} in the settings of the simulation engine. */
    public static final String AVG_LOCATION_STACK_DEPTH = BLOCK + "." + Settings.AVG_LOCATION_STACK_DEPTH;
    /** The path of {@link #generationTicks()} in the settings of the simulation engine. */
    public static final String GENERATION_TICKS = BLOCK + "." + Settings.GENERATION_TICKS;
    /** The path of {@link #maxCellsPerOrganism()} in the settings of the simulation engine. */
    public static final String MAX_CELLS_PER_ORGANISM = BLOCK + "." + Settings.MAX_CELLS_PER_ORGANISM;

    /**
     * The settings that state the assumptions, read from the block that holds them. Every one of them
     * is required; the shipped values stand in {@code reference.conf}.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    private static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
        private static final String ORGANISM_DENSITY_FACTOR = KEYS.add("organism-density-factor");
        private static final String CELL_OCCUPANCY = KEYS.add("cell-occupancy");
        private static final String CELL_CHANGES_PER_ORGANISM_TICK = KEYS.add("cell-changes-per-organism-tick");
        private static final String AVG_CALL_STACK_DEPTH = KEYS.add("avg-call-stack-depth");
        private static final String AVG_PERSISTENT_STATE_PROCEDURES = KEYS.add("avg-persistent-state-procedures");
        private static final String AVG_DATA_STACK_DEPTH = KEYS.add("avg-data-stack-depth");
        private static final String AVG_LOCATION_STACK_DEPTH = KEYS.add("avg-location-stack-depth");
        private static final String GENERATION_TICKS = KEYS.add("generation-ticks");
        private static final String MAX_CELLS_PER_ORGANISM = KEYS.add("max-cells-per-organism");

        /** The assumptions the settings state. */
        private final EstimateAssumptions assumptions;

        /**
         * Reads the settings.
         *
         * @param reader the reader of the block
         * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, of the wrong type or outside the
         *                                       range {@link EstimateAssumptions} describes; the message
         *                                       names the setting
         */
        private Settings(ConfigReader reader) {
            assumptions = new EstimateAssumptions(
                requiredAmount(reader, ORGANISM_DENSITY_FACTOR),
                requiredShare(reader, CELL_OCCUPANCY),
                requiredAmount(reader, CELL_CHANGES_PER_ORGANISM_TICK),
                requiredAmount(reader, AVG_CALL_STACK_DEPTH),
                requiredAmount(reader, AVG_PERSISTENT_STATE_PROCEDURES),
                requiredAmount(reader, AVG_DATA_STACK_DEPTH),
                requiredAmount(reader, AVG_LOCATION_STACK_DEPTH),
                reader.requiredLong(GENERATION_TICKS, 1),
                reader.requiredInt(MAX_CELLS_PER_ORGANISM, 1));
        }

        private static double requiredAmount(ConfigReader reader, String key) {
            double value = reader.requiredDouble(key);
            faultOfAmount(value).ifPresent(fault -> {
                throw reader.invalid(key, fault);
            });
            return value;
        }

        private static double requiredShare(ConfigReader reader, String key) {
            double value = reader.requiredDouble(key);
            faultOfShare(value).ifPresent(fault -> {
                throw reader.invalid(key, fault);
            });
            return value;
        }
    }

    /**
     * Rejects a value no estimate can be built on: a negative or non-finite figure, an occupancy
     * outside the unit interval, a generation shorter than one tick, or an organism without a cell.
     *
     * @throws IllegalArgumentException if a value is out of its range; the message names the first one
     */
    public EstimateAssumptions {
        reject("organismDensityFactor", faultOfAmount(organismDensityFactor));
        reject("cellOccupancy", faultOfShare(cellOccupancy));
        reject("cellChangesPerOrganismTick", faultOfAmount(cellChangesPerOrganismTick));
        reject("avgCallStackDepth", faultOfAmount(avgCallStackDepth));
        reject("avgPersistentStateProcedures", faultOfAmount(avgPersistentStateProcedures));
        reject("avgDataStackDepth", faultOfAmount(avgDataStackDepth));
        reject("avgLocationStackDepth", faultOfAmount(avgLocationStackDepth));
        reject("generationTicks", faultOfCount(generationTicks));
        reject("maxCellsPerOrganism", faultOfCount(maxCellsPerOrganism));
    }

    private static void reject(String component, Optional<String> fault) {
        fault.ifPresent(text -> {
            throw new IllegalArgumentException(component + " " + text);
        });
    }

    /** The fault of a figure that has to be finite and not negative, as the end of a sentence. */
    private static Optional<String> faultOfAmount(double value) {
        return value >= 0.0 && value < Double.POSITIVE_INFINITY ? Optional.empty()
            : Optional.of("must be a finite number of at least 0, but was " + value);
    }

    /** The fault of a share, which lies between 0 and 1, as the end of a sentence. */
    private static Optional<String> faultOfShare(double value) {
        return value >= 0.0 && value <= 1.0 ? Optional.empty()
            : Optional.of("must lie between 0 and 1, but was " + value);
    }

    /** The fault of a count, which is at least one, as the end of a sentence. */
    private static Optional<String> faultOfCount(long value) {
        return value >= 1 ? Optional.empty() : Optional.of("must be at least 1, but was " + value);
    }

    /**
     * Reads the block that states the assumptions.
     *
     * @param reader the reader of the settings that hold the block
     * @param key the key of the block in those settings
     * @return the assumptions the block states
     * @throws org.evochora.util.InvalidConfigurationException if the block is missing, no block or holds a key it does not
     *                                       know, or if one of its settings is refused as {@link Settings}
     *                                       describes; the message names the setting
     */
    public static EstimateAssumptions read(ConfigReader reader, String key) {
        return new Settings(reader.block(key, Settings.KEYS)).assumptions;
    }
}
