package org.evochora.cli.console;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintWriter;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

import org.evochora.cli.console.Consoles.StreamFacts;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * How the profile of a standard stream follows from what is known about it.
 */
@Tag("unit")
class ConsolesTest {

    private static final Charset GERMAN_WINDOWS = Charset.forName("IBM850");

    @Test
    void aStreamThatIsNoTerminalGetsTheProfileOfAFile() {
        assertSame(ConsoleProfile.NO_TERMINAL, Consoles.profile(StreamFacts.NO_TERMINAL, null));
    }

    @Test
    void aTerminalThatInterpretsColorGetsColor() {
        final ConsoleProfile profile = Consoles.profile(new StreamFacts(true, StandardCharsets.UTF_8, true), null);
        assertTrue(profile.colors());
        assertEquals(StandardCharsets.UTF_8, profile.charset());
    }

    @Test
    void noColorSwitchesColorOffWhateverItsValue() {
        final StreamFacts terminal = new StreamFacts(true, StandardCharsets.UTF_8, true);
        assertFalse(Consoles.profile(terminal, "1").colors());
        assertFalse(Consoles.profile(terminal, "false").colors());
        assertTrue(Consoles.profile(terminal, "").colors(), "an empty NO_COLOR counts as not set");
    }

    @Test
    void aTerminalThatDoesNotInterpretColorGetsNone() {
        assertFalse(Consoles.profile(new StreamFacts(true, StandardCharsets.UTF_8, false), null).colors());
    }

    @Test
    void aUnixTerminalInterpretsColorUnlessItNamesItselfDumbOrNothing() {
        assertTrue(Consoles.unixFacts(true, StandardCharsets.UTF_8, "UTF-8", "xterm-256color").colorsPossible());
        assertFalse(Consoles.unixFacts(true, StandardCharsets.UTF_8, "UTF-8", "dumb").colorsPossible());
        assertFalse(Consoles.unixFacts(true, StandardCharsets.UTF_8, "UTF-8", null).colorsPossible());
        assertFalse(Consoles.unixFacts(true, StandardCharsets.UTF_8, "UTF-8", "").colorsPossible());
    }

    @Test
    void aUnixProcessWithoutTerminalHasNone() {
        assertSame(StreamFacts.NO_TERMINAL, Consoles.unixFacts(false, null, "UTF-8", "xterm"));
    }

    @Test
    void theCharacterSetOfAUnixTerminalIsTheOneOfTheStreamAndElseTheOneOfTheConsole() {
        assertEquals(StandardCharsets.US_ASCII,
                Consoles.unixFacts(true, StandardCharsets.UTF_8, "US-ASCII", "xterm").charset());
        assertEquals(StandardCharsets.UTF_8,
                Consoles.unixFacts(true, StandardCharsets.UTF_8, "no-such-charset", "xterm").charset());
        assertEquals(StandardCharsets.UTF_8, Consoles.unixFacts(true, StandardCharsets.UTF_8, null, "xterm").charset());
    }

    @Test
    void aWindowsStreamIsATerminalExactlyWhenWindowsReportsAConsole() {
        assertSame(StreamFacts.NO_TERMINAL, Consoles.windowsFacts(WindowsConsole.Answer.NO_CONSOLE, "IBM850"));
        final StreamFacts console = Consoles.windowsFacts(new WindowsConsole.Answer(true, true), "IBM850");
        assertTrue(console.terminal());
        assertTrue(console.colorsPossible());
        assertEquals(GERMAN_WINDOWS, console.charset());
    }

    @Test
    void aWindowsConsoleThatRefusesColorCodesGetsNone() {
        final StreamFacts refused = Consoles.windowsFacts(new WindowsConsole.Answer(true, false), "IBM850");
        assertFalse(Consoles.profile(refused, null).colors());
    }

    @Test
    void aWindowsConsoleOfUnknownCharacterSetGetsPlainAscii() {
        final ConsoleProfile profile = Consoles.profile(Consoles.windowsFacts(new WindowsConsole.Answer(true, true), null), null);
        assertEquals(StandardCharsets.US_ASCII, profile.charset());
        assertEquals(">>", profile.fit("▶"));
    }

    /** On a system that is not Windows the console functions cannot be reached, which is an answer too. */
    @Test
    void theWindowsConsoleIsOpenedOnlyWhereItsFunctionsExist() {
        final boolean windows = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).startsWith("windows");
        assertEquals(windows, WindowsConsole.open() != null);
    }

    @Test
    void aWriterToAFittedStreamHandsItsTextOnAsText() {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        final ConsolePrintStream stream = new ConsolePrintStream(bytes, ConsoleProfile.ofTerminal(GERMAN_WINDOWS, false));
        final PrintWriter writer = Consoles.writerTo(stream);
        writer.printf("  %s KEEP   %s%n", "✓", "run-a");
        writer.flush();
        assertEquals("  + KEEP   run-a" + System.lineSeparator(), bytes.toString(GERMAN_WINDOWS));
    }
}
