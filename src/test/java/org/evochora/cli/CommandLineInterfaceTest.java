package org.evochora.cli;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.evochora.BuildInfo;
import org.evochora.cli.config.ConfigLoader;
import org.evochora.junit.extensions.logging.ExpectLog;
import org.evochora.junit.extensions.logging.LogLevel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.typesafe.config.ConfigFactory;

import ch.qos.logback.classic.Level;

import picocli.CommandLine;

/**
 * Tests of the root command: how it answers {@code --version}, when it writes the lines of the
 * loading, how it reports a fault of a command, how it lays {@code --set} over every load, and when
 * it sets the logging up again.
 * <p>
 * Each test writes its configuration file into a temporary directory. The file replaces the shipped
 * commands by {@link ProbeCommand} and {@link ProbeGroup}, so that nothing of a shipped command takes
 * part.
 */
@Tag("integration")
public class CommandLineInterfaceTest {

    @TempDir
    Path dir;

    /**
     * reference.conf resolves its paths against the project directory, which the loader sets at
     * startup.
     */
    @BeforeEach
    void setProjectDirectory() {
        System.setProperty(ConfigLoader.HOME_KEY, dir.toString());
        ConfigFactory.invalidateCaches();
    }

    @AfterEach
    void clearProjectDirectory() {
        System.clearProperty(ConfigLoader.HOME_KEY);
        ConfigFactory.invalidateCaches();
    }

    /**
     * Writes a configuration whose commands are the probe, under the name {@code probe}, with the
     * given settings, and the group, under the name {@code group}, and whose logging writes the lines
     * of the loading.
     *
     * @param probeSettings the settings of the probe, as HOCON
     * @return the file
     */
    private Path configuration(String probeSettings) throws IOException {
        Path file = dir.resolve("experiment.conf");
        Files.writeString(file, """
            logging { format = "PLAIN", levels { "org.evochora.cli.CommandLineInterface" = "INFO" } }
            commandline {
              commands = null
              commands {
                probe { class-name = "%s", settings { %s } }
                group { class-name = "%s", settings { greeting = hi } }
              }
              help-order = [probe, group]
            }
            """.formatted(ProbeCommand.class.getName(), probeSettings, ProbeGroup.class.getName()));
        return file;
    }

    @Test
    public void testCliInitialization() {
        CommandLineInterface cli = new CommandLineInterface();
        CommandLine cmd = new CommandLine(cli);
        assertEquals("evochora", cmd.getCommandName());
    }

    @Test
    public void aSubcommandAnswersVersionWithTheBuildsVersion() throws IOException {
        Path file = configuration("greeting = hello");

        CliCall call = CliCall.of("-c", file.toString(), "group", "member", "--version");

        assertEquals(0, call.exitCode(), call.all());
        assertEquals(expectedVersion(), call.out().strip());
    }

    /** A configuration file that does not exist would end the call with 1, had it been loaded. */
    @Test
    public void theRootAnswersVersionWithoutLoadingTheConfiguration() {
        CliCall call = CliCall.of("-c", dir.resolve("missing.conf").toString(), "--version");

        assertEquals(0, call.exitCode());
        assertEquals(expectedVersion(), call.out().strip());
        assertThat(call.log()).isEmpty();
    }

    private static String expectedVersion() {
        return BuildInfo.version()
            .map(version -> "Evochora " + version + " (" + BuildInfo.revision() + ")")
            .orElse("Evochora (revision " + BuildInfo.revision() + ")");
    }

    /** The file replaces the shipped commands: the help lists the probe, the group and {@code help}, and nothing else. */
    @Test
    public void theConfigurationOfTheTestReplacesTheShippedCommands() throws IOException {
        Path file = configuration("greeting = hello");

        CliCall call = CliCall.of("-c", file.toString(), "--help");

        assertEquals(0, call.exitCode(), call.all());
        String commands = call.out().substring(call.out().indexOf("Commands:"));
        List<String> names = commands.lines().skip(1)
            .takeWhile(line -> line.startsWith("  "))
            .map(line -> line.strip().split("\\s+")[0])
            .toList();
        assertThat(names).containsExactly("probe", "group", "help");
    }

