package org.evochora.junit.extensions.logging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;

import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.testkit.engine.EngineTestKit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Tests the log {@link LogWatchExtension} attaches to the failure of a test.
 * <p>
 * Each case is a nested test case class that a test here runs through the JUnit Platform Test Kit,
 * as in {@link LogWatchExtensionVerdictTest}. A log is compared without the times and the threads
 * of its lines.
 */
@Tag("unit")
@FailOnLog(disabled = true)
class LogWatchExtensionFailureLogTest {

    private static final String NAME = LogWatchExtensionFailureLogTest.class.getName();
    private static final Logger LOGGER = LoggerFactory.getLogger(NAME);
    private static final Logger LIBRARY = LoggerFactory.getLogger("com.example.Library");

    @Test
    void aFailureInTheTestCarriesItsLog() {
        assertThat(logsOfTheFailures(FailingTestCase.class)).containsExactly("""
            Log of the test:
              [DEBUG] LOGGER - number 7
              [INFO] LOGGER - failed | java.lang.IllegalStateException: outer <- caused by java.io.IOException: inner
            """);
    }

    @Test
    void aFailureBeforeTheTestCarriesItsLog() {
        assertThat(logsOfTheFailures(FailingBeforeEachTestCase.class)).containsExactly("""
            Log of the test:
              [INFO] LOGGER - preparing
            """);
    }

    @Test
    void aFailureInTheTeardownCarriesTheLogOfTheTestAndOfTheTeardown() {
        assertThat(logsOfTheFailures(FailingAfterEachTestCase.class)).containsExactly("""
            Log of the test:
              [INFO] LOGGER - testing
              [INFO] LOGGER - tearing down, teardown
            """);
    }

    /** The message of the violation names the unexpected log alone; the log is attached to it. */
    @Test
    void aViolatedLogRuleCarriesTheLog() {
        List<Throwable> failures = failures(ViolatedRuleTestCase.class);

        assertThat(failures).singleElement().satisfies(failure -> assertThat(failure)
            .hasMessageContaining("a warning").hasMessageNotContaining("before the warning"));
        assertThat(logs(failures)).containsExactly("""
            Log of the test:
              [INFO] LOGGER - before the warning
              [WARN] LOGGER - a warning
            """);
    }

    @Test
    void aFailureInTheSetupOfTheClassCarriesTheLogOfTheSetup() {
        assertThat(logsOfTheFailures(FailingBeforeAllTestCase.class)).containsExactly("""
            Log of the setup of FailingBeforeAllTestCase:
              [INFO] LOGGER - setting up
            """);
    }

    @Test
    void aFailureInTheTeardownOfTheClassCarriesTheSetupAndWhatFollowedTheLastTest() {
        assertThat(logsOfTheFailures(FailingAfterAllTestCase.class)).containsExactly("""
            Log of the setup of FailingAfterAllTestCase:
              [INFO] LOGGER - setting up
            Log since the last test ended:
              [INFO] LOGGER - closing
            """);
    }

    /** The setup stands before the log of every failed test; the log of another test, passed or failed, does not. */
    @Test
    void everyFailedTestCarriesTheSetupAndItsOwnLogAlone() {
        assertThat(logsOfTheFailures(SeveralTestsTestCase.class)).containsExactly("""
            Log of the setup of SeveralTestsTestCase:
              [INFO] LOGGER - setting up
            Log of the test:
              [INFO] LOGGER - second
            """, """
            Log of the setup of SeveralTestsTestCase:
              [INFO] LOGGER - setting up
            Log of the test:
              [INFO] LOGGER - third
            """);
    }

    @Test
    void aTestOfANestedClassCarriesTheSetupOfTheClassesAroundItFromTheOutside() {
        assertThat(logsOfTheFailures(OuterTestCase.class)).containsExactly("""
            Log of the setup of OuterTestCase:
              [INFO] LOGGER - setting up the outer class
            Log of the setup of InnerTestCase:
              [INFO] LOGGER - setting up the inner class
            Log of the test:
              [INFO] LOGGER - testing
            """, """
            Log of the setup of OuterTestCase:
              [INFO] LOGGER - setting up the outer class
            Log since the last test ended:
              [INFO] LOGGER - closing the outer class
            """);
    }

