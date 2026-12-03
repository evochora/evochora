package org.evochora.cli.console;

import java.io.Console;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.Writer;
import java.nio.charset.Charset;
import java.util.Locale;

/**
 * The profiles of standard output and standard error of this process, found out once.
 * <p>
 * Each stream is asked about by itself, since one of them may be redirected into a file while the
 * other still ends in the terminal: on Windows the console is asked, on every other system the
 * system is. A terminal of those other systems interprets color codes unless it names itself
 * {@code dumb} in {@code TERM}, or names nothing. A user who has set {@code NO_COLOR} gets no
 * color anywhere.
 */
public final class Consoles {

    /** What is known about one standard stream before the wishes of the user are applied */
    record StreamFacts(boolean terminal, Charset charset, boolean colorsPossible) {
        static final StreamFacts NO_TERMINAL = new StreamFacts(false, null, false);
    }

    private static final class Holder {
        private static final WindowsConsole WINDOWS = isWindows() ? WindowsConsole.open() : null;
        private static final ConsoleProfile OUT = profile(facts(false), System.getenv("NO_COLOR"));
        private static final ConsoleProfile ERR = profile(facts(true), System.getenv("NO_COLOR"));

        private static StreamFacts facts(final boolean standardError) {
            final String encoding = System.getProperty(standardError ? "stderr.encoding" : "stdout.encoding");
            if (isWindows()) {
                return windowsFacts(WINDOWS == null ? WindowsConsole.Answer.NO_CONSOLE : WINDOWS.ask(standardError),
                        encoding);
            }
            final Console console = System.console();
            final boolean terminal = PosixTerminal.isTerminal(
                    standardError ? PosixTerminal.STANDARD_ERROR : PosixTerminal.STANDARD_OUTPUT);
            return unixFacts(terminal, console != null ? console.charset() : null, encoding, System.getenv("TERM"));
        }
    }

    private Consoles() {
    }

    /**
     * Returns how text has to be written to standard output.
     *
     * @return the profile of standard output
     */
    public static ConsoleProfile out() {
        return Holder.OUT;
    }

    /**
     * Returns how text has to be written to standard error, which the log goes to.
     *
     * @return the profile of standard error
     */
    public static ConsoleProfile err() {
        return Holder.ERR;
    }

    /**
     * Makes the process write to its standard streams by their profiles: {@code System.out} and
     * {@code System.err} fit what is printed to them. The console modes changed for this are set
     * back when the process ends.
     */
    public static void install() {
        System.setOut(new ConsolePrintStream(new FileOutputStream(FileDescriptor.out), out()));
        System.setErr(new ConsolePrintStream(new FileOutputStream(FileDescriptor.err), err()));
        if (Holder.WINDOWS != null) {
            Runtime.getRuntime().addShutdownHook(new Thread(Holder.WINDOWS::restore, "console-mode-restore"));
        }
    }

    /**
     * Returns a writer for text that goes to one of the fitted standard streams.
     *
     * @param stream {@code System.out} or {@code System.err} after {@link #install()}
     * @return a writer that hands its text to the stream as text, so that the stream fits it
     */
    public static PrintWriter writerTo(final PrintStream stream) {
        return new PrintWriter(new Writer() {
            @Override
            public void write(final char[] characters, final int offset, final int length) {
                stream.print(new String(characters, offset, length));
            }

            @Override
            public void flush() {
                stream.flush();
            }

            @Override
            public void close() {
                stream.flush();
            }
        }, true);
    }

    static ConsoleProfile profile(final StreamFacts facts, final String noColor) {
        if (!facts.terminal()) {
            return ConsoleProfile.NO_TERMINAL;
        }
        final boolean colorWanted = noColor == null || noColor.isEmpty();
        return ConsoleProfile.ofTerminal(facts.charset(), facts.colorsPossible() && colorWanted);
    }

    static StreamFacts unixFacts(final boolean terminal, final Charset consoleCharset, final String encoding,
                                 final String term) {
        if (!terminal) {
            return StreamFacts.NO_TERMINAL;
        }
        final Charset named = charsetNamed(encoding);
        final boolean interpretsColor = term != null && !term.isEmpty() && !"dumb".equals(term);
        return new StreamFacts(true, named != null ? named : consoleCharset, interpretsColor);
    }

    static StreamFacts windowsFacts(final WindowsConsole.Answer answer, final String encoding) {
        if (!answer.console()) {
            return StreamFacts.NO_TERMINAL;
        }
        return new StreamFacts(true, charsetNamed(encoding), answer.colors());
    }

    private static Charset charsetNamed(final String name) {
        try {
            return name != null && Charset.isSupported(name) ? Charset.forName(name) : null;
        } catch (IllegalArgumentException illegalName) {
            return null;
        }
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
    }
}
