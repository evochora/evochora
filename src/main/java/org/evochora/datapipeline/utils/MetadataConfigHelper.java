package org.evochora.datapipeline.utils;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

import org.evochora.datapipeline.api.contracts.SimulationMetadata;
import org.evochora.datapipeline.api.memory.SimulationParameters;
import org.evochora.runtime.model.EnvironmentProperties;
import org.evochora.runtime.model.Topology;

/**
 * Helper class to extract configuration values from SimulationMetadata.
 * <p>
 * Since SimulationMetadata stores most configuration in resolvedConfigJson,
 * this helper provides convenient access to commonly needed values without
 * requiring each caller to parse the JSON themselves.
 */
public final class MetadataConfigHelper {

    private MetadataConfigHelper() {
        // Utility class
    }

    /**
     * Parses the resolved config from metadata.
     *
     * @param metadata The simulation metadata
     * @return The parsed Config object
     */
    public static Config getResolvedConfig(SimulationMetadata metadata) {
        return ConfigFactory.parseString(metadata.getResolvedConfigJson());
    }

    /**
     * Gets the environment shape from metadata.
     *
     * @param metadata The simulation metadata
     * @return Array of dimension sizes
     */
    public static int[] getEnvironmentShape(SimulationMetadata metadata) {
        Config config = getResolvedConfig(metadata);
        return config.getIntList("environment.shape").stream().mapToInt(i -> i).toArray();
    }

    /**
     * Gets whether the environment is toroidal from metadata.
     *
     * @param metadata The simulation metadata
     * @return true if toroidal, false otherwise
     */
    public static boolean isEnvironmentToroidal(SimulationMetadata metadata) {
        Config config = getResolvedConfig(metadata);
        return Topology.parse(config.getString("environment.topology")).isToroidal();
    }

    /**
     * Builds the environment properties of a run from its metadata.
     * <p>
     * Shape and topology are all a consumer needs to turn a persisted flat index back into a
     * coordinate and to measure a distance the way the run measured it. The two values are read
     * here together so that every consumer describes the same world; deriving them separately
     * invites one place to read the topology and another to assume it.
     *
     * @param metadata The simulation metadata
     * @return The world the run took place in
     */
    public static EnvironmentProperties environmentProperties(SimulationMetadata metadata) {
        return new EnvironmentProperties(
            getEnvironmentShape(metadata),
            isEnvironmentToroidal(metadata)
        );
    }

    /**
     * Gets the sampling interval from metadata.
     *
     * @param metadata The simulation metadata
     * @return The sampling interval (default: 1)
     */
    public static int getSamplingInterval(SimulationMetadata metadata) {
        Config config = getResolvedConfig(metadata);
        return config.hasPath("sampling-interval") ? config.getInt("sampling-interval") : 1;
    }

    /**
     * Reads the simulation's sampling interval - the number of ticks between two recorded ticks -
     * of a run that must state it.
     * <p>
     * For a reader that places rows on the recorded ticks of a run, an interval taken for granted
     * would put every row on a tick the run did not record.
     *
     * @param metadata The simulation metadata
     * @return The sampling interval, at least 1
     * @throws IllegalStateException if the metadata carries no run configuration, states no
     *         {@code sampling-interval}, or states one below 1
     */
    public static int requireSamplingInterval(SimulationMetadata metadata) {
        if (metadata.getResolvedConfigJson().isEmpty()) {
            throw new IllegalStateException("The metadata of run '" + metadata.getSimulationRunId()
                + "' carries no run configuration, so its sampling-interval is unknown");
        }
        Config config = getResolvedConfig(metadata);
        if (!config.hasPath("sampling-interval")) {
            throw new IllegalStateException("The metadata of run '" + metadata.getSimulationRunId()
                + "' states no sampling-interval");
        }
        int samplingInterval = config.getInt("sampling-interval");
        if (samplingInterval < 1) {
            throw new IllegalStateException("The metadata of run '" + metadata.getSimulationRunId()
                + "' states sampling-interval=" + samplingInterval + ", which is not a valid recording interval");
        }
        return samplingInterval;
    }

    /**
     * Gets the accumulated delta interval from metadata.
     *
     * @param metadata The simulation metadata
     * @return The accumulated delta interval
     */
    public static int getAccumulatedDeltaInterval(SimulationMetadata metadata) {
        Config config = getResolvedConfig(metadata);
        return config.hasPath("accumulated-delta-interval")
            ? config.getInt("accumulated-delta-interval")
            : SimulationParameters.DEFAULT_ACCUMULATED_DELTA_INTERVAL;
    }

    /**
     * Gets the snapshot interval from metadata.
     *
     * @param metadata The simulation metadata
     * @return The snapshot interval
     */
    public static int getSnapshotInterval(SimulationMetadata metadata) {
        Config config = getResolvedConfig(metadata);
        return config.hasPath("snapshot-interval")
            ? config.getInt("snapshot-interval")
            : SimulationParameters.DEFAULT_SNAPSHOT_INTERVAL;
    }

    /**
     * Gets the chunk interval from metadata.
     *
     * @param metadata The simulation metadata
     * @return The chunk interval
     */
    public static int getChunkInterval(SimulationMetadata metadata) {
        Config config = getResolvedConfig(metadata);
        return config.hasPath("chunk-interval")
            ? config.getInt("chunk-interval")
            : SimulationParameters.DEFAULT_CHUNK_INTERVAL;
    }
}
