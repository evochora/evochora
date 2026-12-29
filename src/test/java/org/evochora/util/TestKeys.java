package org.evochora.util;

/**
 * Builds the keys of a block for a test that reads settings through a {@link ConfigReader} without a
 * settings class.
 */
public final class TestKeys {

    private TestKeys() {
    }

    /**
     * Returns the list of the given keys.
     *
     * @param names the keys the block may hold
     * @return the keys, to be handed to {@link ConfigReader}
     */
    public static ConfigReader.Keys keys(String... names) {
        ConfigReader.Keys keys = new ConfigReader.Keys();
        for (String name : names) {
            keys.add(name);
        }
        return keys;
    }
}
