package org.evochora.cli;

import java.io.File;
import java.io.PrintWriter;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Callable;

import org.evochora.cli.config.ConfigLoader;
import org.evochora.cli.config.LoadedConfiguration;
import org.evochora.cli.config.LoggingConfigurator;
import org.evochora.cli.console.Consoles;
import org.evochora.cli.spi.CommandConfigurationException;
import org.evochora.cli.spi.CommandDefinition;
import org.evochora.cli.spi.ICommandContext;
import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigException;
import com.typesafe.config.ConfigFactory;
import com.typesafe.config.ConfigParseOptions;
import com.typesafe.config.ConfigValue;

import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParseResult;
import picocli.CommandLine.Spec;

/**
 * Root command of the {@code evochora} command line tool. Invoked without a command it prints the
 * usage text and returns exit code 0; all actual work is done by the commands it carries.
 * <p>
 * The root command owns the configuration of a call and keeps it to itself. It reads
 * {@code --config} and {@code --set} from the arguments before the name of the command, loads the
 * configuration, applies its logging settings, and hands the block {@code commandline} to the
 * {@link CommandLoader}, which builds the commands its entries name and registers them. Each
 * command receives the context of its entry, through which it reaches its own settings and nothing
 * else of the configuration. The root command names no class of a command.
 * <p>
 * Each {@code --set} is a line of a configuration file. The settings of all of them are laid over
 * every load of the call, above every other source, a later one over an earlier one: over the
 * first load and over every load a command asks for with overrides of its own laid over the
 * configuration, which rank below them.
 * <p>
 * The logging is set up from the Java system property {@code logging.format}, where it is set,
 * before the configuration is loaded, then from the loaded configuration, and again from a
 * configuration a command asks for whose block {@code logging} differs from the one in force.
 * <p>
 * The lines the loading writes, the project directory and the configuration file, are held back
 * until a command is carried out, so that {@code --help} and a call without a command write none of
 * them. {@code --version} given before the name of a command is answered without loading the
 * configuration. Every usage text the command line prints, a wrong call's included, ends with a line
 * that names the configuration file of the call, or says that only the shipped defaults hold.
 * <p>
 * A configuration that cannot be loaded, a fault of the loader, and a
 * {@link CommandConfigurationException} — when the commands are built or while one is carried out —
 * are each reported as one error line without a stack trace, and the call ends with exit code 1.
 */
@Command(
    name = "evochora",
    mixinStandardHelpOptions = true,
    description = {
        "Evochora - Simulation Platform for Digital Evolution Research",
        "",
        "Start a simulation with:",
        "  bin/evochora node run          (Windows: bin\\evochora.bat node run)",
        "It prints the address to open in your browser. Ctrl+C stops it.",
        ""
    },
    footer = {
        "",
        "JVM Options:",
        "  Default heap size is 8 GB. To adjust, set the EVOCHORA_OPTS or JAVA_OPTS",
        "  environment variable before starting:",
        "",
        "    EVOCHORA_OPTS=\"-Xmx16g\" bin/evochora node run",
        "",
        "The User Guide leads through an experiment: docs/USER_GUIDE.md"
    }
)
public class CommandLineInterface implements Callable<Integer> {

    private static final Logger LOGGER = LoggerFactory.getLogger(CommandLineInterface.class);

    /** The block of the configuration the command line reads. */
    private static final String COMMANDLINE_BLOCK = "commandline";

    /** The key of the section of every usage text that names the configuration of the call. */
    private static final String CONFIGURATION_SECTION = "configuration";

    /** The block of the configuration the logging is set up from. */
    private static final String LOGGING_BLOCK = "logging";

    /** The setting that selects the format of the log. */
    private static final String LOGGING_FORMAT = LOGGING_BLOCK + ".format";

    /** The format of the log that a machine reads. */
    private static final String MACHINE_FORMAT = "JSON";

    @Option(
        names = {"-c", "--config"},
        description = "Path to custom configuration file, relative to the working directory (default: config/evochora.conf of the project directory)"
    )
    private File configFile;

    @Option(
        names = "--set",
        paramLabel = "<key>=<value>",
        converter = SettingConverter.class,
        description = "Sets a setting for this call above every other source, as a line of a configuration file, e.g. --set logging.default-level=DEBUG"
    )
    private List<Config> settings = new ArrayList<>();

