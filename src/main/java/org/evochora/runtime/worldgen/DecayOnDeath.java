package org.evochora.runtime.worldgen;

import com.typesafe.config.Config;
import org.evochora.runtime.model.Molecule;
import org.evochora.runtime.spi.DeathContext;
import org.evochora.runtime.spi.IDeathHandler;
import org.evochora.runtime.spi.IRandomProvider;
import org.evochora.util.ConfigReader;

/**
 * A death handler that replaces all molecules of a dying organism with a configured molecule.
 * <p>
 * When an organism dies, this handler iterates over all cells owned by the organism
 * and replaces non-empty molecules with the configured replacement molecule.
 * </p>
 *
 * <h2>Configuration</h2>
 * <pre>{@code
 * {
 *   class-name = "org.evochora.runtime.worldgen.DecayOnDeath"
 *   settings {
 *     replacement = "ENERGY:100"
 *   }
 * }
 * }</pre>
 *
 * <h2>Common Use Cases</h2>
 * <ul>
 *   <li>{@code "ENERGY:100"} - Convert dead organism to energy (nutrient recycling)</li>
 *   <li>{@code "CODE:0"} - Clear all molecules (cells become empty)</li>
 * </ul>
 *
 * <h2>Valid Types</h2>
 * Every molecule type registered in {@link org.evochora.runtime.model.MoleculeTypeRegistry}, named as it is registered there.
 *
 * <h2>Behavior</h2>
 * <ul>
 *   <li>Empty cells are left unchanged</li>
 *   <li>Non-empty cells are replaced with the configured molecule</li>
 *   <li>After all handlers complete, ownership is automatically cleared by the simulation</li>
 * </ul>
 *
 * @see IDeathHandler
 */
public class DecayOnDeath implements IDeathHandler {

    /**
     * The settings of the plugin, read from the block {@code settings} of its entry. Every setting is
     * required.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    private static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
        private static final String REPLACEMENT = KEYS.add("replacement");

        /** The molecule that takes the place of a dead organism's molecules. */
        private final Molecule replacement;

        /**
         * Reads the settings.
         *
         * @param reader the reader of the block
         * @throws org.evochora.util.InvalidConfigurationException
         *         if the setting is missing or names no molecule; the message names the setting
         */
        private Settings(ConfigReader reader) {
            try {
                replacement = Molecule.parse(reader.requiredString(REPLACEMENT));
            } catch (Molecule.ParseException e) {
                throw reader.invalid(REPLACEMENT, "names '" + e.text() + "', " + e.reason());
            }
        }
    }

    private final Molecule replacementMolecule;

    /**
     * Creates a new decay handler with the specified configuration.
     *
     * @param randomProvider Source of randomness (unused, required by plugin interface)
     * @param config The settings of the plugin, as {@link Settings} reads them
     * @throws org.evochora.util.InvalidConfigurationException
     *         if a setting is missing, unknown or names no molecule; the message names the setting
     */
    public DecayOnDeath(IRandomProvider randomProvider, Config config) {
        this.replacementMolecule = new Settings(ConfigReader.ofEntry(config, Settings.KEYS)).replacement;
    }

    @Override
    public void onDeath(DeathContext ctx) {
        ctx.forEachOwnedCell(() -> {
            Molecule mol = ctx.getMolecule();
            if (!mol.isEmpty()) {
                ctx.setMolecule(replacementMolecule);
            }
        });
    }

    @Override
    public byte[] saveState() {
        // Stateless - no state to serialize
        return new byte[0];
    }

    @Override
    public void loadState(byte[] state) {
        // Stateless - nothing to restore
    }
}
