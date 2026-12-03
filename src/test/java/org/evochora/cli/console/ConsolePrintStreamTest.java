package org.evochora.cli.console;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * A standard stream that fits what is printed to it.
 */
@Tag("unit")
class ConsolePrintStreamTest {

    private static final Charset GERMAN_WINDOWS = Charset.forName("IBM850");
    private static final String NEW_LINE = System.lineSeparator();

    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();

    @Test
    void everyWayOfPrintingTextFitsIt() {
        final ConsolePrintStream stream = new ConsolePrintStream(bytes, ConsoleProfile.ofTerminal(StandardCharsets.US_ASCII, false));
        stream.print("▶ ");
        stream.println("http://localhost:8081/");
        stream.printf("%s KEEP %s%n", "✓", "a");
        stream.print((Object) "✗");
        stream.print('■');
        stream.print(new char[] {'■'});
        stream.append("▶");
        stream.flush();
        assertEquals(">> http://localhost:8081/" + NEW_LINE + "+ KEEP a" + NEW_LINE + "-##>>", bytes.toString(StandardCharsets.US_ASCII));
    }

    @Test
    void theTextIsWrittenInTheCharacterSetOfTheProfile() {
        final ConsolePrintStream stream = new ConsolePrintStream(bytes, ConsoleProfile.ofTerminal(GERMAN_WINDOWS, false));
        stream.print("Jürgen ■");
        stream.flush();
        assertArrayEquals("Jürgen ■".getBytes(GERMAN_WINDOWS), bytes.toByteArray());
    }

    @Test
    void bytesPassUnchanged() {
        final ConsolePrintStream stream = new ConsolePrintStream(bytes, ConsoleProfile.ofTerminal(StandardCharsets.US_ASCII, false));
        final byte[] encoded = "▶".getBytes(StandardCharsets.UTF_8);
        stream.write(encoded, 0, encoded.length);
        stream.flush();
        assertArrayEquals(encoded, bytes.toByteArray());
    }
}
