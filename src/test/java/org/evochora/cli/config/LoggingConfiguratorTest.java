package org.evochora.cli.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.evochora.junit.extensions.logging.TestLogging;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.core.ConsoleAppender;

/**
 * What {@link LoggingConfigurator} accepts in the block {@code logging} and what it applies to
 * Logback. The logging of the tests is restored after each test.
 */
@Tag("unit")
class LoggingConfiguratorTest {

    private static final String VALID = """
        format = PLAIN
        default-level = INFO
        levels {}
        """;

    private static final String LEVELS = "OFF, ERROR, WARN, INFO, DEBUG, TRACE or ALL";

    private final LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
    private final LoggingConfigurator configurator = new LoggingConfigurator();

    @AfterEach
    void restoreTheLogging() {
        TestLogging.restore();
    }

    /** The block of {@link #VALID} with the given settings laid over it. */
    private static Config block(String settings) {
        return ConfigFactory.parseString(settings).withFallback(ConfigFactory.parseString(VALID));
    }

    private String appender() {
        return context.getProperty("evochora.logging.format");
    }

    private Level level(String logger) {
        return context.getLogger(logger).getLevel();
    }

    @ParameterizedTest
    @CsvSource({"PLAIN, PLAIN, true", "detailed, DETAILED, true", "JSON, JSON, false", "Json, JSON, false"})
    void theFormatSelectsTheAppenderInAnyCase(String format, String appender, boolean writtenForPeople) {
        TestLogging.use("logback.xml");

        configurator.configure(block("format = " + format));

        assertThat(appender()).isEqualTo(appender);
        assertThat(context.getLogger(Logger.ROOT_LOGGER_NAME).getAppender(appender)).isNotNull();
        assertThat(configurator.isWrittenForPeople()).isEqualTo(writtenForPeople);
    }

    /** The appenders of the Logback configuration are the formats, whatever their names and their number. */
    @Test
    void theFormatsAreTheAppendersOfTheLogbackConfigurationInForce() {
        TestLogging.use("org/evochora/cli/config/two-formats.xml");

        configurator.configure(block("format = chalk"));
        assertThat(appender()).isEqualTo("Chalk");
        assertThat(configurator.isWrittenForPeople()).isTrue();

        configurator.configure(block("format = Slate"));
        assertThat(appender()).isEqualTo("Slate");
        assertThat(configurator.isWrittenForPeople()).isFalse();

        assertRejected("format = PLAIN", "Logging: setting 'format' must be one of Chalk, Slate, but was \"PLAIN\"");
        assertThat(appender()).as("the logging as it stood").isEqualTo("Slate");
    }

    @Test
    void theLevelsAreThoseOfTheBlock() {
        configurator.configure(block("""
            default-level = error
            levels { "org.evochora.test" = DEBUG, "org.evochora.other" = off }
            """));

        assertThat(level(Logger.ROOT_LOGGER_NAME)).isEqualTo(Level.ERROR);
        assertThat(level("org.evochora.test")).isEqualTo(Level.DEBUG);
        assertThat(level("org.evochora.other")).isEqualTo(Level.OFF);
    }

    @Test
    void withoutLevelsEveryLoggerHasTheDefaultLevel() {
        configurator.configure(block("levels { \"org.evochora.test\" = DEBUG }"));
        configurator.configure(block("default-level = ERROR, levels = null"));

        assertThat(level(Logger.ROOT_LOGGER_NAME)).isEqualTo(Level.ERROR);
        assertThat(level("org.evochora.test")).isNull();
    }

    @Test
    void aSecondBlockReplacesEverySettingOfTheFirst() {
        TestLogging.use("logback.xml");
        configurator.configure(block("format = JSON, levels { \"org.evochora.test\" = DEBUG }"));
        configurator.configure(block("default-level = DEBUG"));

        assertThat(appender()).isEqualTo("PLAIN");
        assertThat(level(Logger.ROOT_LOGGER_NAME)).isEqualTo(Level.DEBUG);
        assertThat(level("org.evochora.test")).isNull();
    }

    @Test
    void anEqualBlockIsNotAppliedAgain() {
        configurator.configure(block("default-level = DEBUG"));
        context.getLogger(Logger.ROOT_LOGGER_NAME).setLevel(Level.ERROR);

        configurator.configure(block("default-level = DEBUG"));

        assertThat(level(Logger.ROOT_LOGGER_NAME)).isEqualTo(Level.ERROR);
    }

    /** Logback finds {@code logback-test.xml} before {@code logback.xml}; it offers one format. */
    @Test
    void theTestsStayOnTheirOwnLogbackConfiguration() {
        configurator.configure(block(""));

        assertRejected("format = JSON", "Logging: setting 'format' must be one of PLAIN, but was \"JSON\"");
        assertThat(context.getLogger(Logger.ROOT_LOGGER_NAME).getAppender("PLAIN"))
            .isInstanceOfSatisfying(ConsoleAppender.class, console -> assertThat(console.getTarget()).isEqualTo("System.out"));
    }

    @Test
    void aFaultLeavesTheLoggingAsItIs() {
        TestLogging.use("logback.xml");
        configurator.configure(block("format = JSON, levels { \"org.evochora.test\" = DEBUG }"));

        assertThatThrownBy(() -> configurator.configure(block("levels { \"org.evochora.test\" = DEBG }")))
            .isInstanceOf(InvalidConfigurationException.class);

        assertThat(appender()).isEqualTo("JSON");
        assertThat(configurator.isWrittenForPeople()).isFalse();
        assertThat(level("org.evochora.test")).isEqualTo(Level.DEBUG);
    }

    @Test
    void everyFaultNamesTheSetting() {
        assertRejected("defaultlevel = DEBUG",
            "Logging: unknown setting 'defaultlevel'. Known settings: default-level, format, levels");
        assertRejected("format = PLAN", "Logging: setting 'format' must be one of PLAIN, but was \"PLAN\"");
        assertRejected("format = null", "Logging: setting 'format' is missing");
        assertRejected("default-level = DEBG",
            "Logging: setting 'default-level' must be " + LEVELS + ", but was \"DEBG\"");
        assertRejected("default-level = null", "Logging: setting 'default-level' is missing");
        assertRejected("levels = DEBUG", "Logging: setting 'levels' must be a block of named entries, but was \"DEBUG\"");
        assertRejected("levels { \"org.evochora.cli\" = DEBG }",
            "Logging: setting 'levels.\"org.evochora.cli\"' must be " + LEVELS + ", but was \"DEBG\"");
        assertRejected("levels { org.evochora.cli = DEBUG }",
            "Logging: setting 'levels.org' must be a level, but was a block: the name of a logger is one key in quotes, "
                + "set in the configuration file or with --set");
    }

    private void assertRejected(String settings, String message) {
        assertThatThrownBy(() -> configurator.configure(block(settings)))
            .isInstanceOf(InvalidConfigurationException.class).hasMessage(message);
    }
}