    /** The command line built around this root command; it prints the usage text of a call without a command. */
    @Spec
    private CommandSpec spec;

    private Config config;

    /** Whether people read the console, by the logging settings in force. */
    private boolean consoleReadByPeople;

    /** The block {@code logging} the logging is set up from; {@code null} where the configuration has none. */
    private ConfigValue loggingInForce;

    /** The configuration file of this call; empty when only the shipped defaults hold. */
    private Optional<Path> configurationFile = Optional.empty();

    /** The lines of the loading, which the reports of faults name. */
    private List<Map.Entry<ConfigLoader.MessageLevel, String>> loadingMessages = List.of();

    /** Whether the lines of the loading are written already. */
    private boolean loadingReported = false;

    @Override
    public Integer call() {
        // Without a command, the usage text is shown
        spec.commandLine().usage(spec.commandLine().getOut());
        return 0;
    }

    /**
     * Entry point of the command line tool. Carries out the call the arguments describe and then
     * terminates the JVM with its exit code, so this method never returns to its caller.
     *
     * @param args the command line arguments in picocli syntax; an empty array prints the usage text
     */
    public static void main(final String[] args) {
        Consoles.install();
        System.exit(execute(Consoles.writerTo(System.out), Consoles.writerTo(System.err), args));
    }

    /**
     * Carries out one call of the command line: reads {@code --config} and {@code --set} from the
     * arguments before the name of the command, sets up the format of the log from the Java system
     * property {@code logging.format} where it is set, loads the configuration with the settings of
     * {@code --set} laid over it, sets up the logging, builds the commands
     * the entries under {@code commandline.commands} name, and carries out the command the
     * arguments select. Every command answers {@code --version}, which its help options offer,
     * with the version the build recorded; given before the name of a command, it is answered
     * without loading the configuration.
     * <p>
     * A configuration that cannot be loaded, a {@code logging.format} the command line does not
     * know, and a {@link CommandConfigurationException}, a fault of the loader of the commands among
     * them, are logged as one error line each and end the call with exit code 1, a call for {@code --help}
     * included. Arguments the command line does not accept, an argument of {@code --set} that is no
     * line of a configuration file or sets nothing among them, end it with exit code 2, as PicoCLI
     * reports them. Any other exception of a command is
     * reported with its stack trace and ends the call with exit code 1.
     *
     * @param out the output the commands write their results to
     * @param err the output the commands write their errors to
     * @param args the command line arguments in picocli syntax; an empty array prints the usage text
     * @return the exit code of the call
     */
    public static int execute(final PrintWriter out, final PrintWriter err, final String... args) {
        final CommandLineInterface cli = new CommandLineInterface();
        final CommandLine root = cli.rootCommandLine(out, err);
        root.setStopAtUnmatched(true);
        final ParseResult beforeTheCommand;
        try {
            beforeTheCommand = root.parseArgs(args);
        } catch (CommandLine.ParameterException e) {
            // Parsed again by execute, which reports the error as for every other call
            return root.execute(args);
        }
        if (beforeTheCommand.isVersionHelpRequested()) {
            return root.execute(args);
        }

        if (!configureFormatFromSystemProperties() || !cli.load() || !cli.configureLogging(cli.config)) {
            return 1;
        }
        final CommandLine commandLine;
        try {
            commandLine = cli.commandLine(out, err);
        } catch (CommandConfigurationException e) {
            LOGGER.error("{} [{}]", e.getMessage(), texts(cli.loadingMessages));
            return 1;
        } catch (RuntimeException | LinkageError e) {
            LOGGER.error("The commands of the command line cannot be built [{}]", texts(cli.loadingMessages), e);
            return 1;
        }
        return commandLine.execute(args);
    }

    /**
     * Creates a command line of this root command alone, without the commands, answering
     * {@code --version} and writing to the given outputs.
     */
    private CommandLine rootCommandLine(final PrintWriter out, final PrintWriter err) {
        final CommandLine commandLine = new CommandLine(this);
        commandLine.setCommandName("evochora");
        commandLine.getCommandSpec().versionProvider(new BuildVersionProvider());
        commandLine.setOut(out);
        commandLine.setErr(err);
        return commandLine;
    }

