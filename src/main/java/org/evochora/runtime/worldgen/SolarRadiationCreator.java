package org.evochora.runtime.worldgen;

import org.evochora.runtime.Config;
import org.evochora.runtime.Simulation;
import org.evochora.runtime.model.Environment;
import org.evochora.runtime.model.Molecule;
import org.evochora.runtime.model.ValueBounds;
import org.evochora.runtime.spi.IRandomProvider;
import org.evochora.runtime.spi.ITickPlugin;
import org.evochora.util.ConfigReader;

import java.util.Random;

/**
 * A solar radiation-based energy distribution tick plugin. Every tick it spawns energy in random
 * free cells, at a rate that scales with the size of the world.
 * <p>
 * The rate is a fraction of all cells per tick: a world twice the size receives twice the
 * attempts, so the density of energy does not depend on the world's shape. Each attempt draws a
 * cell; an occupied cell, or one with an owned cell within the safety radius, takes nothing, so a
 * fuller world receives less.
 * <ul>
 *   <li><b>fraction:</b> Fraction of all cells that receive an attempt per tick (0.0–1.0).</li>
 *   <li><b>energy-amount:</b> Energy placed by an attempt that succeeds.</li>
 *   <li><b>safety-radius:</b> Radius around the placement that must be unowned.</li>
 * </ul>
 */
public class SolarRadiationCreator implements ITickPlugin {

    /**
     * The settings of the plugin, read from the block {@code settings} of its entry. Every setting is
     * required.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    private static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
        private static final String FRACTION = KEYS.add("fraction");
        private static final String ENERGY_AMOUNT = KEYS.add("energy-amount");
        private static final String SAFETY_RADIUS = KEYS.add("safety-radius");

        /** The share of all cells that receive an attempt per tick, 0 to 1. */
        private final double fraction;

        /** The energy an attempt that succeeds places, within the range of a molecule's value. */
        private final int energyAmount;

        /** The radius around the placement that must be unowned, at least 0. */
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
            energyAmount = reader.requiredInt(ENERGY_AMOUNT, ValueBounds.MIN_VALUE, ValueBounds.MAX_VALUE);
            safetyRadius = reader.requiredInt(SAFETY_RADIUS, 0);
        }
    }

    private final Random random;
    private final double fraction;
    private final int energyAmount;
    private final int safetyRadius;

    /**
     * Creates a solar radiation distributor from its configuration.
     *
     * @param randomProvider Source of randomness.
     * @param config The settings of the plugin, as {@link Settings} reads them.
     * @throws org.evochora.util.InvalidConfigurationException
     *         if a setting is missing, unknown, of the wrong type or out of its range; the message names the
     *         setting
     */
    public SolarRadiationCreator(IRandomProvider randomProvider, com.typesafe.config.Config config) {
        Settings settings = new Settings(ConfigReader.ofEntry(config, Settings.KEYS));
        this.random = randomProvider.asJavaRandom();
        this.fraction = settings.fraction;
        this.energyAmount = settings.energyAmount;
        this.safetyRadius = settings.safetyRadius;
    }

    @Override
    public void execute(Simulation simulation) {
        Environment environment = simulation.getEnvironment();
        int attempts = attemptsThisTick(environment.getTotalCells() * fraction, random);
        int[] shape = environment.getShape();
        for (int attempt = 0; attempt < attempts; attempt++) {
            int[] coord = new int[shape.length];
            for (int i = 0; i < shape.length; i++) {
                coord[i] = random.nextInt(shape[i]);
            }

            // Area must be unowned (distance to organism cells)
            if (environment.getMolecule(coord).isEmpty() && environment.isAreaUnowned(coord, this.safetyRadius)) {
                environment.setMolecule(new Molecule(Config.TYPE_ENERGY, energyAmount), coord);
            }
        }
    }

    /**
     * Turns an expected number of attempts into the number made this tick: the whole part always,
     * and one more with the probability of the remainder, so the mean over many ticks is the
     * expectation itself.
     *
     * @param expected The expected number of attempts per tick; not negative.
     * @param random The source the remainder is drawn from; one draw per call.
     * @return The number of attempts to make this tick.
     */
    static int attemptsThisTick(double expected, Random random) {
        int whole = (int) expected;
        return random.nextDouble() < expected - whole ? whole + 1 : whole;
    }

    @Override
    public byte[] saveState() {
        // SolarRadiationCreator is stateless - no state to serialize
        return new byte[0];
    }

    @Override
    public void loadState(byte[] state) {
        // SolarRadiationCreator is stateless - nothing to restore
    }
}
