package org.evochora.cli.console;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Which special characters a console gets in their plain form, by its character set.
 */
@Tag("unit")
class ConsoleSymbolsTest {

    private static final char KEPT = '✓';
    private static final char REMOVED = '✗';
    private static final char BLOCK = '■';
    private static final char POINTER = '▶';

    @Test
    void aConsoleThatRepresentsEveryCharacterGetsNoPlainForm() {
        assertEquals(Map.of(), ConsoleSymbols.plainFormsFor(StandardCharsets.UTF_8));
    }

    @Test
    void aConsoleOfPlainAsciiGetsThePlainFormOfEveryCharacter() {
        assertEquals(
                Map.of(KEPT, "+", REMOVED, "-", BLOCK, "#", POINTER, ">>"),
                ConsoleSymbols.plainFormsFor(StandardCharsets.US_ASCII));
    }

    /** The consoles of a German and of an American Windows hold the block, and neither the marks nor the pointer. */
    @Test
    void aWindowsConsoleKeepsTheBlockItsCodePageHolds() {
        for (final String codePage : new String[] {"IBM850", "IBM437"}) {
            assertEquals(Set.of(KEPT, REMOVED, POINTER),
                    ConsoleSymbols.plainFormsFor(Charset.forName(codePage)).keySet(), codePage);
        }
    }

    @Test
    void theMarksOfAListChangeTogetherInEveryCharacterSet() {
        for (final Charset charset : Charset.availableCharsets().values()) {
            if (!charset.canEncode()) {
                continue;
            }
            final Map<Character, String> plainForms = ConsoleSymbols.plainFormsFor(charset);
            assertEquals(plainForms.containsKey(KEPT), plainForms.containsKey(REMOVED), charset.name());
        }
    }

    @Test
    void thePlainFormsThatStandInColumnsAreAsWideAsTheirCharacters() {
        final Map<Character, String> plainForms = ConsoleSymbols.plainFormsFor(StandardCharsets.US_ASCII);
        for (final char character : new char[] {KEPT, REMOVED, BLOCK}) {
            assertEquals(1, plainForms.get(character).length(), "the plain form of U+" + Integer.toHexString(character));
        }
    }

    @Test
    void everyPlainFormIsAscii() {
        ConsoleSymbols.plainFormsFor(StandardCharsets.US_ASCII).values()
                .forEach(plain -> assertTrue(StandardCharsets.US_ASCII.newEncoder().canEncode(plain), plain));
    }
}