    /**
     * Builds the command line with the commands of the loaded configuration.
     *
     * @throws CommandConfigurationException if the configuration has no block {@code commandline}, the
     *                                       loader finds a fault in it or a command one in its settings
     */
    private CommandLine commandLine(final PrintWriter out, final PrintWriter err) {
        final CommandLine commandLine = new CommandLine(this);
        commandLine.setCommandName("evochora");
        new CommandLoader(commandlineBlock(config), this::context).registerCommands(commandLine);
        commandLine.setCaseInsensitiveEnumValuesAllowed(true);
        answerVersion(commandLine, new BuildVersionProvider());
        nameTheConfiguration(commandLine, configurationLine());
        commandLine.setOut(out);
        commandLine.setErr(err);
        commandLine.setExecutionStrategy(this::carryOut);
        commandLine.setExecutionExceptionHandler((failure, failedCommand, parseResult) -> handleFailure(failure));
        return commandLine;
    }

    /**
     * Ends the usage text of a command and of every command below it with the line that names the
     * configuration of this call, after a blank line and after the footer the command has.
     * <p>
     * The line is a section of its own after the footer, which PicoCLI prints as it stands: a line
     * of the footer would be wrapped at the width of the usage text, and a long path would be
     * broken in two.
     */
    private static void nameTheConfiguration(final CommandLine command, final String line) {
        final CommandLine.Model.UsageMessageSpec usage = command.getCommandSpec().usageMessage();
        final List<String> sections = new ArrayList<>(usage.sectionKeys());
        sections.add(CONFIGURATION_SECTION);
        usage.sectionKeys(sections);
        final Map<String, CommandLine.IHelpSectionRenderer> renderers = new LinkedHashMap<>(usage.sectionMap());
        renderers.put(CONFIGURATION_SECTION, help -> System.lineSeparator() + line + System.lineSeparator());
        usage.sectionMap(renderers);
        command.getSubcommands().values().forEach(subcommand -> nameTheConfiguration(subcommand, line));
    }

    /** The line that names the configuration of this call in every usage text. */
    private String configurationLine() {
        return configurationFile
            .map(file -> "Configuration: " + file)
            .orElse("Configuration: none, the shipped defaults hold");
    }

    private static void answerVersion(final CommandLine command, final CommandLine.IVersionProvider provider) {
        command.getCommandSpec().versionProvider(provider);
        command.getSubcommands().values().forEach(subcommand -> answerVersion(subcommand, provider));
    }

    /**
     * Returns the block {@code commandline} of a configuration.
     *
     * @throws CommandConfigurationException if the configuration has no block {@code commandline}
     */
    private static Config commandlineBlock(final Config configuration) {
        try {
            return ConfigReader.namedWithoutKeyCheck("Configuration", configuration).freeBlock(COMMANDLINE_BLOCK);
        } catch (InvalidConfigurationException e) {
            throw new CommandConfigurationException(e.getMessage(), e);
        }
    }

    /** The context of the command of an entry. */
    private ICommandContext context(final String name, final Config settings) {
        return new CommandContext(name, settings, COMMANDLINE_BLOCK + "." + CommandLoader.settingsPathOf(name),
            overrides -> reloadSettings(name, overrides), () -> consoleReadByPeople);
    }

    /**
     * Carries out a parsed call: shows a help that was asked for, and otherwise writes the lines of
     * the loading if a command is carried out, then carries the last command of the call out. A
     * command is carried out when the last command of the call has no subcommands and is not
     * {@code help}; the root and a group called without a subcommand show their usage.
     */
    private int carryOut(final ParseResult parseResult) {
        final Integer helpExitCode = CommandLine.executeHelpRequest(parseResult);
        if (helpExitCode != null) {
            return helpExitCode;
        }
        final List<CommandLine> commands = parseResult.asCommandLineList();
        final CommandLine last = commands.get(commands.size() - 1);
        if (last.getSubcommands().isEmpty() && !(last.getCommand() instanceof CommandLine.HelpCommand)) {
            reportLoading();
        }
        return new CommandLine.RunLast().execute(parseResult);
    }

    /**
     * Reports a {@link CommandConfigurationException} of a command as one error line and ends the
     * call with exit code 1. Any other exception is left to PicoCLI, which reports it with its
     * stack trace.
     */
    private int handleFailure(final Exception failure) throws Exception {
        if (failure instanceof CommandConfigurationException) {
            LOGGER.error("{} [{}]", failure.getMessage(), texts(loadingMessages));
            return 1;
        }
        throw failure;
    }

