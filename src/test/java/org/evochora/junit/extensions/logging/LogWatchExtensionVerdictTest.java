package org.evochora.junit.extensions.logging;

import static org.evochora.junit.extensions.logging.LogLevel.WARN;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.platform.testkit.engine.EngineTestKit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Tests what {@link LogWatchExtension} decides about a test from the logs the test writes.
 * <p>
 * Each case is a nested test case class with one test. A test here runs it through the JUnit
 * Platform Test Kit and checks whether that test passed or failed. The nested classes end in
 * {@code TestCase}, so the suite does not run them as tests: some of them fail by design.
 * <p>
 * Their logs pass the watch of this class too, which is therefore switched off: the verdict on a
 * test case is the Test Kit's result.
 */
@Tag("unit")
@FailOnLog(disabled = true)
class LogWatchExtensionVerdictTest {

    private static final Logger LOGGER = LoggerFactory.getLogger(LogWatchExtensionVerdictTest.class);

    @Test
    void aWarnThatIsNotAnnouncedFailsTheTest() {
        assertFails(UnannouncedWarnTestCase.class);
    }

    @Test
    void anErrorThatIsNotAnnouncedFailsTheTest() {
        assertFails(UnannouncedErrorTestCase.class);
    }

    @Test
    void anExpectedWarnPasses() {
        assertPasses(ExpectedWarnTestCase.class);
    }

    @Test
    void anExpectedLogThatNeverComesFailsTheTest() {
        assertFails(MissingExpectedLogTestCase.class);
    }

    @Test
    void anAllowedWarnPasses() {
        assertPasses(AllowedWarnTestCase.class);
    }

    /** An expectation names one level: an error where a warning was expected is the wrong log. */
    @Test
    void anErrorDoesNotMeetAnExpectedWarn() {
        assertFails(ErrorWhereAWarnIsExpectedTestCase.class);
    }

    /** An allowance names one level: allowing a warning does not allow an error. */
    @Test
    void anErrorIsNotCoveredByAnAllowedWarn() {
        assertFails(ErrorWhereAWarnIsAllowedTestCase.class);
    }

    private static void assertPasses(Class<?> testCase) {
        run(testCase, 1, 0);
    }

    private static void assertFails(Class<?> testCase) {
        run(testCase, 0, 1);
    }

    private static void run(Class<?> testCase, int succeeded, int failed) {
        EngineTestKit.engine("junit-jupiter")
            .selectors(selectClass(testCase))
            .execute()
            .testEvents()
            .assertStatistics(stats -> stats.started(1).succeeded(succeeded).failed(failed));
    }

    @ExtendWith(LogWatchExtension.class)
    static class UnannouncedWarnTestCase {
        @Test
        void logsAWarn() {
            LOGGER.warn("a warning");
        }
    }

    @ExtendWith(LogWatchExtension.class)
    static class UnannouncedErrorTestCase {
        @Test
        void logsAnError() {
            LOGGER.error("an error");
        }
    }

    @ExtendWith(LogWatchExtension.class)
    static class ExpectedWarnTestCase {
        @Test
        @ExpectLog(level = WARN, messagePattern = "a warning")
        void logsTheExpectedWarn() {
            LOGGER.warn("a warning");
        }
    }

    @ExtendWith(LogWatchExtension.class)
    static class MissingExpectedLogTestCase {
        @Test
        @ExpectLog(level = WARN, messagePattern = "a warning")
        void logsNothing() {
        }
    }

    @ExtendWith(LogWatchExtension.class)
    static class AllowedWarnTestCase {
        @Test
        @AllowLog(level = WARN, messagePattern = "a warning")
        void logsTheAllowedWarn() {
            LOGGER.warn("a warning");
        }
    }

    @ExtendWith(LogWatchExtension.class)
    static class ErrorWhereAWarnIsExpectedTestCase {
        @Test
        @ExpectLog(level = WARN, messagePattern = "a message")
        void logsAnErrorWithTheExpectedMessage() {
            LOGGER.error("a message");
        }
    }

    @ExtendWith(LogWatchExtension.class)
    static class ErrorWhereAWarnIsAllowedTestCase {
        @Test
        @AllowLog(level = WARN, messagePattern = "a message")
        void logsAnErrorWithTheAllowedMessage() {
            LOGGER.error("a message");
        }
    }
}
