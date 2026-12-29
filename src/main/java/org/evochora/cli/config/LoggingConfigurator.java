package org.evochora.cli.config;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.evochora.cli.console.ConsoleEncoder;
import org.evochora.util.ConfigReader;
import org.slf4j.LoggerFactory;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigUtil;
import com.typesafe.config.ConfigValueType;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.util.ContextInitializer;
import ch.qos.logback.core.Appender;
import ch.qos.logback.core.CoreConstants;
import ch.qos.logback.core.OutputStreamAppender;
import ch.qos.logback.core.joran.spi.JoranException;
import ch.qos.logback.core.model.AppenderModel;
import ch.qos.logback.core.model.Model;

/**
 * Sets up the logging from the block {@code logging} of the configuration, whose one owner it is.
 * <p>
 * The block holds the format of the log, the level of every logger that has none of its own, and the
 * levels of single loggers by their names. Its defaults and their explanation stand in
 * {@code reference.conf}. A format is an appender of the Logback configuration and has its name, so
 * which formats there are is written in that file alone.
 * <p>
 * A set-up reads the whole block first, so that a fault in it leaves the logging as it is. Then it
 * resets Logback and lets it configure itself from the file it finds, as at the start of the JVM:
 * the format selects the appender while the file is read, and the reset takes every level away. The
 * levels of the block are therefore set last.
 * <p>
 * An instance belongs to one call of the command line and knows the block it set the logging up
 * from. The logging itself is one for the whole JVM.
 * <p>
 * <strong>Thread Safety:</strong> not thread-safe; the thread that starts the call uses it alone.
 */
public final class LoggingConfigurator {

    private static final org.slf4j.Logger LOGGER = LoggerFactory.getLogger(LoggingConfigurator.class);

    /** The name the messages give the block. */
    private static final String OWNER = "Logging";

    /** The property of the Logback context by which the root logger of {@code logback.xml} selects its appender. */
    private static final String APPENDER_PROPERTY = "evochora.logging.format";

    /** The block the logging is set up from; {@code null} before the first set-up. */
    private Config inForce;

    /**
     * Sets the logging up from a block {@code logging}, unless this configurator set it up from an
     * equal block last.
     *
     * @param block the block {@code logging} of a resolved configuration; must not be null
     * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, unknown or
     *         not valid; the message names the setting, and the logging stays as it is
     */
    public void configure(final Config block) {
        if (block.equals(inForce)) {
            return;
        }
        final Settings settings = new Settings(ConfigReader.named(OWNER, block, Settings.KEYS));
        apply(settings);
        this.inForce = block;
        LOGGER.debug("Logging set up: format={}, default-level={}, levels={}",
            settings.format, settings.defaultLevel, settings.levels);
    }

    /**
     * Tells whether the log is written for people, which it is where the appender in force fits its
     * lines to the console with a {@link ConsoleEncoder}.
     *
     * @return {@code true} if an appender of the root logger writes with a {@link ConsoleEncoder}
     */
    public boolean isWrittenForPeople() {
        final LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
        final Iterator<Appender<ILoggingEvent>> appenders =
            context.getLogger(Logger.ROOT_LOGGER_NAME).iteratorForAppenders();
        while (appenders.hasNext()) {
            if (appenders.next() instanceof OutputStreamAppender<ILoggingEvent> console
                    && console.getEncoder() instanceof ConsoleEncoder) {
                return true;
            }
        }
        return false;
    }

    private static void apply(final Settings settings) {
        final LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
        context.reset();
        context.putProperty(APPENDER_PROPERTY, settings.format);
        try {
            new ContextInitializer(context).autoConfig();
        } catch (final JoranException e) {
            throw new IllegalStateException("Logback cannot be configured", e);
        }
        context.getLogger(Logger.ROOT_LOGGER_NAME).setLevel(settings.defaultLevel);
        settings.levels.forEach((name, level) -> context.getLogger(name).setLevel(level));
    }

    /**
     * The formats of the log: the names of the appenders in the configuration Logback was set up
     * from, in the order of the file. Logback instantiates only the appender the root logger refers
     * to, so the others are known by the model of the file alone.
     */
    private static List<String> formats() {
        final Model file = (Model) ((LoggerContext) LoggerFactory.getILoggerFactory())
            .getObject(CoreConstants.SAFE_JORAN_CONFIGURATION);
        if (file == null) {
            throw new IllegalStateException("Logback is not set up from a configuration file it could read");
        }
        return file.getSubModels().stream()
            .filter(AppenderModel.class::isInstance)
            .map(appender -> ((AppenderModel) appender).getName())
            .toList();
    }

    /** The settings of the block {@code logging}. */
    private static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
        private static final String FORMAT = KEYS.add("format");
        private static final String DEFAULT_LEVEL = KEYS.add("default-level");
        private static final String LEVELS = KEYS.add("levels");

        /** The name of the appender that writes the format, as the Logback configuration writes it. */
        private final String format;
        private final Level defaultLevel;

        /** The levels of single loggers by the names of the loggers, in alphabetical order; empty without the block. */
        private final Map<String, Level> levels = new LinkedHashMap<>();

        private Settings(final ConfigReader reader) {
            final String formatText = reader.requiredString(FORMAT);
            final List<String> formats = formats();
            this.format = formats.stream().filter(name -> name.equalsIgnoreCase(formatText)).findFirst()
                .orElseThrow(() -> reader.invalid(FORMAT,
                    "must be one of " + String.join(", ", formats) + ", but was \"" + formatText + "\""));
            this.defaultLevel = level(reader, DEFAULT_LEVEL);
            for (final String logger : reader.optionalEntryNames(LEVELS).orElse(List.of())) {
                final String key = ConfigUtil.joinPath(LEVELS, logger);
                if (reader.optionalValue(key).filter(value -> value.valueType() == ConfigValueType.OBJECT).isPresent()) {
                    throw reader.invalid(key, "must be a level, but was a block: the name of a logger is one key"
                        + " in quotes, set in the configuration file or with --set");
                }
                levels.put(logger, level(reader, key));
            }
        }

        private static Level level(final ConfigReader reader, final String key) {
            final String text = reader.requiredString(key);
            final Level level = Level.toLevel(text, null);
            if (level == null) {
                throw reader.invalid(key,
                    "must be OFF, ERROR, WARN, INFO, DEBUG, TRACE or ALL, but was \"" + text + "\"");
            }
            return level;
        }
    }
}
