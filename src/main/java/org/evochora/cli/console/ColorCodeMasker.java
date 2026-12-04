package org.evochora.cli.console;

import net.logstash.logback.mask.ValueMasker;
import tools.jackson.core.TokenStreamContext;

/**
 * Leaves the color codes out of the texts of the JSON log, which programs read.
 */
public class ColorCodeMasker implements ValueMasker {

    @Override
    public Object mask(final TokenStreamContext context, final Object value) {
        if (value instanceof CharSequence text) {
            final String original = text.toString();
            final String plain = ConsoleProfile.withoutColorCodes(original);
            // null tells the encoder that this masker leaves the value as it is
            return plain.equals(original) ? null : plain;
        }
        return null;
    }
}
