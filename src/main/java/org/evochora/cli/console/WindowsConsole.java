package org.evochora.cli.console;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.util.ArrayList;
import java.util.List;

/**
 * Asks the Windows console what the Java runtime does not know about it.
 * <p>
 * A standard stream ends in a console exactly when Windows reports a console mode for its handle.
 * Such a console interprets color codes once the processing of virtual terminal sequences is
 * switched on for it, which a program requests and Windows grants or refuses; this is the way
 * Microsoft documents for finding out whether a console supports them. A mode that was changed
 * here is set back by {@link #restore()}.
 * <p>
 * Every question that cannot be asked, on another system or because a call fails, is answered
 * with no.
 */
final class WindowsConsole {

    /** What Windows said about one standard stream */
    record Answer(boolean console, boolean colors) {
        static final Answer NO_CONSOLE = new Answer(false, false);
    }

    private static final int STD_OUTPUT_HANDLE = -11;
    private static final int STD_ERROR_HANDLE = -12;
    private static final int ENABLE_VIRTUAL_TERMINAL_PROCESSING = 0x0004;

    private final MethodHandle getStdHandle;
    private final MethodHandle getConsoleMode;
    private final MethodHandle setConsoleMode;
    private final List<Runnable> restores = new ArrayList<>();

    private WindowsConsole(final MethodHandle getStdHandle, final MethodHandle getConsoleMode,
                           final MethodHandle setConsoleMode) {
        this.getStdHandle = getStdHandle;
        this.getConsoleMode = getConsoleMode;
        this.setConsoleMode = setConsoleMode;
    }

    /**
     * Opens the access to the console functions of Windows.
     *
     * @return the access, or null where the functions cannot be reached
     */
    static WindowsConsole open() {
        try {
            final Linker linker = Linker.nativeLinker();
            final SymbolLookup kernel32 = SymbolLookup.libraryLookup("kernel32", Arena.global());
            return new WindowsConsole(
                    linker.downcallHandle(kernel32.find("GetStdHandle").orElseThrow(),
                            FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.JAVA_INT)),
                    linker.downcallHandle(kernel32.find("GetConsoleMode").orElseThrow(),
                            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS)),
                    linker.downcallHandle(kernel32.find("SetConsoleMode").orElseThrow(),
                            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT)));
        } catch (Throwable unreachable) {
            return null;
        }
    }

    /**
     * Asks about standard output or standard error.
     *
     * @param standardError whether standard error is asked about, standard output otherwise
     * @return whether the stream ends in a console, and whether that console interprets color
     *         codes, switched on here where it was off and Windows granted it
     */
    Answer ask(final boolean standardError) {
        try (Arena arena = Arena.ofConfined()) {
            final MemorySegment handle = (MemorySegment) getStdHandle.invoke(
                    standardError ? STD_ERROR_HANDLE : STD_OUTPUT_HANDLE);
            final MemorySegment mode = arena.allocate(ValueLayout.JAVA_INT);
            if ((int) getConsoleMode.invoke(handle, mode) == 0) {
                return Answer.NO_CONSOLE;
            }
            final int before = mode.get(ValueLayout.JAVA_INT, 0);
            if ((before & ENABLE_VIRTUAL_TERMINAL_PROCESSING) != 0) {
                return new Answer(true, true);
            }
            if ((int) setConsoleMode.invoke(handle, before | ENABLE_VIRTUAL_TERMINAL_PROCESSING) == 0) {
                return new Answer(true, false);
            }
            restores.add(() -> {
                try {
                    final int ignored = (int) setConsoleMode.invoke(handle, before);
                } catch (Throwable gone) {
                    // The console is gone with the process that held it; nothing is left to set back
                }
            });
            return new Answer(true, true);
        } catch (Throwable failed) {
            return Answer.NO_CONSOLE;
        }
    }

    /** Sets every console mode back that was changed here. */
    void restore() {
        restores.forEach(Runnable::run);
        restores.clear();
    }
}
