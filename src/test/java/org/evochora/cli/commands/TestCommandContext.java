package org.evochora.cli.commands;

import org.evochora.cli.spi.ICommandContext;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import com.typesafe.config.ConfigUtil;

/**
 * The context of a command in a test: the command's options come from a text of the test, and
 * nothing else of a configuration takes part.
 * <p>
 * The options stand in a configuration of their own at {@code commandline.commands.<name>.options},
 * where the command line keeps them, so that settings laid over it by their full paths reach them as
 * they do in the command line.
 */
public final class TestCommandContext implements ICommandContext {

    private final String name;
    private final Config configuration;
    private final boolean consoleReadByPeople;

    private TestCommandContext(String name, Config configuration, boolean consoleReadByPeople) {
        this.name = name;
        this.configuration = configuration;
        this.consoleReadByPeople = consoleReadByPeople;
    }

    /**
     * Creates the context of a command whose options are the given text, with a console read by
     * people.
     *
     * @param name the name of the command's entry
     * @param options the options, as HOCON
     * @return the context
     */
    public static TestCommandContext withOptions(String name, String options) {
        return new TestCommandContext(name,
            ConfigFactory.parseString("commandline.commands." + ConfigUtil.quoteString(name) + ".options {\n" + options + "\n}"),
            true);
    }

    /**
     * Returns this context with a console that a machine reads.
     *
     * @return the context
     */
    public TestCommandContext readByMachine() {
        return new TestCommandContext(name, configuration, false);
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public Config options() {
        return optionsOf(configuration);
    }

    @Override
    public String optionsPath() {
        return ConfigUtil.joinPath("commandline", "commands", name, "options");
    }

    @Override
    public Config optionsWith(Config overrides) {
        return optionsOf(overrides.withFallback(configuration));
    }

    @Override
    public boolean consoleReadByPeople() {
        return consoleReadByPeople;
    }

    private Config optionsOf(Config unresolved) {
        return unresolved.resolve().getConfig(optionsPath());
    }
}
