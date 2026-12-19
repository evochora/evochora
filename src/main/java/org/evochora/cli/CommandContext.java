package org.evochora.cli;

import java.util.function.Function;

import org.evochora.cli.spi.ICommandContext;

import com.typesafe.config.Config;

/**
 * The context the command line gives one command: the name of its entry under
 * {@code commandline.commands}, its options, the options once more from the configuration with
 * settings laid over it, and whether people read the console.
 * <p>
 * <strong>Thread Safety:</strong> immutable; the configuration with settings laid over it is
 * loaded anew on every call of {@link #optionsWith(Config)}.
 */
final class CommandContext implements ICommandContext {

    private final String name;
    private final Config options;
    private final Function<Config, Config> optionsWithOverrides;
    private final boolean consoleReadByPeople;

    /**
     * Creates the context of one command.
     *
     * @param name the name of the command's entry
     * @param options the options of the entry
     * @param optionsWithOverrides loads the configuration with the given settings laid over it and
     *                             returns the options of the entry from it; it reports a fault as a
     *                             {@link org.evochora.cli.spi.CommandConfigurationException}
     * @param consoleReadByPeople whether people read the console
     */
    CommandContext(String name, Config options, Function<Config, Config> optionsWithOverrides,
                   boolean consoleReadByPeople) {
        this.name = name;
        this.options = options;
        this.optionsWithOverrides = optionsWithOverrides;
        this.consoleReadByPeople = consoleReadByPeople;
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public Config options() {
        return options;
    }

    @Override
    public Config optionsWith(Config overrides) {
        return optionsWithOverrides.apply(overrides);
    }

    @Override
    public boolean consoleReadByPeople() {
        return consoleReadByPeople;
    }
}
