package org.evochora.datapipeline.api.analytics;

import org.evochora.datapipeline.api.contracts.SimulationMetadata;

/**
 * What a plugin learns about the run it is given rows of.
 */
public interface IAnalyticsContext {
    /**
     * Returns the metadata of the run being processed. It is loaded once before plugins run and
     * does not change over the lifetime of this context, so plugins may cache anything derived
     * from it.
     *
     * @return The simulation metadata for the current run
     */
    SimulationMetadata getMetadata();

    /**
     * Returns the run this context was created for. It is fixed for the lifetime of the context.
     *
     * @return The run ID of the current simulation
     */
    String getRunId();
}
