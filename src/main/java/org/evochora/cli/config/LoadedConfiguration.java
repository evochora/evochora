package org.evochora.cli.config;

import java.nio.file.Path;
import java.util.Optional;

import com.typesafe.config.Config;

/**
 * A configuration as {@link ConfigLoader} resolved it, with the file it was loaded from.
 *
 * @param config the fully resolved configuration
 * @param file the absolute path of the configuration file that was loaded; empty when no file was
 *             found and only the shipped defaults hold
 */
public record LoadedConfiguration(Config config, Optional<Path> file) {
}
