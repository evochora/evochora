package org.evochora.runtime.worldgen;

import java.util.Random;
import java.util.Set;
import java.util.TreeSet;

import org.evochora.runtime.Simulation;
import org.evochora.runtime.model.Environment;
import org.evochora.runtime.model.Molecule;
import org.evochora.runtime.spi.IRandomProvider;
import org.evochora.runtime.spi.ITickPlugin;

import com.typesafe.config.Config;

/**
 * A tick plugin that seeds a fraction of the environment's cells with a specified amount
 * of energy at the beginning of the simulation (tick 0).
 * <p>
 * The cells are drawn at random and an occupied one is passed over, so the requested number is
 * placed on empty cells without the world ever being listed. This plugin runs only once and is
 * stateless.
 * <ul>
 *   <li><b>fraction:</b> Fraction of all cells to fill with energy (0.0–1.0).</li>
 *   <li><b>energy-amount:</b> The base amount of energy for each seeded molecule.</li>
 *   <li><b>energy-amount-variance:</b> A factor to vary the energy amount randomly. For
 *   example, 0.2 with an amount of 100 will result in energy values between 80
 *   and 120.</li>
 * </ul>
 */
public class SeedEnergyCreator implements ITickPlugin {

    /**
     * Draw attempts per cell to be seeded before the search is abandoned. Every draw but a
     * vanishing few hits an empty cell in a world that is empty except for its founding
     * organisms, so the limit is never approached; it exists so that a world too full to hold the
     * requested amount fails instead of looping forever.
     */
    private static final int MAX_ATTEMPTS_PER_CELL = 100;

    /** The keys the settings block may carry. */
    private static final Set<String> SETTING_KEYS = Set.of("fraction", "energy-amount", "energy-amount-variance");

    private final Random random;
    private final double fraction;
    private final int amount;
    private final double amountVariance;
    private boolean hasRun = false;

    /**
     * Creates a new SeedEnergyCreator based on the given configuration.
     *
     * @param randomProvider The source of randomness.
     * @param config The configuration object containing the creator's parameters.
     *               Must contain 'fraction' and 'energy-amount'. 'energy-amount-variance' is optional.
     * @throws IllegalArgumentException if the block carries an unknown key.
     */
    public SeedEnergyCreator(IRandomProvider randomProvider, Config config) {
        requireKnownKeys(config);
        this.random = randomProvider.asJavaRandom();
        this.fraction = config.getDouble("fraction");
        this.amount = config.getInt("energy-amount");
        if (config.hasPath("energy-amount-variance")) {
            this.amountVariance = config.getDouble("energy-amount-variance");
        } else {
            this.amountVariance = 0.0;
        }
    }

    @Override
    public void execute(Simulation simulation) {
        long currentTick = simulation.getCurrentTick();
        if (currentTick != 0 || hasRun) {
            return;
        }

        Environment environment = simulation.getEnvironment();
        int totalCells = environment.getTotalCells();
        int cellsToSeed = (int) (totalCells * fraction);

        // Cells are drawn rather than collected: listing the world to sample a fraction of a
        // percent of it costs memory proportional to the world, and the draw costs none. A cell
        // that is already taken is skipped and the next one drawn, so a cell seeded a moment ago
        // is passed over the same way an organism's cell is - the environment holds that
        // knowledge, and nothing here has to repeat it.
        long attemptsLeft = (long) cellsToSeed * MAX_ATTEMPTS_PER_CELL;
        int seeded = 0;
        int[] coord = new int[environment.getProperties().getDimensions()];
        while (seeded < cellsToSeed) {
            if (attemptsLeft-- <= 0) {
                throw new IllegalStateException(
                        "Seeding stopped after " + ((long) cellsToSeed * MAX_ATTEMPTS_PER_CELL)
                        + " attempts with " + seeded + " of " + cellsToSeed
                        + " cells placed: the environment holds too few empty cells");
            }

            // The draw selects a flat index, so the seeded cells depend on the random
            // stream and the world's shape alone, not on how the grid is laid out in memory.
            environment.getProperties().flatIndexToCoordinates(random.nextInt(totalCells), coord);
            if (environment.getMoleculeIntAt(coord) != 0) {
                continue;
            }

            int finalAmount = amount;
            if (amountVariance > 0.0) {
                double variance = (random.nextDouble() * 2.0 - 1.0) * amountVariance; // -1.0 to 1.0
                finalAmount = (int) (amount * (1.0 + variance));
            }
            if (finalAmount > 0) {
                environment.setMoleculeAt(coord,
                        new Molecule(org.evochora.runtime.Config.TYPE_ENERGY, finalAmount));
            }
            seeded++;
        }

        this.hasRun = true;
    }

    private static void requireKnownKeys(Config config) {
        for (String key : config.root().keySet()) {
            if (!SETTING_KEYS.contains(key)) {
                throw new IllegalArgumentException("Unknown key '" + key
                        + "' in the settings of SeedEnergyCreator. Accepted keys: " + new TreeSet<>(SETTING_KEYS));
            }
        }
    }

    @Override
    public byte[] saveState() {
        // This creator is stateless as it runs only once at the beginning.
        return new byte[0];
    }

    @Override
    public void loadState(byte[] state) {
        // This creator is stateless, so there is nothing to restore.
        // hasRun is not part of the state because if a simulation is loaded
        // from a state > tick 0, this creator should not run again anyway.
    }
}