    /**
     * Loads the configuration of this call and keeps the lines of the loading until a command is
     * carried out. A configuration that cannot be loaded is logged as one line, and the line names
     * what the loader had found up to then.
     *
     * @return whether the configuration was loaded
     */
    private boolean load() {
        final List<Map.Entry<ConfigLoader.MessageLevel, String>> messages = new ArrayList<>();
        try {
            final LoadedConfiguration loaded = resolve(ConfigFactory.empty(), messages);
            this.config = loaded.config();
            this.configurationFile = loaded.file();
        } catch (IllegalArgumentException e) {
            LOGGER.error("{} [{}]", e.getMessage(), texts(messages));
            return false;
        } catch (ConfigException e) {
            LOGGER.error("Failed to load or parse configuration: {} [{}]", e.getMessage(), texts(messages));
            return false;
        }
        this.loadingMessages = messages;
        return true;
    }

    /**
     * Resolves the configuration of this call with the given overrides laid over it, and the
     * settings of {@code --set} over both, a later one over an earlier one.
     *
     * @throws IllegalArgumentException if a named configuration file does not exist
     * @throws ConfigException if the configuration cannot be parsed or resolved
     */
    private LoadedConfiguration resolve(final Config overrides,
                                        final List<Map.Entry<ConfigLoader.MessageLevel, String>> messages) {
        Config layered = overrides;
        for (final Config setting : settings) {
            layered = setting.withFallback(layered);
        }
        return ConfigLoader.resolve(this.configFile, layered,
                (level, message) -> messages.add(Map.entry(level, message)));
    }

    /**
     * Writes the lines of the loading once. The project directory and the configuration file are
     * written at INFO, how the loader found them at DEBUG, and a missing configuration file at WARN.
     */
    private void reportLoading() {
        if (loadingReported) {
            return;
        }
        for (final Map.Entry<ConfigLoader.MessageLevel, String> message : loadingMessages) {
            switch (message.getKey()) {
                case INFO -> LOGGER.info(message.getValue());
                case DEBUG -> LOGGER.debug(message.getValue());
                case WARN -> LOGGER.warn(message.getValue());
            }
        }
        loadingReported = true;
    }

    /**
     * Loads the configuration of this call again with the given overrides laid over it and returns
     * the settings of one command's entry from it. The lines of this loading are not written, since
     * it finds the same project directory and file. Where the block {@code logging} of that
     * configuration differs from the one in force, the logging is set up again from it.
     *
     * @param name the name of the command's entry under {@code commandline.commands}
     * @param overrides an unresolved configuration placed above every other source but the
     *                  settings of {@code --set}
     * @return the settings of the entry in the configuration with the overrides laid over it
     * @throws CommandConfigurationException if that configuration cannot be loaded, names a
     *                                       {@code logging.format} the command line does not know,
     *                                       or holds no readable entry of the command; the message
     *                                       names it
     */
    private Config reloadSettings(final String name, final Config overrides) {
        final Config reloaded;
        try {
            reloaded = resolve(overrides, new ArrayList<>()).config();
        } catch (IllegalArgumentException | ConfigException e) {
            throw new CommandConfigurationException(CommandDefinition.Settings.ownerOf(name)
                + ": the configuration with the overrides laid over it cannot be loaded: " + e.getMessage(), e);
        }
        if (!Objects.equals(reloaded.root().get(LOGGING_BLOCK), loggingInForce)) {
            try {
                setUpLogging(reloaded);
            } catch (IllegalArgumentException e) {
                throw new CommandConfigurationException(CommandDefinition.Settings.ownerOf(name)
                    + ": the configuration with the overrides laid over it cannot be loaded: " + e.getMessage(), e);
            }
        }
        try {
            return CommandLoader.settingsOf(commandlineBlock(reloaded), name);
        } catch (CommandConfigurationException e) {
            throw new CommandConfigurationException(CommandDefinition.Settings.ownerOf(name)
                + ": the configuration with the overrides laid over it holds no readable entry of the command: "
                + e.getMessage(), e);
        }
    }

