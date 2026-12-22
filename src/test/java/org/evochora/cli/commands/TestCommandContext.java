package org.evochora.cli.commands;

import org.evochora.cli.spi.ICommandContext;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import com.typesafe.config.ConfigUtil;

/**
 * The context of a command in a test: the command's settings come from a text of the test, and
 * nothing else of a configuration takes part.
 * <p>
 * The settings stand in a configuration of their own at
 * {@code commandline.commands.<name>.settings}, where the command line keeps them, so that
 * overrides laid over it by their full paths reach them as they do in the command line.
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
     * Creates the context of a command whose settings are the given text, with a console read by
     * people.
     *
     * @param name the name of the command's entry
     * @param settings the settings, as HOCON
     * @return the context
     */
    public static TestCommandContext withSettings(String name, String settings) {
        return new TestCommandContext(name,
            ConfigFactory.parseString("commandline.commands." + ConfigUtil.quoteString(name) + ".settings {\n" + settings + "\n}"),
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
    public Config settings() {
        return settingsOf(configuration);
    }

    @Override
    public String settingsPath() {
        return ConfigUtil.joinPath("commandline", "commands", name, "settings");
    }

    @Override
    public Config settingsWith(Config overrides) {
        return settingsOf(overrides.withFallback(configuration));
    }

    @Override
    public boolean consoleReadByPeople() {
        return consoleReadByPeople;
    }

    private Config settingsOf(Config unresolved) {
        return unresolved.resolve().getConfig(settingsPath());
    }
}