    /**
     * The project directory and the configuration file are named in the log once the logging of the
     * configuration applies, once although the command loads the configuration a second time.
     */
    @Test
    public void theProjectDirectoryAndTheConfigurationFileAreLoggedOnce() throws IOException {
        Path file = configuration("greeting = hello");

        CliCall call = CliCall.of("-c", file.toString(), "probe",
            "--override", "commandline.commands.probe.settings.greeting = again");

        assertEquals(0, call.exitCode(), call.all());
        assertThat(call.out()).contains("greeting=hello").contains("greeting=again");
        String folderLine = "Project: " + dir.toFile().getAbsolutePath();
        assertThat(call.messages()).containsExactly(folderLine, "Configuration: " + file.toFile().getAbsolutePath());
    }

    @Test
    public void theHelpAndACallWithoutACommandWriteNoLineOfTheLoading() throws IOException {
        Path file = configuration("greeting = hello");

        for (String[] args : new String[][] {
                {"-c", file.toString(), "--help"},
                {"-c", file.toString(), "probe", "--help"},
                {"-c", file.toString(), "group", "member", "--help"},
                {"-c", file.toString(), "help", "probe"},
                {"-c", file.toString()}}) {
            CliCall call = CliCall.of(args);

            assertEquals(0, call.exitCode(), call.all());
            assertThat(call.out()).as(String.join(" ", args)).contains("Usage: evochora");
            assertThat(call.log()).as(String.join(" ", args)).isEmpty();
        }
    }

    @Test
    public void aCommandThatIsCarriedOutWritesTheLinesOfTheLoading() throws IOException {
        Path file = configuration("greeting = hello");

        CliCall call = CliCall.of("-c", file.toString(), "group", "member");

        assertEquals(0, call.exitCode(), call.all());
        assertThat(call.out()).contains("member of greeting=hi");
        assertThat(call.messages()).anyMatch(message -> message.startsWith("Project: "))
            .anyMatch(message -> message.startsWith("Configuration: "));
    }

    /** A fault in the settings of a command ends every call with one line, the help included. */
    @Test
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Command 'probe': unknown setting 'salutation'.*", occurrences = 2)
    public void aFaultOfACommandIsReportedAsOneLineAlsoForTheHelp() throws IOException {
        Path file = configuration("salutation = hello");

        for (String[] args : new String[][] {
                {"-c", file.toString(), "--help"},
                {"-c", file.toString(), "probe"}}) {
            CliCall call = CliCall.of(args);

            assertEquals(1, call.exitCode(), call.all());
            assertThat(call.out()).isEmpty();
            assertOneError(call, "Command 'probe': unknown setting 'salutation'");
        }
    }

    /** A fault the command finds while it is carried out is reported as one line as well. */
    @Test
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Command 'probe': setting 'greeting' is missing.*")
    public void aFaultWhileACommandIsCarriedOutIsReportedAsOneLine() throws IOException {
        Path file = configuration("greeting = hello");

        CliCall call = CliCall.of("-c", file.toString(), "probe",
            "--override", "commandline.commands.probe.settings.greeting = null");

        assertEquals(1, call.exitCode(), call.all());
        assertThat(call.out()).isEqualTo("greeting=hello" + System.lineSeparator());
        assertOneError(call, "Command 'probe': setting 'greeting' is missing");
    }

    @Test
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Command 'broken': setting 'class-name' names .* which is not found.*")
    public void aFaultOfTheLoaderEndsTheCallWithOneLine() throws IOException {
        Path file = dir.resolve("broken.conf");
        Files.writeString(file, """
            commandline {
              commands = null
              commands { broken { class-name = "org.evochora.NoSuchCommand", settings {} } }
              help-order = [broken]
            }
            """);

        CliCall call = CliCall.of("-c", file.toString(), "--help");

        assertEquals(1, call.exitCode());
        assertOneError(call, "Command 'broken': setting 'class-name' names 'org.evochora.NoSuchCommand', which is not found");
    }

