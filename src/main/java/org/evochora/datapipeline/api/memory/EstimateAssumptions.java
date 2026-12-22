package org.evochora.datapipeline.api.memory;

import org.evochora.util.ConfigReader;

import com.typesafe.config.Config;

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

    /** Option block of the simulation engine that holds the assumptions. */
    public static final String BLOCK = "memory-estimate";
    /** Option path of {@link #organismDensityFactor()}. */
    public static final String ORGANISM_DENSITY_FACTOR = BLOCK + ".organism-density-factor";
    /** Option path of {@link #cellOccupancy()}. */
    public static final String CELL_OCCUPANCY = BLOCK + ".cell-occupancy";
    /** Option path of {@link #cellChangesPerOrganismTick()}. */
    public static final String CELL_CHANGES_PER_ORGANISM_TICK = BLOCK + ".cell-changes-per-organism-tick";
    /** Option path of {@link #avgCallStackDepth()}. */
    public static final String AVG_CALL_STACK_DEPTH = BLOCK + ".avg-call-stack-depth";
    /** Option path of {@link #avgPersistentStateProcedures()}. */
    public static final String AVG_PERSISTENT_STATE_PROCEDURES = BLOCK + ".avg-persistent-state-procedures";
    /** Option path of {@link #avgDataStackDepth()}. */
    public static final String AVG_DATA_STACK_DEPTH = BLOCK + ".avg-data-stack-depth";
    /** Option path of {@link #avgLocationStackDepth()}. */
    public static final String AVG_LOCATION_STACK_DEPTH = BLOCK + ".avg-location-stack-depth";
    /** Option path of {@link #generationTicks()}. */
    public static final String GENERATION_TICKS = BLOCK + ".generation-ticks";
    /** Option path of {@link #maxCellsPerOrganism()}. */
    public static final String MAX_CELLS_PER_ORGANISM = BLOCK + ".max-cells-per-organism";

    /**
     * Rejects a value no estimate can be built on: a negative or non-finite figure, an occupancy
     * outside the unit interval, a generation shorter than one tick, or an organism without a cell.
     *
     * @throws IllegalArgumentException naming the setting of the first value out of range
     */
    public EstimateAssumptions {
        requireNotNegative(ORGANISM_DENSITY_FACTOR, organismDensityFactor);
        if (!(cellOccupancy >= 0.0 && cellOccupancy <= 1.0)) {
            throw new IllegalArgumentException(CELL_OCCUPANCY + " must lie between 0 and 1, got " + cellOccupancy);
        }
        requireNotNegative(CELL_CHANGES_PER_ORGANISM_TICK, cellChangesPerOrganismTick);
        requireNotNegative(AVG_CALL_STACK_DEPTH, avgCallStackDepth);
        requireNotNegative(AVG_PERSISTENT_STATE_PROCEDURES, avgPersistentStateProcedures);
        requireNotNegative(AVG_DATA_STACK_DEPTH, avgDataStackDepth);
        requireNotNegative(AVG_LOCATION_STACK_DEPTH, avgLocationStackDepth);
        if (generationTicks < 1) {
            throw new IllegalArgumentException(GENERATION_TICKS + " must be >= 1, got " + generationTicks);
        }
        if (maxCellsPerOrganism < 1) {
            throw new IllegalArgumentException(MAX_CELLS_PER_ORGANISM + " must be >= 1, got " + maxCellsPerOrganism);
        }
    }

    private static void requireNotNegative(String key, double value) {
        if (!(value >= 0.0 && value < Double.POSITIVE_INFINITY)) {
            throw new IllegalArgumentException(key + " must be a number >= 0, got " + value);
        }
    }

    /**
     * Reads the assumptions from the {@value #BLOCK} block of a simulation engine's settings. Every
     * one of them is required; the shipped values stand in {@code reference.conf}.
     *
     * @param owner The simulation engine the settings belong to, as the messages name it
     * @param engineSettings The settings of the simulation engine
     * @return the assumptions the settings state
     * @throws IllegalArgumentException if a setting is missing or out of its range; the message
     *                                  names the setting
     * @throws com.typesafe.config.ConfigException.WrongType if a setting is not a number
     */
    public static EstimateAssumptions fromConfig(String owner, Config engineSettings) {
        ConfigReader reader = new ConfigReader(owner, engineSettings);
        return new EstimateAssumptions(
            reader.requiredDouble(ORGANISM_DENSITY_FACTOR),
            reader.requiredDouble(CELL_OCCUPANCY),
            reader.requiredDouble(CELL_CHANGES_PER_ORGANISM_TICK),
            reader.requiredDouble(AVG_CALL_STACK_DEPTH),
            reader.requiredDouble(AVG_PERSISTENT_STATE_PROCEDURES),
            reader.requiredDouble(AVG_DATA_STACK_DEPTH),
            reader.requiredDouble(AVG_LOCATION_STACK_DEPTH),
            reader.requiredLong(GENERATION_TICKS),
            reader.requiredInt(MAX_CELLS_PER_ORGANISM));
    }
}