    private static String texts(final List<Map.Entry<ConfigLoader.MessageLevel, String>> messages) {
        return String.join("; ", messages.stream().map(Map.Entry::getValue).toList());
    }

    /**
     * Sets the format of the log up from the Java system property {@code logging.format}, where it
     * is set, before the configuration is loaded, so that a configuration that cannot be loaded is
     * reported in that format too. A format the command line does not know is logged as one line.
     *
     * @return whether the format is set up or the system property is not set
     */
    private static boolean configureFormatFromSystemProperties() {
        final String format = System.getProperty(LOGGING_FORMAT);
        if (format == null) {
            return true;
        }
        try {
            setUpFormat(format);
        } catch (IllegalArgumentException e) {
            LOGGER.error(e.getMessage());
            return false;
        }
        return true;
    }

    /**
     * Applies the logging settings of a configuration and keeps its block {@code logging} as the
     * one in force. A {@code logging.format} the command line does not know is logged as one line.
     *
     * @param configuration the configuration whose logging settings are applied
     * @return whether the logging settings could be applied
     */
    private boolean configureLogging(final Config configuration) {
        try {
            setUpLogging(configuration);
        } catch (IllegalArgumentException e) {
            LOGGER.error(e.getMessage());
            return false;
        }
        return true;
    }

    /**
     * Applies the logging settings of a configuration, keeps its block {@code logging} as the one
     * in force, and answers from it whether people read the console.
     *
     * @param configuration the configuration whose logging settings are applied
     * @throws IllegalArgumentException if {@code logging.format} names a format the command line
     *                                  does not know; nothing is applied then
     */
    private void setUpLogging(final Config configuration) {
        if (configuration.hasPath(LOGGING_FORMAT)) {
            setUpFormat(configuration.getString(LOGGING_FORMAT));
        }
        LoggingConfigurator.configure(configuration);
        this.loggingInForce = configuration.root().get(LOGGING_BLOCK);
        this.consoleReadByPeople = !(configuration.hasPath(LOGGING_FORMAT)
            && MACHINE_FORMAT.equalsIgnoreCase(configuration.getString(LOGGING_FORMAT)));
    }

    /**
     * Sets up the appender of the given format of the log.
     *
     * @param format the value of {@code logging.format}
     * @throws IllegalArgumentException if the format is none the command line knows; nothing is
     *                                  set up then
     */
    private static void setUpFormat(final String format) {
        System.setProperty("evochora.logging.format", LoggingConfigurator.appenderFor(format));
        reconfigureLogback();
    }

    private static void reconfigureLogback() {
        try {
            ch.qos.logback.classic.LoggerContext context = (ch.qos.logback.classic.LoggerContext) LoggerFactory.getILoggerFactory();
            ch.qos.logback.classic.joran.JoranConfigurator configurator = new ch.qos.logback.classic.joran.JoranConfigurator();
            configurator.setContext(context);
            context.reset();
            java.net.URL configUrl = CommandLineInterface.class.getClassLoader().getResource("logback.xml");
            if (configUrl != null) {
                configurator.doConfigure(configUrl);
            }
        } catch (Exception e) {
            System.err.println("Failed to reconfigure Logback: " + e.getMessage());
        }
    }

    /**
     * Reads the argument of {@code --set} as a line of a configuration file, whose origin is the
     * argument as the call gave it.
     */
    private static final class SettingConverter implements CommandLine.ITypeConverter<Config> {

        /**
         * Parses one argument of {@code --set}.
         *
         * @param argument the argument, such as {@code shared.run.recording=${shared.presets.recordings.dense}}
         * @return the setting, unresolved
         * @throws CommandLine.TypeConversionException if the argument is no line of a configuration
         *                                             file or sets nothing; the message names the
         *                                             argument
         */
        @Override
        public Config convert(final String argument) {
            final Config setting;
            try {
                setting = ConfigFactory.parseString(argument,
                    ConfigParseOptions.defaults().setOriginDescription("--set " + argument));
            } catch (ConfigException e) {
                throw new CommandLine.TypeConversionException("'" + argument
                    + "' is no line of a configuration file: " + e.getMessage());
            }
            if (setting.root().isEmpty()) {
                throw new CommandLine.TypeConversionException("'" + argument + "' sets nothing");
            }
            return setting;
        }
    }
}
