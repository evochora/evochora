package org.evochora.cli.commands;

import java.io.PrintWriter;
import java.io.StringWriter;

import picocli.CommandLine;

/**
 * One run of a command in a test, carried out by PicoCLI as the command line carries it out, with
 * what the command wrote to its outputs.
 *
 * @param exitCode the exit code of the run
 * @param out what the command wrote to its output
 * @param err what the command wrote to its error output
 */
public record CommandRun(int exitCode, String out, String err) {

    /**
     * Carries out a command with the given arguments.
     *
     * @param command the command, built by the test
     * @param args the arguments, beginning with the name of a subcommand where there is one
     * @return the run with its exit code and what the command wrote
     */
    public static CommandRun of(Object command, String... args) {
        StringWriter out = new StringWriter();
        StringWriter err = new StringWriter();
        CommandLine commandLine = new CommandLine(command);
        commandLine.setOut(new PrintWriter(out, true));
        commandLine.setErr(new PrintWriter(err, true));
        int exitCode = commandLine.execute(args);
        return new CommandRun(exitCode, out.toString(), err.toString());
    }
}
