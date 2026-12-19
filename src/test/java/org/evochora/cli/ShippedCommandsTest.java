package org.evochora.cli;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.Callable;

import org.evochora.cli.config.ConfigLoader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

import picocli.CommandLine;
import picocli.CommandLine.Command;

/**
 * Contract test for the commands the project ships: every entry under {@code commandline.commands}
 * of {@code reference.conf} can be built, with the options it is shipped with, and
 * {@code help-order} names only entries.
 * <p>
 * {@code reference.conf} is resolved as a whole, with the project directory the loader would set,
 * and its block {@code commandline} is handed to the {@link CommandLoader} as the command line
 * hands it.
 */
@Tag("unit")
class ShippedCommandsTest {

    /** The root command the shipped commands are registered with. */
    @Command(name = "evochora")
    static class Root implements Callable<Integer> {
        @Override
        public Integer call() {
            return 0;
        }
    }

    /** The loader keeps the project directory in a system property; no test leaves it behind for the next. */
    @BeforeEach
    void setProjectDirectory() {
        System.setProperty(ConfigLoader.HOME_KEY, System.getProperty("java.io.tmpdir"));
        ConfigFactory.invalidateCaches();
    }

    @AfterEach
    void clearProjectDirectory() {
        System.clearProperty(ConfigLoader.HOME_KEY);
        ConfigFactory.invalidateCaches();
    }

    @Test
    void everyShippedCommandIsBuiltAndTheHelpOrderNamesOnlyEntries() {
        Config shipped = ConfigFactory.systemProperties()
            .withFallback(ConfigFactory.defaultReferenceUnresolved())
            .resolve();
        Config commandline = shipped.getConfig("commandline");
        CommandLine root = new CommandLine(new Root());

        new CommandLoader(commandline, (name, options) -> new CommandContext(name, options,
            overrides -> {
                throw new UnsupportedOperationException("no settings are laid over the options here");
            }, true)).registerCommands(root);

        assertThat(root.getSubcommands().keySet())
            .containsAll(commandline.getStringList("help-order"))
            .containsAll(commandline.getObject("commands").keySet())
            .hasSize(commandline.getObject("commands").size() + 1);
    }
}
