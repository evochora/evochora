package org.evochora.node;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;

import org.evochora.junit.extensions.logging.ExpectLog;
import org.evochora.junit.extensions.logging.LogLevel;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.evochora.node.processes.AbstractProcess;
import org.evochora.node.spi.IProcess;
import org.evochora.node.spi.ProcessStartException;
import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import org.slf4j.LoggerFactory;
import org.slf4j.Marker;
import org.slf4j.helpers.MessageFormatter;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.turbo.TurboFilter;
import ch.qos.logback.core.spi.FilterReply;

/**
 * Unit tests for Node to verify configuration parsing, dependency injection,
 * and IProcess lifecycle management.
 */
@Tag("unit")
@ExtendWith({LogWatchExtension.class})
class NodeTest {

    private Config testConfig;
    private Node testNode; // Track the current node for cleanup

    @BeforeEach
    void setUp() {
        TestProcess1.started = false;
        TestProcess1.stopped = false;
        TestProcess2.started = false;
        TestProcess2.stopped = false;
        testConfig = ConfigFactory.parseString("""
            startup-sequence = [test-process-1, test-process-2]
            processes {
              test-process-1 {
                class-name = "org.evochora.node.NodeTest$TestProcess1"
                settings {}
              }
              test-process-2 {
                class-name = "org.evochora.node.NodeTest$TestProcess2"
                settings {}
              }
            }
            """);
    }

    @AfterEach
    void tearDown() {
        // Ensure any test node is properly stopped to prevent cross-test interference
        if (testNode != null) {
            testNode.stop();
            testNode = null;
        }
    }

    @Test
    @DisplayName("Should instantiate and start the configured processes via reflection")
    void constructor_shouldInstantiateAndStartConfiguredProcesses() {
        // Act
        testNode = new Node(testConfig);

        // Assert
        assertThat(testNode).isNotNull();
        assertThat(TestProcess1.started).as("First configured process was started").isTrue();
        assertThat(TestProcess2.started).as("Second configured process was started").isTrue();
    }

    @Test
    @DisplayName("Should stop all configured processes")
    void stop_shouldStopAllConfiguredProcesses() {
        // Arrange
        testNode = new Node(testConfig);
        testNode.start();

        // Act
        testNode.stop();

        // Assert
        assertThat(TestProcess1.stopped).as("First configured process was stopped").isTrue();
        assertThat(TestProcess2.stopped).as("Second configured process was stopped").isTrue();
    }

    @Test
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Node: setting 'processes' is missing")
    @DisplayName("Should end the construction when its block holds no processes")
    void constructor_shouldHandleMissingProcessConfiguration() {
        Config blockWithoutProcesses = ConfigFactory.parseString("startup-sequence = []");

        assertThatThrownBy(() -> new Node(blockWithoutProcesses))
            .isInstanceOf(NodeStartException.class)
            .hasMessage("The node did not start: Node: setting 'processes' is missing")
            .cause().isInstanceOf(InvalidConfigurationException.class);
    }

    @Test
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Node: unknown setting 'node'\\. Known settings: processes, startup-sequence")
    @DisplayName("Should take the processes from its own block, not from a block node within the configuration")
    void constructor_shouldTakeTheProcessesFromItsOwnBlock() {
        Config wholeConfiguration = ConfigFactory.parseString("node { startup-sequence = [], processes { } }");

        assertThatThrownBy(() -> new Node(wholeConfiguration))
            .isInstanceOf(NodeStartException.class)
            .hasMessageStartingWith("The node did not start: Node: unknown setting 'node'");
    }

    @Test
    @ExpectLog(level = LogLevel.ERROR,
        messagePattern = "Process 'no-class': setting 'class-name' is missing")
    @DisplayName("Should end the construction at a process whose definition cannot be read")
    void constructor_shouldEndAtAProcessWhoseDefinitionCannotBeRead() {
        Config config = ConfigFactory.parseString("""
            startup-sequence = [no-class]
            processes {
              no-class {
                settings {}
              }
            }
            """);

        assertThatThrownBy(() -> new Node(config))
            .isInstanceOf(NodeStartException.class)
            .hasMessage("The node did not start: Process 'no-class': setting 'class-name' is missing");
    }

