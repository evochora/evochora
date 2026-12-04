package org.evochora.cli.console;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;

/**
 * Asks Linux or macOS whether a standard stream ends in a terminal.
 * <p>
 * The Java runtime answers this only for standard input and standard output together, so a
 * process whose standard error alone is redirected into a file counts as writing to a terminal
 * there, and one whose standard output alone is redirected counts as writing to none. The system
 * answers for each stream by itself, through the function {@code isatty} of its C library.
 * <p>
 * A question that cannot be asked, on another system or because the call fails, is answered with
 * no.
 */
final class PosixTerminal {

    static final int STANDARD_OUTPUT = 1;
    static final int STANDARD_ERROR = 2;

    private static final MethodHandle ISATTY = find();

    private PosixTerminal() {
    }

    /**
     * Says whether a stream of this process ends in a terminal.
     *
     * @param fileDescriptor the number the system knows the stream by
     * @return true where the system says it is a terminal
     */
    static boolean isTerminal(final int fileDescriptor) {
        if (ISATTY == null) {
            return false;
        }
        try {
            return (int) ISATTY.invokeExact(fileDescriptor) == 1;
        } catch (Throwable failedCall) {
            return false;
        }
    }

    private static MethodHandle find() {
        try {
            final Linker linker = Linker.nativeLinker();
            return linker.defaultLookup().find("isatty")
                    .map(function -> linker.downcallHandle(function,
                            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT)))
                    .orElse(null);
        } catch (RuntimeException unreachable) {
            return null;
        }
    }
}
