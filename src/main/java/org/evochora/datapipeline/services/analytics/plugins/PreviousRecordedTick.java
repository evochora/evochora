package org.evochora.datapipeline.services.analytics.plugins;

import org.evochora.datapipeline.api.contracts.SimulationMetadata;
import org.evochora.datapipeline.utils.MetadataConfigHelper;

/**
 * Tells the recorded tick before a given one, for a plugin that has to know what happened since.
 * <p>
 * A plugin sees one recorded tick at a time and keeps nothing of the one before. An organism that
 * was born after the previous recorded tick is a newborn of this one, so a plugin that reports
 * births has to know where the previous recorded tick lies. It lies one {@code sampling-interval}
 * of the simulation before: the simulation records a tick exactly when it is a multiple of that
 * interval, and a pause or a resume does not shift this. The first recorded tick of a run has no
 * predecessor; the answer for it lies before the run begins, so the organisms the run starts with,
 * born at its first tick, count as born since.
 * <p>
 * The interval is the simulation's and is read from the metadata of the run. It is not the
 * {@code analysis-interval} a plugin is configured with, which counts recorded ticks between two
 * of its rows.
 * <p>
 * The rule holds while all recorded ticks of a run lie one interval apart.
 * <p>
 * <strong>Thread Safety:</strong> Immutable.
 */
public final class PreviousRecordedTick {

    private final int samplingInterval;

    /**
     * Reads the simulation's sampling interval of a run.
     *
     * @param metadata The metadata of the run the plugin works on
     * @throws IllegalStateException if the metadata does not state a valid sampling interval
     */
    public PreviousRecordedTick(SimulationMetadata metadata) {
        this.samplingInterval = MetadataConfigHelper.requireSamplingInterval(metadata);
    }

    /**
     * Returns the recorded tick before the given one.
     *
     * @param tick The number of a recorded tick
     * @return The number of the recorded tick before it; for the first recorded tick of a run, a
     *         number before the run begins
     */
    public long of(long tick) {
        return tick - samplingInterval;
    }
}
