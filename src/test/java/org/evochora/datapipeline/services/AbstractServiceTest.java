package org.evochora.datapipeline.services;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import com.typesafe.config.ConfigValueFactory;
import org.evochora.datapipeline.api.memory.SimulationParameters;
import org.evochora.datapipeline.api.resources.IResource;
import org.evochora.datapipeline.api.resources.OperationalError;
import org.evochora.datapipeline.api.services.IService;
import org.evochora.junit.extensions.logging.ExpectLog;
import org.evochora.junit.extensions.logging.LogLevel;
import org.evochora.util.ConfigReader;
import org.slf4j.LoggerFactory;
import org.slf4j.Marker;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.turbo.TurboFilter;
import ch.qos.logback.core.spi.FilterReply;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

@Tag("unit")
public class AbstractServiceTest {

    private Config config;
    private Map<String, List<IResource>> resources;

    @BeforeEach
    void setUp() {
        config = ConfigFactory.parseString("shutdown-timeout = 5");
        resources = new HashMap<>();
    }

    // Test implementation of AbstractService
    private static class TestService extends AbstractService {
        private final CountDownLatch latch = new CountDownLatch(1);
        private final AtomicBoolean wasInterrupted = new AtomicBoolean(false);
        volatile boolean isRunning = false;

        protected TestService(String name, Config settings, Map<String, List<IResource>> resources) {
            super(name, new Settings(ConfigReader.ofEntry(settings, Settings.KEYS)), resources);
        }

        @Override
        protected void run() throws InterruptedException {
            isRunning = true;
            try {
                while (!Thread.currentThread().isInterrupted()) {
                    checkPause();
                    // Simulate work
                    Thread.sleep(10);
                }
            } catch (InterruptedException e) {
                wasInterrupted.set(true);
                Thread.currentThread().interrupt();
            } finally {
                latch.countDown();
                isRunning = false;
            }
        }

        public boolean wasInterrupted() {
            return wasInterrupted.get();
        }

        public void awaitTermination() throws InterruptedException {
            latch.await(5, TimeUnit.SECONDS);
        }
    }

    /** A service whose loop throws, as a defect in a service would. */
    private static class FailingService extends AbstractService {
        private final CountDownLatch terminated = new CountDownLatch(1);
        private final Throwable defect;

        protected FailingService(String name, Config settings, Map<String, List<IResource>> resources,
                                 Throwable defect) {
            super(name, new Settings(ConfigReader.ofEntry(settings, Settings.KEYS)), resources);
            this.defect = defect;
        }

        @Override
        protected void run() {
            try {
                if (defect instanceof Error error) {
                    throw error;
                }
                throw (RuntimeException) defect;
            } finally {
                terminated.countDown();
            }
        }
    }

    /**
     * Sees the ERROR call of the failing service before any other filter and takes it out of the
     * log, so the test harness, which fails a test on an unexpected ERROR, never sees it. Records
     * the call's format and the throwable it was made with: logback hands a trailing throwable
     * argument to the filter as the last parameter, not yet as {@code t}.
     */
    private static class ErrorCallRecorder extends TurboFilter {
        volatile String message;
        volatile Object[] params;
        volatile Throwable throwable;

        @Override
        public FilterReply decide(Marker marker, Logger logger, Level level, String format,
                                  Object[] params, Throwable t) {
            if (level != Level.ERROR || message != null) {
                return FilterReply.NEUTRAL;
            }
            message = format;
            this.params = params;
            if (t != null) {
                throwable = t;
            } else if (params != null && params.length > 0 && params[params.length - 1] instanceof Throwable last) {
                throwable = last;
            }
            return FilterReply.DENY;
        }
    }

    /** A service whose thread runs until stopped and whose start announcement fails. */
    private static class AnnouncementFailingService extends AbstractService {
        private final CountDownLatch runEnded = new CountDownLatch(1);
        private final RuntimeException announcementFailure = new IllegalStateException("test-induced defect");

