package org.evochora.cli;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;

/**
 * One call of the command line in a test, carried out through
 * {@link CommandLineInterface#execute(PrintWriter, PrintWriter, String...)}, with what it wrote.
 * <p>
 * The log of the command line goes to {@code System.err}, which the call captures for its duration
 * as {@code systemErr}, together with what a command writes there directly.
 *
 * @param exitCode the exit code of the call
 * @param out what the commands wrote to their output
 * @param err what the commands wrote to their error output
 * @param systemErr what was written to {@code System.err} during the call, the log among it
 */
public record CliCall(int exitCode, String out, String err, String systemErr) {

    /**
     * Carries out one call of the command line.
     *
     * @param args the arguments of the call
     * @return the call with its exit code and what it wrote
     */
    public static CliCall of(String... args) {
        StringWriter out = new StringWriter();
        StringWriter err = new StringWriter();
        ByteArrayOutputStream systemErr = new ByteArrayOutputStream();
        PrintStream originalErr = System.err;
        int exitCode;
        try {
            System.setErr(new PrintStream(systemErr, true, StandardCharsets.UTF_8));
            exitCode = CommandLineInterface.execute(new PrintWriter(out, true), new PrintWriter(err, true), args);
        } finally {
            System.setErr(originalErr);
        }
        return new CliCall(exitCode, out.toString(), err.toString(), systemErr.toString(StandardCharsets.UTF_8));
    }

    /**
     * Returns everything the call wrote: its output, its error output and {@code System.err}.
     *
     * @return the three, one after the other
     */
    public String all() {
        return out + err + systemErr;
    }
}