    @Test
    void aFailedDynamicTestCarriesTheLogOfItsFactoryUpToItsFailure() {
        assertThat(logsOfTheFailures(DynamicTestCase.class)).containsExactly("""
            Log of the test:
              [INFO] LOGGER - building
              [INFO] LOGGER - passing
              [INFO] LOGGER - failing
            """);
    }

    /** The test after the factory shows that the log of a factory ends with it. */
    @Test
    void aFactoryThatFailsItselfCarriesItsLog() {
        assertThat(logsOfTheFailures(FailingFactoryTestCase.class)).containsExactly("""
            Log of the test:
              [INFO] LOGGER - building
            """, """
            Log of the test:
              [INFO] LOGGER - after the factory
            """);
    }

    @Test
    void theLogHoldsTheLastEntriesAndSaysHowManyAreMissing() {
        String log = logsOfTheFailures(ManyEntriesTestCase.class).get(0);

        assertThat(log).startsWith("""
            Log of the test:
              ... 3 earlier entries dropped
              [DEBUG] LOGGER - entry 3
            """).endsWith("entry 2002\n");
        assertThat(log.lines()).hasSize(2002);
    }

    @Test
    void ofOtherLoggersTheLogHoldsInfoAndAbove() {
        assertThat(logsOfTheFailures(LibraryTestCase.class)).containsExactly("""
            Log of the test:
              [INFO] com.example.Library - info of a library
            """);
    }

    /** The logging of the tests lets DEBUG pass, so code that asks before it logs leaves its line as well. */
    @Test
    void aDebugLineBehindAQuestionWhetherDebugIsEnabledIsInTheLog() {
        assertThat(logsOfTheFailures(GuardedDebugTestCase.class)).containsExactly("""
            Log of the test:
              [DEBUG] org.evochora.Guarded - computed
            """);
    }

    @Test
    void aFailureWithoutAnyLogCarriesNothing() {
        List<Throwable> failures = failures(SilentTestCase.class);

        assertThat(failures).singleElement().satisfies(failure -> assertThat(failure.getSuppressed()).isEmpty());
    }

    private static List<String> logsOfTheFailures(Class<?> testCase) {
        return logs(failures(testCase));
    }

    /** What the tests and the classes of the test case failed with, in the order they ended. */
    private static List<Throwable> failures(Class<?> testCase) {
        return EngineTestKit.engine("junit-jupiter")
            .selectors(selectClass(testCase))
            .execute()
            .allEvents().finished().stream()
            .map(event -> event.getRequiredPayload(TestExecutionResult.class))
            .flatMap(result -> result.getThrowable().stream())
            .toList();
    }

    /** The one log attached to each failure, without times and threads, the logger of this class as LOGGER. */
    private static List<String> logs(List<Throwable> failures) {
        return failures.stream()
            .map(failure -> {
                assertThat(failure.getSuppressed()).as("what is attached to %s", failure).hasSize(1);
                return failure.getSuppressed()[0].toString()
                    .replaceAll("(?m)^ +\\d+ ms ", "  ")
                    .replaceAll("(?m) \\(thread [^,)]*(, teardown)?\\)$", "$1")
                    .replace(NAME, "LOGGER");
            })
            .toList();
    }

    private static void fail() {
        throw new IllegalStateException("fails by design");
    }

    @ExtendWith(LogWatchExtension.class)
    static class FailingTestCase {
        @Test
        void fails() {
            LOGGER.debug("number {}", 7);
            LOGGER.info("failed", new IllegalStateException("outer", new java.io.IOException("inner")));
            fail();
        }
    }

    @ExtendWith(LogWatchExtension.class)
    static class FailingBeforeEachTestCase {
        @BeforeEach
        void prepare() {
            LOGGER.info("preparing");
            fail();
        }

        @Test
        void isNotReached() {
        }
    }