        protected AnnouncementFailingService(String name, Config settings, Map<String, List<IResource>> resources) {
            super(name, new Settings(ConfigReader.ofEntry(settings, Settings.KEYS)), resources);
        }

        @Override
        protected void run() throws InterruptedException {
            try {
                while (!isStopRequested()) {
                    Thread.sleep(10);
                }
            } finally {
                runEnded.countDown();
            }
        }

        @Override
        protected void logStarted() {
            throw announcementFailure;
        }
    }

    /** The same service, with a start announcement that fails with an Error. */
    private static class AnnouncementErrorFailingService extends AnnouncementFailingService {
        private final LinkageError linkageFailure = new LinkageError("test-induced defect");

        protected AnnouncementErrorFailingService(String name, Config settings, Map<String, List<IResource>> resources) {
            super(name, settings, resources);
        }

        @Override
        protected void logStarted() {
            throw linkageFailure;
        }
    }

    @Test
    void aStartThatFailsWithAnErrorAfterItsThreadStartedLeavesNoThreadRunning() throws InterruptedException {
        AnnouncementErrorFailingService service = new AnnouncementErrorFailingService("announcement-error-failing", config, resources);

        LinkageError thrown = assertThrows(LinkageError.class, service::start);

        assertSame(service.linkageFailure, thrown, "the failure is passed on unchanged");
        AnnouncementFailingService worker = service;
        assertTrue(worker.runEnded.await(5, TimeUnit.SECONDS), "the thread the start had started has ended");
        assertEquals(IService.State.STOPPED, service.getCurrentState());
    }

    @Test
    void aStartThatFailsAfterItsThreadStartedLeavesNoThreadRunning() throws InterruptedException {
        AnnouncementFailingService service = new AnnouncementFailingService("announcement-failing", config, resources);

        RuntimeException thrown = assertThrows(RuntimeException.class, service::start);

        assertSame(service.announcementFailure, thrown, "the failure is passed on unchanged");
        assertTrue(service.runEnded.await(5, TimeUnit.SECONDS), "the thread the start had started has ended");
        assertEquals(IService.State.STOPPED, service.getCurrentState());
    }

    /**
     * Makes the stop of one service fail: throws when that stop announces its end, the last thing
     * {@code stop()} does once the service's thread has ended.
     */
    private static class StopFailureInjector extends TurboFilter {
        final LinkageError stopFailure = new LinkageError("test-induced stop failure");
        private final String serviceClass;

        StopFailureInjector(String serviceClass) {
            this.serviceClass = serviceClass;
        }

        @Override
        public FilterReply decide(Marker marker, Logger logger, Level level, String format,
                                  Object[] params, Throwable t) {
            if ("{} stopped".equals(format) && params != null && params.length == 1
                    && serviceClass.equals(params[0])) {
                throw stopFailure;
            }
            return FilterReply.NEUTRAL;
        }
    }

    @Test
    void aStopThatFailsAfterAFailedStartTravelsWithTheFailureOfTheStart() throws InterruptedException {
        AnnouncementFailingService service = new AnnouncementFailingService("announcement-and-stop-failing", config, resources);
        LoggerContext loggerContext = (LoggerContext) LoggerFactory.getILoggerFactory();
        StopFailureInjector injector = new StopFailureInjector(AnnouncementFailingService.class.getSimpleName());
        injector.start();
        loggerContext.getTurboFilterList().add(0, injector);
        try {
            RuntimeException thrown = assertThrows(RuntimeException.class, service::start);

            assertSame(service.announcementFailure, thrown, "the failure of the start is the one passed on");
            assertArrayEquals(new Throwable[] {injector.stopFailure}, thrown.getSuppressed(),
                    "the failure of the stop that followed travels with it");
            assertTrue(service.runEnded.await(5, TimeUnit.SECONDS), "the thread the start had started has ended");
        } finally {
            loggerContext.getTurboFilterList().remove(injector);
        }
    }

