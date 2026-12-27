package org.evochora.runtime.worldgen;

import org.evochora.runtime.Config;
import org.evochora.runtime.Simulation;
import org.evochora.runtime.model.Environment;
import org.evochora.runtime.model.Molecule;
import org.evochora.runtime.model.ValueBounds;
import org.evochora.runtime.spi.IRandomProvider;
import org.evochora.runtime.spi.ITickPlugin;
import org.evochora.util.ConfigReader;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/**
 * A geyser-based energy distribution tick plugin. It creates geysers that erupt
 * at regular intervals, distributing energy to nearby cells.
 * <p>
 * The number of geysers scales with the environment size via a configurable
 * fraction of total cells.
 * <ul>
 *   <li><b>fraction:</b> Fraction of total cells to place as geyser sources (0.0–1.0); at
 *   least one is placed where a free cell is found.</li>
 *   <li><b>interval:</b> Tick interval between eruptions.</li>
 *   <li><b>energy-amount:</b> Energy amount placed per eruption.</li>
 *   <li><b>safety-radius:</b> Radius around placement that must be unowned.</li>
 * </ul>
 */
public class GeyserCreator implements ITickPlugin {

    /**
     * The settings of the plugin, read from the block {@code settings} of its entry. Every setting is
     * required.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    private static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
        private static final String FRACTION = KEYS.add("fraction");
        private static final String INTERVAL = KEYS.add("interval");
        private static final String ENERGY_AMOUNT = KEYS.add("energy-amount");
        private static final String SAFETY_RADIUS = KEYS.add("safety-radius");

        /** The share of all cells to place as geyser sources, 0 to 1; at least one source is placed where a free cell is found. */
        private final double fraction;

        /** The ticks from one eruption to the next, at least 1. */
        private final int interval;

        /** The energy an eruption places, within the range of a molecule's value. */
        private final int energyAmount;

        /** The radius around a placement that must be unowned, at least 0. */
        private final int safetyRadius;

        /**
         * Reads the settings.
         *
         * @param reader the reader of the block
         * @throws org.evochora.util.InvalidConfigurationException
         *         if a setting is missing, of the wrong type or out of its range; the message names the setting
         */
        private Settings(ConfigReader reader) {
            fraction = reader.requiredDouble(FRACTION, 0, 1);
            interval = reader.requiredInt(INTERVAL, 1);
            energyAmount = reader.requiredInt(ENERGY_AMOUNT, ValueBounds.MIN_VALUE, ValueBounds.MAX_VALUE);
            safetyRadius = reader.requiredInt(SAFETY_RADIUS, 0);
        }
    }

    private final double geyserFraction;
    private final int tickInterval;
    private final int energyAmount;
    /** Radius around a candidate cell that must be free of organism-owned cells. */
    private final int safetyRadius;
    private final Random random;
    private List<int[]> geyserLocations = null; // Initialized on first call

    /**
     * Creates a geyser-based energy distributor.
     *
     * @param randomProvider Source of randomness.
     * @param config The settings of the plugin, as {@link Settings} reads them.
     * @throws org.evochora.util.InvalidConfigurationException
     *         if a setting is missing, unknown, of the wrong type or out of its range; the message names the
     *         setting
     */
    public GeyserCreator(IRandomProvider randomProvider, com.typesafe.config.Config config) {
        Settings settings = new Settings(ConfigReader.ofEntry(config, Settings.KEYS));
        this.random = randomProvider.asJavaRandom();
        this.geyserFraction = settings.fraction;
        this.tickInterval = settings.interval;
        this.energyAmount = settings.energyAmount;
        this.safetyRadius = settings.safetyRadius;
    }

    @Override
    public void execute(Simulation simulation) {
        Environment environment = simulation.getEnvironment();
        long currentTick = simulation.getCurrentTick();

        if (geyserLocations == null) {
            initializeGeysers(environment);
        }

        if (currentTick > 0 && currentTick % tickInterval == 0) {
            for (int[] geyserPos : geyserLocations) {
                // Find all valid neighbor cells (empty and safe distance from owned cells) in N dimensions
                List<int[]> validTargets = new ArrayList<>();
                int dims = environment.getShape().length;
                for (int axis = 0; axis < dims; axis++) {
                    for (int delta : new int[]{-1, 1}) {
                        int[] checkPos = java.util.Arrays.copyOf(geyserPos, dims);
                        checkPos[axis] = checkPos[axis] + delta;
                        if (environment.getMolecule(checkPos).isEmpty() && environment.isAreaUnowned(checkPos, this.safetyRadius)) {
                            validTargets.add(checkPos);
                        }
                    }
                }

                // Choose a random valid target and place the energy
                if (!validTargets.isEmpty()) {
                    Collections.shuffle(validTargets, random);
                    int[] targetCell = validTargets.get(0);
                    environment.setMolecule(new Molecule(Config.TYPE_ENERGY, energyAmount), targetCell);
                }
            }
        }
    }

    private void initializeGeysers(Environment environment) {
        geyserLocations = new ArrayList<>();
        int[] shape = environment.getShape();
        long totalCells = 1;
        for (int dim : shape) {
            totalCells *= dim;
        }
        int geyserCount = Math.max(1, (int) (geyserFraction * totalCells));

        for (int i = 0; i < geyserCount; i++) {
            int[] coord = null;
            // Try to find a safe source: cell is empty and safety radius is unowned
            for (int attempt = 0; attempt < 1000; attempt++) {
                int[] c = new int[shape.length];
                for (int d = 0; d < shape.length; d++) {
                    c[d] = random.nextInt(shape[d]);
                }
                if (environment.getMolecule(c).isEmpty() && environment.isAreaUnowned(c, this.safetyRadius)) {
                    coord = c;
                    break;
                }
            }
            if (coord == null) {
                // Fallback: no safe position found, skip
                continue;
            }
            geyserLocations.add(coord);
            // Mark the source itself as indestructible to avoid conflicts
            environment.setMolecule(new Molecule(Config.TYPE_STRUCTURE, -1), coord);
        }
    }

    @Override
    public byte[] saveState() {
        if (geyserLocations == null || geyserLocations.isEmpty()) {
            return new byte[0]; // Not initialized yet
        }

        // Calculate buffer size: count(4) + dimension(4) + (count * dimension * 4)
        int dimension = geyserLocations.get(0).length;
        int bufferSize = 4 + 4 + (geyserLocations.size() * dimension * 4);
        ByteBuffer buffer = ByteBuffer.allocate(bufferSize);

        // Write count and dimension
        buffer.putInt(geyserLocations.size());
        buffer.putInt(dimension);

        // Write all coordinates
        for (int[] coord : geyserLocations) {
            for (int c : coord) {
                buffer.putInt(c);
            }
        }

        return buffer.array();
    }

    @Override
    public void loadState(byte[] state) {
        if (state == null) {
            throw new IllegalArgumentException("GeyserCreator state cannot be null");
        }

        if (state.length == 0) {
            geyserLocations = null;
            return;
        }

        ByteBuffer buffer = ByteBuffer.wrap(state);
        int count = buffer.getInt();
        int dimension = buffer.getInt();

        geyserLocations = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            int[] coord = new int[dimension];
            for (int d = 0; d < dimension; d++) {
                coord[d] = buffer.getInt();
            }
            geyserLocations.add(coord);
        }
    }
}