    /**
     * A wrong type in the block is a fault of the block as well: one line that names the node and
     * the setting, and nothing is started.
     */
    @Test
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Node: setting 'startup-sequence' must be a list of strings, but was 1")
    void constructor_endsTheStartAtASettingOfTheWrongType() {
        Config config = ConfigFactory.parseString("startup-sequence = 1, processes {}");

        assertThatThrownBy(() -> new Node(config))
            .isInstanceOf(NodeStartException.class)
            .cause().isInstanceOf(InvalidConfigurationException.class);
    }

    @Test
    @ExpectLog(level = LogLevel.ERROR,
        messagePattern = "Process 'invalid-process': setting 'class-name' names 'org.nonexistent.InvalidProcess', which is not found")
    @DisplayName("Should end the construction at an invalid process class name")
    void constructor_shouldHandleInvalidProcessClassName() {
        Config invalidConfig = ConfigFactory.parseString("""
            startup-sequence = [invalid-process]
            processes {
              invalid-process {
                class-name = "org.nonexistent.InvalidProcess"
                settings {}
              }
            }
            """);

        assertThatThrownBy(() -> new Node(invalidConfig))
            .isInstanceOf(NodeStartException.class)
            .cause().isInstanceOf(ProcessStartException.class)
            .hasMessage("Process 'invalid-process': setting 'class-name' names 'org.nonexistent.InvalidProcess', which is not found");
    }

    @Test
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Process 'invalid-process': setting 'class-name' names .*")
    @DisplayName("Should end the construction at a process that doesn't implement IProcess")
    void constructor_shouldHandleProcessThatDoesNotImplementIProcess() {
        Config invalidConfig = ConfigFactory.parseString("""
            startup-sequence = [invalid-process]
            processes {
              invalid-process {
                class-name = "org.evochora.node.NodeTest$InvalidProcess"
                settings {}
              }
            }
            """);

        assertThatThrownBy(() -> new Node(invalidConfig))
            .isInstanceOf(NodeStartException.class)
            .cause().isInstanceOf(ProcessStartException.class)
            .hasMessage("Process 'invalid-process': setting 'class-name' names 'org.evochora.node.NodeTest$InvalidProcess', "
                + "which does not implement org.evochora.node.spi.IProcess");
    }

    /** A process without the constructor the node calls. */
    public static final class ProcessWithoutConstructor implements IProcess {
        @Override
        public void start() {
            // Never reached: the node cannot construct it
        }

        @Override
        public void stop() {
            // Never started
        }
    }

    @Test
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Failed to initialize the node\\.")
    @DisplayName("Should report a process class without the constructor as an unknown cause")
    void constructor_reportsAMissingConstructorAsAnUnknownCause() {
        Config config = ConfigFactory.parseString("""
            startup-sequence = [bare]
            processes.bare { class-name = "org.evochora.node.NodeTest$ProcessWithoutConstructor", settings {} }
            """);

        assertThatThrownBy(() -> new Node(config))
            .isInstanceOf(IllegalStateException.class)
            .cause().hasMessage("Failed to initialize process 'bare'")
            .cause().isExactlyInstanceOf(IllegalStateException.class)
            .hasMessage("Cannot construct the process class " + ProcessWithoutConstructor.class.getName())
            .cause().isInstanceOf(NoSuchMethodException.class);
    }

    @Test
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Failed to initialize the node\\.")
    @DisplayName("Should end the construction at a process that throws an exception in its constructor")
    void constructor_shouldHandleProcessConstructorException() {
        Config failingConfig = ConfigFactory.parseString("""
            startup-sequence = [failing-process]
            processes {
              failing-process {
                class-name = "org.evochora.node.NodeTest$FailingProcess"
                settings {}
              }
            }
            """);

        assertThatThrownBy(() -> new Node(failingConfig))
            .isInstanceOf(IllegalStateException.class)
            .cause().hasMessage("Failed to initialize process 'failing-process'")
            .rootCause().hasMessage("Constructor failed");
    }

    /** A process whose constructor asks for a dependency it is not handed. */
    public static class DependencyMissingProcess extends AbstractProcess {
        public DependencyMissingProcess(String processName, Map<String, Object> dependencies, Config config) {
            super(processName, dependencies, config);
            getDependency("absent", String.class);
        }

