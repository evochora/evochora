package org.evochora.cli;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;

import org.evochora.junit.extensions.logging.TestLogging;
import org.slf4j.LoggerFactory;
import org.slf4j.Marker;
import org.slf4j.helpers.FormattingTuple;
import org.slf4j.helpers.MessageFormatter;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.LoggerContextListener;
import ch.qos.logback.classic.turbo.TurboFilter;
import ch.qos.logback.core.spi.FilterReply;

/**
 * One call of the command line in a test, carried out through
 * {@link CommandLineInterface#execute(PrintWriter, PrintWriter, String...)}, with what it wrote and
 * what it logged.
 * <p>
 * The log is recorded as events, not as text: a test runs on the logging of the tests, and the watch
 * over the log takes a line a test expects out before it is written. After the call the logging of
 * the tests is restored, whatever the call set.
 *
 * @param exitCode the exit code of the call
 * @param out what the commands wrote to their output
 * @param err what the commands wrote to their error output
 * @param systemErr what was written to {@code System.err} during the call
 * @param log what the call logged at a level its logger lets pass, in the order it was logged
 */
public record CliCall(int exitCode, String out, String err, String systemErr, List<LogEvent> log) {

    /**
     * One event of the log.
     *
     * @param level the level it was logged at
     * @param logger the name of the logger
     * @param message the message with its arguments
     * @param thrown the exception logged with it, whose stack trace the log would show, or {@code null}
     * @param appender the appender the logging was set up with at that moment, or {@code null}
     *                 before the call set it up
     */
    public record LogEvent(Level level, String logger, String message, Throwable thrown, String appender) {
    }

    /**
     * Carries out one call of the command line.
     *
     * @param args the arguments of the call
     * @return the call with its exit code, what it wrote and what it logged
     */
    public static CliCall of(String... args) {
        StringWriter out = new StringWriter();
        StringWriter err = new StringWriter();
        ByteArrayOutputStream systemErr = new ByteArrayOutputStream();
        PrintStream originalErr = System.err;
        LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
        LogRecorder recorder = new LogRecorder();
        int exitCode;
        try {
            System.setErr(new PrintStream(systemErr, true, StandardCharsets.UTF_8));
            context.addListener(recorder);
            context.getTurboFilterList().add(0, recorder);
            exitCode = CommandLineInterface.execute(new PrintWriter(out, true), new PrintWriter(err, true), args);
        } finally {
            System.setErr(originalErr);
            context.removeListener(recorder);
            TestLogging.restore();
        }
        return new CliCall(exitCode, out.toString(), err.toString(), systemErr.toString(StandardCharsets.UTF_8),
            List.copyOf(recorder.events));
    }

    /**
     * Carries out one call of the command line on the Logback configuration the application ships,
     * for a test whose subject is the formats that configuration offers.
     *
     * @param args the arguments of the call
     * @return the call with its exit code, what it wrote and what it logged
     */
    public static CliCall onTheShippedLogging(String... args) {
        TestLogging.use("logback.xml");
        return of(args);
    }

    /**
     * Returns what the call logged at WARN and above.
     *
     * @return the events in the order they were logged
     */
    public List<LogEvent> faults() {
        return log.stream().filter(event -> event.level().isGreaterOrEqual(Level.WARN)).toList();
    }

    /**
     * Returns the messages the call logged, whatever their level.
     *
     * @return the messages in the order they were logged
     */
    public List<String> messages() {
        return log.stream().map(LogEvent::message).toList();
    }

    /**
     * Returns everything the call wrote and logged.
     *
     * @return its output, its error output, {@code System.err} and the messages of the log, one after
     *         the other
     */
    public String all() {
        return out + err + systemErr + messages().stream().collect(Collectors.joining(System.lineSeparator()));
    }

    /**
     * Records the log. It stands first among the turbo filters, before the watch over the log takes
     * an expected line out, and enters itself again after each reset of the Logback context.
     */
    private static final class LogRecorder extends TurboFilter implements LoggerContextListener {

        private final List<LogEvent> events = new CopyOnWriteArrayList<>();

        /** Takes every call up that logs, and passes over a question whether a level is enabled. */
        @Override
        public FilterReply decide(Marker marker, Logger logger, Level level, String format, Object[] params, Throwable t) {
            boolean question = format == null && params == null && t == null;
            if (!question && level.isGreaterOrEqual(logger.getEffectiveLevel())) {
                FormattingTuple formatted = MessageFormatter.arrayFormat(format, params);
                events.add(new LogEvent(level, logger.getName(), formatted.getMessage(),
                    t != null ? t : formatted.getThrowable(),
                    logger.getLoggerContext().getProperty("evochora.logging.format")));
            }
            return FilterReply.NEUTRAL;
        }

        @Override
        public boolean isResetResistant() {
            return true;
        }

        @Override
        public void onReset(LoggerContext context) {
            context.getTurboFilterList().add(0, this);
        }

        @Override
        public void onStart(LoggerContext context) {
            // The recorder is entered by the call
        }

        @Override
        public void onStop(LoggerContext context) {
            // A stopped context logs nothing
        }

        @Override
        public void onLevelChange(Logger logger, Level level) {
            // The level is asked at each event
        }
    }
}