    @Test
    void anExceptionFromRunIsLoggedWithItsStackTraceAndStopsTheServiceWithError() throws InterruptedException {
        assertTheDefectIsLoggedAndStopsTheServiceWithError(new IllegalStateException("test-induced defect"));
    }

    @Test
    void anErrorFromRunIsLoggedWithItsStackTraceAndStopsTheServiceWithError() throws InterruptedException {
        assertTheDefectIsLoggedAndStopsTheServiceWithError(new LinkageError("test-induced defect"));
    }

    @Test
    void anOutOfMemoryErrorFromRunIsLoggedAsOneLineWithTheHeapAndNoStackTrace() throws InterruptedException {
        RuntimeException wrapped = new IllegalStateException("chunk could not be built",
                new OutOfMemoryError("Java heap space"));
        FailingService service = new FailingService("failing-service", config, resources, wrapped);
        LoggerContext loggerContext = (LoggerContext) LoggerFactory.getILoggerFactory();
        ErrorCallRecorder recorder = new ErrorCallRecorder();
        recorder.start();
        loggerContext.getTurboFilterList().add(0, recorder);
        try {
            service.start();
            assertTrue(service.terminated.await(5, TimeUnit.SECONDS));
            await().atMost(2, TimeUnit.SECONDS).untilAsserted(() ->
                assertEquals(IService.State.ERROR, service.getCurrentState()));

            String expected = "FailingService ran out of memory (heap "
                    + SimulationParameters.formatBytes(Runtime.getRuntime().maxMemory())
                    + "): start again with a larger heap (-Xmx)";
            assertEquals(expected, recorder.message);
            assertNull(recorder.throwable, "a full heap is a known cause: no stack trace");
            assertTrue(recorder.params == null || recorder.params.length == 0, "the line is logged as it stands");

            assertEquals(1, service.getErrors().size());
            OperationalError failure = service.getErrors().get(0);
            assertEquals(OperationalError.SERVICE_FAILED, failure.errorType());
            assertEquals(expected, failure.message());
            assertEquals(OutOfMemoryError.class.getName(), failure.details());
        } finally {
            loggerContext.getTurboFilterList().remove(recorder);
        }
    }

    private void assertTheDefectIsLoggedAndStopsTheServiceWithError(Throwable defect) throws InterruptedException {
        FailingService service = new FailingService("failing-service", config, resources, defect);
        LoggerContext loggerContext = (LoggerContext) LoggerFactory.getILoggerFactory();
        ErrorCallRecorder recorder = new ErrorCallRecorder();
        recorder.start();
        loggerContext.getTurboFilterList().add(0, recorder);
        try {
            service.start();
            assertTrue(service.terminated.await(5, TimeUnit.SECONDS));
            await().atMost(2, TimeUnit.SECONDS).untilAsserted(() ->
                assertEquals(IService.State.ERROR, service.getCurrentState()));

            // The cause of an exception that left run() is unknown to the service, so the log
            // line carries the trace that finds it - at ERROR, where a production run sees it.
            assertEquals("{} stopped with ERROR", recorder.message);
            assertNotNull(recorder.throwable, "the stack trace is part of the ERROR line");
            assertSame(defect, recorder.throwable, "the ERROR line carries the trace of the defect itself");

            // A service in ERROR reports why: the failure that ended it
            assertEquals(1, service.getErrors().size());
            OperationalError failure = service.getErrors().get(0);
            assertEquals(OperationalError.SERVICE_FAILED, failure.errorType());
            assertTrue(failure.message().contains("test-induced defect"), failure.message());
            assertEquals(defect.getClass().getName(), failure.details());
        } finally {
            loggerContext.getTurboFilterList().remove(recorder);
        }
    }

