package org.evochora.cli.commands;

import java.io.PrintWriter;
import java.util.function.BiFunction;

import org.evochora.cli.spi.CommandConfigurationException;
import org.evochora.cli.spi.ICommand;
import org.evochora.cli.spi.ICommandContext;
import org.evochora.util.InvalidConfigurationException;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigException;

import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Spec;

/**
 * The base of a command of the command line: it reads the command's settings when the command is
 * built, and offers the command its outputs and the way to report a wrong call.
 * <p>
 * The settings are read at once, by the reader of the command's settings class, with the owner
 * {@code Command '<name of the entry>'}, so that a fault in them is found when the command line
 * starts and not first when the command is carried out. A fault the reader reports, an
 * {@link InvalidConfigurationException} whose message names that owner or a {@link ConfigException},
 * is turned into a {@link CommandConfigurationException} whose message names the command by its entry.
 * <p>
 * The base knows no setting of any command: what the settings hold is the business of the command's
 * settings class.
 * <p>
 * <strong>Thread Safety:</strong> not thread-safe; a command is built and carried out on one thread.
 * <p>
 * The class carries an empty {@link Command} annotation, which PicoCLI requires of a class whose
 * fields it fills; each command gives its name, help and subcommands with an annotation of its own,
 * and adds what an annotation cannot say through {@link #completeSpec(CommandSpec)}.
 *
 * @param <O> the type of the command's settings
 */
@Command
public abstract class AbstractCommand<O> implements ICommand {

    private final ICommandContext context;
    private final BiFunction<String, Config, O> reader;
    private final String owner;
    private final O settings;

    /** The command as PicoCLI built it, which holds its outputs. */
    private CommandSpec spec;

    /**
     * Creates the command and reads its settings.
     *
     * @param context the context of the command, from which its settings are read
     * @param reader the reader of the command's settings class, which takes the owner the messages
     *               name and the settings; it reports a fault as an
     *               {@link InvalidConfigurationException} whose message names the owner, or as a
     *               {@link ConfigException}
     * @throws CommandConfigurationException if the settings cannot be read; the message names the
     *                                       command by its entry
     */
    protected AbstractCommand(ICommandContext context, BiFunction<String, Config, O> reader) {
        this.context = context;
        this.reader = reader;
        this.owner = "Command '" + context.name() + "'";
        this.settings = read(context.settings());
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
     * such as subcommands and options the command's settings describe. It does nothing unless a
     * command overrides it.
     * <p>
     * PicoCLI calls it while it builds a command line around the command, after the command was
     * built and its settings were read, so an override may use {@link #settings()}. It is never
     * called from a constructor.
     *
     * @param spec the command as PicoCLI built it, to which the override adds
     */
    protected void completeSpec(CommandSpec spec) {
        // A command whose annotations say everything adds nothing
    }

    /**
     * Returns the settings of the command, as they were read when it was built.
     *
     * @return the settings
     */
    protected final O settings() {
        return settings;
    }

    /**
     * Returns what the messages call the command: {@code Command '<name of the entry>'}.
     *
     * @return the kind and the name of the entry
     */
    protected final String owner() {
        return owner;
    }

    /**
     * Reads the settings of the command again, from the configuration with the given overrides laid
     * over it, with the same reader as when the command was built.
     *
     * @param overrides an unresolved configuration that names its settings by their full paths
     * @return the settings read from the configuration with the overrides laid over it
     * @throws CommandConfigurationException if that configuration cannot be loaded or the settings
     *                                       cannot be read from it; the message names the command
     *                                       by its entry
     */
    protected final O settingsWith(Config overrides) {
        return read(context.settingsWith(overrides));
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
     * Returns the path of the command's settings in the configuration, as the configuration library
     * writes a path. A command uses it only to let an override it lays over the configuration
     * through {@link #settingsWith(Config)} refer to a place in its own settings, as a
     * substitution.
     *
     * @return the path of the settings of the command's entry
     */
    protected final String settingsPath() {
        return context.settingsPath();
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

    private O read(Config settingsToRead) {
        try {
            return reader.apply(owner, settingsToRead);
        } catch (InvalidConfigurationException e) {
            throw new CommandConfigurationException(e.getMessage(), e);
        } catch (ConfigException e) {
            throw new CommandConfigurationException(owner + ": " + e.getMessage(), e);
        }
    }
}
