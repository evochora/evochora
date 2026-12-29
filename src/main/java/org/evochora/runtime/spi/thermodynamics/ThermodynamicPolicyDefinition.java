package org.evochora.runtime.spi.thermodynamics;

import java.lang.reflect.InvocationTargetException;

import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * The definition of one thermodynamic policy, its owner and its {@link Settings}, and the one place that
 * builds a policy from them. The owner is what the messages call the policy: the place of its entry in the
 * configuration, such as {@code thermodynamics.default}.
 * <p>
 * The definition does not read the settings of the policy: the policy checks them itself.
 * <p>
 * Building loads the class the settings name, checks that it is an {@link IThermodynamicPolicy}, and calls
 * its constructor {@code (Config)} with the settings handed on to it.
 * <p>
 * A class name that cannot be used and an {@link InvalidConfigurationException} of the constructor, which
 * says that the policy rejects its settings, are an {@link InvalidConfigurationException} whose message
 * names the owner and the setting. A class without that constructor is a defect of the class and an {@link
 * IllegalStateException}. Any other unchecked exception of the constructor is passed on as it is, anything
 * else as the cause of an {@link IllegalStateException}.
 * <p>
 * <strong>Thread Safety:</strong> immutable; building may be called from any thread, and gives a new policy
 * every time.
 */
public final class ThermodynamicPolicyDefinition {

    /**
     * The settings of a thermodynamic policy, read from its entry in the configuration.
     * <p>
     * An entry holds {@code class-name}, the class of the policy, and optionally {@code settings}, the block
     * handed to its constructor as it stands. An entry that holds more, such as the instructions the policy is for,
     * is read by a type whose keys begin with {@link #KEYS}.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    public static final class Settings {

        /** The keys of these settings, with which the keys of an entry that holds more begin. */
        public static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
        private static final String CLASS_NAME = KEYS.add("class-name");
        private static final String SETTINGS = KEYS.add("settings");

        /** The class of the policy. */
        private final ConfigReader.ClassName className;

        /** The settings handed to the constructor of the policy, as they stand; empty where the entry has none. */
        private final Config settings;

        /**
         * Reads these settings from the entry of a policy.
         *
         * @param reader the reader of the entry
         * @throws InvalidConfigurationException if a setting is missing or of the wrong type; the message
         *                                       names the setting
         */
        public Settings(ConfigReader reader) {
            className = reader.requiredClassName(CLASS_NAME);
            settings = reader.optional(SETTINGS, reader::freeBlock).orElse(ConfigFactory.empty());
        }
    }

    private final String owner;
    private final Settings settings;

    /**
     * Creates the definition of a thermodynamic policy.
     *
     * @param owner what the messages call the policy: the place of its entry in the configuration
     * @param settings the settings of the policy, read from its entry
     */
    public ThermodynamicPolicyDefinition(String owner, Settings settings) {
        this.owner = owner;
        this.settings = settings;
    }

    /**
     * Builds the policy. A {@link RuntimeException} of the constructor other than an
     * {@link InvalidConfigurationException} is passed on as it is.
     *
     * @return a new policy
     * @throws InvalidConfigurationException if the class is not found or is no {@link IThermodynamicPolicy}, or
     *                                       if the constructor throws one, which is then the cause; the
     *                                       message names the owner and the setting
     * @throws IllegalStateException if the class has no constructor {@code (Config)}, or if the constructor
     *                               throws an {@link Error} or a checked exception, which is the cause
     */
    public IThermodynamicPolicy build() {
        Class<? extends IThermodynamicPolicy> type = settings.className.load(IThermodynamicPolicy.class);
        try {
            return type.getConstructor(Config.class).newInstance(settings.settings);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof InvalidConfigurationException fault) {
                throw new InvalidConfigurationException(owner + ": " + fault.getMessage(), fault);
            }
            if (e.getCause() instanceof RuntimeException failure) {
                throw failure;
            }
            throw new IllegalStateException("Cannot construct the thermodynamic policy class " + type.getName(), e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot construct the thermodynamic policy class " + type.getName(), e);
        }
    }
}