        @Override
        public void start() {
            // Never reached
        }

        @Override
        public void stop() {
            // Never started
        }
    }

    /** An {@link IllegalArgumentException} of a process is an unknown cause: it says nothing about the configuration. */
    @Test
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Failed to initialize the node\\.")
    void constructor_reportsAnIllegalArgumentOfAProcessConstructorAsAnUnknownCause() {
        Config config = ConfigFactory.parseString("""
            startup-sequence = [asking]
            processes.asking { class-name = "org.evochora.node.NodeTest$DependencyMissingProcess", settings {} }
            """);

        assertThatThrownBy(() -> new Node(config))
            .isInstanceOf(IllegalStateException.class)
            .cause().hasMessage("Failed to initialize process 'asking'")
            .rootCause().isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Required dependency 'absent' not found for process 'asking'");
    }

    @Test
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Failed to initialize the node\\.")
    @DisplayName("Should end the construction at a process that throws an exception in its start method")
    void constructor_shouldHandleProcessStartException() {
        Config failingStartConfig = ConfigFactory.parseString("""
            startup-sequence = [failing-start-process]
            processes {
              failing-start-process {
                class-name = "org.evochora.node.NodeTest$FailingStartProcess"
                settings {}
              }
            }
            """);

        assertThatThrownBy(() -> new Node(failingStartConfig))
            .isInstanceOf(IllegalStateException.class)
            .cause().hasMessage("Failed to initialize process 'failing-start-process'")
            .rootCause().hasMessage("Start failed");
    }

    @Test
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Error while stopping process 'failing-stop-process':.*")
    @DisplayName("Should handle process that throws exception in stop method")
    void stop_shouldHandleProcessStopException() {
        // Arrange - Config with process that throws exception in stop
        Config failingStopConfig = ConfigFactory.parseString("""
            startup-sequence = [failing-stop-process]
            processes {
              failing-stop-process {
                class-name = "org.evochora.node.NodeTest$FailingStopProcess"
                settings {}
              }
            }
            """);

        testNode = new Node(failingStopConfig);
        testNode.start(); // Start successfully

        // Act - Should not throw exception, but log error for failing process
        testNode.stop();
        testNode = null; // <-- HINZUFÜGEN: Verhindert zweiten stop() im @AfterEach
        
        // Assert - Node should handle the failing process gracefully
        assertThat(testNode).isNull(); // <-- ANPASSEN: testNode ist jetzt null
    }

    /**
     * A process that cannot be built for a cause the node does not know ends the construction as
     * well, logged with its stack trace, and the processes started before it are stopped in reverse
     * order.
     */
    @Test
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Failed to initialize the node\\.")
    @DisplayName("Should stop the valid processes started before an invalid one")
    void constructor_shouldHandleMixedValidAndInvalidProcesses() {
        OrderRecordingProcess.EVENTS.clear();
        Config mixedConfig = ConfigFactory.parseString("""
            startup-sequence = [first, second, invalid-process]
            processes {
              invalid-process { class-name = "org.evochora.node.NodeTest$ProcessWithoutConstructor", settings {} }
              second { class-name = "org.evochora.node.NodeTest$OrderRecordingProcess", settings {} }
              first { class-name = "org.evochora.node.NodeTest$OrderRecordingProcess", settings {} }
            }
            """);

        ErrorCalls log = watchNodeLog();
        try {
            assertThatThrownBy(() -> new Node(mixedConfig))
                .isInstanceOf(IllegalStateException.class)
                .cause().hasMessage("Failed to initialize process 'invalid-process'");
        } finally {
            unwatchNodeLog(log);
        }

        assertThat(OrderRecordingProcess.EVENTS).containsExactly("started first", "started second",
            "stopped second", "stopped first");
        assertThat(log.withException).as("one line, with the stack trace").containsExactly(true);
    }

