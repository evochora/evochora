package org.evochora.datapipeline;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import org.evochora.datapipeline.api.resources.IContextualResource;
import org.evochora.datapipeline.api.resources.IResource;
import org.evochora.datapipeline.api.resources.IWrappedResource;
import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.api.resources.queues.IInputQueueResource;
import org.evochora.datapipeline.api.resources.storage.IBatchStorageWrite;
import org.evochora.datapipeline.api.resources.topics.ITopicWriter;
import org.evochora.datapipeline.api.services.IService;
import org.evochora.datapipeline.api.services.ServiceStatus;
import org.evochora.datapipeline.api.resources.IResourceInitializer;
import org.evochora.datapipeline.resources.database.H2DatabaseConfigs;
import org.evochora.datapipeline.services.PersistenceService;
import org.evochora.datapipeline.api.resources.storage.IResourceBatchStorageRead;
import org.evochora.datapipeline.api.resources.topics.IResourceTopicReader;
import org.evochora.datapipeline.api.resources.database.IResourceSchemaAwareMetadataReader;
import org.evochora.datapipeline.api.resources.analytics.IAnalyticsDataWriter;
import org.evochora.datapipeline.api.analytics.IAnalyticsPlugin;
import org.evochora.datapipeline.api.services.Ports;
import org.evochora.datapipeline.api.services.ServiceBindings;
import org.evochora.datapipeline.services.analytics.plugins.BirthsPlugin;
import org.evochora.datapipeline.services.indexers.AnalyticsIndexer;
import org.evochora.junit.extensions.logging.AllowLog;
import org.evochora.junit.extensions.logging.ExpectLog;
import org.evochora.junit.extensions.logging.FailOnLog;
import org.evochora.junit.extensions.logging.LogLevel;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.evochora.util.CauseChain;
import org.evochora.util.ConfigReader;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.awaitility.Awaitility.await;
import static org.evochora.util.TestKeys.keys;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

@Tag("integration")
@ExtendWith(LogWatchExtension.class)
public class ServiceManagerTest {

    private Config createTestConfig(boolean longRunning) {
        String maxMessages = longRunning ? "-1" : "10";
        return ConfigFactory.parseString(String.format("""
            startup.auto-start = false
            startup.sequence = ["consumer", "producer"]
            startup.excluded-resources = []
            resources {
              "test-queue" {
                class-name = "org.evochora.datapipeline.resources.queues.InMemoryBlockingQueue"
                settings { capacity = 100, metrics-window-seconds = 30, coalescing-delay-ms = 0, disable-timestamps = false, estimated-item-size = 0 }
              }
              "consumer-dlq" {
                class-name = "org.evochora.datapipeline.resources.queues.NullDeadLetterQueue"
                settings {}
              }
              "consumer-idempotency-tracker" {
                class-name = "org.evochora.datapipeline.resources.idempotency.InMemoryIdempotencyTracker"
                settings {
                  max-keys = 1000
                  initial-capacity = 1000
                }
              }
            }
            services {
              producer {
                class-name = "org.evochora.datapipeline.services.DummyProducerService"
                resources { output { resource = test-queue } }
                settings { interval-ms = 10, max-messages = %s, message-prefix = "Message", metrics-window-seconds = 30, shutdown-timeout = 5 }
              }
              consumer {
                class-name = "org.evochora.datapipeline.services.DummyConsumerService"
                resources {
                  input { resource = test-queue }
                  idempotency-tracker { resource = consumer-idempotency-tracker }
                  dlq { resource = consumer-dlq }
                }
                settings { max-messages = %s, processing-delay-ms = 0, log-received-messages = false, metrics-window-seconds = 30, max-retries = 3, shutdown-timeout = 5 }
              }
            }
        """, maxMessages, maxMessages));
    }

    /** What the recording parts of a test's pipeline did, in the order they did it. */
    static final List<String> EVENTS = new CopyOnWriteArrayList<>();

    /**
     * An initializer that records that it ran, with the setting {@code mark} it was given. A class of
     * initializer runs once in the process, so a test that looks for one takes a class of its own.
     */
    public abstract static class RecordingInitializer implements IResourceInitializer {
        @Override
        public void initialize(Config settings) {
            EVENTS.add("initialized " + settings.getString("mark"));
        }
    }

    /** The initializer two resources of a pipeline name. */
    public static class InitializerOfTwoResources extends RecordingInitializer {
    }

    /** The initializer of a resource that is excluded. */
    public static class InitializerOfAnExcludedResource extends RecordingInitializer {
    }

    /** An initializer that fails when it runs. */
    public static class FailingInitializer implements IResourceInitializer {
        @Override
        public void initialize(Config settings) {
            throw new IllegalStateException("test-induced initializer failure");
        }
    }

    /** A resource that records that it was built and that it was closed. */
    public static class EventRecordingResource implements IResource, AutoCloseable {
        private final String name;

        public EventRecordingResource(String name, Config settings) {
            this.name = name;
            EVENTS.add("built " + name);
        }

        @Override
        public UsageState getUsageState() {
            return UsageState.ACTIVE;
        }

        @Override
        public String getResourceName() {
            return name;
        }

        @Override
        public void close() {
            EVENTS.add("closed " + name);
        }
    }

    /** A service that records that it was started and that it was stopped. */
    public static class EventRecordingService implements IService {
        private final String name;
        private volatile State state = State.STOPPED;

        public EventRecordingService(String name, Config settings, ServiceBindings bindings) {
            this.name = name;
        }

        @Override
        public void start() {
            state = State.RUNNING;
            EVENTS.add("started " + name);
        }

        @Override
        public void stop() {
            state = State.STOPPED;
            EVENTS.add("stopped " + name);
        }

        @Override
        public void pause() {
            state = State.PAUSED;
        }

        @Override
        public void resume() {
            state = State.RUNNING;
        }

        @Override
        public State getCurrentState() {
            return state;
        }

        @Override
        public ShutdownPhase getShutdownPhase() {
            return ShutdownPhase.WAITING;
        }
    }

    /**
     * A service whose construction fails for the cause its setting {@code cause} names, one of the
     * causes the manager recognises: {@code memory}, {@code compilation}, {@code resume},
     * {@code reader} for a fault {@link ConfigReader} reports, or {@code configuration} for one the
     * service reports itself.
     */
    public static class KnownCauseService extends EventRecordingService {
        public KnownCauseService(String name, Config settings, ServiceBindings bindings)
                throws org.evochora.compiler.api.CompilationException {
            super(name, settings, bindings);
            switch (settings.getString("cause")) {
                case "memory" -> throw new OutOfMemoryError("test-induced");
                case "compilation" -> throw new org.evochora.compiler.api.CompilationException(
                        "[ERROR] main.evo:1: first error\n[ERROR] main.evo:2: second error",
                        List.of("main.evo:1: first error", "main.evo:2: second error"));
                case "resume" -> throw new IllegalStateException(
                        new org.evochora.datapipeline.resume.ResumeException("test-induced unusable checkpoint"));
                case "reader" -> ConfigReader.ofEntry(settings, keys("cause", "size")).requiredInt("size");
                default -> throw new IllegalArgumentException("test-induced rejected setting");
            }
        }
    }

    /** A service class without the constructor a service has. */
    public static class ServiceWithoutConstructor extends EventRecordingService {
        public ServiceWithoutConstructor(String name) {
            super(name, ConfigFactory.empty(), TestBindings.of(Map.of()));
        }
    }

    /**
     * A pipeline of the recording parts: the resource {@code a-recorder}, whose name sorts before
     * every other resource of a test, and the services {@code first} and {@code last}, which the
     * startup sequence of a test names around the one it examines. It clears what was recorded.
     */
    private static Config recordingConfig() {
        EVENTS.clear();
        return ConfigFactory.parseString("""
            startup { auto-start = false, sequence = [], excluded-resources = [] }
            resources {
              a-recorder { class-name = "org.evochora.datapipeline.ServiceManagerTest$EventRecordingResource", settings {} }
            }
            services {
              first { class-name = "org.evochora.datapipeline.ServiceManagerTest$EventRecordingService", settings {}, resources {} }
              last { class-name = "org.evochora.datapipeline.ServiceManagerTest$EventRecordingService", settings {}, resources {} }
            }
            """);
    }

