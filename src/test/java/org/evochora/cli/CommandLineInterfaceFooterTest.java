package org.evochora.cli;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.evochora.cli.config.ConfigLoader;
import org.evochora.cli.config.LoggingConfigurator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.typesafe.config.ConfigFactory;

/**
 * Every usage text the command line prints ends with the line that names the configuration it was
 * built from, and a group called without a subcommand is a wrong call that writes no line of the
 * loading.
 * <p>
 * Each test writes its configuration file into a temporary directory; the file replaces the shipped
 * commands by {@link ProbeCommand} and {@link ProbeGroup}.
 */
@Tag("integration")
class CommandLineInterfaceFooterTest {

    @TempDir
    Path dir;

    /**
     * reference.conf resolves its paths against the project directory, which the loader sets at
     * startup. The levels of the logging are applied once in a JVM, so they are applied anew.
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

    /** Writes the configuration of these tests, whose logging writes the lines of the loading. */
    private Path configuration() throws IOException {
        Path file = dir.resolve("experiment.conf");
        Files.writeString(file, """
            logging { format = "PLAIN", levels { "org.evochora.cli.CommandLineInterface" = "INFO" } }
            commandline {
              commands = null
              commands {
                probe { className = "%s", options { greeting = hello } }
                group { className = "%s", options { greeting = hi } }
              }
              help-order = [probe, group]
            }
            """.formatted(ProbeCommand.class.getName(), ProbeGroup.class.getName()));
        return file;
    }

    private static String lastLine(String text) {
        List<String> lines = text.strip().lines().toList();
        return lines.get(lines.size() - 1);
    }

    @Test
    void everyHelpEndsWithTheLineNamingTheFile() throws IOException {
        Path file = configuration();
        String line = "Configuration: " + file.toAbsolutePath();

        for (String[] args : new String[][] {
                {"-c", file.toString(), "--help"},
                {"-c", file.toString(), "probe", "--help"},
                {"-c", file.toString(), "group", "member", "--help"},
                {"-c", file.toString(), "help", "probe"},
                {"-c", file.toString(), "help", "group"}}) {
            CliCall call = CliCall.of(args);

            assertThat(call.exitCode()).as(String.join(" ", args)).isZero();
            assertThat(lastLine(call.out())).as(String.join(" ", args)).isEqualTo(line);
            List<String> lines = call.out().strip().lines().toList();
            assertThat(lines.get(lines.size() - 2)).as("a blank line before it").isBlank();
        }
    }

    /** A path longer than the width of the usage text stays on its one line. */
    @Test
    void aLongPathStaysOnOneLine() throws IOException {
        Path file = configuration();
        Path longer = Files.createDirectories(dir.resolve("a-directory-whose-name-makes-the-path-longer-than-a-line-of-the-usage-text"))
            .resolve("experiment.conf");
        Files.move(file, longer);

        CliCall call = CliCall.of("-c", longer.toString(), "--help");

        assertThat(call.exitCode()).isZero();
        assertThat(lastLine(call.out())).isEqualTo("Configuration: " + longer.toAbsolutePath());
    }

    @Test
    void theRootKeepsItsFooterBeforeTheLine() throws IOException {
        Path file = configuration();

        String help = CliCall.of("-c", file.toString(), "--help").out();

        assertThat(help.indexOf("The User Guide leads through an experiment"))
            .isPositive()
            .isLessThan(help.indexOf("Configuration: " + file.toAbsolutePath()));
    }

    @Test
    void aGroupWithoutASubcommandIsAWrongCallWithTheLineAndWithoutTheLoading() throws IOException {
        Path file = configuration();

        CliCall call = CliCall.of("-c", file.toString(), "group");

        assertThat(call.exitCode()).isEqualTo(2);
        assertThat(call.err()).contains("Missing required subcommand").contains("member");
        assertThat(lastLine(call.err())).isEqualTo("Configuration: " + file.toAbsolutePath());
        assertThat(call.systemErr()).doesNotContain("Project:").doesNotContain("Configuration:");
    }

    @Test
    void aMemberOfAGroupIsCarriedOutWithTheLoading() throws IOException {
        Path file = configuration();

        CliCall call = CliCall.of("-c", file.toString(), "group", "member");

        assertThat(call.exitCode()).isZero();
        assertThat(call.out()).isEqualTo("member of greeting=hi" + System.lineSeparator());
        assertThat(call.systemErr()).contains("Project: ").contains("Configuration: ");
    }

    /** The project directory of these tests holds no config/evochora.conf, and no file is named. */
    @Test
    void withoutAFileTheLineSaysThatTheShippedDefaultsHold() {
        CliCall call = CliCall.of("--help");

        assertThat(call.exitCode()).isZero();
        assertThat(lastLine(call.out())).isEqualTo("Configuration: none, the shipped defaults hold");
    }

    @Test
    void theVersionShowsNoSuchLine() throws IOException {
        Path file = configuration();

        CliCall call = CliCall.of("-c", file.toString(), "--version");

        assertThat(call.exitCode()).isZero();
        assertThat(call.out()).doesNotContain("Configuration:");
    }
}