    @Test
    void serviceStartsAndStopsCorrectly() throws InterruptedException {
        TestService service = new TestService("test-service", config, resources);
        assertEquals(IService.State.STOPPED, service.getCurrentState());

        service.start();
        await().atMost(2, TimeUnit.SECONDS).untilAsserted(() -> {
            assertEquals(IService.State.RUNNING, service.getCurrentState());
            assertTrue(service.isRunning);
        });

        service.stop();
        service.awaitTermination();
        assertEquals(IService.State.STOPPED, service.getCurrentState());
        assertFalse(service.isRunning);
        assertTrue(service.wasInterrupted());
    }

    @Test
    void servicePausesAndResumesCorrectly() throws InterruptedException {
        TestService service = new TestService("test-service", config, resources);
        service.start();
        await().atMost(2, TimeUnit.SECONDS).untilAsserted(() -> 
            assertEquals(IService.State.RUNNING, service.getCurrentState()));

        service.pause();
        await().atMost(2, TimeUnit.SECONDS).untilAsserted(() -> 
            assertEquals(IService.State.PAUSED, service.getCurrentState()));

        service.resume();
        await().atMost(2, TimeUnit.SECONDS).untilAsserted(() -> 
            assertEquals(IService.State.RUNNING, service.getCurrentState()));

        service.stop();
        service.awaitTermination();
    }

    @Test
    void restartMethodWorksCorrectly() throws InterruptedException {
        TestService service = new TestService("test-service", config, resources);
        service.start();
        await().atMost(2, TimeUnit.SECONDS).untilAsserted(() -> 
            assertEquals(IService.State.RUNNING, service.getCurrentState()));

        service.restart();
        await().atMost(2, TimeUnit.SECONDS).untilAsserted(() -> {
            assertEquals(IService.State.RUNNING, service.getCurrentState());
            assertTrue(service.isRunning);
        });

        service.stop();
        service.awaitTermination();
    }

    @Test
    void getRequiredResourceReturnsCorrectResource() {
        IResource mockResource = mock(IResource.class);
        resources.put("testPort", Collections.singletonList(mockResource));
        TestService service = new TestService("test-service", config, resources);

        IResource retrieved = service.getRequiredResource("testPort", IResource.class);
        assertSame(mockResource, retrieved);
    }

    @Test
    void getRequiredResourceThrowsWhenPortNotConfigured() {
        TestService service = new TestService("test-service", config, resources);
        assertThrows(IllegalStateException.class, () -> {
            service.getRequiredResource("nonExistent", IResource.class);
        });
    }

    @Test
    void getRequiredResourceThrowsWhenNoResources() {
        resources.put("emptyPort", Collections.emptyList());
        TestService service = new TestService("test-service", config, resources);
        assertThrows(IllegalStateException.class, () -> {
            service.getRequiredResource("emptyPort", IResource.class);
        });
    }

    @Test
    void getRequiredResourceThrowsWhenMultipleResources() {
        resources.put("multiPort", List.of(mock(IResource.class), mock(IResource.class)));
        TestService service = new TestService("test-service", config, resources);
        assertThrows(IllegalStateException.class, () -> {
            service.getRequiredResource("multiPort", IResource.class);
        });
    }

    @Test
    void getRequiredResourceThrowsWhenWrongType() {
        resources.put("wrongTypePort", Collections.singletonList(mock(IResource.class)));
        TestService service = new TestService("test-service", config, resources);
        assertThrows(IllegalStateException.class, () -> {
            service.getRequiredResource("wrongTypePort", TestResource.class);
        });
    }

    /**
     * A service that stays in WAITING phase (default) and blocks on Thread.sleep().
     * stop() should interrupt it immediately.
     */
    private static class WaitingPhaseService extends AbstractService {
        private final CountDownLatch runningLatch = new CountDownLatch(1);

        protected WaitingPhaseService(String name, Config settings, Map<String, List<IResource>> resources) {
            super(name, new Settings(ConfigReader.ofEntry(settings, Settings.KEYS)), resources);
        }