    @Test
    void aSettingThatCannotBeReadEndsTheStartWithTheMessageOfTheSettings() {
        Config missing = recordingConfig().withoutPath("services");
        Config wrongType = ConfigFactory.parseString("startup.auto-start = sometimes").withFallback(recordingConfig());

        assertEquals("Pipeline: setting 'services' is missing",
                assertThrows(PipelineStartException.class, () -> new ServiceManager(missing)).getMessage());
        assertTrue(assertThrows(PipelineStartException.class, () -> new ServiceManager(wrongType)).getMessage()
                .matches("Pipeline: .*auto-start.*"));
        assertEquals(List.of(), EVENTS, "nothing was built");
    }

    /**
     * An initializer runs once, however many resources name it: right before the first of them is
     * built, with the settings that one gives it.
     */
    @Test
    void anInitializerRunsOnceBeforeTheFirstResourceThatNamesIt() {
        Config config = ConfigFactory.parseString("""
            resources {
              b-recorder {
                class-name = "org.evochora.datapipeline.ServiceManagerTest$EventRecordingResource"
                settings {}
                init { class-name = "org.evochora.datapipeline.ServiceManagerTest$InitializerOfTwoResources", settings { mark = b } }
              }
              c-recorder {
                class-name = "org.evochora.datapipeline.ServiceManagerTest$EventRecordingResource"
                settings {}
                init { class-name = "org.evochora.datapipeline.ServiceManagerTest$InitializerOfTwoResources", settings { mark = c } }
              }
            }
            """).withFallback(recordingConfig());

        ServiceManager sm = new ServiceManager(config);
        sm.shutdown();

        assertEquals(List.of("built a-recorder", "initialized b", "built b-recorder", "built c-recorder"), EVENTS.subList(0, 4));
    }

    @Test
    void anInitializerThatFailsEndsTheStartBeforeItsResourceIsBuiltAndTheResourcesBuiltAreClosed() {
        Config config = ConfigFactory.parseString("""
            resources.b-recorder {
              class-name = "org.evochora.datapipeline.ServiceManagerTest$EventRecordingResource"
              settings {}
              init { class-name = "org.evochora.datapipeline.ServiceManagerTest$FailingInitializer", settings {} }
            }
            """).withFallback(recordingConfig());

        PipelineStartException thrown = assertThrows(PipelineStartException.class, () -> new ServiceManager(config));

        assertEquals("Resource 'b-recorder': initializer: test-induced initializer failure", thrown.getMessage());
        assertEquals(List.of("built a-recorder", "closed a-recorder"), EVENTS);
    }

    @Test
    void anInitializerWhoseClassIsNotFoundEndsTheStart() {
        Config config = ConfigFactory.parseString("""
            resources.b-recorder {
              class-name = "org.evochora.datapipeline.ServiceManagerTest$EventRecordingResource"
              settings {}
              init { class-name = "org.example.NoInitializer", settings {} }
            }
            """).withFallback(recordingConfig());

        PipelineStartException thrown = assertThrows(PipelineStartException.class, () -> new ServiceManager(config));

        assertEquals("Resource 'b-recorder': setting 'init.class-name' names 'org.example.NoInitializer', which is not found",
                thrown.getMessage());
    }

    @Test
    void aServiceEntryThatCannotBeUsedEndsTheStartAndTheResourcesBuiltAreClosed() {
        Config unknownResource = ConfigFactory.parseString("""
            services.first.resources { port { resource = missing } }
            """).withFallback(recordingConfig());

        PipelineStartException thrown = assertThrows(PipelineStartException.class, () -> new ServiceManager(unknownResource));

        assertEquals("Service 'first': setting 'resources.port.resource' names 'missing', which is no resource of the pipeline", thrown.getMessage());
        assertEquals(List.of("built a-recorder", "closed a-recorder"), EVENTS);
    }

