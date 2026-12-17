package org.evochora.datapipeline.services;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.List;

import org.evochora.datapipeline.api.contracts.OrganismState;
import org.evochora.datapipeline.api.memory.EstimateAssumptions;
import org.evochora.datapipeline.api.memory.SimulationParameters;
import org.evochora.datapipeline.utils.delta.DeltaCodec;
import org.slf4j.Logger;

/**
 * Tells the person who started a run when the run exceeds an assumption the memory estimate was
 * built on, once per assumption, at the first recorded tick where it does.
 * <p>
 * It reads only what the recording of a tick holds anyway: the organism states handed to the
 * encoder and the cells the encoder wrote. The organism density and the averages of the stacks are
 * checked at every recorded tick, the share of occupied cells at every snapshot, which holds every
 * occupied cell. The changed cells are checked over a chunk, as the estimate plans them: the cells
 * of the deltas since the last snapshot are summed and compared with the cells the estimate plans
 * for the deltas of one chunk, so that a single recorded tick with many changes reports nothing
 * while the chunk stays within the plan. The entries of the stacks and the procedures with
 * persistent state are counted over all organisms of the recorded tick and compared with what the
 * estimate plans for the largest number of organisms, so that few organisms with deep stacks
 * report nothing while they hold less than planned for all. Once every assumption has been
 * reported, a check costs one comparison.
 * <p>
 * <strong>Thread Safety:</strong> not thread-safe; used by the engine's simulation thread only.
 */
final class EstimateAssumptionCheck {

    private final Logger log;
    private final EstimateAssumptions assumptions;
    private final long totalCells;
    private final int maxOrganisms;
    private final long occupiedCells;
    private final int samplingInterval;
    private final long changedCellsPerChunk;

    /** The cells of the deltas recorded since the last snapshot. */
    private long deltaCellsSinceSnapshot;
    /** The ticks the deltas recorded since the last snapshot cover, added up delta by delta. */
    private long deltaTicksSinceSnapshot;

    private boolean densityReported;
    private boolean occupancyReported;
    private boolean changesReported;
    private boolean callStackReported;
    private boolean persistentStateReported;
    private boolean dataStackReported;
    private boolean locationStackReported;
    private boolean allReported;

    /**
     * Creates the check for the assumptions of a run.
     *
     * @param params The parameters the run's memory estimate was built on
     * @param log The logger the reports go to
     */
    EstimateAssumptionCheck(SimulationParameters params, Logger log) {
        this.log = log;
        this.assumptions = params.assumptions();
        this.totalCells = params.totalCells();
        this.maxOrganisms = params.maxOrganisms();
        this.occupiedCells = params.occupiedCells();
        this.samplingInterval = params.samplingInterval();
        this.changedCellsPerChunk = params.changedCellsPerChunk();
    }

    /**
     * Compares the tick the encoder has just captured with the assumptions not yet reported.
     *
     * @param tick The recorded tick
     * @param organisms The organism states the encoder captured for the tick
     * @param encoder The encoder, which has just captured the tick
     */
    void check(long tick, List<OrganismState> organisms, DeltaCodec.Encoder encoder) {
        if (allReported) {
            return;
        }
        int count = organisms.size();
        if (!densityReported && count > maxOrganisms) {
            densityReported = report(EstimateAssumptions.ORGANISM_DENSITY_FACTOR, assumptions.organismDensityFactor(),
                    (double) count / totalCells, tick);
        }
        int samplesCovered = encoder.lastSamplesCovered();
        int cells = encoder.lastCellCount();
        if (samplesCovered == 0) {
            deltaCellsSinceSnapshot = 0;
            deltaTicksSinceSnapshot = 0;
            if (!occupancyReported && cells > occupiedCells) {
                occupancyReported = report(EstimateAssumptions.CELL_OCCUPANCY, assumptions.cellOccupancy(),
                        (double) cells / totalCells, tick);
            }
        } else if (!changesReported) {
            deltaCellsSinceSnapshot += cells;
            deltaTicksSinceSnapshot += (long) samplesCovered * samplingInterval;
            if (deltaCellsSinceSnapshot > changedCellsPerChunk) {
                // The rate at which the assumed organisms would have changed these cells in these ticks
                changesReported = report(EstimateAssumptions.CELL_CHANGES_PER_ORGANISM_TICK,
                        assumptions.cellChangesPerOrganismTick(),
                        deltaCellsSinceSnapshot / ((double) maxOrganisms * deltaTicksSinceSnapshot), tick);
            }
        }
        if (count > 0 && !(callStackReported && persistentStateReported && dataStackReported && locationStackReported)) {
            checkAverages(tick, organisms);
        }
        allReported = densityReported && occupancyReported && changesReported
                && callStackReported && persistentStateReported && dataStackReported && locationStackReported;
    }

    private void checkAverages(long tick, List<OrganismState> organisms) {
        long callFrames = 0;
        long persistentProcedures = 0;
        long dataEntries = 0;
        long locationEntries = 0;
        for (OrganismState organism : organisms) {
            callFrames += organism.getCallStackCount();
            persistentProcedures += organism.getPersistentRegisterStore().getProcedureSnapshotsCount();
            dataEntries += organism.getDataStackCount();
            locationEntries += organism.getLocationStackCount();
        }
        // What all organisms of the tick hold together, per organism the estimate plans for
        double planned = maxOrganisms;
        if (!callStackReported) {
            callStackReported = reportIfAbove(EstimateAssumptions.AVG_CALL_STACK_DEPTH,
                    assumptions.avgCallStackDepth(), callFrames / planned, tick);
        }
        if (!persistentStateReported) {
            persistentStateReported = reportIfAbove(EstimateAssumptions.AVG_PERSISTENT_STATE_PROCEDURES,
                    assumptions.avgPersistentStateProcedures(), persistentProcedures / planned, tick);
        }
        if (!dataStackReported) {
            dataStackReported = reportIfAbove(EstimateAssumptions.AVG_DATA_STACK_DEPTH,
                    assumptions.avgDataStackDepth(), dataEntries / planned, tick);
        }
        if (!locationStackReported) {
            locationStackReported = reportIfAbove(EstimateAssumptions.AVG_LOCATION_STACK_DEPTH,
                    assumptions.avgLocationStackDepth(), locationEntries / planned, tick);
        }
    }

    private boolean reportIfAbove(String key, double assumed, double reached, long tick) {
        return reached > assumed && report(key, assumed, reached, tick);
    }

    /** Logs that the run exceeded an assumption, and returns {@code true}. */
    private boolean report(String key, double assumed, double reached, long tick) {
        log.info("Memory estimate too low: {} is {}, the run reached {} at tick {}",
                key, plain(assumed), plainAbove(reached, assumed), tick);
        return true;
    }

    private static String plain(double value) {
        return BigDecimal.valueOf(value).stripTrailingZeros().toPlainString();
    }

    /**
     * Writes the reached value with two significant digits, or with as many more as it takes
     * to tell it from the assumed value it exceeds.
     */
    private static String plainAbove(double reached, double assumed) {
        BigDecimal exact = new BigDecimal(reached);
        BigDecimal limit = BigDecimal.valueOf(assumed);
        BigDecimal rounded = exact.round(new MathContext(2));
        for (int digits = 3; rounded.compareTo(limit) <= 0 && digits <= 17; digits++) {
            rounded = exact.round(new MathContext(digits));
        }
        return rounded.stripTrailingZeros().toPlainString();
    }
}
