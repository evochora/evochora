package org.evochora.cli;

import java.util.function.BooleanSupplier;
import java.util.function.Function;

import org.evochora.cli.spi.ICommandContext;

import com.typesafe.config.Config;

/**
 * The context the command line gives one command: the name of its entry under
 * {@code commandline.commands}, its settings and their path in the configuration, the settings once
 * more from the configuration with overrides laid over it, and whether people read the console.
 * <p>
 * <strong>Thread Safety:</strong> holds no state of its own; the configuration with overrides laid
 * over it is loaded anew on every call of {@link #settingsWith(Config)}, and whether people read
 * the console is asked anew on every call of {@link #consoleReadByPeople()}.
 */
final class CommandContext implements ICommandContext {

    private final String name;
    private final Config settings;
    private final String settingsPath;
    private final Function<Config, Config> settingsWithOverrides;
    private final BooleanSupplier consoleReadByPeople;

    /**
     * Creates the context of one command.
     *
     * @param name the name of the command's entry
     * @param settings the settings of the entry
     * @param settingsPath the path of the settings of the entry in the configuration
     * @param settingsWithOverrides loads the configuration with the given overrides laid over it
     *                             and returns the settings of the entry from it; it reports a fault
     *                             as a {@link org.evochora.cli.spi.CommandConfigurationException}
     * @param consoleReadByPeople tells whether people read the console, by the configuration in
     *                            force when it is asked
     */
    CommandContext(String name, Config settings, String settingsPath, Function<Config, Config> settingsWithOverrides,
                   BooleanSupplier consoleReadByPeople) {
        this.name = name;
        this.settings = settings;
        this.settingsPath = settingsPath;
        this.settingsWithOverrides = settingsWithOverrides;
        this.consoleReadByPeople = consoleReadByPeople;
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public Config settings() {
        return settings;
    }

    @Override
    public String settingsPath() {
        return settingsPath;
    }

    @Override
    public Config settingsWith(Config overrides) {
        return settingsWithOverrides.apply(overrides);
    }

    @Override
    public boolean consoleReadByPeople() {
        return consoleReadByPeople.getAsBoolean();
    }
}
