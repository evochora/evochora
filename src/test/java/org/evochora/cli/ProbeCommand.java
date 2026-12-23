package org.evochora.cli;

import org.evochora.cli.commands.AbstractCommand;
import org.evochora.cli.spi.ICommandContext;
import org.evochora.util.ConfigReader;

import com.typesafe.config.ConfigFactory;

import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

/**
 * A command of the tests of the command line. Its one setting is {@code greeting}, which it writes
 * when it is carried out; with {@code --override} it writes the greeting once more, as the
 * configuration with that HOCON laid over it holds it.
 */
@Command(name = "probe", mixinStandardHelpOptions = true, description = "Writes its greeting")
public class ProbeCommand extends AbstractCommand<String> {

    private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
    private static final String GREETING = KEYS.add("greeting");

    @Option(names = "--override")
    private String override;

    /**
     * Creates the command and reads its greeting.
     *
     * @param context the context of the command
     */
    public ProbeCommand(ICommandContext context) {
        super(context, (owner, settings) -> ConfigReader.named(owner, settings, KEYS).requiredString(GREETING));
    }

    @Override
    public Integer call() {
        out().println("greeting=" + settings());
        if (override != null) {
            out().println("greeting=" + settingsWith(ConfigFactory.parseString(override)));
        }
        return 0;
    }
}
