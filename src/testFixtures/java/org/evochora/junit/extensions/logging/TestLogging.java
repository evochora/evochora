package org.evochora.junit.extensions.logging;

import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.ClassicConstants;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.util.ContextInitializer;
import ch.qos.logback.core.joran.spi.JoranException;

/**
 * Sets the logging of the JVM up for a test: from another Logback configuration than that of the
 * tests, and back to it, so that no level and no format a test set holds for a later test of the JVM.
 */
public final class TestLogging {

    private TestLogging() {
    }

    /**
     * Sets the logging up from another Logback configuration, which stays the one Logback finds
     * until {@link #restore()} is called.
     *
     * @param configuration the file as a resource of the class path, such as {@code logback.xml}
     */
    public static void use(String configuration) {
        System.setProperty(ClassicConstants.CONFIG_FILE_PROPERTY, configuration);
        configure();
    }

    /** Takes every level and every property away and sets the logging up from {@code logback-test.xml} again. */
    public static void restore() {
        System.clearProperty(ClassicConstants.CONFIG_FILE_PROPERTY);
        configure();
    }

    private static void configure() {
        LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
        context.reset();
        try {
            new ContextInitializer(context).autoConfig();
        } catch (JoranException e) {
            throw new IllegalStateException("The logging of the test cannot be set up", e);
        }
    }
}
