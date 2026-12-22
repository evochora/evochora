package org.evochora.cli.commands;

import java.util.function.BiFunction;

import org.evochora.cli.spi.ICommandContext;

import com.typesafe.config.Config;

/**
 * The base of a command that consists only of subcommands, such as {@code node} or {@code video}.
 * Carried out without a subcommand, it reports the wrong call "Missing required subcommand", which
 * PicoCLI answers with the usage of the command and exit code 2.
 *
 * @param <O> the type of the command's settings
 */
public abstract class AbstractCommandGroup<O> extends AbstractCommand<O> {

    /**
     * Creates the command and reads its settings.
     *
     * @param context the context of the command, from which its settings are read
     * @param reader the reader of the command's settings class
     * @throws org.evochora.cli.spi.CommandConfigurationException if the settings cannot be read
     */
    protected AbstractCommandGroup(ICommandContext context, BiFunction<String, Config, O> reader) {
        super(context, reader);
    }

    /**
     * Reports that no subcommand was given.
     *
     * @return never
     * @throws picocli.CommandLine.ParameterException always, as the wrong call it is
     */
    @Override
    public final Integer call() {
        throw wrongCall("Missing required subcommand");
    }
}
