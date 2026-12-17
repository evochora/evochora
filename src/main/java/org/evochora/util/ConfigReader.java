package org.evochora.util;

import com.typesafe.config.Config;

/**
 * Reads the settings a component requires from its configuration, for the class that holds a
 * component's settings as fields and is built once at startup.
 * <p>
 * A setting has its default in {@code reference.conf} and none in the code, so a setting that is
 * missing is an error of the configuration. Every method here fails for a missing setting with a
 * message that names the component and the setting, where the configuration library alone would
 * name only the setting.
 * <p>
 * A key may be a path into a nested block, such as {@code journalRetention.enabled}. A setting
 * whose value is {@code null} counts as missing.
 * <p>
 * <strong>Thread Safety:</strong> immutable.
 */
public final class ConfigReader {

    private final String owner;
    private final Config config;

    /**
     * Creates a reader for the settings of one component.
     *
     * @param owner the component the settings belong to, as the messages name it, for example
     *              {@code Embedded broker (serverId=1)}; must not be null
     * @param config the configuration the settings are read from; must not be null
     */
    public ConfigReader(String owner, Config config) {
        this.owner = owner;
        this.config = config;
    }

    /**
     * Reads a required boolean setting.
     *
     * @param key the key of the setting, or a path into a nested block
     * @return the value of the setting
     * @throws IllegalArgumentException if the setting is missing; the message names the component
     *                                  and the setting
     * @throws com.typesafe.config.ConfigException.WrongType if the value is not a boolean
     */
    public boolean requiredBoolean(String key) {
        require(key);
        return config.getBoolean(key);
    }

    /**
     * Reads a required int setting.
     *
     * @param key the key of the setting, or a path into a nested block
     * @return the value of the setting
     * @throws IllegalArgumentException if the setting is missing; the message names the component
     *                                  and the setting
     * @throws com.typesafe.config.ConfigException.WrongType if the value is not an int
     */
    public int requiredInt(String key) {
        require(key);
        return config.getInt(key);
    }

    /**
     * Reads a required int setting that has a lower bound.
     *
     * @param key the key of the setting, or a path into a nested block
     * @param min the smallest value the setting may have
     * @return the value of the setting
     * @throws IllegalArgumentException if the setting is missing or smaller than {@code min}; the
     *                                  message names the component, the setting and, for a value
     *                                  that is too small, the bound and the value
     * @throws com.typesafe.config.ConfigException.WrongType if the value is not an int
     */
    public int requiredInt(String key, int min) {
        int value = requiredInt(key);
        if (value < min) {
            throw new IllegalArgumentException(
                owner + ": setting '" + key + "' must be at least " + min + ", but was " + value);
        }
        return value;
    }

    /**
     * Reads a required long setting.
     *
     * @param key the key of the setting, or a path into a nested block
     * @return the value of the setting
     * @throws IllegalArgumentException if the setting is missing; the message names the component
     *                                  and the setting
     * @throws com.typesafe.config.ConfigException.WrongType if the value is not a long
     */
    public long requiredLong(String key) {
        require(key);
        return config.getLong(key);
    }

    /**
     * Reads a required double setting.
     *
     * @param key the key of the setting, or a path into a nested block
     * @return the value of the setting
     * @throws IllegalArgumentException if the setting is missing; the message names the component
     *                                  and the setting
     * @throws com.typesafe.config.ConfigException.WrongType if the value is not a number
     */
    public double requiredDouble(String key) {
        require(key);
        return config.getDouble(key);
    }

    /**
     * Reads a required string setting.
     *
     * @param key the key of the setting, or a path into a nested block
     * @return the value of the setting
     * @throws IllegalArgumentException if the setting is missing; the message names the component
     *                                  and the setting
     * @throws com.typesafe.config.ConfigException.WrongType if the value is not a string
     */
    public String requiredString(String key) {
        require(key);
        return config.getString(key);
    }

    private void require(String key) {
        if (!config.hasPath(key)) {
            throw new IllegalArgumentException(owner + ": setting '" + key + "' is missing");
        }
    }
}
