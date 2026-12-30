package org.evochora.junit.extensions.logging;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.LoggerContextListener;
import ch.qos.logback.classic.turbo.TurboFilter;
import ch.qos.logback.core.spi.FilterReply;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.AfterTestExecutionCallback;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.DynamicTestInvocationContext;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.InvocationInterceptor;
import org.junit.jupiter.api.extension.TestExecutionExceptionHandler;
import org.junit.jupiter.api.extension.TestWatcher;
import org.slf4j.LoggerFactory;
import org.slf4j.Marker;
import org.slf4j.helpers.FormattingTuple;
import org.slf4j.helpers.MessageFormatter;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;

/**
 * Watches the log of every test: a test that logs at WARN or above without announcing it with
 * {@link ExpectLog} or {@link AllowLog} fails, and so does one whose expected log never comes.
 * <p>
 * A test that fails carries its log in the test report, attached to its failure as a suppressed
 * exception: first what was logged while the classes around the test were set up, from the outermost
 * class to its own, then what the test logged. The log holds the calls of the loggers of Evochora
 * from DEBUG on and those of all others from INFO on, whatever level the loggers have. A test that
 * passes leaves nothing.
 */
public class LogWatchExtension implements BeforeAllCallback, BeforeEachCallback, AfterAllCallback,
        AfterTestExecutionCallback, AfterEachCallback, TestExecutionExceptionHandler, TestWatcher,
        InvocationInterceptor {

    private static final String STORE_NAMESPACE = "org.evochora.junit.extensions.logging.LogWatchExtension";
    private static final String LOG_OF_THE_TEST = "Log of the test";

    @Override
    public void beforeAll(ExtensionContext context) {
        ExtensionContext.Store store = context.getStore(ExtensionContext.Namespace.create(STORE_NAMESPACE));
        ValidationRules rules = resolveRules(context);
        LoggerContext lc = (LoggerContext) LoggerFactory.getILoggerFactory();
        TestScopedTurboFilter filter = new TestScopedTurboFilter(rules,
                context.getRequiredTestClass().getSimpleName(), filterOf(context));
        filter.start();
        lc.addTurboFilter(filter);
        lc.addListener(filter);
        store.put("filter", filter);
        store.put("rules", rules);
        // Events are already empty in a new filter, but clearEvents() ensures clean state
        filter.clearEvents();
    }

    /** The watch of the class of the context or, before that class has one, of the class around it; {@code null} if there is none. */
    private static TestScopedTurboFilter filterOf(ExtensionContext context) {
        return context.getStore(ExtensionContext.Namespace.create(STORE_NAMESPACE))
                .get("filter", TestScopedTurboFilter.class);
    }

    @Override
    public void beforeEach(ExtensionContext context) {
        // Clear events from previous test FIRST to ensure clean slate
        // Then update rules for current test method
        TestScopedTurboFilter filter = filterOf(context);
        if (filter != null) {
            // CRITICAL: Clear events BEFORE updating rules to ensure proper isolation
            filter.clearEvents();
            filter.testStarted();
            
            // Now update rules for the new test method
            ValidationRules methodRules = resolveRules(context);
            filter.updateRules(methodRules);
        }
    }

    @Override
    public void handleTestExecutionException(ExtensionContext context, Throwable throwable) throws Throwable {
        throw throwable;
    }

    /**
     * Runs right after the test method, before its {@code @AfterEach} methods: from here on an
     * event belongs to the teardown, which the report says, so that a log written while a server
     * or a service is stopped is told apart from one written while the test ran.
     */
    @Override
    public void afterTestExecution(ExtensionContext context) {
        TestScopedTurboFilter filter = filterOf(context);
        if (filter != null) {
            filter.testMethodEnded();
        }
    }

    @Override
    public void afterAll(ExtensionContext context) {
        ExtensionContext.Store store = context.getStore(ExtensionContext.Namespace.create(STORE_NAMESPACE));
        TestScopedTurboFilter filter = store.remove("filter", TestScopedTurboFilter.class);

        if (filter != null) {
            context.getExecutionException().ifPresent(failure ->
                    filter.attachLogTo(failure, "Log since the last test ended"));
            LoggerContext lc = (LoggerContext) LoggerFactory.getILoggerFactory();
            lc.removeListener(filter);
            lc.getTurboFilterList().remove(filter);
            filter.stop();
            filter.classEnded();
        }
    }

    /** Called once everything that belongs to the test is over, its teardown and the check of its log included. */
    @Override
    public void testFailed(ExtensionContext context, Throwable cause) {
        TestScopedTurboFilter filter = filterOf(context);
        if (filter != null) {
            filter.attachLogTo(cause, LOG_OF_THE_TEST);
            filter.testEnded();
        }
    }

    @Override
    public void testSuccessful(ExtensionContext context) {
        dropLog(context);
    }

    @Override
    public void testAborted(ExtensionContext context, Throwable cause) {
        dropLog(context);
    }

    private static void dropLog(ExtensionContext context) {
        TestScopedTurboFilter filter = filterOf(context);
        if (filter != null) {
            filter.testEnded();
        }
    }

    /**
     * JUnit tells a {@link TestWatcher} nothing of a dynamic test, so its failure gets the log here:
     * what its factory logged up to then, the dynamic tests before it included.
     */
    @Override
    public void interceptDynamicTest(Invocation<Void> invocation, DynamicTestInvocationContext dynamicTest,
                                     ExtensionContext context) throws Throwable {
        try {
            invocation.proceed();
        } catch (Throwable failure) {
            TestScopedTurboFilter filter = filterOf(context);
            if (filter != null) {
                filter.attachLogTo(failure, LOG_OF_THE_TEST);
            }
            throw failure;
        }
    }

    @Override
    public void afterEach(ExtensionContext context) {
        AssertionError violation = checkLog(context);
        if (context.getRequiredTestMethod().isAnnotationPresent(TestFactory.class)) {
            // The factory itself is no test a TestWatcher is told of either
            Optional.<Throwable>ofNullable(violation).or(context::getExecutionException)
                    .ifPresentOrElse(failure -> testFailed(context, failure), () -> dropLog(context));
        }
        if (violation != null) {
            throw violation;
        }
    }

    /** Checks the log of the test against its rules and returns the violation, or {@code null} if there is none. */
    private AssertionError checkLog(ExtensionContext context) {
        TestScopedTurboFilter filter = filterOf(context);

        if (filter != null) {
            // Resolve rules for the current test method (not class-level rules)
            ValidationRules rules = resolveRules(context);
            List<CapturedEvent> events = filter.getCapturedEvents();

            List<String> unexpected = findUnexpected(events, rules);
            List<String> missingExpected = findMissingExpected(events, rules);

            if (!unexpected.isEmpty() || !missingExpected.isEmpty()) {
                StringBuilder sb = new StringBuilder();
                if (!unexpected.isEmpty()) {
                    sb.append("Unexpected logs:\n");
                    unexpected.forEach(msg -> sb.append("  ").append(msg).append('\n'));
                }
                if (!missingExpected.isEmpty()) {
                    sb.append("Missing expected logs:\n");
                    missingExpected.forEach(msg -> sb.append("  ").append(msg).append('\n'));
                }
                return new AssertionError(sb.toString());
            }

            // NOTE: Events are NOT cleared here - they will be cleared in beforeEach() of the next test
            // This ensures proper isolation and prevents race conditions between tests
        }
        return null;
    }

    private ValidationRules resolveRules(ExtensionContext context) {
        FailOnLog fail = context.getElement().map(el -> el.getAnnotation(FailOnLog.class))
                .orElse(context.getTestClass().map(c -> c.getAnnotation(FailOnLog.class)).orElse(null));
        AllowLog[] allows = findAllowLogs(context);
        ExpectLog[] expects = findExpectLogs(context);

        LogLevel minLevel = (fail != null) ? fail.level() : LogLevel.WARN;
        boolean disabled = (fail != null) && fail.disabled();
        return new ValidationRules(minLevel, disabled, allows, expects);
    }

    private AllowLog[] findAllowLogs(ExtensionContext context) {
        AllowLog[] fromElement = context.getElement().map(el -> el.getAnnotationsByType(AllowLog.class)).orElse(new AllowLog[0]);
        AllowLog[] fromClass = context.getTestClass().map(c -> c.getAnnotationsByType(AllowLog.class)).orElse(new AllowLog[0]);
        AllowLog[] merged = new AllowLog[fromElement.length + fromClass.length];
        System.arraycopy(fromClass, 0, merged, 0, fromClass.length);
        System.arraycopy(fromElement, 0, merged, fromClass.length, fromElement.length);
        return merged;
    }

    private ExpectLog[] findExpectLogs(ExtensionContext context) {
        ExpectLog[] fromElement = context.getElement().map(el -> el.getAnnotationsByType(ExpectLog.class)).orElse(new ExpectLog[0]);
        ExpectLog[] fromClass = context.getTestClass().map(c -> c.getAnnotationsByType(ExpectLog.class)).orElse(new ExpectLog[0]);
        ExpectLog[] merged = new ExpectLog[fromElement.length + fromClass.length];
        System.arraycopy(fromClass, 0, merged, 0, fromClass.length);
        System.arraycopy(fromElement, 0, merged, fromClass.length, fromElement.length);
        return merged;
    }

    private List<String> findUnexpected(List<CapturedEvent> events, ValidationRules rules) {
        if (rules.disabled) return List.of();
        List<String> result = new ArrayList<>();
        for (CapturedEvent e : events) {
            if (!isAtLeast(e.level, rules.minLevel)) continue;
            if (isAllowed(e, rules.allows)) continue;
            if (isExpected(e, rules.expects)) continue;
            result.add(format(e));
        }
        return result;
    }

    private List<String> findMissingExpected(List<CapturedEvent> events, ValidationRules rules) {
        List<String> result = new ArrayList<>();
        for (ExpectLog exp : rules.expects) {
            long count = events.stream().filter(e -> matches(e, exp)).count();
            if (count < exp.occurrences()) {
                result.add(String.format("Expected %d x [%s] logger=\"%s\" message=\"%s\", but found %d.",
                        exp.occurrences(), exp.level(), exp.loggerPattern(), exp.messagePattern(), count));
            }
        }
        return result;
    }

    private boolean matches(CapturedEvent e, ExpectLog exp) {
        return e.level.equals(toLogback(exp.level())) &&
               Pattern.matches(exp.loggerPattern(), e.loggerName) &&
               Pattern.matches(exp.messagePattern(), e.message);
    }

    private boolean isAllowed(CapturedEvent e, AllowLog[] allows) {
        for (AllowLog a : allows) {
            if (e.level.equals(toLogback(a.level())) &&
                Pattern.matches(a.loggerPattern(), e.loggerName) &&
                Pattern.matches(a.messagePattern(), e.message)) {
                return true;
            }
        }
        return false;
    }

    private boolean isExpected(CapturedEvent e, ExpectLog[] expects) {
        for (ExpectLog exp : expects) {
            if (matches(e, exp)) {
                return true;
            }
        }
        return false;
    }

    private boolean isAtLeast(Level level, LogLevel minLevel) {
        return level.isGreaterOrEqual(toLogback(minLevel));
    }

    /**
     * One unexpected event for the report: the line as logged, where and when it was logged, what
     * was thrown with it, by class and causes first and as a stack trace below, then the stack of
     * the thread that logged it and the stacks of the other threads of the system at that moment,
     * so that a failure that only the log shows can be traced to the code that produced it and to
     * what the rest of the system was doing.
     */
    private String format(CapturedEvent e) {
        String line = String.format("[%s] %s - %s", e.level, e.loggerName, e.message);
        String where = String.format("    (thread %s, %d ms after the test began, %s)",
                e.thread, e.millisSinceTestStart, e.duringTeardown ? "during the teardown" : "while the test ran");
        StringBuilder report = new StringBuilder(line);
        if (e.throwable.isEmpty()) {
            report.append('\n').append(where);
        } else {
            report.append("\n    ").append(e.throwable).append('\n').append(where).append('\n').append(e.stackTrace);
        }
        if (!e.loggingStack.isEmpty()) {
            report.append("\n    logged from:\n").append(e.loggingStack);
        }
        if (!e.threadDump.isEmpty()) {
            report.append("\n    other threads at that moment:\n").append(e.threadDump);
        }
        return report.toString();
    }

    private static Level toLogback(LogLevel lvl) {
        return switch (lvl) {
            case INFO -> Level.INFO;
            case WARN -> Level.WARN;
            case ERROR -> Level.ERROR;
        };
    }

    /**
     * The watch over the log of one test class. A reset of the Logback context, such as every call
     * of the command line makes, takes all turbo filters away; as a listener of the context the
     * watch learns of it and enters itself again.
     */
    private static class TestScopedTurboFilter extends TurboFilter implements LoggerContextListener {
        private final List<CapturedEvent> events = new CopyOnWriteArrayList<>();
        private final String className;
        /** The watch of the class around this one, {@code null} if there is none. */
        private final TestScopedTurboFilter outer;
        /** What was logged from the beginning of the class to its first test. */
        private final LogPart setup = new LogPart();
        /** What was logged since the last test ended, which is the log of the test while one runs. */
        private final LogPart test = new LogPart();
        /** The part that takes up what is logged now, {@code null} while a class nested in this one runs. */
        private volatile LogPart recording = setup;
        private volatile long testStartNanos = System.nanoTime();
        private volatile boolean testMethodEnded;
        private volatile ValidationRules rules;

        TestScopedTurboFilter(ValidationRules rules, String className, TestScopedTurboFilter outer) {
            this.rules = rules;
            this.className = className;
            this.outer = outer;
            if (outer != null) {
                outer.recording = null;
            }
        }

        @Override
        public boolean isResetResistant() {
            return true;
        }

        @Override
        public void onReset(LoggerContext context) {
            start();
            context.addTurboFilter(this);
        }

        @Override
        public void onStart(LoggerContext context) {
            // The watch is entered by the extension
        }

        @Override
        public void onStop(LoggerContext context) {
            // A stopped context logs nothing
        }

        @Override
        public void onLevelChange(Logger logger, Level level) {
            // The watch sees every call, whatever level the logger has
        }

        void updateRules(ValidationRules newRules) {
            this.rules = newRules;
        }

        /**
         * Sees every log call of the test before the logger's level filters it, and also every
         * question whether a level is enabled, such as {@code isWarnEnabled()}, which Logback
         * passes here without message, arguments or exception. Such a question logs nothing, so
         * it is neither counted nor kept in the log of the test. A log call with a {@code null} message
         * and nothing else arrives in the same form and is passed over as well.
         */
        @Override
        public FilterReply decide(Marker marker, Logger logger, Level level, String format, Object[] params, Throwable t) {
            if (format == null && params == null && t == null) {
                return FilterReply.NEUTRAL;
            }
            LogPart part = recording;
            boolean kept = part != null && level.isGreaterOrEqual(
                    logger.getName().startsWith("org.evochora.") ? Level.DEBUG : Level.INFO);
            boolean watched = level.isGreaterOrEqual(toLogback(rules.minLevel));
            if (!kept && !watched) {
                return FilterReply.NEUTRAL;
            }
            long millis = (System.nanoTime() - testStartNanos) / 1_000_000L;
            boolean teardown = testMethodEnded;
            String thread = Thread.currentThread().getName();
            FormattingTuple formatted = MessageFormatter.arrayFormat(format, params);
            String message = format == null ? "" : formatted.getMessage();
            Throwable thrown = t != null ? t : formatted.getThrowable();
            if (kept) {
                part.add(new LogEntry(millis, level, logger.getName(), message, describe(thrown), thread, teardown));
            }
            if (watched) {
                boolean allowed = isAllowedLocal(logger.getName(), level, message, rules.allows);
                boolean expected = isExpectedLocal(logger.getName(), level, message, rules.expects);
                boolean reported = !rules.disabled && !allowed && !expected;
                CapturedEvent ev = new CapturedEvent(logger.getName(), level, message,
                        describe(thrown), stackTraceOf(thrown), thread, millis, teardown,
                        reported ? loggingStack() : "", reported ? otherThreads() : "");
                events.add(ev);
                if (allowed || expected) {
                    return FilterReply.DENY;
                }
            }
            return FilterReply.NEUTRAL;
        }

        /**
         * Attaches the log to a failure, by which the test report shows it with the test that failed.
         *
         * @param failure the failure
         * @param heading what the log after the setup of the classes is
         */
        void attachLogTo(Throwable failure, String heading) {
            StringBuilder log = new StringBuilder();
            appendSetup(log);
            test.appendTo(log, heading);
            if (!log.isEmpty()) {
                failure.addSuppressed(new AttachedLog(log.toString()));
            }
        }

        /** Appends what was logged during the setup of the classes, the outermost first. */
        private void appendSetup(StringBuilder log) {
            if (outer != null) {
                outer.appendSetup(log);
            }
            setup.appendTo(log, "Log of the setup of " + className);
        }

        /** Drops the log of the test that ended; from here on the log is that of the next one. */
        void testEnded() {
            test.clear();
            testStarted();
        }

        /** Hands the recording back to the class around this one, whose setup is over with it. */
        void classEnded() {
            if (outer != null) {
                outer.testEnded();
            }
        }

        /**
         * The stack of the thread logging an event, taken while it logs, without the frames of the
         * logging libraries and of this extension: it shows where the event was logged, which for a
         * throwable is where it was caught, not where it was created.
         */
        private static String loggingStack() {
            StringBuilder sb = new StringBuilder();
            int frames = 0;
            for (StackTraceElement frame : Thread.currentThread().getStackTrace()) {
                String cls = frame.getClassName();
                if (cls.startsWith("java.lang.Thread") || cls.startsWith("ch.qos.logback")
                        || cls.startsWith("org.slf4j") || cls.startsWith(LogWatchExtension.class.getName())) {
                    continue;
                }
                sb.append("        at ").append(frame).append('\n');
                if (++frames == 40) {
                    sb.append("        ...\n");
                    break;
                }
            }
            return sb.toString().stripTrailing();
        }

        /**
         * The stacks of the other threads at the moment an event is logged, limited to threads that
         * run code of the system, Jetty or Javalin, and to the top of each stack, so that the report
         * shows what the rest of the system was doing, for example a test stopping a server while
         * the server still answers.
         */
        private static String otherThreads() {
            StringBuilder sb = new StringBuilder();
            Thread self = Thread.currentThread();
            for (Map.Entry<Thread, StackTraceElement[]> entry : Thread.getAllStackTraces().entrySet()) {
                Thread thread = entry.getKey();
                StackTraceElement[] frames = entry.getValue();
                if (thread == self || !runsTheSystem(frames)) {
                    continue;
                }
                sb.append("        \"").append(thread.getName()).append("\" ").append(thread.getState()).append('\n');
                for (int i = 0; i < frames.length && i < 30; i++) {
                    sb.append("            at ").append(frames[i]).append('\n');
                }
                if (frames.length > 30) {
                    sb.append("            ...\n");
                }
                if (sb.length() > 20000) {
                    sb.append("        ... (cut)\n");
                    break;
                }
            }
            return sb.toString().stripTrailing();
        }

        private static boolean runsTheSystem(StackTraceElement[] frames) {
            for (StackTraceElement frame : frames) {
                String cls = frame.getClassName();
                if (cls.startsWith("org.evochora.") || cls.startsWith("org.eclipse.jetty.") || cls.startsWith("io.javalin.")) {
                    return true;
                }
            }
            return false;
        }

        List<CapturedEvent> getCapturedEvents() {
            return new ArrayList<>(events);
        }

        void testStarted() {
            recording = test;
            testStartNanos = System.nanoTime();
            testMethodEnded = false;
        }

        void testMethodEnded() {
            testMethodEnded = true;
        }

        void clearEvents() {
            events.clear();
        }

        /**
         * Describes a logged throwable by the class and message of it and of each of its causes, so
         * that a test failing on an unexpected log shows what was thrown.
         *
         * @param thrown the throwable logged with the event, or {@code null}
         * @return the description, empty if nothing was thrown
         */
        private static String describe(Throwable thrown) {
            StringBuilder sb = new StringBuilder();
            for (Throwable c = thrown; c != null && sb.length() < 2000; c = c.getCause() == c ? null : c.getCause()) {
                if (sb.length() > 0) {
                    sb.append(" <- caused by ");
                }
                sb.append(c.getClass().getName());
                if (c.getMessage() != null) {
                    sb.append(": ").append(c.getMessage());
                }
            }
            return sb.toString();
        }

        /**
         * The stack trace of what was thrown, with its causes, as the JDK prints it, every line
         * indented for the report, cut after a bound so that a deep trace cannot flood it.
         */
        private static String stackTraceOf(Throwable thrown) {
            if (thrown == null) {
                return "";
            }
            java.io.StringWriter out = new java.io.StringWriter();
            thrown.printStackTrace(new java.io.PrintWriter(out));
            String trace = out.toString().stripTrailing();
            if (trace.length() > 12000) {
                trace = trace.substring(0, 12000) + "\n... (cut)";
            }
            return trace.indent(8).stripTrailing();
        }

        private static boolean isExpectedLocal(String loggerName, Level level, String message, ExpectLog[] expects) {
            for (ExpectLog exp : expects) {
                if (level.isGreaterOrEqual(toLogback(exp.level())) &&
                    Pattern.matches(exp.loggerPattern(), loggerName) &&
                    Pattern.matches(exp.messagePattern(), message)) {
                    return true;
                }
            }
            return false;
        }

        private static boolean isAllowedLocal(String loggerName, Level level, String message, AllowLog[] allows) {
            for (AllowLog a : allows) {
                if (level.isGreaterOrEqual(toLogback(a.level())) &&
                    Pattern.matches(a.loggerPattern(), loggerName) &&
                    Pattern.matches(a.messagePattern(), message)) {
                    return true;
                }
            }
            return false;
        }
    }

    /** One part of the log, the last entries of it, oldest first. */
    private static class LogPart {
        private static final int LIMIT = 2000;

        private final Deque<LogEntry> entries = new ArrayDeque<>();
        private int dropped;

        synchronized void add(LogEntry entry) {
            if (entries.size() == LIMIT) {
                entries.removeFirst();
                dropped++;
            }
            entries.addLast(entry);
        }

        synchronized void clear() {
            entries.clear();
            dropped = 0;
        }

        /** Appends the entries under the heading, and nothing if there are none. */
        synchronized void appendTo(StringBuilder log, String heading) {
            if (entries.isEmpty()) {
                return;
            }
            log.append(heading).append(":\n");
            if (dropped > 0) {
                log.append("  ... ").append(dropped).append(" earlier entries dropped\n");
            }
            entries.forEach(entry -> log.append("  ").append(entry).append('\n'));
        }
    }

    /**
     * One log call.
     *
     * @param millis how long after the beginning of the setup or of the test it was logged
     * @param level the level
     * @param logger the name of the logger
     * @param message the message with its arguments
     * @param thrown what was thrown, by class and message along its causes; empty if nothing
     * @param thread the thread that logged it
     * @param teardown whether the test method had ended
     */
    private record LogEntry(long millis, Level level, String logger, String message, String thrown, String thread,
                            boolean teardown) {
        @Override
        public String toString() {
            return String.format("%6d ms [%s] %s - %s%s (thread %s%s)", millis, level, logger, message,
                    thrown.isEmpty() ? "" : " | " + thrown, thread, teardown ? ", teardown" : "");
        }
    }

    /** Carries the log to the report, where a suppressed exception is printed with the failure; it has no stack trace. */
    private static final class AttachedLog extends Exception {
        private static final long serialVersionUID = 1L;

        AttachedLog(String log) {
            super(log, null, false, false);
        }

        /** The log alone, without the name of this class. */
        @Override
        public String toString() {
            return getMessage();
        }
    }

    private static class CapturedEvent {
        final String loggerName;
        final Level level;
        final String message;
        /** What was thrown with the event, by class and message along its causes; empty if nothing. */
        final String throwable;
        /** The stack trace of what was thrown, with its causes, indented for the report; empty if nothing. */
        final String stackTrace;
        /** The thread the event was logged on. */
        final String thread;
        /** How long after the start of the test the event was logged. */
        final long millisSinceTestStart;
        /** Whether the event was logged after the test method had ended, in its teardown. */
        final boolean duringTeardown;
        /** The stack of the logging thread when it logged, for an event the report will show; else empty. */
        final String loggingStack;
        /** The stacks of the other threads when the event was logged, for an event the report will show; else empty. */
        final String threadDump;

        CapturedEvent(String loggerName, Level level, String message, String throwable, String stackTrace,
                      String thread, long millisSinceTestStart, boolean duringTeardown,
                      String loggingStack, String threadDump) {
            this.loggerName = loggerName;
            this.level = level;
            this.message = message != null ? message : "";
            this.throwable = throwable;
            this.stackTrace = stackTrace;
            this.thread = thread;
            this.millisSinceTestStart = millisSinceTestStart;
            this.duringTeardown = duringTeardown;
            this.loggingStack = loggingStack;
            this.threadDump = threadDump;
        }
    }

    private static class ValidationRules {
        final LogLevel minLevel;
        final boolean disabled;
        final AllowLog[] allows;
        final ExpectLog[] expects;

        ValidationRules(LogLevel minLevel, boolean disabled, AllowLog[] allows, ExpectLog[] expects) {
            this.minLevel = minLevel;
            this.disabled = disabled;
            this.allows = allows;
            this.expects = expects;
        }
    }
}