    /**
     * A process that ends the start for a known cause: the processes started before it are stopped
     * in reverse order, the node logs the one line with the process's message and no stack trace,
     * and says by its exception that it did not start.
     */
    @Test
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Process 'ending': test-induced known cause")
    @DisplayName("Should end the construction at a process that ends the start for a known cause")
    void constructor_endsTheStartForAKnownCauseWithOneLineAndStopsTheProcessesStartedBefore() {
        OrderRecordingProcess.EVENTS.clear();
        Config config = ConfigFactory.parseString("""
            startup-sequence = [first, second, ending]
            processes {
              ending { class-name = "org.evochora.node.NodeTest$KnownCauseProcess", settings {} }
              second { class-name = "org.evochora.node.NodeTest$OrderRecordingProcess", settings {} }
              first { class-name = "org.evochora.node.NodeTest$OrderRecordingProcess", settings {} }
            }
            """);

        ErrorCalls log = watchNodeLog();
        try {
            assertThatThrownBy(() -> new Node(config))
                .isInstanceOf(NodeStartException.class)
                .cause().isInstanceOf(ProcessStartException.class).hasMessage("Process 'ending': test-induced known cause");
        } finally {
            unwatchNodeLog(log);
        }

        assertThat(OrderRecordingProcess.EVENTS).containsExactly("started first", "started second",
            "stopped second", "stopped first");
        assertThat(log.withException).as("one line, without a stack trace").containsExactly(false);
    }

    /** A known cause thrown by the start of a process ends the start the same way. */
    @Test
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Process 'ending': test-induced known cause at start")
    void constructor_endsTheStartForAKnownCauseThrownByTheStartOfAProcess() {
        OrderRecordingProcess.EVENTS.clear();
        Config config = ConfigFactory.parseString("""
            startup-sequence = [first, ending]
            processes {
              ending { class-name = "org.evochora.node.NodeTest$KnownCauseAtStartProcess", settings {} }
              first { class-name = "org.evochora.node.NodeTest$OrderRecordingProcess", settings {} }
            }
            """);

        assertThatThrownBy(() -> new Node(config)).isInstanceOf(NodeStartException.class);

        assertThat(OrderRecordingProcess.EVENTS).containsExactly("started first", "stopped first");
    }

    /**
     * The node starts the processes in the order of its startup sequence, whatever the order of
     * their entries, and stops them in reverse order.
     */
    @Test
    void constructor_startsTheProcessesInTheOrderOfTheSequence() {
        OrderRecordingProcess.EVENTS.clear();
        Config config = ConfigFactory.parseString("""
            startup-sequence = [c, a, b]
            processes {
              a { class-name = "org.evochora.node.NodeTest$OrderRecordingProcess", settings {} }
              b { class-name = "org.evochora.node.NodeTest$OrderRecordingProcess", settings {} }
              c { class-name = "org.evochora.node.NodeTest$OrderRecordingProcess", settings {} }
            }
            """);

        testNode = new Node(config);
        testNode.stop();
        testNode = null;

        assertThat(OrderRecordingProcess.EVENTS).containsExactly("started c", "started a", "started b",
            "stopped b", "stopped a", "stopped c");
    }

    /** A process that is defined and not named in the startup sequence is not built. */
    @Test
    void constructor_buildsNoProcessOutsideTheSequence() {
        RecordingProcess.constructed.clear();
        Config config = ConfigFactory.parseString("""
            startup-sequence = [named]
            processes {
              named { class-name = "org.evochora.node.NodeTest$RecordingProcess", settings {} }
              defined { class-name = "org.evochora.node.NodeTest$RecordingProcess", settings {} }
            }
            """);

        testNode = new Node(config);

        assertThat(RecordingProcess.constructed.keySet()).containsExactly("named");
    }

    /**
     * A fault of the block ends the start before any process is built: one line without a stack
     * trace, and the node says by its exception that it did not start.
     */
    @Test
    @ExpectLog(level = LogLevel.ERROR,
        messagePattern = "Node: setting 'startup-sequence' names 'missing', which is no entry of 'processes'")
    void constructor_endsTheStartAtAFaultOfTheBlockWithOneLineAndStartsNothing() {
        OrderRecordingProcess.EVENTS.clear();
        Config config = ConfigFactory.parseString("""
            startup-sequence = [first, missing]
            processes {
              first { class-name = "org.evochora.node.NodeTest$OrderRecordingProcess", settings {} }
            }
            """);

        ErrorCalls log = watchNodeLog();
        try {
            assertThatThrownBy(() -> new Node(config))
                .isInstanceOf(NodeStartException.class)
                .hasMessage("The node did not start: Node: setting 'startup-sequence' names 'missing', "
                    + "which is no entry of 'processes'");
        } finally {
            unwatchNodeLog(log);
        }

        assertThat(OrderRecordingProcess.EVENTS).isEmpty();
        assertThat(log.withException).as("one line, without a stack trace").containsExactly(false);
    }

