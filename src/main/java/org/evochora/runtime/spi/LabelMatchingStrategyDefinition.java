package org.evochora.runtime.spi;

import java.lang.reflect.InvocationTargetException;

import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * The definition of the label matching strategy of a run, read from the block {@code label-matching}, and
 * the one place that builds the strategy.
 * <p>
 * The definition does not read the settings of the strategy: the strategy checks them itself.
 * <p>
 * Building loads the class the settings name, checks that it is an {@link ILabelMatchingStrategy}, and
 * calls its constructor {@code (Config)} with the settings handed on to it.
 * <p>
 * A class name that cannot be used and an {@link InvalidConfigurationException} of the constructor, which
 * says that the strategy rejects its settings, are an {@link InvalidConfigurationException} whose message
 * names the block and the setting. A class without that constructor is a defect of the class and an {@link
 * IllegalStateException}. Any other unchecked exception of the constructor is passed on as it is, anything
 * else as the cause of an {@link IllegalStateException}.
 * <p>
 * <strong>Thread Safety:</strong> immutable; building may be called from any thread, and gives a new
 * strategy every time.
 */
public final class LabelMatchingStrategyDefinition {

    /** What the messages call the block the settings are read from. */
    private static final String OWNER = "label-matching";

    /**
     * The settings of the definition: {@code class-name}, the class of the strategy, and {@code settings},
     * the block handed to its constructor as it stands.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    private static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
        private static final String CLASS_NAME = KEYS.add("class-name");
        private static final String SETTINGS = KEYS.add("settings");

        /** The class of the strategy. */
        private final ConfigReader.ClassName className;

        /** The settings handed to the constructor of the strategy, as they stand; empty where the entry has none. */
        private final Config settings;

        /**
         * Reads the settings.
         *
         * @param reader the reader of the block
         * @throws InvalidConfigurationException if a setting is missing or of the wrong type; the message
         *                                       names the setting
         */
        private Settings(ConfigReader reader) {
            className = reader.requiredClassName(CLASS_NAME);
            settings = reader.optional(SETTINGS, reader::freeBlock).orElse(ConfigFactory.empty());
        }
    }

    private final Settings settings;

    private LabelMatchingStrategyDefinition(Settings settings) {
        this.settings = settings;
    }

    /**
     * Reads the definition from its block. The class is not loaded, and its settings are not checked.
     *
     * @param block the block {@code label-matching}; must not be null
     * @return the definition the block states
     * @throws InvalidConfigurationException if a setting is missing, unknown or of the wrong type; the
     *                                       message names the block and the setting
     */
    public static LabelMatchingStrategyDefinition read(Config block) {
        return new LabelMatchingStrategyDefinition(new Settings(ConfigReader.named(OWNER, block, Settings.KEYS)));
    }

    /**
     * Builds the strategy. A {@link RuntimeException} of the constructor other than an
     * {@link InvalidConfigurationException} is passed on as it is.
     *
     * @return a new strategy
     * @throws InvalidConfigurationException if the class is not found or is no {@link ILabelMatchingStrategy},
     *                                       or if the constructor throws one, which is then the cause; the
     *                                       message names the block and the setting
     * @throws IllegalStateException if the class has no constructor {@code (Config)}, or if the constructor
     *                               throws an {@link Error} or a checked exception, which is the cause
     */
    public ILabelMatchingStrategy build() {
        Class<? extends ILabelMatchingStrategy> type = settings.className.load(ILabelMatchingStrategy.class);
        try {
            return type.getConstructor(Config.class).newInstance(settings.settings);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof InvalidConfigurationException fault) {
                throw new InvalidConfigurationException(OWNER + ": " + fault.getMessage(), fault);
            }
            if (e.getCause() instanceof RuntimeException failure) {
                throw failure;
            }
            throw new IllegalStateException("Cannot construct the label matching strategy class " + type.getName(), e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot construct the label matching strategy class " + type.getName(), e);
        }
    }
}
