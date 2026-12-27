package org.evochora.runtime.thermodynamics.impl;

import org.evochora.runtime.model.ValueBounds;
import org.evochora.runtime.spi.thermodynamics.IThermodynamicPolicy;
import org.evochora.util.ConfigReader;

import com.typesafe.config.Config;

/**
 * A simple policy that applies fixed energy costs and entropy deltas.
 * Useful for default behavior and simple instructions like NOP or basic arithmetic.
 * <p>
 * It prices nothing beyond its base values: an instruction under this policy costs the same
 * whether it touched a cell or not.
 * <p>
 * Configuration settings, both required:
 * <ul>
 *   <li>{@code energy}: The fixed energy cost</li>
 *   <li>{@code entropy}: The fixed entropy change</li>
 * </ul>
 * <p>
 * <strong>Thread Safety:</strong> immutable.
 */
public class FixedCostPolicy implements IThermodynamicPolicy {

    /**
     * The settings of the policy, read from the block {@code settings} of its entry.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    private static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
        private static final String ENERGY = KEYS.add("energy");
        private static final String ENTROPY = KEYS.add("entropy");

        /** The energy an instruction costs; negative for a gain. */
        private final int energy;

        /** The entropy an instruction adds; negative where it takes some away. */
        private final int entropy;

        /**
         * Reads the settings.
         *
         * @param reader the reader of the block
         * @throws org.evochora.util.InvalidConfigurationException
         *         if a setting is missing, of the wrong type or outside the range of a molecule's value; the
         *         message names the setting
         */
        private Settings(ConfigReader reader) {
            energy = reader.requiredInt(ENERGY, ValueBounds.MIN_VALUE, ValueBounds.MAX_VALUE);
            entropy = reader.requiredInt(ENTROPY, ValueBounds.MIN_VALUE, ValueBounds.MAX_VALUE);
        }
    }

    private final int energyCost;
    private final int entropyDelta;

    /**
     * Creates the policy.
     *
     * @param settings the block {@code settings} of the policy's entry
     * @throws org.evochora.util.InvalidConfigurationException
     *         if a setting is missing, unknown or refused as {@link Settings} describes; the message names
     *         the setting
     */
    public FixedCostPolicy(Config settings) {
        this(new Settings(ConfigReader.ofEntry(settings, Settings.KEYS)));
    }

    private FixedCostPolicy(Settings settings) {
        this.energyCost = settings.energy;
        this.entropyDelta = settings.entropy;
    }

    @Override
    public int baseEnergy() {
        return this.energyCost;
    }

    @Override
    public int baseEntropy() {
        return this.entropyDelta;
    }

    @Override
    public Thermodynamics priceEffect(boolean isWrite, int moleculeInt, int ownerId, int actorId) {
        return FREE;
    }
}