    /**
     * A resource {@code startup.excluded-resources} names is defined and not built: its initializer
     * does not run, it is not among the resources the manager reports or closes, and asking for it
     * says which setting excludes it.
     */
    @Test
    void anExcludedResourceIsNotBuiltAndItsInitializerDoesNotRun() {
        Config config = ConfigFactory.parseString("""
            startup.excluded-resources = [b-recorder]
            resources.b-recorder {
              class-name = "org.evochora.datapipeline.ServiceManagerTest$EventRecordingResource"
              settings {}
              init { class-name = "org.evochora.datapipeline.ServiceManagerTest$InitializerOfAnExcludedResource", settings { mark = b } }
            }
            """).withFallback(recordingConfig());

        ServiceManager sm = new ServiceManager(config);
        try {
            assertEquals(java.util.Set.of("a-recorder"), sm.getAllResourceStatus().keySet());
            IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class,
                    () -> sm.getResource("b-recorder", IResource.class));
            assertEquals("setting 'startup.excluded-resources' excludes it",
                    thrown.getMessage());
        } finally {
            sm.shutdown();
        }
        assertEquals(List.of("built a-recorder", "closed a-recorder"), EVENTS);
    }

    @Test
    void aServiceOfTheSequenceThatBindsAnExcludedResourceEndsTheStart() {
        Config config = ConfigFactory.parseString("""
            startup { auto-start = true, sequence = ["last", "first"], excluded-resources = [b-recorder] }
            resources.b-recorder { class-name = "org.evochora.datapipeline.ServiceManagerTest$EventRecordingResource", settings {} }
            services.first.resources { port { resource = b-recorder } }
            """).withFallback(recordingConfig());

        PipelineStartException thrown = assertThrows(PipelineStartException.class, () -> new ServiceManager(config));

        assertEquals("Service 'first': setting 'resources.port.resource' names 'b-recorder', which setting 'startup.excluded-resources' excludes",
                thrown.getMessage());
        assertEquals(List.of("built a-recorder", "closed a-recorder"), EVENTS, "no service was started");
    }

    /**
     * A service outside the startup sequence may bind an excluded resource: the manager starts.
     * Its start through the API is refused as a known cause, with the same text, and the manager
     * goes on.
     */
    @Test
    @ExpectLog(level = LogLevel.ERROR,
        messagePattern = "Service 'first': setting 'resources.port.resource' names 'b-recorder', which setting 'startup.excluded-resources' excludes")
    void aServiceOutsideTheSequenceThatBindsAnExcludedResourceIsRefusedOnlyWhenItIsStarted() {
        Config config = ConfigFactory.parseString("""
            startup { auto-start = true, sequence = ["last"], excluded-resources = [b-recorder] }
            resources.b-recorder { class-name = "org.evochora.datapipeline.ServiceManagerTest$EventRecordingResource", settings {} }
            services.first.resources { port { resource = b-recorder } }
            """).withFallback(recordingConfig());

        ServiceManager sm = new ServiceManager(config);
        try {
            sm.startService("first");
            assertEquals(IService.State.STOPPED, sm.getServiceStatus("first").state());
            assertEquals(IService.State.RUNNING, sm.getServiceStatus("last").state(), "the manager goes on");
        } finally {
            sm.shutdown();
        }
        assertEquals(List.of("built a-recorder", "started last", "stopped last", "closed a-recorder"), EVENTS);
    }

    /**
     * A fault that shows only when a service binds its ports names the service once, and what was bound
     * before it is closed.
     */
    @Test
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Service 'bound': unknown setting 'resources\\.prot'\\. Known settings: port")
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Service 'bound': port 'output': unknown setting 'consumer-group'\\. "
            + "Known settings: metrics-window-seconds")
    void aFaultOfABindingThatShowsWhenTheServiceIsBuiltNamesTheServiceOnce() {
        Config config = configWithRecordedBinding("BoundIdleService");
        ServiceManager withUnknownPort = new ServiceManager(
            ConfigFactory.parseString("services.bound.resources.prot { resource = recorded }").withFallback(config));
        ServiceManager withUnknownSetting = new ServiceManager(ConfigFactory.parseString("""
            services.bound {
              class-name = "org.evochora.datapipeline.services.DummyProducerService"
              settings { interval-ms = 10, max-messages = 1, message-prefix = "Message", metrics-window-seconds = 30, shutdown-timeout = 5 }
              resources { output { resource = test-queue, settings { consumer-group = a } } }
            }
            """).withFallback(createTestConfig(true)));
        try {
            withUnknownPort.startService("bound");
            withUnknownSetting.startService("bound");

            assertEquals(IService.State.STOPPED, withUnknownPort.getServiceStatus("bound").state());
            assertEquals(IService.State.STOPPED, withUnknownSetting.getServiceStatus("bound").state());
        } finally {
            withUnknownPort.shutdown();
            withUnknownSetting.shutdown();
        }
    }

    /** A binding to a resource that is not defined is a fault for every service, in the sequence or not. */
    @Test
    void aBindingToAnUndefinedResourceEndsTheStartAlsoWhenResourcesAreExcluded() {
        Config config = ConfigFactory.parseString("""
            startup { auto-start = false, sequence = [], excluded-resources = [a-recorder] }
            services.last.resources { port { resource = missing } }
            """).withFallback(recordingConfig());

        PipelineStartException thrown = assertThrows(PipelineStartException.class, () -> new ServiceManager(config));

        assertEquals("Service 'last': setting 'resources.port.resource' names 'missing', which is no resource of the pipeline", thrown.getMessage());
    }

    @Test
    void aServiceClassWithoutTheConstructorOfAServiceEndsTheStartForAnUnknownCause() {
        Config config = ConfigFactory.parseString("""
            services.first.class-name = "org.evochora.datapipeline.ServiceManagerTest$ServiceWithoutConstructor"
            """).withFallback(recordingConfig());

        IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> new ServiceManager(config));

        assertEquals("Cannot construct the service class " + ServiceWithoutConstructor.class.getName(), thrown.getMessage());
        assertInstanceOf(NoSuchMethodException.class, thrown.getCause());
    }

    @Test
    void aNameOfTheSequenceThatIsNoServiceEndsTheStartBeforeAnythingIsBuilt() {
        Config config = ConfigFactory.parseString("""
            startup { auto-start = true, sequence = ["first", "missing", "last"], excluded-resources = [] }
            """).withFallback(recordingConfig());

        PipelineStartException thrown = assertThrows(PipelineStartException.class, () -> new ServiceManager(config));

        assertEquals("Pipeline: setting 'startup.sequence' names 'missing', which is no entry of 'services'",
            thrown.getMessage());
        assertEquals(List.of(), EVENTS);
    }

    /**
     * A service of the startup sequence that cannot start for a cause the manager recognises ends
     * the start with the explanation a start through the API logs; the services started before it
     * are stopped, the resources are closed, and the services after it are never started.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "memory        | Failed to start service 'broken': out of memory \\(heap [^)]+\\): start again with a larger heap \\(-Xmx\\)",
        "resume        | Resume failed for service 'broken': test-induced unusable checkpoint",
        "reader        | Service 'broken': setting 'size' is missing",
        "configuration | Service 'broken': test-induced rejected setting"})
    void aServiceOfTheSequenceThatCannotStartForAKnownCauseEndsTheStartWithItsExplanation(String cause, String explanation) {
        Config config = ConfigFactory.parseString("""
            startup { auto-start = true, sequence = ["first", "broken", "last"], excluded-resources = [] }
            services.broken {
              class-name = "org.evochora.datapipeline.ServiceManagerTest$KnownCauseService"
              settings { cause = %s }
              resources {}
            }
            """.formatted(cause)).withFallback(recordingConfig());

        PipelineStartException thrown = assertThrows(PipelineStartException.class, () -> new ServiceManager(config));

        assertTrue(thrown.getMessage().matches(explanation), thrown.getMessage());
        assertEquals(List.of("built a-recorder", "started first", "stopped first", "closed a-recorder"), EVENTS);
    }

    /**
     * A program that does not compile ends the start with a single-line explanation, after one line
     * for each of its errors; the services started before are stopped and the resources closed.
     */
    @Test
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Service 'broken': main\\.evo:1: first error")
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Service 'broken': main\\.evo:2: second error")
    void aProgramOfTheSequenceThatDoesNotCompileEndsTheStartAfterOneLinePerError() {
        Config config = ConfigFactory.parseString("""
            startup { auto-start = true, sequence = ["first", "broken", "last"], excluded-resources = [] }
            services.broken {
              class-name = "org.evochora.datapipeline.ServiceManagerTest$KnownCauseService"
              settings { cause = compilation }
              resources {}
            }
            """).withFallback(recordingConfig());

        PipelineStartException thrown = assertThrows(PipelineStartException.class, () -> new ServiceManager(config));

        assertEquals("Compilation failed for service 'broken': its programs do not compile", thrown.getMessage());
        assertEquals(List.of("built a-recorder", "started first", "stopped first", "closed a-recorder"), EVENTS);
    }

    /**
     * A program that does not compile, started through the API, logs one line for each of its
     * errors and the single-line explanation, and the manager goes on.
     */
    @Test
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Service 'broken': main\\.evo:1: first error")
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Service 'broken': main\\.evo:2: second error")
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Compilation failed for service 'broken': its programs do not compile")
    void aProgramThatDoesNotCompileStartedThroughTheApiIsLoggedOneLinePerErrorAndTheManagerGoesOn() {
        Config config = ConfigFactory.parseString("""
            services.broken {
              class-name = "org.evochora.datapipeline.ServiceManagerTest$KnownCauseService"
              settings { cause = compilation }
              resources {}
            }
            """).withFallback(recordingConfig());

        ServiceManager sm = new ServiceManager(config);
        try {
            sm.startService("broken");
            assertEquals(IService.State.STOPPED, sm.getServiceStatus("broken").state());

            sm.startService("first");
            assertEquals(IService.State.RUNNING, sm.getServiceStatus("first").state());
        } finally {
            sm.shutdown();
        }
    }

    /** A persistence service that works with mocks, whatever it is bound to. */
    public static class PersistenceServiceOnMocks extends PersistenceService {
        public PersistenceServiceOnMocks(String name, Config settings, ServiceBindings bindings) {
            super(name, settings, TestBindings.of(Map.of(
                "input", mock(IInputQueueResource.class),
                "storage", mock(IBatchStorageWrite.class),
                "topic", mock(ITopicWriter.class))));
        }
    }

    /**
     * A service whose settings lack one the service requires is reported by one line, which names the
     * service once and then the setting.
     */
    @Test
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Service 'persistence-service-1': setting 'max-batch-size' is missing")
    void aServiceThatLacksASettingIsNamedOnceWithTheSetting() {
        Config config = ConfigFactory.parseString("""
            services.persistence-service-1 {
              class-name = "org.evochora.datapipeline.ServiceManagerTest$PersistenceServiceOnMocks"
              settings { batch-timeout-seconds = 1, retry-backoff-ms = 1, max-retry-backoff-ms = 1, shutdown-timeout = 5 }
              resources {}
            }
            """).withFallback(recordingConfig());
        ServiceManager sm = new ServiceManager(config);
        try {
            sm.startService("persistence-service-1");

            assertEquals(IService.State.STOPPED, sm.getServiceStatus("persistence-service-1").state());
        } finally {
            sm.shutdown();
        }
    }

    /** A class that is no service is found when the entries are checked, before anything is started. */
    @Test
    void aClassThatIsNoServiceEndsTheStart() {
        Config config = ConfigFactory.parseString("services.first.class-name = java.lang.String").withFallback(recordingConfig());

        PipelineStartException thrown = assertThrows(PipelineStartException.class, () -> new ServiceManager(config));

        assertEquals("Service 'first': setting 'class-name' names 'java.lang.String', which does not implement "
            + IService.class.getName(), thrown.getMessage());
    }

    /** An analytics plugin without the constructor a plugin is built through. */
    public abstract static class PluginWithoutConstructor implements IAnalyticsPlugin {
        /**
         * Creates the plugin.
         *
         * @param mark not used
         */
        protected PluginWithoutConstructor(String mark) {
            // Nothing to set up
        }
    }

    /** An analytics indexer that works with mocks, whatever it is bound to. */
    public static class AnalyticsIndexerOnMocks extends AnalyticsIndexer<Object> {
        public AnalyticsIndexerOnMocks(String name, Config settings, ServiceBindings bindings) {
            super(name, settings, TestBindings.of(Map.of(
                "storage", mock(IResourceBatchStorageRead.class),
                "topic", mock(IResourceTopicReader.class),
                "metadata", mock(IResourceSchemaAwareMetadataReader.class),
                "analytics-output", mock(IAnalyticsDataWriter.class))));
        }
    }

    /** Starts an analytics indexer whose one plugin is of the given class and has the given settings. */
    private static void startIndexerWithPlugin(String pluginClass, String pluginSettings) {
        Config config = ConfigFactory.parseString("""
            services.first {
              class-name = "org.evochora.datapipeline.ServiceManagerTest$AnalyticsIndexerOnMocks"
              settings {
                insert-batch-size = 1, flush-timeout-ms = 1000, metadata-poll-interval-ms = 1, metadata-max-poll-duration-ms = 1000
                poll-interval-ms = 1000, max-poll-duration-ms = 300000, shutdown-timeout = 5
                plugins.m { class-name = "%s", settings { %s } }
              }
            }
            """.formatted(pluginClass, pluginSettings)).withFallback(recordingConfig());
        ServiceManager sm = new ServiceManager(config);
        try {
            sm.startService("first");
        } finally {
            sm.shutdown();
        }
    }

    @Test
    @ExpectLog(level = LogLevel.ERROR,
        messagePattern = "Service 'first': analytics plugin 'm': setting 'class-name' names 'org.example.Missing', which is not found")
    void aPluginWhoseClassIsNotFoundIsReportedInOneLineThatNamesTheServiceAndThePlugin() {
        startIndexerWithPlugin("org.example.Missing", "");
    }

    @Test
    @ExpectLog(level = LogLevel.ERROR,
        messagePattern = "Service 'first': analytics plugin 'm': unknown setting 'analysis-interval'\\. Known settings: max-data-points")
    void aFaultInTheSettingsOfAPluginIsReportedInOneLineThatNamesTheServiceAndThePlugin() {
        startIndexerWithPlugin(BirthsPlugin.class.getName(), "analysis-interval = 1");
    }

    @Test
    void aPluginWithoutTheConstructorIsAnUnknownCause() {
        ServiceStartException thrown = assertThrows(ServiceStartException.class,
            () -> startIndexerWithPlugin(PluginWithoutConstructor.class.getName(), ""));

        assertInstanceOf(NoSuchMethodException.class, CauseChain.root(thrown));
    }

    /**
     * A start through the API in a running manager that fails for a known cause logs the line it
     * has always logged, and the manager goes on: it starts another service afterwards.
     */
    @Test
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Service 'broken': test-induced rejected setting")
    void aStartThroughTheApiThatFailsForAKnownCauseIsLoggedAndTheManagerGoesOn() {
        Config config = ConfigFactory.parseString("""
            services.broken {
              class-name = "org.evochora.datapipeline.ServiceManagerTest$KnownCauseService"
              settings { cause = configuration }
              resources {}
            }
            """).withFallback(recordingConfig());

        ServiceManager sm = new ServiceManager(config);
        try {
            sm.startService("broken");
            assertEquals(IService.State.STOPPED, sm.getServiceStatus("broken").state());

            sm.startService("first");
            assertEquals(IService.State.RUNNING, sm.getServiceStatus("first").state());
        } finally {
            sm.shutdown();
        }
    }

    /** The one port of a service that works with nothing and may be bound to any resource. */
    static final Ports ONE_PORT = new Ports();
    static {
        ONE_PORT.add("port", IResource.class);
    }

    /** A service whose construction fails for a reason the manager does not recognise. */
    public static class ConstructionFailingService extends org.evochora.datapipeline.services.AbstractService {
        public ConstructionFailingService(String name, Config settings, ServiceBindings bindings) {
            super(name, new Settings(ConfigReader.ofEntry(settings, Settings.KEYS)), bindings.bind(ONE_PORT));
            throw new IllegalStateException("test-induced defect");
        }

        @Override
        protected void run() {
        }
    }

    /** A service that starts its thread and then fails, as a defect after the start would. */
    public static class StartAnnouncementFailingService extends org.evochora.datapipeline.services.AbstractService {
        public StartAnnouncementFailingService(String name, Config settings, ServiceBindings bindings) {
            super(name, new Settings(ConfigReader.ofEntry(settings, Settings.KEYS)), bindings.bind(new Ports()));
        }

        @Override
        protected void run() {
        }

        @Override
        protected void logStarted() {
            throw new LinkageError("test-induced defect");
        }
    }

    /**
     * A service of the startup sequence that fails for a cause the manager does not recognise ends
     * the start: the defect is passed on, unlogged, for whoever handles it to log with its stack
     * trace; the service started before it is stopped, the resources are closed, and the service
     * after it is never started.
     */
    @Test
    void aServiceOfTheSequenceFailingForAnUnknownCauseEndsTheStartAndTakesDownWhatWasStarted() {
        Config config = ConfigFactory.parseString("""
            startup.auto-start = true
            startup.sequence = ["first", "broken", "last"]
            startup.excluded-resources = []
            services.broken = { class-name = "org.evochora.datapipeline.ServiceManagerTest$ConstructionFailingService", settings { shutdown-timeout = 5 }, resources {} }
        """).withFallback(recordingConfig());

        ServiceStartException thrown = assertThrows(ServiceStartException.class, () -> new ServiceManager(config));

        assertTrue(thrown.getMessage().contains("'broken'"), thrown.getMessage());
        assertInstanceOf(IllegalStateException.class, CauseChain.root(thrown));
        assertEquals(List.of("built a-recorder", "started first", "stopped first", "closed a-recorder"), EVENTS);
    }

    /**
     * A single start, as the HTTP API makes it, passes the defect on to its caller, unlogged: the
     * caller handles it and logs it, and no other service is involved.
     */
    @Test
    void aSingleStartPassesADefectOnWithoutLoggingIt() {
        Config config = ConfigFactory.parseString("""
            startup.auto-start = false
            services.broken = { class-name = "org.evochora.datapipeline.ServiceManagerTest$ConstructionFailingService", settings { shutdown-timeout = 5 }, resources {} }
        """).withFallback(createTestConfig(true));

        ServiceManager sm = new ServiceManager(config);
        try {
            ServiceStartException thrown = assertThrows(ServiceStartException.class, () -> sm.startService("broken"));
            assertTrue(thrown.getMessage().contains("'broken'"), thrown.getMessage());
            assertNotNull(thrown.getCause());
            assertEquals(IService.State.STOPPED, sm.getServiceStatus("broken").state());
        } finally {
            sm.shutdown();
        }
    }

    @Test
    void anErrorDuringAStartOfTheSequenceEndsTheStartLikeAnException() {
        Config config = ConfigFactory.parseString("""
            startup.auto-start = true
            startup.sequence = ["first", "broken", "last"]
            startup.excluded-resources = []
            services.broken = { class-name = "org.evochora.datapipeline.ServiceManagerTest$StartAnnouncementFailingService", settings { shutdown-timeout = 5 }, resources {} }
        """).withFallback(recordingConfig());

        ServiceStartException thrown = assertThrows(ServiceStartException.class, () -> new ServiceManager(config));

        assertInstanceOf(LinkageError.class, thrown.getCause());
        assertEquals(List.of("built a-recorder", "started first", "stopped first", "closed a-recorder"), EVENTS);
    }

    /** A service whose construction runs out of memory; the reflection that builds it wraps the error. */
    public static class ConstructionOutOfMemoryService extends org.evochora.datapipeline.services.AbstractService {
        public ConstructionOutOfMemoryService(String name, Config settings, ServiceBindings bindings) {
            super(name, new Settings(ConfigReader.ofEntry(settings, Settings.KEYS)), bindings.bind(new Ports()));
            throw new OutOfMemoryError("test-induced");
        }

        @Override
        protected void run() {
        }
    }

    /** A service that runs out of memory while it is started, outside the reflection that builds it. */
    public static class StartOutOfMemoryService extends org.evochora.datapipeline.services.AbstractService {
        public StartOutOfMemoryService(String name, Config settings, ServiceBindings bindings) {
            super(name, new Settings(ConfigReader.ofEntry(settings, Settings.KEYS)), bindings.bind(new Ports()));
        }

        @Override
        protected void run() {
        }

        @Override
        protected void logStarted() {
            throw new OutOfMemoryError("test-induced");
        }
    }

    @Test
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Failed to start service 'broken': out of memory \\(heap [^)]+\\): start again with a larger heap \\(-Xmx\\)")
    void runningOutOfMemoryWhileAServiceIsBuiltIsLoggedAsOneLine() {
        assertOutOfMemoryAtStartLeavesTheServiceStopped("ConstructionOutOfMemoryService");
    }

    @Test
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Failed to start service 'broken': out of memory \\(heap [^)]+\\): start again with a larger heap \\(-Xmx\\)")
    void runningOutOfMemoryWhileAServiceIsStartedIsLoggedAsOneLine() {
        assertOutOfMemoryAtStartLeavesTheServiceStopped("StartOutOfMemoryService");
    }

    private void assertOutOfMemoryAtStartLeavesTheServiceStopped(String serviceClass) {
        Config config = ConfigFactory.parseString("""
            startup.auto-start = false
            services.broken = { class-name = "org.evochora.datapipeline.ServiceManagerTest$%s", settings { shutdown-timeout = 5 }, resources {} }
        """.formatted(serviceClass)).withFallback(createTestConfig(true));

        ServiceManager sm = new ServiceManager(config);
        try {
            sm.startService("broken");
            assertEquals(IService.State.STOPPED, sm.getServiceStatus("broken").state());
        } finally {
            sm.shutdown();
        }
    }

    /** A binding a service holds to a {@link BindingRecordingResource}; it records being closed. */
    static final class RecordedBinding implements IWrappedResource, AutoCloseable {
        private volatile boolean closed;

        boolean isClosed() {
            return closed;
        }

        @Override
        public String getResourceName() {
            return "recorded";
        }

        @Override
        public UsageState getUsageState() {
            return UsageState.ACTIVE;
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    /**
     * A resource that hands every service a binding of its own and records all of them, and that
     * records whether it was closed itself.
     */
    public static class BindingRecordingResource implements IContextualResource, AutoCloseable {
        static final List<RecordedBinding> BINDINGS = new CopyOnWriteArrayList<>();
        static volatile boolean resourceClosed;

        public BindingRecordingResource(String name, Config settings) {
        }

        @Override
        public Optional<IWrappedResource> getWrappedResource(ResourceContext context) {
            RecordedBinding binding = new RecordedBinding();
            BINDINGS.add(binding);
            return Optional.of(binding);
        }

        @Override
        public String getResourceName() {
            return "recorded";
        }

        @Override
        public UsageState getUsageState() {
            return UsageState.ACTIVE;
        }

        @Override
        public void close() {
            resourceClosed = true;
        }
    }

    /** A service that runs until it is stopped, whatever it is bound to. */
    public static class BoundIdleService extends org.evochora.datapipeline.services.AbstractService {
        public BoundIdleService(String name, Config settings, ServiceBindings bindings) {
            super(name, new Settings(ConfigReader.ofEntry(settings, Settings.KEYS)), bindings.bind(ONE_PORT));
        }

        @Override
        protected void run() throws InterruptedException {
            while (!isStopRequested()) {
                checkPause();
                Thread.sleep(10);
            }
        }
    }

    private static Config configWithRecordedBinding(String serviceClass) {
        BindingRecordingResource.BINDINGS.clear();
        BindingRecordingResource.resourceClosed = false;
        return ConfigFactory.parseString("""
            startup.auto-start = false
            startup.sequence = []
            startup.excluded-resources = []
            resources {
              recorded { class-name = "org.evochora.datapipeline.ServiceManagerTest$BindingRecordingResource", settings {} }
            }
            services {
              bound {
                class-name = "org.evochora.datapipeline.ServiceManagerTest$%s"
                settings { shutdown-timeout = 5 }
                resources { port { resource = recorded } }
              }
            }
            """.formatted(serviceClass));
    }

    /**
     * The manager creates a service's bindings when it starts the service, so it closes them when
     * it discards that instance. A restarted service gets new bindings; the old ones must not stay
     * open, and the resource behind them stays untouched.
     */
    @Test
    void aRestartClosesTheBindingsOfTheInstanceItReplaces() {
        ServiceManager sm = new ServiceManager(configWithRecordedBinding("BoundIdleService"));
        try {
            sm.startService("bound");
            assertEquals(1, BindingRecordingResource.BINDINGS.size());
            assertFalse(BindingRecordingResource.BINDINGS.get(0).isClosed(), "a running service keeps its binding");

            sm.restartService("bound");

            assertEquals(2, BindingRecordingResource.BINDINGS.size(), "the new instance got a binding of its own");
            assertTrue(BindingRecordingResource.BINDINGS.get(0).isClosed(), "the replaced instance's binding is closed");
            assertFalse(BindingRecordingResource.BINDINGS.get(1).isClosed(), "the new instance's binding is open");
            assertFalse(BindingRecordingResource.resourceClosed, "the resource itself stays open");
        } finally {
            sm.shutdown();
        }
    }

    /** A start that fails leaves no instance behind, so the bindings created for it are closed. */
    @Test
    void aStartThatFailsClosesTheBindingsItCreated() {
        ServiceManager sm = new ServiceManager(configWithRecordedBinding("ConstructionFailingService"));
        try {
            assertThrows(ServiceStartException.class, () -> sm.startService("bound"));

            assertEquals(1, BindingRecordingResource.BINDINGS.size());
            assertTrue(BindingRecordingResource.BINDINGS.get(0).isClosed());
        } finally {
            sm.shutdown();
        }
    }

    /** A resource whose construction fails with a cause wrapped in a failure of its own. */
    public static class ConstructionFailingResource implements IResource {
        public ConstructionFailingResource(String name, Config settings) {
            throw new IllegalStateException("cannot build " + name,
                    new java.io.IOException("test-induced root cause"));
        }

        @Override
        public UsageState getUsageState() {
            throw new UnsupportedOperationException();
        }

        @Override
        public String getResourceName() {
            throw new UnsupportedOperationException();
        }
    }

    /**
     * An environment whose count of cells no {@code int} can hold, even one whose product of
     * dimensions overflows a {@code long}, is rejected by the simulation engine before anything is
     * compiled or allocated, and the manager reports it as an error of the configuration.
     */
    @Test
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Service 'simulation-engine': setting 'environment\\.shape' is rejected: "
            + "Environment too large: more than 2147483647 cells\\. Reduce environment dimensions\\. "
            + "Shape: \\[524256, 524256, 524256, 524256, 524256\\]")
    void anEnvironmentTooLargeForTheEngineIsReportedAsAConfigurationError() {
        ServiceManager sm = new ServiceManager(ConfigFactory.parseString("""
            startup { auto-start = false, sequence = [], excluded-resources = [] }
            resources {
              ticks {
                class-name = "org.evochora.datapipeline.resources.queues.InMemoryBlockingQueue"
                settings { capacity = 1, metrics-window-seconds = 30, coalescing-delay-ms = 0, disable-timestamps = false, estimated-item-size = 0 }
              }
              metadata {
                class-name = "org.evochora.datapipeline.resources.queues.InMemoryBlockingQueue"
                settings { capacity = 1, metrics-window-seconds = 30, coalescing-delay-ms = 0, disable-timestamps = false, estimated-item-size = 0 }
              }
            }
            services {
              "simulation-engine" {
                class-name = "org.evochora.datapipeline.services.SimulationEngine"
                resources { tick-data { resource = ticks }, metadata-output { resource = metadata } }
                settings {
                  environment { shape = [524256, 524256, 524256, 524256, 524256], topology = "TORUS" }
                  organisms = [{ program = "never-compiled.evo" }]
                  shutdown-timeout = 5
                  memory-estimate {
                    organism-density-factor = 0.0001
                    cell-occupancy = 0.5
                    cell-changes-per-organism-tick = 0.1
                    avg-call-stack-depth = 2
                    avg-persistent-state-procedures = 8
                    avg-data-stack-depth = 2
                    avg-location-stack-depth = 1
                    generation-ticks = 10000
                    max-cells-per-organism = 20000
                  }
                }
              }
            }
            """).withFallback(SimulationEngineTestSettings.complete().atPath("services.simulation-engine.settings")));
        try {
            sm.startService("simulation-engine");
            assertEquals(IService.State.STOPPED, sm.getServiceStatus("simulation-engine").state());
        } finally {
            sm.shutdown();
        }
    }

    /**
     * A resource that cannot be built ends the start with its message, named by its name, and the
     * resources built before it are closed.
     */
    @Test
    void aResourceThatCannotBeBuiltEndsTheStartWithItsMessageAndTheResourcesBuiltBeforeAreClosed() {
        Config config = ConfigFactory.parseString("""
            resources.broken = { class-name = "org.evochora.datapipeline.ServiceManagerTest$ConstructionFailingResource", settings {} }
        """).withFallback(recordingConfig());

        PipelineStartException thrown = assertThrows(PipelineStartException.class, () -> new ServiceManager(config));

        assertEquals("Resource 'broken': cannot build broken", thrown.getMessage());
        assertEquals(List.of("built a-recorder", "closed a-recorder"), EVENTS);
    }

    /**
     * A resource of the pipeline that refuses its configuration only throws; the service manager
     * ends the start with the one message, the resource's own, and logs nothing. A line from the
     * resource itself would fail the test as an unexpected error.
     */
    @Test
    void aPipelineResourceThatCannotBeBuiltIsReportedInOneLineWithItsMessage() {
        Config config = ConfigFactory.parseString("""
            resources.index-database {
              class-name = "org.evochora.datapipeline.resources.database.H2Database"
              settings.jdbc-url = "jdbc:h2:mem:refused-%s;CACHE_SIZE=1024"
            }
        """.formatted(UUID.randomUUID()))
            .withFallback(H2DatabaseConfigs.settingsWithoutChunks().atPath("resources.index-database.settings"))
            .withFallback(createTestConfig(false));

        PipelineStartException thrown = assertThrows(PipelineStartException.class, () -> new ServiceManager(config));

        assertTrue(thrown.getMessage().matches("Resource 'index-database': jdbc-url names CACHE_SIZE, .*"),
                thrown.getMessage());
        assertFalse(thrown.getMessage().contains("\n"), "one line");
    }

    @Test
    void testInitialization() {
        ServiceManager serviceManager = new ServiceManager(createTestConfig(false));
        assertNotNull(serviceManager);
        assertEquals(2, serviceManager.getAllServiceStatus().size());
        assertEquals(3, serviceManager.getMetrics().get("resources_total")); // queue + dlq + idempotency tracker
        assertTrue(serviceManager.getAllServiceStatus().containsKey("producer"));
        assertTrue(serviceManager.getAllServiceStatus().containsKey("consumer"));
    }

    @Test
    void pausingAndResumingPassesOverAServiceThatHasFinished() {
        ServiceManager sm = new ServiceManager(createTestConfig(true));

        sm.startAll();
        await().atMost(2, TimeUnit.SECONDS).untilAsserted(() -> {
            assertEquals(IService.State.RUNNING, sm.getServiceStatus("producer").state());
            assertEquals(IService.State.RUNNING, sm.getServiceStatus("consumer").state());
        });

        // A one-shot service that has done its work leaves the same trace: it is simply stopped
        sm.stopService("consumer");
        await().atMost(2, TimeUnit.SECONDS).untilAsserted(
                () -> assertEquals(IService.State.STOPPED, sm.getServiceStatus("consumer").state()));

        sm.pauseAll();
        await().atMost(1, TimeUnit.SECONDS).untilAsserted(() -> {
            assertEquals(IService.State.PAUSED, sm.getServiceStatus("producer").state());
            assertEquals(IService.State.STOPPED, sm.getServiceStatus("consumer").state());
        });

        sm.resumeAll();
        await().atMost(1, TimeUnit.SECONDS).untilAsserted(() -> {
            assertEquals(IService.State.RUNNING, sm.getServiceStatus("producer").state());
            assertEquals(IService.State.STOPPED, sm.getServiceStatus("consumer").state());
        });

        sm.stopAll();
    }

    @Test
    @AllowLog(level = LogLevel.WARN, messagePattern = ".* is not running or paused. Stop command ignored")
    void testLifecycleMethods() {
        ServiceManager sm = new ServiceManager(createTestConfig(true));

        sm.startAll();
        await().atMost(2, TimeUnit.SECONDS).untilAsserted(() -> {
            assertEquals(IService.State.RUNNING, sm.getServiceStatus("producer").state());
            assertEquals(IService.State.RUNNING, sm.getServiceStatus("consumer").state());
            assertEquals(2, (long) sm.getMetrics().get("services_running"));
        });

        // Assert that starting again throws an exception
        assertThrows(IllegalStateException.class, () -> sm.startService("producer"));

        sm.pauseAll();
        await().atMost(1, TimeUnit.SECONDS).untilAsserted(() -> {
            assertEquals(IService.State.PAUSED, sm.getServiceStatus("producer").state());
            assertEquals(IService.State.PAUSED, sm.getServiceStatus("consumer").state());
            assertEquals(2, (long) sm.getMetrics().get("services_paused"));
        });
        assertThrows(IllegalStateException.class, () -> sm.pauseService("producer"));


        sm.resumeAll();
        await().atMost(1, TimeUnit.SECONDS).untilAsserted(() -> {
             assertEquals(IService.State.RUNNING, sm.getServiceStatus("producer").state());
             assertEquals(IService.State.RUNNING, sm.getServiceStatus("consumer").state());
        });
        assertThrows(IllegalStateException.class, () -> sm.resumeService("producer"));

        sm.stopAll();
        await().atMost(2, TimeUnit.SECONDS).untilAsserted(() -> {
            assertEquals(IService.State.STOPPED, sm.getServiceStatus("producer").state());
            assertEquals(IService.State.STOPPED, sm.getServiceStatus("consumer").state());
            assertEquals(2, (long) sm.getMetrics().get("services_stopped"));
        });
        // Stopping an already stopped service should throw an exception (consistent with pause/resume)
        assertThrows(IllegalStateException.class, () -> sm.stopService("producer"));
    }

    @Test
    @AllowLog(level = LogLevel.WARN, messagePattern = ".*")
    void testSingleServiceLifecycle() {
        ServiceManager sm = new ServiceManager(createTestConfig(true));
        sm.startService("producer");
        await().atMost(1, TimeUnit.SECONDS).until(() -> sm.getServiceStatus("producer").state() == IService.State.RUNNING);
        assertEquals(IService.State.STOPPED, sm.getServiceStatus("consumer").state());

        sm.stopService("producer");
        await().atMost(1, TimeUnit.SECONDS).until(() -> sm.getServiceStatus("producer").state() == IService.State.STOPPED);

        // This should now work because restartService is more resilient
        sm.restartService("consumer");
        await().atMost(1, TimeUnit.SECONDS).until(() -> sm.getServiceStatus("consumer").state() == IService.State.RUNNING);
        sm.stopService("consumer");
        await().atMost(1, TimeUnit.SECONDS).until(() -> sm.getServiceStatus("consumer").state() == IService.State.STOPPED);
    }

    /**
     * Configuration with a service that is defined but left out of the startup sequence, which is
     * what an operator gets when a service is switched on for one run only.
     */
    private Config createConfigWithServiceOutsideStartupSequence() {
        return ConfigFactory.parseString("""
            startup.auto-start = false
            startup.sequence = ["consumer", "producer"]
            startup.excluded-resources = []
            resources {
              "test-queue" {
                class-name = "org.evochora.datapipeline.resources.queues.InMemoryBlockingQueue"
                settings { capacity = 100, metrics-window-seconds = 30, coalescing-delay-ms = 0, disable-timestamps = false, estimated-item-size = 0 }
              }
              "consumer-dlq" {
                class-name = "org.evochora.datapipeline.resources.queues.NullDeadLetterQueue"
                settings {}
              }
              "consumer-idempotency-tracker" {
                class-name = "org.evochora.datapipeline.resources.idempotency.InMemoryIdempotencyTracker"
                settings { max-keys = 1000, initial-capacity = 1000 }
              }
            }
            services {
              producer {
                class-name = "org.evochora.datapipeline.services.DummyProducerService"
                resources { output { resource = test-queue } }
                settings { interval-ms = 10, max-messages = -1, message-prefix = "Message", metrics-window-seconds = 30, shutdown-timeout = 5 }
              }
              consumer {
                class-name = "org.evochora.datapipeline.services.DummyConsumerService"
                resources {
                  input { resource = test-queue }
                  idempotency-tracker { resource = consumer-idempotency-tracker }
                  dlq { resource = consumer-dlq }
                }
                settings { max-messages = -1, processing-delay-ms = 0, log-received-messages = false, metrics-window-seconds = 30, max-retries = 3, shutdown-timeout = 5 }
              }
              "extra-producer" {
                class-name = "org.evochora.datapipeline.services.DummyProducerService"
                resources { output { resource = test-queue } }
                settings { interval-ms = 10, max-messages = -1, message-prefix = "Message", metrics-window-seconds = 30, shutdown-timeout = 5 }
              }
            }
        """);
    }

    /**
     * A restart has to give back what it took. Stopping reaches every running service, so starting
     * has to reach them as well and not just the startup sequence, or a service switched on for the
     * current run disappears without anything saying so.
     */
    @Test
    @AllowLog(level = LogLevel.WARN, messagePattern = ".*")
    void restartAllStartsTheServicesThatWereRunning_notOnlyTheStartupSequence() {
        ServiceManager sm = new ServiceManager(createConfigWithServiceOutsideStartupSequence());

        sm.startAll();
        sm.startService("extra-producer");
        await().atMost(2, TimeUnit.SECONDS).untilAsserted(() -> {
            assertEquals(IService.State.RUNNING, sm.getServiceStatus("producer").state());
            assertEquals(IService.State.RUNNING, sm.getServiceStatus("consumer").state());
            assertEquals(IService.State.RUNNING, sm.getServiceStatus("extra-producer").state());
        });

        sm.restartAll();

        await().atMost(2, TimeUnit.SECONDS).untilAsserted(() -> {
            assertEquals(IService.State.RUNNING, sm.getServiceStatus("producer").state());
            assertEquals(IService.State.RUNNING, sm.getServiceStatus("consumer").state());
            assertEquals(IService.State.RUNNING, sm.getServiceStatus("extra-producer").state(),
                    "a service started outside the startup sequence must come back too");
        });

        sm.stopAll();
    }

    @Test
    void stopAllDoesNotWarnAboutAServiceThatStoppedByItselfInTheMeantime() {
        ServiceManager sm = new ServiceManager(ConfigFactory.parseString("""
            startup.auto-start = false
            startup.sequence = ["one-shot"]
            startup.excluded-resources = []
            resources {}
            services {
              one-shot {
                class-name = "org.evochora.datapipeline.SelfStoppingTestService"
                settings {}
                resources {}
              }
            }
            """));
        sm.startAll();
        assertEquals(IService.State.RUNNING, sm.getServiceStatus("one-shot").state());

        // The log watch fails this test on any warning
        sm.stopAll();

        assertEquals(IService.State.STOPPED, sm.getServiceStatus("one-shot").state());
    }

    @Test
    @AllowLog(level = LogLevel.WARN, messagePattern = ".*")
    void testStatusAndMetrics() {
        ServiceManager sm = new ServiceManager(createTestConfig(true));
        sm.startAll();
        await().atMost(1, TimeUnit.SECONDS).until(() -> (long) sm.getMetrics().get("services_running") == 2);

        ServiceStatus producerStatus = sm.getServiceStatus("producer");
        assertEquals(IService.State.RUNNING, producerStatus.state());
        assertFalse(producerStatus.resourceBindings().isEmpty());

        sm.stopAll();
        await().atMost(1, TimeUnit.SECONDS).until(() -> (long) sm.getMetrics().get("services_stopped") == 2);
        assertTrue(sm.isHealthy());
    }

    @Test
    void testErrorHandling() {
        Config badResourceConfig = ConfigFactory.parseString("""
             startup { auto-start = false, sequence = [], excluded-resources = [] }
             resources {}
             services.test {
               class-name = "org.evochora.datapipeline.services.DummyConsumerService"
               settings {}
               resources.input { resource = non-existent-queue }
             }
        """);
        PipelineStartException unknownResource = assertThrows(PipelineStartException.class,
                () -> new ServiceManager(badResourceConfig));
        assertEquals("Service 'test': setting 'resources.input.resource' names 'non-existent-queue', which is no resource of the pipeline",
                unknownResource.getMessage());

        Config badClassConfig = ConfigFactory.parseString("""
            startup { auto-start = false, sequence = [], excluded-resources = [] }
            resources {}
            services.test {
              class-name = "com.example.NonExistent"
              settings {}
              resources {}
            }
        """);
        PipelineStartException unknownClass = assertThrows(PipelineStartException.class,
                () -> new ServiceManager(badClassConfig));
        assertEquals("Service 'test': setting 'class-name' names 'com.example.NonExistent', which is not found", unknownClass.getMessage());
    }

    /**
     * A service that runs until it is stopped, but whose first construction since {@link #reset()}
     * fails, once the test lets it.
     */
    public static class FirstConstructionFailingService extends BoundIdleService {
        static final AtomicInteger CONSTRUCTIONS = new AtomicInteger();
        static volatile CountDownLatch firstConstructing;
        static volatile CountDownLatch firstMayFail;

        /** Makes the next construction the first one. */
        static void reset() {
            CONSTRUCTIONS.set(0);
            firstConstructing = new CountDownLatch(1);
            firstMayFail = new CountDownLatch(1);
        }

        public FirstConstructionFailingService(String name, Config settings, ServiceBindings bindings) {
            super(name, settings, bindings);
            if (CONSTRUCTIONS.incrementAndGet() == 1) {
                firstConstructing.countDown();
                try {
                    firstMayFail.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                throw new IllegalStateException("test-induced defect");
            }
        }
    }

    /**
     * A start that fails while a second start of the same service waits must leave the second one
     * to come up on its own: without the manager's lock the second would register a running
     * instance during the first one's construction, and the first one's failure would then remove
     * that running instance from the registry, so that the service is reported as stopped while it
     * runs.
     */
    @Test
    void aStartWaitsForAnotherStartOfTheSameServiceToEnd() throws InterruptedException {
        FirstConstructionFailingService.reset();
        ServiceManager sm = new ServiceManager(ConfigFactory.parseString("""
            services.producer.class-name = "org.evochora.datapipeline.ServiceManagerTest$FirstConstructionFailingService"
            services.producer.settings { shutdown-timeout = 5 }
            """).withFallback(createTestConfig(true).withoutPath("services.producer.settings").withoutPath("services.producer.resources")));
        java.util.concurrent.atomic.AtomicReference<RuntimeException> firstFailure = new java.util.concurrent.atomic.AtomicReference<>();
        Thread first = new Thread(() -> {
            try {
                sm.startService("producer");
            } catch (ServiceStartException e) {
                firstFailure.set(e);
            }
        }, "first-start");
        Thread second = new Thread(() -> sm.startService("producer"), "second-start");
        try {
            first.start();
            assertTrue(FirstConstructionFailingService.firstConstructing.await(5, TimeUnit.SECONDS), "the first start is constructing");
            second.start();
            // Waiting for the first start, or, without the lock, already through
            await().atMost(5, TimeUnit.SECONDS).until(() ->
                    second.getState() == Thread.State.BLOCKED || second.getState() == Thread.State.TERMINATED);
            FirstConstructionFailingService.firstMayFail.countDown();
            first.join(5000);
            second.join(5000);

            assertEquals(2, FirstConstructionFailingService.CONSTRUCTIONS.get());
            assertNotNull(firstFailure.get(), "the first start passes its failure on");
            ServiceStatus producer = sm.getServiceStatus("producer");
            assertEquals(IService.State.RUNNING, producer.state());
        } finally {
            FirstConstructionFailingService.firstMayFail.countDown();
            sm.shutdown();
        }
    }

    @Test
    @AllowLog(level = LogLevel.WARN, messagePattern = ".*")
    void testConcurrentLifecycleCalls() throws InterruptedException {
        ServiceManager sm = new ServiceManager(createTestConfig(true));
        ExecutorService executor = Executors.newFixedThreadPool(8);

        for (int i = 0; i < 5; i++) {
            executor.submit(sm::startAll);
            executor.submit(sm::stopAll);
            executor.submit(sm::pauseAll);
            executor.submit(sm::resumeAll);
            executor.submit(() -> sm.startService("producer"));
            executor.submit(() -> sm.stopService("consumer"));
        }

        executor.shutdown();
        assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS), "Tasks should complete without deadlock.");

        // Make sure everything is stopped at the end, tolerating that some may already be stopped.
        sm.stopAll();

        await().atMost(2, TimeUnit.SECONDS).untilAsserted(() -> {
            assertEquals(IService.State.STOPPED, sm.getServiceStatus("producer").state());
            assertEquals(IService.State.STOPPED, sm.getServiceStatus("consumer").state());
        });
    }

    @Test
    @FailOnLog(level = LogLevel.INFO)
    void testInitializationLogging() {
        new ServiceManager(createTestConfig(false));
    }

    @Test
    void testResourceNamesAreCorrectlyAssigned() {
        ServiceManager serviceManager = new ServiceManager(createTestConfig(false));
        serviceManager.startAll();

        await().atMost(2, TimeUnit.SECONDS).untilAsserted(() -> {
            ServiceStatus producerStatus = serviceManager.getServiceStatus("producer");
            assertFalse(producerStatus.resourceBindings().isEmpty());
            IResource producerResource = producerStatus.resourceBindings().get(0).resource();
            assertEquals("test-queue", producerResource.getResourceName());

            ServiceStatus consumerStatus = serviceManager.getServiceStatus("consumer");
            assertFalse(consumerStatus.resourceBindings().isEmpty());
            IResource consumerResource = consumerStatus.resourceBindings().stream()
                    .filter(binding -> binding.context().portName().equals("input"))
                    .findFirst().orElseThrow().resource();
            assertEquals("test-queue", consumerResource.getResourceName());
        });
    }

    /**
     * A resource set to {@code null} in the configuration is not there: not instantiated, not
     * listed, and no error about it. That is how a configuration that includes the defaults takes
     * a resource out again.
     */
    @Test
    void aResourceSetToNullIsNotThere() {
        ServiceManager sm = new ServiceManager(ConfigFactory.parseString("""
            startup.auto-start = false
            startup.sequence = ["producer"]
            startup.excluded-resources = []
            resources {
              "test-queue" {
                class-name = "org.evochora.datapipeline.resources.queues.InMemoryBlockingQueue"
                settings { capacity = 100, metrics-window-seconds = 30, coalescing-delay-ms = 0, disable-timestamps = false, estimated-item-size = 0 }
              }
              gone = null
            }
            services {
              producer {
                class-name = "org.evochora.datapipeline.services.DummyProducerService"
                resources { output { resource = test-queue } }
                settings { interval-ms = 10, max-messages = 1, message-prefix = "Message", metrics-window-seconds = 30, shutdown-timeout = 5 }
              }
            }
            """));

        assertNotNull(sm.getResource("test-queue", IResource.class));
        IllegalArgumentException notThere = assertThrows(IllegalArgumentException.class,
                () -> sm.getResource("gone", IResource.class));
        assertEquals("it is no resource of the pipeline. Resources: test-queue", notThere.getMessage());
        IllegalArgumentException ofAnotherKind = assertThrows(IllegalArgumentException.class,
                () -> sm.getResource("test-queue", IBatchStorageWrite.class));
        assertEquals("it is a org.evochora.datapipeline.resources.queues.InMemoryBlockingQueue", ofAnotherKind.getMessage());
    }

    /** A service set to {@code null} gets no factory and is unknown to the manager. */
    @Test
    void aServiceSetToNullIsNotThere() {
        ServiceManager sm = new ServiceManager(ConfigFactory.parseString("""
            startup.auto-start = false
            startup.sequence = ["producer"]
            startup.excluded-resources = []
            resources {
              "test-queue" {
                class-name = "org.evochora.datapipeline.resources.queues.InMemoryBlockingQueue"
                settings { capacity = 100, metrics-window-seconds = 30, coalescing-delay-ms = 0, disable-timestamps = false, estimated-item-size = 0 }
              }
            }
            services {
              producer {
                class-name = "org.evochora.datapipeline.services.DummyProducerService"
                resources { output { resource = test-queue } }
                settings { interval-ms = 10, max-messages = 1, message-prefix = "Message", metrics-window-seconds = 30, shutdown-timeout = 5 }
              }
              gone = null
            }
            """));

        assertEquals(IService.State.STOPPED, sm.getServiceStatus("producer").state());
        assertThrows(IllegalArgumentException.class, () -> sm.getServiceStatus("gone"));
    }

    /**
     * A resource binding set to {@code null} is not bound: the service starts with the bindings
     * that remain. A service that binds a resource only for a mode that is switched off can so
     * be run in a configuration where that resource is gone.
     */
    @Test
    void aBindingSetToNullIsNotBound() {
        ServiceManager sm = new ServiceManager(ConfigFactory.parseString("""
            startup.auto-start = false
            startup.sequence = ["consumer"]
            startup.excluded-resources = []
            resources {
              "test-queue" {
                class-name = "org.evochora.datapipeline.resources.queues.InMemoryBlockingQueue"
                settings { capacity = 100, metrics-window-seconds = 30, coalescing-delay-ms = 0, disable-timestamps = false, estimated-item-size = 0 }
              }
              "consumer-dlq" { class-name = "org.evochora.datapipeline.resources.queues.NullDeadLetterQueue" }
            }
            services {
              consumer {
                class-name = "org.evochora.datapipeline.services.DummyConsumerService"
                resources {
                  input { resource = test-queue }
                  dlq { resource = consumer-dlq }
                  idempotency-tracker = null
                }
                settings { max-messages = -1, processing-delay-ms = 0, log-received-messages = false, metrics-window-seconds = 30, max-retries = 3, shutdown-timeout = 5 }
              }
            }
            """));

        sm.startAll();
        await().atMost(2, TimeUnit.SECONDS).untilAsserted(() ->
                assertEquals(IService.State.RUNNING, sm.getServiceStatus("consumer").state()));
        assertEquals(2, sm.getServiceStatus("consumer").resourceBindings().size(),
                "only the bindings that were not taken out");
        sm.stopAll();
    }
}