        @Override
        protected void run() throws InterruptedException {
            runningLatch.countDown();
            // Blocks indefinitely — relies on interrupt to exit
            Thread.sleep(Long.MAX_VALUE);
        }
    }

    /**
     * A service that enters PROCESSING phase and stays there for a controlled duration.
     * stop() should wait for the grace period instead of interrupting immediately.
     */
    private static class ProcessingPhaseService extends AbstractService {
        private final CountDownLatch runningLatch = new CountDownLatch(1);
        /** Counted down once the service has entered PROCESSING, which it then stays in. */
        private final CountDownLatch processingLatch = new CountDownLatch(1);
        private final AtomicBoolean wasInterruptedDuringProcessing = new AtomicBoolean(false);
        private final long processingDurationMs;

        protected ProcessingPhaseService(String name, Config settings, Map<String, List<IResource>> resources,
                                         long processingDurationMs) {
            super(name, new Settings(ConfigReader.ofEntry(settings, Settings.KEYS)), resources);
            this.processingDurationMs = processingDurationMs;
        }

        @Override
        protected void run() throws InterruptedException {
            runningLatch.countDown();
            setShutdownPhase(ShutdownPhase.PROCESSING);
            processingLatch.countDown();

            // Hold the phase until a stop is requested, so that a test observes it without having
            // to catch a window of its own duration.
            while (!isStopRequested()) {
                if (Thread.currentThread().isInterrupted()) {
                    wasInterruptedDuringProcessing.set(true);
                    return;
                }
                Thread.yield();
            }

            // Simulate a long write operation that must run to its end although a stop was requested
            long start = System.currentTimeMillis();
            while ((System.currentTimeMillis() - start) < processingDurationMs) {
                if (Thread.currentThread().isInterrupted()) {
                    wasInterruptedDuringProcessing.set(true);
                    return;
                }
                Thread.yield();
            }

            setShutdownPhase(ShutdownPhase.WAITING);
        }

        public boolean wasInterruptedDuringProcessing() {
            return wasInterruptedDuringProcessing.get();
        }
    }

    @Test
    @Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void waitingPhaseServiceIsInterruptedImmediately() throws InterruptedException {
        // The service blocks forever and its shutdown timeout is an hour, so only the immediate
        // interrupt of the WAITING phase can end it: that stop() returns at all is the proof, and
        // the timeout of this test turns its absence into a failure rather than a hanging build.
        // A stopwatch would say the same and would fail on a stalled machine.
        Config longTimeout = config.withValue("shutdown-timeout", ConfigValueFactory.fromAnyRef(3600));
        WaitingPhaseService service = new WaitingPhaseService("waiting-svc", longTimeout, resources);
        service.start();
        assertTrue(service.runningLatch.await(2, TimeUnit.SECONDS), "Service should be running");

        service.stop();

        assertEquals(IService.State.STOPPED, service.getCurrentState());
    }

    /**
     * A service that stays in PROCESSING until a stop is requested, then switches back to WAITING
     * and waits in a way that checks no stop request, as a wait for data that never comes does.
     */
    private static class StopDuringProcessingService extends AbstractService {
        final CountDownLatch processingLatch = new CountDownLatch(1);

        StopDuringProcessingService(String name, Config settings, Map<String, List<IResource>> resources) {
            super(name, new Settings(ConfigReader.ofEntry(settings, Settings.KEYS)), resources);
        }

        @Override
        protected void run() throws InterruptedException {
            setShutdownPhase(ShutdownPhase.PROCESSING);
            processingLatch.countDown();
            while (!isStopRequested()) {
                Thread.sleep(5);
            }
            setShutdownPhase(ShutdownPhase.WAITING);
            new CountDownLatch(1).await();
        }
    }

