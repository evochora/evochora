package org.evochora.cli;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.evochora.BuildInfo;
import org.evochora.cli.config.ConfigLoader;
import org.evochora.cli.config.LoggingConfigurator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.typesafe.config.ConfigFactory;

import picocli.CommandLine;

/**
 * Tests of the root command: how it answers {@code --version}, when it writes the lines of the
 * loading, and how it reports a fault of a command.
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
     * startup. The levels of the logging are applied once in a JVM; another test may have applied
     * them before, so they are applied anew.
     */
    @BeforeEach
    void setProjectDirectory() {
        System.setProperty(ConfigLoader.HOME_KEY, dir.toString());
        ConfigFactory.invalidateCaches();
        LoggingConfigurator.reset();
    }

    @AfterEach
    void clearProjectDirectory() {
        System.clearProperty(ConfigLoader.HOME_KEY);
        ConfigFactory.invalidateCaches();
    }

    /**
     * Writes a configuration whose commands are the probe, under the name {@code probe}, with the
     * given options, and the group, under the name {@code group}, and whose logging writes the lines
     * of the loading.
     *
     * @param probeOptions the options of the probe, as HOCON
     * @return the file
     */
    private Path configuration(String probeOptions) throws IOException {
        Path file = dir.resolve("experiment.conf");
        Files.writeString(file, """
            logging { format = "PLAIN", levels { "org.evochora.cli.CommandLineInterface" = "INFO" } }
            commandline {
              commands = null
              commands {
                probe { className = "%s", options { %s } }
                group { className = "%s", options { greeting = hi } }
              }
              help-order = [probe, group]
            }
            """.formatted(ProbeCommand.class.getName(), probeOptions, ProbeGroup.class.getName()));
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
        assertThat(call.systemErr()).doesNotContain("missing.conf");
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
            "--override", "commandline.commands.probe.options.greeting = again");

        assertEquals(0, call.exitCode(), call.all());
        assertThat(call.out()).contains("greeting=hello").contains("greeting=again");
        String folderLine = "Project: " + dir.toFile().getAbsolutePath();
        assertThat(call.systemErr()).contains(folderLine).contains("Configuration: " + file.toFile().getAbsolutePath());
        assertEquals(call.systemErr().indexOf(folderLine), call.systemErr().lastIndexOf(folderLine),
            "named once: " + call.systemErr());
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
            assertThat(call.systemErr()).as(String.join(" ", args))
                .doesNotContain("Project:").doesNotContain("Configuration:");
        }
    }

    @Test
    public void aCommandThatIsCarriedOutWritesTheLinesOfTheLoading() throws IOException {
        Path file = configuration("greeting = hello");

        CliCall call = CliCall.of("-c", file.toString(), "group", "member");

        assertEquals(0, call.exitCode(), call.all());
        assertThat(call.out()).contains("member of greeting=hi");
        assertThat(call.systemErr()).contains("Project: ").contains("Configuration: ");
    }

    /** A fault in the options of a command ends every call with one line, the help included. */
    @Test
    public void aFaultOfACommandIsReportedAsOneLineAlsoForTheHelp() throws IOException {
        Path file = configuration("salutation = hello");

        for (String[] args : new String[][] {
                {"-c", file.toString(), "--help"},
                {"-c", file.toString(), "probe"}}) {
            CliCall call = CliCall.of(args);

            assertEquals(1, call.exitCode(), call.all());
            assertThat(call.out()).isEmpty();
            assertThat(call.systemErr()).as(String.join(" ", args))
                .contains("Command 'probe': unknown setting 'salutation'")
                .doesNotContain("\tat ");
            assertThat(call.systemErr().strip().lines()).as(String.join(" ", args)).hasSize(1);
        }
    }

    /** A fault the command finds while it is carried out is reported as one line as well. */
    @Test
    public void aFaultWhileACommandIsCarriedOutIsReportedAsOneLine() throws IOException {
        Path file = configuration("greeting = hello");

        CliCall call = CliCall.of("-c", file.toString(), "probe",
            "--override", "commandline.commands.probe.options.greeting = null");

        assertEquals(1, call.exitCode(), call.all());
        assertThat(call.out()).isEqualTo("greeting=hello" + System.lineSeparator());
        assertThat(call.systemErr()).contains("Command 'probe': setting 'greeting' is missing").doesNotContain("\tat ");
    }

    @Test
    public void aFaultOfTheLoaderEndsTheCallWithOneLine() throws IOException {
        Path file = dir.resolve("broken.conf");
        Files.writeString(file, """
            commandline {
              commands = null
              commands { broken { className = "org.evochora.NoSuchCommand", options {} } }
              help-order = [broken]
            }
            """);

        CliCall call = CliCall.of("-c", file.toString(), "--help");

        assertEquals(1, call.exitCode());
        assertThat(call.systemErr())
            .contains("Command 'broken' (org.evochora.NoSuchCommand) cannot be loaded")
            .doesNotContain("\tat ");
        assertThat(call.systemErr().strip().lines()).hasSize(1);
    }

    @Test
    public void anUnknownCommandIsAnsweredWithExitCodeTwo() throws IOException {
        Path file = configuration("greeting = hello");

        CliCall call = CliCall.of("-c", file.toString(), "nothing");

        assertEquals(2, call.exitCode());
        assertThat(call.err()).contains("nothing");
    }
}
