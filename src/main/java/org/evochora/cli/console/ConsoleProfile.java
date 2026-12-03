package org.evochora.cli.console;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * How text has to be written to one of the standard streams so that it arrives as intended.
 *
 * @param charset    the character set the bytes of the stream are read in
 * @param colors     whether what reads the stream interprets color codes
 * @param plainForms the special characters that are written in their plain form, each with it
 */
public record ConsoleProfile(Charset charset, boolean colors, Map<Character, String> plainForms) {

    /** A color code, as the level highlighting and a few messages write it */
    private static final Pattern COLOR_CODE = Pattern.compile("\u001B\\[[0-9;]*m");
    private static final char ESCAPE = '\u001B';
    private static final char LAST_ASCII = '\u007F';

    /**
     * The profile of a stream that ends in a file, a pipe or a log collector. Nothing says what
     * will read it and in which character set, so the special characters are written in their
     * plain form, and no color codes, which nothing there interprets. Text from elsewhere, such
     * as a path, is written in UTF-8.
     */
    public static final ConsoleProfile NO_TERMINAL =
            new ConsoleProfile(StandardCharsets.UTF_8, false, ConsoleSymbols.plainForms());

    /**
     * Returns the profile of a terminal.
     *
     * @param charset the character set of the terminal, or null where it is not known; the output
     *                is then plain ASCII
     * @param colors  whether the terminal interprets color codes
     * @return the profile, with the plain form of every special character the terminal cannot
     *         represent
     */
    public static ConsoleProfile ofTerminal(final Charset charset, final boolean colors) {
        final Charset known = charset != null ? charset : StandardCharsets.US_ASCII;
        return new ConsoleProfile(known, colors, ConsoleSymbols.plainFormsFor(known));
    }

    /**
     * Removes the color codes from a text.
     *
     * @param text a text that may carry color codes
     * @return the text without them
     */
    public static String withoutColorCodes(final String text) {
        return text.indexOf(ESCAPE) < 0 ? text : COLOR_CODE.matcher(text).replaceAll("");
    }

    /**
     * Fits a text to the stream: removes the color codes where they would not be interpreted, and
     * writes the special characters the stream cannot represent in their plain form.
     *
     * @param text the text as the program wrote it
     * @return the text as the stream gets it; the same object where nothing had to change
     */
    public String fit(final String text) {
        boolean special = false;
        for (int i = 0; i < text.length() && !special; i++) {
            final char character = text.charAt(i);
            special = character > LAST_ASCII || character == ESCAPE;
        }
        if (!special) {
            return text;
        }
        final String colored = colors ? text : withoutColorCodes(text);
        if (plainForms.isEmpty()) {
            return colored;
        }
        final StringBuilder fitted = new StringBuilder(colored.length());
        for (int i = 0; i < colored.length(); i++) {
            final char character = colored.charAt(i);
            final String plain = plainForms.get(character);
            if (plain != null) {
                fitted.append(plain);
            } else {
                fitted.append(character);
            }
        }
        return fitted.toString();
    }
}