    @Test
    @Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aStopRequestedWhileProcessingInterruptsTheServiceWhenItWaitsAgain() throws InterruptedException {
        // The stop finds the service processing and leaves it alone; afterwards the service waits
        // for ever and its shutdown timeout is an hour. Only the interrupt that the switch back to
        // WAITING delivers can end it: that stop() returns at all is the proof.
        Config longTimeout = config.withValue("shutdown-timeout", ConfigValueFactory.fromAnyRef(3600));
        StopDuringProcessingService service = new StopDuringProcessingService("stop-during-processing", longTimeout, resources);
        service.start();
        assertTrue(service.processingLatch.await(2, TimeUnit.SECONDS), "Service should be processing");

        service.stop();

        assertEquals(IService.State.STOPPED, service.getCurrentState());
    }

    @Test
    void processingPhaseServiceGetsGracePeriod() throws InterruptedException {
        // The service enters PROCESSING, stays there until the stop request, and then writes for
        // 500ms; stop() must let that writing finish instead of interrupting it.
        ProcessingPhaseService service = new ProcessingPhaseService("processing-svc", config, resources, 500);
        service.start();
        assertTrue(service.processingLatch.await(2, TimeUnit.SECONDS),
            "Service should have entered the PROCESSING phase");

        service.stop();

        assertEquals(IService.State.STOPPED, service.getCurrentState());
        // Service should NOT have been interrupted while in PROCESSING
        assertFalse(service.wasInterruptedDuringProcessing(),
            "Service should not be interrupted during PROCESSING phase");
    }

    /** A service that is still processing when its shutdown timeout is over is interrupted all the same. */
    @Test
    @ExpectLog(level = LogLevel.WARN, messagePattern = "ProcessingPhaseService did not stop within 0s, forcing interrupt")
    void aServiceStillProcessingAfterItsShutdownTimeoutIsInterrupted() throws InterruptedException {
        Config noTimeout = config.withValue("shutdown-timeout", ConfigValueFactory.fromAnyRef(0));
        ProcessingPhaseService service = new ProcessingPhaseService("processing-svc", noTimeout, resources, Long.MAX_VALUE);
        service.start();
        assertTrue(service.processingLatch.await(2, TimeUnit.SECONDS), "Service should be processing");

        service.stop();

        assertEquals(IService.State.STOPPED, service.getCurrentState());
        assertTrue(service.wasInterruptedDuringProcessing(), "Service should be interrupted once its timeout is over");
    }

    /**
     * A service that receives an interrupt while still WAITING and then switches to PROCESSING,
     * as a stop's interrupt can arrive just after the service has taken its batch.
     */
    private static class InterruptedBeforeProcessingService extends AbstractService {
        private final CountDownLatch done = new CountDownLatch(1);
        private final AtomicBoolean interruptedWhileProcessing = new AtomicBoolean(true);

        protected InterruptedBeforeProcessingService(String name, Config settings, Map<String, List<IResource>> resources) {
            super(name, new Settings(ConfigReader.ofEntry(settings, Settings.KEYS)), resources);
        }

        @Override
        protected void run() {
            Thread.currentThread().interrupt();
            setShutdownPhase(ShutdownPhase.PROCESSING);
            interruptedWhileProcessing.set(Thread.currentThread().isInterrupted());
            setShutdownPhase(ShutdownPhase.WAITING);
            done.countDown();
        }
    }

    @Test
    void anInterruptMeantForWaitingDoesNotReachProcessing() throws InterruptedException {
        InterruptedBeforeProcessingService service = new InterruptedBeforeProcessingService("switching-svc", config, resources);
        service.start();
        assertTrue(service.done.await(2, TimeUnit.SECONDS), "Service should have switched phases");

        assertFalse(service.interruptedWhileProcessing.get(),
            "the switch to PROCESSING clears an interrupt sent while the service was WAITING");
    }

    @Test
    void defaultShutdownPhaseIsWaiting() {
        TestService service = new TestService("test-service", config, resources);
        assertEquals(IService.ShutdownPhase.WAITING, service.getShutdownPhase());
    }

    private interface TestResource extends IResource {}
}