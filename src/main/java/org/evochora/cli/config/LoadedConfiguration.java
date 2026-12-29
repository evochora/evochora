package org.evochora.cli.config;

import java.nio.file.Path;
import java.util.Optional;

import org.evochora.util.ConfigReader;

import com.typesafe.config.Config;

/**
 * A configuration as {@link ConfigLoader} resolved it, with the file it was loaded from.
 * <p>
 * It hands out one block of the top level at a time, for the class that owns the block and reads
 * it. The top level itself belongs to no class and is not checked: beside the blocks it holds the
 * system properties of the JVM and whatever the writer of the configuration keeps there.
 * <p>
 * <strong>Thread Safety:</strong> immutable.
 */
public final class LoadedConfiguration {

    private final Config config;
    private final Optional<Path> file;

    /**
     * Creates the configuration.
     *
     * @param config the resolved configuration
     * @param file the absolute path of the file it was loaded from; empty for none
     */
    LoadedConfiguration(final Config config, final Optional<Path> file) {
        this.config = config;
        this.file = file;
    }

    /**
     * Returns a block of the top level unread.
     *
     * @param name the name of the block, a single key
     * @return the block
     * @throws org.evochora.util.InvalidConfigurationException if the configuration has no such block
     *         or something else under its name; the message names it
     */
    public Config block(final String name) {
        final ConfigReader.Keys only = new ConfigReader.Keys();
        only.add(name);
        return ConfigReader.named("Configuration", config.withOnlyPath(name), only).freeBlock(name);
    }

    /**
     * Returns the file the configuration was loaded from.
     *
     * @return the absolute path of the file; empty when none was found and only the shipped defaults
     *         hold
     */
    public Optional<Path> file() {
        return file;
    }
}