    @ExtendWith(LogWatchExtension.class)
    static class FailingAfterEachTestCase {
        @Test
        void passes() {
            LOGGER.info("testing");
        }

        @AfterEach
        void tearDown() {
            LOGGER.info("tearing down");
            fail();
        }
    }

    @ExtendWith(LogWatchExtension.class)
    static class ViolatedRuleTestCase {
        @Test
        void logsAWarn() {
            LOGGER.info("before the warning");
            LOGGER.warn("a warning");
        }
    }

    @ExtendWith(LogWatchExtension.class)
    static class FailingBeforeAllTestCase {
        @BeforeAll
        static void setUp() {
            LOGGER.info("setting up");
            fail();
        }

        @Test
        void isNotReached() {
        }
    }

    @ExtendWith(LogWatchExtension.class)
    static class FailingAfterAllTestCase {
        @BeforeAll
        static void setUp() {
            LOGGER.info("setting up");
        }

        @Test
        void passes() {
            LOGGER.info("testing");
        }

        @AfterAll
        static void close() {
            LOGGER.info("closing");
            fail();
        }
    }

    @ExtendWith(LogWatchExtension.class)
    @TestMethodOrder(MethodOrderer.OrderAnnotation.class)
    static class SeveralTestsTestCase {
        @BeforeAll
        static void setUp() {
            LOGGER.info("setting up");
        }

        @Test
        @Order(1)
        void passes() {
            LOGGER.info("first");
        }

        @Test
        @Order(2)
        void fails() {
            LOGGER.info("second");
            fail();
        }

        @Test
        @Order(3)
        void failsToo() {
            LOGGER.info("third");
            fail();
        }
    }

    @ExtendWith(LogWatchExtension.class)
    static class OuterTestCase {
        @BeforeAll
        static void setUp() {
            LOGGER.info("setting up the outer class");
        }

        @AfterAll
        static void close() {
            LOGGER.info("closing the outer class");
            fail();
        }

        @Nested
        class InnerTestCase {
            @BeforeAll
            static void setUp() {
                LOGGER.info("setting up the inner class");
            }

            @Test
            void fails() {
                LOGGER.info("testing");
                fail();
            }
        }
    }

    @ExtendWith(LogWatchExtension.class)
    static class DynamicTestCase {
        @TestFactory
        Stream<DynamicTest> factory() {
            LOGGER.info("building");
            return Stream.of(
                DynamicTest.dynamicTest("passes", () -> LOGGER.info("passing")),
                DynamicTest.dynamicTest("fails", () -> {
                    LOGGER.info("failing");
                    fail();
                }),
                DynamicTest.dynamicTest("is not in the log", () -> LOGGER.info("passing again")));
        }
    }

    @ExtendWith(LogWatchExtension.class)
    @TestMethodOrder(MethodOrderer.OrderAnnotation.class)
    static class FailingFactoryTestCase {
        @TestFactory
        @Order(1)
        Stream<DynamicTest> factory() {
            LOGGER.info("building");
            throw new IllegalStateException("fails by design");
        }

        @Test
        @Order(2)
        void fails() {
            LOGGER.info("after the factory");
            fail();
        }
    }

    @ExtendWith(LogWatchExtension.class)
    static class ManyEntriesTestCase {
        @Test
        void fails() {
            for (int i = 0; i < 2003; i++) {
                LOGGER.debug("entry {}", i);
            }
            fail();
        }
    }

    @ExtendWith(LogWatchExtension.class)
    static class LibraryTestCase {
        @Test
        void fails() {
            LIBRARY.debug("debug of a library");
            LIBRARY.info("info of a library");
            fail();
        }
    }

    @ExtendWith(LogWatchExtension.class)
    static class GuardedDebugTestCase {
        @Test
        void fails() {
            Logger logger = LoggerFactory.getLogger("org.evochora.Guarded");
            if (logger.isDebugEnabled()) {
                logger.debug("computed");
            }
            fail();
        }
    }

    @ExtendWith(LogWatchExtension.class)
    static class SilentTestCase {
        @Test
        void fails() {
            fail();
        }
    }
}