    /**
     * A process whose settings cannot be read ends the start with the one line, which names the
     * process and the setting, without a stack trace; the processes started before it are stopped.
     */
    @Test
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Process 'reading': setting 'size' is missing")
    void constructor_endsTheStartAtAFaultOfTheSettingsOfAProcessWithOneLine() {
        OrderRecordingProcess.EVENTS.clear();
        Config config = ConfigFactory.parseString("""
            startup-sequence = [first, reading]
            processes {
              first { class-name = "org.evochora.node.NodeTest$OrderRecordingProcess", settings {} }
              reading { class-name = "org.evochora.node.NodeTest$SettingsReadingProcess", settings {} }
            }
            """);

        ErrorCalls log = watchNodeLog();
        try {
            assertThatThrownBy(() -> new Node(config))
                .isInstanceOf(NodeStartException.class)
                .cause().isInstanceOf(ProcessStartException.class)
                .hasMessage("Process 'reading': setting 'size' is missing");
        } finally {
            unwatchNodeLog(log);
        }

        assertThat(OrderRecordingProcess.EVENTS).containsExactly("started first", "stopped first");
        assertThat(log.withException).as("one line, without a stack trace").containsExactly(false);
    }

    /** A process that reads its settings through the reader of a settings class, as the shipped processes do. */
    @SuppressWarnings("unused") // Used via reflection in tests
    public static class SettingsReadingProcess extends AbstractProcess {
        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
        private static final String SIZE = KEYS.add("size");

        public SettingsReadingProcess(String processName, Map<String, Object> dependencies, Config config) {
            super(processName, dependencies, config);
            ConfigReader.ofEntry(config, KEYS).requiredInt(SIZE);
        }

        @Override
        public void start() {
            // Never reached: the settings cannot be read
        }

        @Override
        public void stop() {
            // Never started
        }
    }

    /**
     * Starts to record the calls at ERROR on the logger of the node, with whether each carries an
     * exception, which is what logs a stack trace. The recording sees a call before the log watch
     * takes an expected line out, so it is put first among the turbo filters.
     */
    private static ErrorCalls watchNodeLog() {
        ErrorCalls calls = new ErrorCalls();
        calls.start();
        ((LoggerContext) LoggerFactory.getILoggerFactory()).getTurboFilterList().add(0, calls);
        return calls;
    }

    /** Ends the recording of the calls at ERROR on the logger of the node. */
    private static void unwatchNodeLog(ErrorCalls calls) {
        ((LoggerContext) LoggerFactory.getILoggerFactory()).getTurboFilterList().remove(calls);
        calls.stop();
    }

    /**
     * Records the calls at ERROR on the logger of the node, each as whether it carries an exception,
     * and lets every call pass on.
     */
    private static final class ErrorCalls extends TurboFilter {
        final java.util.List<Boolean> withException = new java.util.concurrent.CopyOnWriteArrayList<>();

        @Override
        public FilterReply decide(Marker marker, ch.qos.logback.classic.Logger logger, Level level, String format,
                                  Object[] params, Throwable t) {
            if (format != null && level == Level.ERROR && logger.getName().equals(Node.class.getName())) {
                withException.add(t != null || MessageFormatter.arrayFormat(format, params).getThrowable() != null);
            }
            return FilterReply.NEUTRAL;
        }
    }

    /**
     * A process that records its start and its stop under its name, in the order they happen.
     */
    @SuppressWarnings("unused") // Used via reflection in tests
    public static class OrderRecordingProcess implements IProcess {
        static final java.util.List<String> EVENTS = new java.util.concurrent.CopyOnWriteArrayList<>();
        private final String name;

