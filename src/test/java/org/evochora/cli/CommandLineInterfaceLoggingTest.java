package org.evochora.cli;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.evochora.cli.config.ConfigLoader;
import org.evochora.junit.extensions.logging.ExpectLog;
import org.evochora.junit.extensions.logging.LogLevel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.typesafe.config.ConfigFactory;

/**
 * From which source a call of the command line takes the settings of its logging, when it sets the
 * logging up, and how it reports a fault in them.
 * <p>
 * The configurator writes a line at DEBUG each time it sets the logging up, which names the
 * settings it applied; the tests give its logger that level.
 */
@Tag("integration")
class CommandLineInterfaceLoggingTest {

    private static final String CONFIGURATOR = "org.evochora.cli.config.LoggingConfigurator";
    private static final String SHOW_SET_UPS = "logging.levels.\"" + CONFIGURATOR + "\" = DEBUG";
    private static final String FORMAT_PROPERTY = "logging.format";
    private static final String LEVEL_PROPERTY = "logging.default-level";
    private static final String LOGGER_PROPERTY = "logging.levels." + CONFIGURATOR;

    @TempDir
    Path dir;

    /** reference.conf resolves its paths against the project directory, which the loader sets at startup. */
    @BeforeEach
    void setProjectDirectory() {
        System.setProperty(ConfigLoader.HOME_KEY, dir.toString());
        ConfigFactory.invalidateCaches();
    }

    @AfterEach
    void clearSystemProperties() {
        System.clearProperty(ConfigLoader.HOME_KEY);
        System.clearProperty(FORMAT_PROPERTY);
        System.clearProperty(LEVEL_PROPERTY);
        System.clearProperty(LOGGER_PROPERTY);
        ConfigFactory.invalidateCaches();
    }

    /** Writes a configuration whose one command is the probe, with the given further lines. */
    private String configuration(String lines) throws IOException {
        return Files.writeString(dir.resolve("experiment.conf"), """
            commandline {
              commands = null
              commands { probe { class-name = "%s", settings { greeting = hello } } }
              help-order = [probe]
            }
            %s
            """.formatted(ProbeCommand.class.getName(), lines)).toString();
    }

    /** The format and the default level the logging was set up with, one text for each set-up, as far as the level of the configurator shows them. */
    private static List<String> setUps(CliCall call) {
        assertThat(call.exitCode()).as(call.all()).isZero();
        return call.messages().stream()
            .filter(message -> message.startsWith("Logging set up: "))
            .map(message -> message.substring("Logging set up: ".length(), message.indexOf(", levels=")))
            .toList();
    }

    @Test
    void anOrdinaryCallSetsTheLoggingUpOnce() throws IOException {
        String file = configuration("logging { format = PLAIN, default-level = INFO }");

        assertThat(setUps(CliCall.of("-c", file, "--set", SHOW_SET_UPS, "probe")))
            .containsExactly("format=PLAIN, default-level=INFO");
    }

    @Test
    void aFileThatChangesTheLoggingSetsItUpAgain() throws IOException {
        String file = configuration("logging.default-level = ERROR");

        assertThat(setUps(CliCall.of("-c", file, "--set", SHOW_SET_UPS, "probe")))
            .containsExactly("format=PLAIN, default-level=INFO", "format=PLAIN, default-level=ERROR");
    }

    /** Each source ranks above the one before it: the file, a system property, the overrides of a command, {@code --set}. */
    @Test
    void aStrongerSourceReplacesTheFormatOfAWeakerOne() throws IOException {
        String file = configuration("logging.format = DETAILED\n" + SHOW_SET_UPS);

        assertThat(setUps(CliCall.onTheShippedLogging("-c", file, "probe"))).last()
            .isEqualTo("format=DETAILED, default-level=INFO");

        System.setProperty(FORMAT_PROPERTY, "JSON");
        ConfigFactory.invalidateCaches();
        assertThat(setUps(CliCall.onTheShippedLogging("-c", file, "probe"))).last()
            .isEqualTo("format=JSON, default-level=INFO");
        assertThat(setUps(CliCall.onTheShippedLogging("-c", file, "probe", "--override", "logging.format = PLAIN")))
            .containsExactly("format=JSON, default-level=INFO", "format=PLAIN, default-level=INFO");
        assertThat(setUps(CliCall.onTheShippedLogging("-c", file, "--set", "logging.format = DETAILED",
            "probe", "--override", "logging.format = PLAIN"))).last().isEqualTo("format=DETAILED, default-level=INFO");
    }

