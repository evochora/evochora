package org.evochora.cli.commands;

import java.io.PrintWriter;
import java.util.concurrent.Callable;

import com.typesafe.config.Config;

import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.ParentCommand;
import picocli.CommandLine.Spec;

/**
 * The base of a part of a command that PicoCLI builds with the command, such as {@code node resume}
 * or {@code inspect storage}. It reads no configuration: it asks its command for the command's
 * settings and hands them to its subclass, and a subclass reaches its command, which it gets with
 * its type, for what it needs of it besides the settings.
 * <p>
 * A subcommand is no {@link org.evochora.cli.spi.ICommand}: it is not named by an entry of the
 * configuration, but by the annotation of its command.
 * <p>
 * The class carries an empty {@link Command} annotation, which PicoCLI requires of a class whose
 * fields it fills; each subcommand gives its name and help with an annotation of its own.
 *
 * @param <C> the type of the command the subcommand belongs to
 * @param <O> the type of the settings of that command
 */
@Command
public abstract class AbstractSubcommand<C extends AbstractCommand<O>, O> implements Callable<Integer> {

    /** The command the subcommand belongs to, which PicoCLI sets when it parses the call. */
    @ParentCommand
    private C command;

    /** The subcommand as PicoCLI built it, which holds its outputs. */
    @Spec
    private CommandSpec spec;

    /**
     * Returns the command the subcommand belongs to.
     *
     * @return the command
     */
    protected final C command() {
        return command;
    }

    /**
     * Returns the settings of the command the subcommand belongs to, as they were read when the
     * command was built.
     *
     * @return the settings of the command
     */
    protected final O settings() {
        return command.settings();
    }

    /**
     * Returns what the messages call the command the subcommand belongs to: {@code Command '<name of
     * the entry>'}.
     *
     * @return the kind and the name of the entry of the command
     */
    protected final String owner() {
        return command.owner();
    }

    /**
     * Reads the settings of the command the subcommand belongs to again, from the configuration
     * with the given overrides laid over it.
     *
     * @param overrides an unresolved configuration that names its settings by their full paths
     * @return the settings read from the configuration with the overrides laid over it
     * @throws org.evochora.cli.spi.CommandConfigurationException if that configuration cannot be
     *                                                            loaded or the settings cannot be
     *                                                            read from it
     */
    protected final O settingsWith(Config overrides) {
        return command.settingsWith(overrides);
    }

    /**
     * Carries the subcommand out.
     *
     * @return the exit code: 0 when the subcommand was carried out, 1 when it failed, 2 when it was
     *         called wrongly
     * @throws Exception if the subcommand fails for a cause it does not know
     */
    @Override
    public abstract Integer call() throws Exception;

    /**
     * Returns the output for the results of the subcommand.
     *
     * @return PicoCLI's output of the subcommand
     */
    protected final PrintWriter out() {
        return spec.commandLine().getOut();
    }

    /**
     * Returns the output for the errors of the subcommand.
     *
     * @return PicoCLI's error output of the subcommand
     */
    protected final PrintWriter err() {
        return spec.commandLine().getErr();
    }

    /**
     * Creates the report of a wrong call of the subcommand, which PicoCLI answers with the message,
     * the usage of the subcommand and exit code 2. The subcommand throws it.
     *
     * @param message what is wrong with the call
     * @return the exception to throw
     */
    protected final CommandLine.ParameterException wrongCall(String message) {
        return new CommandLine.ParameterException(spec.commandLine(), message);
    }
}
