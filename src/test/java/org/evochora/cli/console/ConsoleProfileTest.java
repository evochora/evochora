package org.evochora.cli.console;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * How a text is fitted to the stream it is written to.
 */
@Tag("unit")
class ConsoleProfileTest {

    private static final String READY = "\u001B[1;30;42m READY \u001B[0m \u001B[1;32m▶\u001B[0m http://localhost:8081/";

    @Test
    void aTerminalThatTakesEverythingGetsTheTextAsItWasWritten() {
        final ConsoleProfile terminal = ConsoleProfile.ofTerminal(StandardCharsets.UTF_8, true);
        assertSame(READY, terminal.fit(READY));
    }

    @Test
    void aStreamThatIsNoTerminalGetsThePlainFormsAndNoColorCode() {
        assertEquals(" READY  >> http://localhost:8081/", ConsoleProfile.NO_TERMINAL.fit(READY));
        assertEquals("# + - Jürgen", ConsoleProfile.NO_TERMINAL.fit("■ ✓ ✗ Jürgen"));
        assertEquals(StandardCharsets.UTF_8, ConsoleProfile.NO_TERMINAL.charset());
    }

    @Test
    void aTerminalGetsThePlainFormOfWhatItCannotRepresentAndKeepsTheRest() {
        final ConsoleProfile germanWindows = ConsoleProfile.ofTerminal(Charset.forName("IBM850"), true);
        assertEquals("\u001B[1;30;42m READY \u001B[0m \u001B[1;32m>>\u001B[0m http://localhost:8081/",
                germanWindows.fit(READY));
        assertEquals("■ Jürgen", germanWindows.fit("■ Jürgen"));
    }

    @Test
    void aTerminalWithoutColorGetsNoColorCode() {
        final ConsoleProfile plain = ConsoleProfile.ofTerminal(StandardCharsets.UTF_8, false);
        assertEquals(" READY  ▶ http://localhost:8081/", plain.fit(READY));
    }

    @Test
    void aTerminalOfUnknownCharacterSetGetsPlainAscii() {
        final ConsoleProfile unknown = ConsoleProfile.ofTerminal(null, false);
        assertEquals(StandardCharsets.US_ASCII, unknown.charset());
        assertEquals("  + KEEP   a  - DELETE b  #", unknown.fit("  ✓ KEEP   a  ✗ DELETE b  ■"));
    }

    @Test
    void aTextOfAsciiAloneIsHandedOnUnchanged() {
        final String text = "Node started. Press Ctrl+C to stop.";
        assertSame(text, ConsoleProfile.ofTerminal(null, false).fit(text));
    }

    @Test
    void aCharacterThatIsNotListedStaysAsItIs() {
        assertEquals("/home/Jürgen", ConsoleProfile.ofTerminal(StandardCharsets.US_ASCII, false).fit("/home/Jürgen"));
    }
}