    @Test
    void aSystemPropertySetsTheDefaultLevel() throws IOException {
        System.setProperty(LEVEL_PROPERTY, "ERROR");
        ConfigFactory.invalidateCaches();

        assertThat(setUps(CliCall.of("-c", configuration(SHOW_SET_UPS), "probe")))
            .containsExactly("format=PLAIN, default-level=ERROR");
    }

    /** The library takes every dot in the name of a property for the border between two keys, quotes or not. */
    @Test
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Logging: setting 'levels\\.org' must be a level, .*")
    void aSystemPropertyThatNamesALoggerIsReported() throws IOException {
        System.setProperty(LOGGER_PROPERTY, "DEBUG");
        ConfigFactory.invalidateCaches();

        assertOneError(CliCall.of("-c", configuration(""), "probe"), "Logging: setting 'levels.org' must be a level, but "
            + "was a block: the name of a logger is one key in quotes, set in the configuration file or with --set");
    }

    /** The overrides of a command take effect: they give the configurator the level its line needs. */
    @Test
    void theOverridesOfACommandSetTheLevelOfALogger() throws IOException {
        String file = configuration("");

        assertThat(setUps(CliCall.of("-c", file, "probe", "--override", SHOW_SET_UPS)))
            .containsExactly("format=PLAIN, default-level=INFO");
    }

    /** A setting of {@code --set} may refer to what only the file defines, within the logging and elsewhere. */
    @Test
    void setMayReferToWhatTheFileDefines() throws IOException {
        String file = configuration("my { level = ERROR, recording = ${shared.presets.recordings.dense} }");

        assertThat(setUps(CliCall.of("-c", file, "--set", SHOW_SET_UPS,
            "--set", "shared.run.recording=${my.recording}", "probe"))).containsExactly("format=PLAIN, default-level=INFO");
        assertThat(setUps(CliCall.of("-c", file, "--set", SHOW_SET_UPS,
            "--set", "logging.default-level=${my.level}", "probe"))).containsExactly("format=PLAIN, default-level=ERROR");
    }

    @Test
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Failed to load or parse configuration: .*my\\.format.*")
    void aReferenceNothingDefinesIsReportedByTheLoading() throws IOException {
        CliCall call = CliCall.of("-c", configuration(""), "--set", "logging.format=${my.format}", "probe");

        assertOneError(call, "Failed to load or parse configuration: ");
        assertThat(call.faults().get(0).message()).contains("Could not resolve substitution to a value: ${my.format}");
    }

    @Test
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Logging: setting 'default-level' must be .*")
    void aFaultInSetIsReportedBeforeTheFileIsRead() {
        CliCall call = CliCall.of("-c", dir.resolve("missing.conf").toString(),
            "--set", "logging.default-level=DEBG", "probe");

        assertOneError(call, "Logging: setting 'default-level' must be OFF, ERROR, WARN, INFO, DEBUG, TRACE or ALL, but was \"DEBG\"");
    }

    @Test
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Logging: unknown setting 'defaultlevel'.*")
    void aFaultInTheFileIsReportedWithItsPlace() throws IOException {
        String file = Files.writeString(dir.resolve("broken.conf"), "logging {\n  defaultlevel = DEBUG\n}\n").toString();

        CliCall call = CliCall.onTheShippedLogging("-c", file, "--set", "logging.format=JSON", "probe");

        assertOneError(call, "Logging: unknown setting 'defaultlevel'. Known settings: default-level, format, levels ("
            + file + ": 2)");
        assertThat(call.faults().get(0).appender()).as("the logging as it stood").isEqualTo("JSON");
    }

    @Test
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Configuration: setting 'logging' is missing")
    void aMissingBlockIsReported() throws IOException {
        assertOneError(CliCall.of("-c", configuration("logging = null"), "probe"), "Configuration: setting 'logging' is missing");
    }

    @Test
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Command 'probe': the configuration with the overrides .*")
    void aFaultInTheOverridesOfACommandNamesTheCommand() throws IOException {
        CliCall call = CliCall.of("-c", configuration(""), "probe", "--override", "logging.format = PLAN");

        assertOneError(call, "Command 'probe': the configuration with the overrides laid over it cannot be loaded: "
            + "Logging: setting 'format' must be one of PLAIN, but was \"PLAN\"");
        assertThat(call.out()).isEqualTo("greeting=hello" + System.lineSeparator());
    }

    private static void assertOneError(CliCall call, String beginning) {
        assertThat(call.exitCode()).isEqualTo(1);
        assertThat(call.faults()).as(call.all()).singleElement().satisfies(fault -> {
            assertThat(fault.message()).startsWith(beginning).hasLineCount(1);
            assertThat(fault.thrown()).isNull();
        });
    }
}
