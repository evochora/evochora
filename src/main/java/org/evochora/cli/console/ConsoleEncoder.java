package org.evochora.cli.console;

import ch.qos.logback.classic.encoder.PatternLayoutEncoder;
import ch.qos.logback.classic.spi.ILoggingEvent;

/**
 * Encodes the lines of the log for standard error: lays an event out by the pattern, fits the
 * line by the profile of standard error and writes it in the character set of that profile.
 */
public class ConsoleEncoder extends PatternLayoutEncoder {

    private ConsoleProfile profile = ConsoleProfile.NO_TERMINAL;

    @Override
    public void start() {
        profile = Consoles.err();
        setCharset(profile.charset());
        super.start();
    }

    @Override
    public byte[] encode(final ILoggingEvent event) {
        return profile.fit(layout.doLayout(event)).getBytes(profile.charset());
    }
}
