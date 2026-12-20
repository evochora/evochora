package org.evochora.cli;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.util.ContextInitializer;
import ch.qos.logback.core.joran.spi.JoranException;

/**
 * The format of the log given as the Java system property {@code logging.format} holds before the
 * configuration is loaded, so that a configuration file that cannot be loaded is reported in it.
 * <p>
 * The test stands in a class of its own: setting the format up resets the logging, and with it the
 * watch over the log, which therefore does not see the error the call reports. Afterwards the test
 * sets the logging up again as Logback sets it up when the JVM starts.
 */
@Tag("unit")
class CommandLineInterfaceLoggingFormatTest {

    private static final String FORMAT_PROPERTY = "logging.format";
    private static final String APPENDER_PROPERTY = "evochora.logging.format";

    private String appenderBefore;

    @BeforeEach
    void rememberTheAppender() {
        appenderBefore = System.getProperty(APPENDER_PROPERTY);
    }

    @AfterEach
    void restoreTheLogging() throws JoranException {
        System.clearProperty(FORMAT_PROPERTY);
        if (appenderBefore == null) {
            System.clearProperty(APPENDER_PROPERTY);
        } else {
            System.setProperty(APPENDER_PROPERTY, appenderBefore);
        }
        LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
        context.reset();
        new ContextInitializer(context).autoConfig();
    }

    @Test
    void aFileThatCannotBeLoadedIsReportedInTheFormatOfTheSystemProperty(@TempDir Path dir) {
        System.setProperty(FORMAT_PROPERTY, "JSON");

        CliCall call = CliCall.of("-c", dir.resolve("missing.conf").toString(), "probe");

        assertThat(call.exitCode()).isEqualTo(1);
        assertThat(call.systemErr().strip().lines()).singleElement().satisfies(line -> assertThat(line)
            .startsWith("{").contains("\"level\":\"ERROR\"").contains("Configuration file not found"));
    }
}