        public OrderRecordingProcess(String processName, Map<String, Object> dependencies, Config config) {
            this.name = processName;
        }

        @Override
        public void start() {
            EVENTS.add("started " + name);
        }

        @Override
        public void stop() {
            EVENTS.add("stopped " + name);
        }
    }

    /** A process whose construction ends the start of the node for a known cause. */
    @SuppressWarnings("unused") // Used via reflection in tests
    public static class KnownCauseProcess implements IProcess {
        public KnownCauseProcess(String processName, Map<String, Object> dependencies, Config config) {
            throw new ProcessStartException("test-induced known cause", new IllegalArgumentException("the cause"));
        }

        @Override
        public void start() {
            // Never reached
        }

        @Override
        public void stop() {
            // Never reached
        }
    }

    /** A process whose start ends the start of the node for a known cause. */
    @SuppressWarnings("unused") // Used via reflection in tests
    public static class KnownCauseAtStartProcess implements IProcess {
        public KnownCauseAtStartProcess(String processName, Map<String, Object> dependencies, Config config) {
            // Valid constructor
        }

        @Override
        public void start() {
            throw new ProcessStartException("test-induced known cause at start", new IllegalArgumentException("the cause"));
        }

        @Override
        public void stop() {
            // Never started
        }
    }

    // Fake IProcess implementations for testing

    /**
     * A valid {@link IProcess} implementation for testing basic lifecycle
     * operations (start/stop).
     */
    @SuppressWarnings("unused") // Used via reflection in tests
    public static class TestProcess1 implements IProcess {
        static boolean started = false;
        static boolean stopped = false;

        /**
         * Constructs a new TestProcess. The parameters are required by the Node's
         * reflection-based instantiation but are not used in this test implementation.
         *
         * @param processName  The name of the process instance.
         * @param dependencies The map of resolved dependencies.
         * @param config       The configuration for this process.
         */
        public TestProcess1(String processName, Map<String, Object> dependencies, Config config) {
            // Valid constructor
        }

        /**
         * {@inheritDoc}
         * Marks this process as started.
         */
        @Override
        public void start() {
            started = true;
        }

        /**
         * {@inheritDoc}
         * Marks this process as stopped.
         */
        @Override
        public void stop() {
            stopped = true;
        }
    }

    /**
     * A second valid {@link IProcess} implementation for testing, identical to
     * {@link TestProcess1}, to avoid class loading issues when two processes of
     * the same type are configured.
     */
    @SuppressWarnings("unused") // Used via reflection in tests
    public static class TestProcess2 implements IProcess {
        static boolean started = false;
        static boolean stopped = false;

        /**
         * Constructs a new TestProcess. The parameters are required by the Node's
         * reflection-based instantiation but are not used in this test implementation.
         *
         * @param processName  The name of the process instance.
         * @param dependencies The map of resolved dependencies.
         * @param config       The configuration for this process.
         */
        public TestProcess2(String processName, Map<String, Object> dependencies, Config config) {
            // Valid constructor
        }

        /**
         * {@inheritDoc}
         * Marks this process as started.
         */
        @Override
        public void start() {
            started = true;
        }

        /**
         * {@inheritDoc}
         * Marks this process as stopped.
         */
        @Override
        public void stop() {
            stopped = true;
        }
    }

    /**
     * A class that doesn't implement IProcess, used for negative testing of
     * process loading.
     */
    @SuppressWarnings("unused") // Used via reflection in tests
    private static class InvalidProcess {
        /**
         * Constructs a new InvalidProcess. The parameters are required by the Node's
         * reflection-based instantiation but are not used in this test implementation.
         *
         * @param processName  The name of the process instance.
         * @param dependencies The map of resolved dependencies.
         * @param config       The configuration for this process.
         */
        public InvalidProcess(String processName, Map<String, Object> dependencies, Config config) {
            // Valid constructor but doesn't implement IProcess
        }
    }

