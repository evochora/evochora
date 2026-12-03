package org.evochora.cli.console;

import java.nio.charset.Charset;
import java.nio.charset.CharsetEncoder;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The characters outside ASCII that Evochora itself writes to a console, each with the plain form
 * that stands in for it on a console that cannot represent it.
 * <p>
 * The characters come in groups. The characters of one group appear side by side in the same
 * output, so they change to their plain forms together: a list never shows the mark of one entry
 * as a symbol and that of the next as its plain form. Where a group marks the entries of a list,
 * its plain forms are as wide as its characters, so that the columns stay where they are.
 */
public final class ConsoleSymbols {

    private static final List<Map<Character, String>> GROUPS = List.of(
            // The marks of an entry that is kept and of one that is removed
            Map.of('\u2713', "+", '\u2717', "-"),
            // The block the welcome banner is drawn with
            Map.of('\u25A0', "#"),
            // The pointer in front of the address of the web interface
            Map.of('\u25B6', ">>"));

    private ConsoleSymbols() {
    }

    /**
     * Returns the plain form of every listed character.
     *
     * @return each listed character with its plain form
     */
    public static Map<Character, String> plainForms() {
        final Map<Character, String> plainForms = new HashMap<>();
        GROUPS.forEach(plainForms::putAll);
        return Map.copyOf(plainForms);
    }

    /**
     * Says which characters a console of the given character set gets in their plain form.
     *
     * @param charset the character set of the console
     * @return the plain form of every listed character whose group the character set cannot
     *         represent completely; empty where it represents all of them
     */
    public static Map<Character, String> plainFormsFor(final Charset charset) {
        final CharsetEncoder encoder = charset.newEncoder();
        final Map<Character, String> plainForms = new HashMap<>();
        for (final Map<Character, String> group : GROUPS) {
            if (!group.keySet().stream().allMatch(encoder::canEncode)) {
                plainForms.putAll(group);
            }
        }
        return Map.copyOf(plainForms);
    }
}
