package org.evochora.cli.console;

import java.io.OutputStream;
import java.io.PrintStream;

/**
 * A standard stream that fits the text printed to it by its {@link ConsoleProfile} and writes it
 * in the character set of that profile. Bytes written to it pass unchanged: whoever writes bytes
 * has encoded them already.
 */
final class ConsolePrintStream extends PrintStream {

    private final ConsoleProfile profile;

    ConsolePrintStream(final OutputStream target, final ConsoleProfile profile) {
        super(target, true, profile.charset());
        this.profile = profile;
    }

    @Override
    public void print(final String text) {
        super.print(profile.fit(String.valueOf(text)));
    }

    @Override
    public void print(final Object object) {
        print(String.valueOf(object));
    }

    @Override
    public void print(final char[] characters) {
        print(new String(characters));
    }

    @Override
    public void print(final char character) {
        print(String.valueOf(character));
    }
}
