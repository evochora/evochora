package org.evochora.cli.commands;

import java.io.PrintWriter;
import java.util.function.BiFunction;

import org.evochora.cli.spi.CommandConfigurationException;
import org.evochora.cli.spi.ICommand;
import org.evochora.cli.spi.ICommandContext;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigException;

import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Spec;

/**
 * The base of a command of the command line: it reads the command's options when the command is
 * built, and offers the command its outputs and the way to report a wrong call.
 * <p>
 * The options are read at once, by the reader of the command's options class, with the owner
 * {@code Command '<name of the entry>'}, so that a fault in them is found when the command line
 * starts and not first when the command is carried out. A fault the reader reports, an
 * {@link IllegalArgumentException} whose message names that owner or a {@link ConfigException}, is
 * turned into a {@link CommandConfigurationException} whose message names the command by its entry.
 * <p>
 * The base knows no option of any command: what the options hold is the business of the command's
 * options class.
 * <p>
 * <strong>Thread Safety:</strong> not thread-safe; a command is built and carried out on one thread.
 * <p>
 * The class carries an empty {@link Command} annotation, which PicoCLI requires of a class whose
 * fields it fills; each command gives its name, help and subcommands with an annotation of its own,
 * and adds what an annotation cannot say through {@link #completeSpec(CommandSpec)}.
 *
 * @param <O> the type of the command's options
 */
@Command
public abstract class AbstractCommand<O> implements ICommand {

    private final ICommandContext context;
    private final BiFunction<String, Config, O> reader;
    private final String owner;
    private final O options;

    /** The command as PicoCLI built it, which holds its outputs. */
    private CommandSpec spec;

    /**
     * Creates the command and reads its options.
     *
     * @param context the context of the command, from which its options are read
     * @param reader the reader of the command's options class, which takes the owner the messages
     *               name and the options; it reports a fault as an {@link IllegalArgumentException}
     *               whose message names the owner, or as a {@link ConfigException}
     * @throws CommandConfigurationException if the options cannot be read; the message names the
     *                                       command by its entry
     */
    protected AbstractCommand(ICommandContext context, BiFunction<String, Config, O> reader) {
        this.context = context;
        this.reader = reader;
        this.owner = "Command '" + context.name() + "'";
        this.options = read(context.options());
    }

    /**
     * Receives the command as PicoCLI built it from the annotations, keeps it for the outputs, and
     * lets the command add to it what its annotations cannot say, through
     * {@link #completeSpec(CommandSpec)}. PicoCLI calls it once for every command line it builds
     * around this command.
     *
     * @param spec the command as PicoCLI built it
     */
    @Spec
    private void spec(CommandSpec spec) {
        this.spec = spec;
        completeSpec(spec);
    }

    /**
     * Adds to the command as PicoCLI built it from the annotations what the annotations cannot say,
     * such as subcommands and options the command's options describe. It does nothing unless a
     * command overrides it.
     * <p>
     * PicoCLI calls it while it builds a command line around the command, after the command was
     * built and its options were read, so an override may use {@link #options()}. It is never
     * called from a constructor.
     *
     * @param spec the command as PicoCLI built it, to which the override adds
     */
    protected void completeSpec(CommandSpec spec) {
        // A command whose annotations say everything adds nothing
    }

    /**
     * Returns the options of the command, as they were read when it was built.
     *
     * @return the options
     */
    protected final O options() {
        return options;
    }

    /**
     * Reads the options of the command again, from the configuration with the given settings laid
     * over it, with the same reader as when the command was built.
     *
     * @param overrides an unresolved configuration that names its settings by their full paths
     * @return the options read from the configuration with the settings laid over it
     * @throws CommandConfigurationException if that configuration cannot be loaded or the options
     *                                       cannot be read from it; the message names the command
     *                                       by its entry
     */
    protected final O optionsWith(Config overrides) {
        return read(context.optionsWith(overrides));
    }

    /**
     * Returns the output for the results of the command.
     *
     * @return PicoCLI's output of the command
     */
    protected final PrintWriter out() {
        return spec.commandLine().getOut();
    }

    /**
     * Returns the output for the errors of the command.
     *
     * @return PicoCLI's error output of the command
     */
    protected final PrintWriter err() {
        return spec.commandLine().getErr();
    }

    /**
     * Returns the path of the command's options in the configuration, as the configuration library
     * writes a path. A command uses it only to let a setting it lays over the configuration through
     * {@link #optionsWith(Config)} refer to a place in its own options, as a substitution.
     *
     * @return the path of the options of the command's entry
     */
    protected final String optionsPath() {
        return context.optionsPath();
    }

    /**
     * Tells whether the console is read by people, or by a machine that reads the log as JSON.
     *
     * @return {@code true} if people read the console
     */
    protected final boolean consoleReadByPeople() {
        return context.consoleReadByPeople();
    }

    /**
     * Creates the report of a wrong call of the command, which PicoCLI answers with the message,
     * the usage of the command and exit code 2. The command throws it.
     *
     * @param message what is wrong with the call
     * @return the exception to throw
     */
    protected final CommandLine.ParameterException wrongCall(String message) {
        return new CommandLine.ParameterException(spec.commandLine(), message);
    }

    private O read(Config optionsToRead) {
        try {
            return reader.apply(owner, optionsToRead);
        } catch (IllegalArgumentException e) {
            throw new CommandConfigurationException(e.getMessage(), e);
        } catch (ConfigException e) {
            throw new CommandConfigurationException(owner + ": " + e.getMessage(), e);
        }
    }
}
