package org.evochora.cli.commands.video;

import static org.assertj.core.api.Assertions.assertThat;

import org.evochora.cli.commands.CommandRun;
import org.evochora.cli.commands.TestCommandContext;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import picocli.CommandLine;

/**
 * Smoke tests for the video rendering command.
 * Tests command registration, subcommand discovery, and option parsing.
 */
@Tag("unit")
public class RenderVideoCommandTest {

    /** Settings of the video command whose storage is defined but never built. */
    private static final String SETTINGS = """
        resources { tick-storage { class-name = "a.Storage", settings {} } }
        storage = "tick-storage"
        """;

    private static RenderVideoCommand command() {
        return new RenderVideoCommand(TestCommandContext.withSettings("video", SETTINGS));
    }

    @Test
    void testVideoCommandRegistered() {
        CommandLine cmdLine = new CommandLine(command());

        assertThat(cmdLine.getCommandName()).isEqualTo("video");
    }

    @Test
    void testHelpOutput() {
        CommandRun run = CommandRun.of(command(), "--help");

        // Video command shows subcommands, not detailed options
        String output = run.out() + run.err();
        assertThat(output).contains("video");
        assertThat(output).contains("exact");
        assertThat(output).contains("minimap");
    }

    @Test
    void testExactSubcommandRegistered() {
        CommandLine videoCmd = new CommandLine(command());
        assertThat(videoCmd.getSubcommands()).containsKey("exact");
    }

    @Test
    void testMinimapSubcommandRegistered() {
        CommandLine videoCmd = new CommandLine(command());
        assertThat(videoCmd.getSubcommands()).containsKey("minimap");
    }

    @Test
    void testExactSubcommandHelp() {
        CommandRun run = CommandRun.of(command(), "exact", "--help");

        String output = run.out() + run.err();
        assertThat(output).contains("exact");
        assertThat(output).contains("--scale");
    }

    @Test
    void testMinimapSubcommandHelp() {
        CommandRun run = CommandRun.of(command(), "minimap", "--help");

        String output = run.out() + run.err();
        assertThat(output).contains("minimap");
        assertThat(output).contains("--scale");
    }

    @Test
    void testVideoWithoutSubcommandShowsError() {
        // Running video without a renderer subcommand is a wrong call, answered with the usage
        CommandRun run = CommandRun.of(command());

        assertThat(run.exitCode()).isEqualTo(2);
        assertThat(run.err()).contains("Missing required subcommand").contains("exact");
    }

    @Test
    void aStorageTheResourcesDoNotDefineIsAWrongCall() {
        CommandRun run = CommandRun.of(command(), "exact", "--storage", "missing");

        assertThat(run.exitCode()).isEqualTo(2);
        assertThat(run.err()).contains("--storage: Resource 'missing' is not configured");
    }
}
