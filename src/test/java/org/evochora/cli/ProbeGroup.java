package org.evochora.cli;

import org.evochora.cli.commands.AbstractCommandGroup;
import org.evochora.cli.commands.AbstractSubcommand;
import org.evochora.cli.spi.ICommandContext;
import org.evochora.util.ConfigReader;

import picocli.CommandLine.Command;

/**
 * A command group of the tests of the command line: it has one setting, {@code greeting}, and one
 * subcommand, {@code member}, which writes the greeting.
 */
@Command(name = "group", mixinStandardHelpOptions = true, description = "Groups its member",
    subcommands = ProbeGroup.Member.class)
public class ProbeGroup extends AbstractCommandGroup<String> {

    private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
    private static final String GREETING = KEYS.add("greeting");

    /**
     * Creates the group and reads its greeting.
     *
     * @param context the context of the group
     */
    public ProbeGroup(ICommandContext context) {
        super(context, (owner, settings) -> ConfigReader.named(owner, settings, KEYS).requiredString(GREETING));
    }

    /** The member of the group, which writes the group's greeting. */
    @Command(name = "member", mixinStandardHelpOptions = true, description = "Writes the greeting")
    public static class Member extends AbstractSubcommand<ProbeGroup, String> {

        @Override
        public Integer call() {
            out().println("member of greeting=" + settings());
            return 0;
        }
    }
}