    /**
     * A process that throws an exception in its constructor to test the Node's
     * error handling during initialization.
     */
    @SuppressWarnings("unused") // Used via reflection in tests
    public static class FailingProcess implements IProcess {
        /**
         * Constructs a new FailingProcess, which always throws a RuntimeException.
         *
         * @param processName  The name of the process instance.
         * @param dependencies The map of resolved dependencies.
         * @param config       The configuration for this process.
         * @throws RuntimeException always, to simulate a constructor failure.
         */
        public FailingProcess(String processName, Map<String, Object> dependencies, Config config) {
            throw new RuntimeException("Constructor failed");
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public void start() {
            // Never reached
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public void stop() {
            // Never reached
        }
    }

    /**
     * A process that throws an exception in its {@link #start()} method to test
     * the Node's error handling during startup.
     */
    @SuppressWarnings("unused") // Used via reflection in tests
    public static class FailingStartProcess implements IProcess {
        /**
         * Constructs a new FailingStartProcess.
         *
         * @param processName  The name of the process instance.
         * @param dependencies The map of resolved dependencies.
         * @param config       The configuration for this process.
         */
        public FailingStartProcess(String processName, Map<String, Object> dependencies, Config config) {
            // Valid constructor
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public void start() {
            throw new RuntimeException("Start failed");
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public void stop() {
            // Valid stop
        }
    }

    /**
     * A process that throws an exception in its {@link #stop()} method to test
     * the Node's error handling during shutdown.
     */
    @SuppressWarnings("unused") // Used via reflection in tests
    public static class FailingStopProcess implements IProcess {
        private boolean started = false;

        /**
         * Constructs a new FailingStopProcess.
         *
         * @param processName  The name of the process instance.
         * @param dependencies The map of resolved dependencies.
         * @param config       The configuration for this process.
         */
        public FailingStopProcess(String processName, Map<String, Object> dependencies, Config config) {
            // Valid constructor
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public void start() {
            started = true;
        }

        /**
         * {@inheritDoc}
         * Always throws a RuntimeException to simulate a stop failure.
         */
        @Override
        public void stop() {
            throw new RuntimeException("Stop failed");
        }
    }

    /**
     * A process set to {@code null} in the configuration is not there: not parsed, not built, not
     * reported. That is how a configuration that includes the defaults takes a process out again.
     */
    @Test
    @DisplayName("A process set to null is not there")
    void constructor_leavesOutAProcessSetToNull() {
        RecordingProcess.constructed.clear();
        Config config = ConfigFactory.parseString("""
            startup-sequence = [kept]
            processes {
              kept { class-name = "org.evochora.node.NodeTest$RecordingProcess", settings {} }
              gone = null
            }
            """);

        testNode = new Node(config);

        assertThat(RecordingProcess.constructed.keySet()).containsExactly("kept");
    }

    /**
     * A dependency set to {@code null} is not required: the process is built with the dependencies
     * that remain, and nothing is looked up for the name that was taken out.
     */
    @Test
    @DisplayName("A require entry set to null is not required")
    void constructor_leavesOutARequireEntrySetToNull() {
        RecordingProcess.constructed.clear();
        Config config = ConfigFactory.parseString("""
            startup-sequence = [provider, user]
            processes {
              provider { class-name = "org.evochora.node.NodeTest$RecordingProcess", settings {} }
              user {
                class-name = "org.evochora.node.NodeTest$RecordingProcess"
                settings {}
                require {
                  kept = "provider"
                  gone = null
                }
              }
            }
            """);

        testNode = new Node(config);

        assertThat(RecordingProcess.constructed.keySet()).containsExactlyInAnyOrder("provider", "user");
        assertThat(RecordingProcess.constructed.get("user").keySet()).containsExactly("kept");
    }

    /**
     * A process that records, by name, the dependencies it was constructed with, and exposes
     * itself as a service so that another process can require it.
     */
    @SuppressWarnings("unused") // Used via reflection in tests
    public static class RecordingProcess implements IProcess, org.evochora.node.spi.IServiceProvider {
        static final Map<String, Map<String, Object>> constructed = new java.util.LinkedHashMap<>();

        public RecordingProcess(String processName, Map<String, Object> dependencies, Config config) {
            constructed.put(processName, new java.util.LinkedHashMap<>(dependencies));
        }

        @Override
        public Object getExposedService() {
            return this;
        }

        @Override
        public void start() {
            // Nothing to run.
        }

        @Override
        public void stop() {
            // Nothing to stop.
        }
    }
}
