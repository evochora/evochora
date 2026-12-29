package org.evochora.cli.console;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.joran.JoranConfigurator;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.LoggingEvent;
import ch.qos.logback.classic.util.LogbackMDCAdapter;
import ch.qos.logback.core.ConsoleAppender;
import ch.qos.logback.core.encoder.Encoder;

/**
 * The lines of the log as the shipped {@code logback.xml} encodes them. A test runs without a
 * terminal, so standard error has the profile of a file here: UTF-8, every character, no color.
 */
@Tag("integration")
class ConsoleLogTest {

    private static final String READY = "\u001B[1;30;42m READY \u001B[0m \u001B[1;32m▶\u001B[0m http://localhost:8081/";

    private LoggerContext context;

    @BeforeEach
    void setUp() {
        context = new LoggerContext();
        // A context of its own has no adapter for the diagnostic context, which the JSON encoder reads
        context.setMDCAdapter(new LogbackMDCAdapter());
    }

    @AfterEach
    void tearDown() {
        context.stop();
    }

    @Test
    void aLineOfThePlainLogCarriesNoColorCodeWhereNoTerminalReadsIt() throws Exception {
        final String line = new String(encoderOf("PLAIN").encode(event(READY)), StandardCharsets.UTF_8);
        assertFalse(line.contains("\u001B"), line);
        assertTrue(line.contains("INFO   READY  >> http://localhost:8081/"), line);
    }

    @Test
    void aLineOfTheDetailedLogIsFittedTheSameWay() throws Exception {
        final String line = new String(encoderOf("DETAILED").encode(event(READY)), StandardCharsets.UTF_8);
        assertFalse(line.contains("\u001B"), line);
        assertTrue(line.contains(" READY  >> http://localhost:8081/"), line);
    }

    @Test
    void theJsonLogCarriesNoColorCodeAndEveryCharacter() throws Exception {
        final String line = new String(encoderOf("JSON").encode(event(READY)), StandardCharsets.UTF_8);
        assertFalse(line.contains("\\u001B"), line);
        assertFalse(line.contains("\u001B"), line);
        assertTrue(line.contains("\"message\":\" READY  ▶ http://localhost:8081/\""), line);
    }

    /** The property of the Logback context that selects the appender is no part of the log. */
    @Test
    void theJsonLogDoesNotNameTheAppender() throws Exception {
        final String line = new String(encoderOf("JSON").encode(event("Node started.")), StandardCharsets.UTF_8);
        assertFalse(line.contains("evochora.logging.format"), line);
        assertTrue(line.contains("\"level\":\"INFO\""), line);
    }

    @Test
    void theMaskerLeavesAValueWithoutColorCodeToTheEncoder() {
        final ColorCodeMasker masker = new ColorCodeMasker();
        assertEquals(null, masker.mask(null, "Node started."));
        assertEquals(null, masker.mask(null, 42));
        assertEquals(" READY ", masker.mask(null, "\u001B[1;30;42m READY \u001B[0m"));
    }

    private Encoder<ILoggingEvent> encoderOf(final String appender) throws Exception {
        context.putProperty("evochora.logging.format", appender);
        final JoranConfigurator configurator = new JoranConfigurator();
        configurator.setContext(context);
        configurator.doConfigure(getClass().getClassLoader().getResource("logback.xml"));
        final ConsoleAppender<ILoggingEvent> console = (ConsoleAppender<ILoggingEvent>)
                context.getLogger(Logger.ROOT_LOGGER_NAME).getAppender(appender);
        return console.getEncoder();
    }

    private ILoggingEvent event(final String message) {
        final ch.qos.logback.classic.Logger logger = context.getLogger("org.evochora.Test");
        return new LoggingEvent(ConsoleLogTest.class.getName(), logger, Level.INFO, message, null, null);
    }
}