    /** An {@link IllegalArgumentException} a command's constructor throws is a defect and keeps its stack trace. */
    @Test
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "The commands of the command line cannot be built.*")
    public void aDefectInTheConstructorOfACommandIsReportedWithItsStackTrace() throws IOException {
        Path file = dir.resolve("defective.conf");
        Files.writeString(file, """
            commandline {
              commands = null
              commands { faulty { class-name = "%s", settings {} } }
              help-order = [faulty]
            }
            """.formatted(DefectiveCommand.class.getName()));

        CliCall call = CliCall.of("-c", file.toString(), "--help");

        assertEquals(1, call.exitCode());
        assertThat(call.faults()).singleElement().satisfies(fault -> {
            assertThat(fault.message()).startsWith("The commands of the command line cannot be built");
            assertThat(fault.thrown()).hasStackTraceContaining(DefectiveCommand.DEFECT);
        });
    }

    /** Without the block {@code commandline} there is nothing to build the commands from. */
    @Test
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Configuration: setting 'commandline' is missing.*")
    public void aMissingBlockOfTheCommandLineEndsTheCallWithOneLine() throws IOException {
        Path file = Files.writeString(dir.resolve("without.conf"), "commandline = null");

        CliCall call = CliCall.of("-c", file.toString(), "--help");

        assertEquals(1, call.exitCode());
        assertOneError(call, "Configuration: setting 'commandline' is missing");
    }

    @Test
    public void anUnknownCommandIsAnsweredWithExitCodeTwo() throws IOException {
        Path file = configuration("greeting = hello");

        CliCall call = CliCall.of("-c", file.toString(), "nothing");

        assertEquals(2, call.exitCode());
        assertThat(call.err()).contains("nothing");
    }

    /** {@code --set} ranks above the file in the first load, and above the overrides a command lays over the configuration in a reload. */
    @Test
    public void aSettingOfSetIsLaidOverTheFirstLoadAndOverAReload() throws IOException {
        Path file = configuration("greeting = hello");

        CliCall call = CliCall.of("-c", file.toString(), "--set", "commandline.commands.probe.settings.greeting=set",
            "probe", "--override", "commandline.commands.probe.settings.greeting = again");

        assertEquals(0, call.exitCode(), call.all());
        assertThat(call.out().lines()).containsExactly("greeting=set", "greeting=set");
    }

    @Test
    public void aLaterSetOfOneSettingRanksOverAnEarlierOne() throws IOException {
        Path file = configuration("greeting = hello");

        CliCall call = CliCall.of("-c", file.toString(),
            "--set", "commandline.commands.probe.settings.greeting=first",
            "--set", "commandline.commands.probe.settings.greeting=second", "probe");

        assertEquals(0, call.exitCode(), call.all());
        assertThat(call.out().lines()).containsExactly("greeting=second");
    }

    /** An argument of {@code --set} that is no line of a configuration file, or one that sets nothing, is a wrong call. */
    @Test
    public void aFaultySetIsAWrongCall() throws IOException {
        Path file = configuration("greeting = hello");

        for (String argument : List.of("greeting", "# a comment")) {
            CliCall call = CliCall.of("-c", file.toString(), "--set", argument, "probe");

            assertEquals(2, call.exitCode(), call.all());
            assertThat(call.err()).as(argument)
                .contains("Invalid value for option '--set'").contains("'" + argument + "'")
                .contains("Usage: evochora");
            assertThat(call.out()).isEmpty();
        }
    }

    /**
     * The logging is set up again after a reload whose block {@code logging} differs from the one
     * in force, and not after one whose block is the same. The configurator writes a line at DEBUG
     * each time it sets the logging up.
     */
    @Test
    public void theLoggingIsSetUpAgainOnlyAfterAReloadThatChangedIt() throws IOException {
        Path file = configuration("greeting = hello");
        String[] call = {"-c", file.toString(), "--set",
            "logging.levels.\"org.evochora.cli.config.LoggingConfigurator\" = DEBUG", "probe", "--override", null};

        call[6] = "commandline.commands.probe.settings.greeting = again";
        CliCall unchanged = CliCall.of(call);
        call[6] = "logging.default-level = ERROR";
        CliCall changed = CliCall.of(call);

        assertEquals(0, unchanged.exitCode(), unchanged.all());
        assertThat(setUpsAfterTheLoading(unchanged)).as(unchanged.all()).isEmpty();
        assertEquals(0, changed.exitCode(), changed.all());
        assertThat(setUpsAfterTheLoading(changed)).as(changed.all()).singleElement()
            .satisfies(setUp -> assertThat(setUp.message()).contains("default-level=ERROR"));
    }

    /** The set-ups after the lines of the loading, which are written before the command is carried out. */
    private static List<CliCall.LogEvent> setUpsAfterTheLoading(CliCall call) {
        return call.log().stream()
            .dropWhile(event -> !event.message().startsWith("Configuration: "))
            .filter(event -> event.message().startsWith("Logging set up: "))
            .toList();
    }

    /** The call logged one fault, an error in one line without a stack trace, that begins with the given text. */
    private static void assertOneError(CliCall call, String beginning) {
        assertThat(call.faults()).as(call.all()).singleElement().satisfies(fault -> {
            assertThat(fault.level()).isEqualTo(Level.ERROR);
            assertThat(fault.message()).startsWith(beginning).hasLineCount(1);
            assertThat(fault.thrown()).isNull();
        });
    }
}
