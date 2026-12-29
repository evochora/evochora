package org.evochora.datapipeline.services;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import org.evochora.datapipeline.TestBindings;
import org.evochora.datapipeline.api.contracts.SystemContracts.DummyMessage;
import org.evochora.datapipeline.api.resources.IResource;
import org.evochora.datapipeline.api.resources.queues.IOutputQueueResource;
import org.evochora.datapipeline.api.services.IService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.util.concurrent.TimeUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

public class DummyProducerServiceTest {

    private IOutputQueueResource<DummyMessage> mockOutputQueue;
    private Map<String, IResource> resources;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        mockOutputQueue = mock(IOutputQueueResource.class);
        resources = new HashMap<>();
        resources.put("output", mockOutputQueue);
    }

    @Test
    void testMessageSending() throws InterruptedException {
        Config config = ConfigFactory.parseString("interval-ms=10, max-messages=3, message-prefix=\"Test\", "
            + "metrics-window-seconds=30, shutdown-timeout=5");
        DummyProducerService service = new DummyProducerService("test-producer", config, TestBindings.of(resources));

        service.start();

        await().atMost(5, TimeUnit.SECONDS)
            .until(() -> service.getCurrentState() == IService.State.STOPPED);

        ArgumentCaptor<DummyMessage> captor = ArgumentCaptor.forClass(DummyMessage.class);
        verify(mockOutputQueue, times(3)).put(captor.capture());

        List<DummyMessage> sentMessages = captor.getAllValues();
        assertEquals(3, sentMessages.size());
        assertEquals("Test-0", sentMessages.get(0).getContent());
        assertEquals("Test-1", sentMessages.get(1).getContent());
        assertEquals("Test-2", sentMessages.get(2).getContent());
    }

    @Test
    void testLifecycle() throws InterruptedException {
        Config config = ConfigFactory.parseString("interval-ms=1000, max-messages=-1, "
            + "message-prefix=\"Message\", metrics-window-seconds=30, shutdown-timeout=5");
        DummyProducerService service = new DummyProducerService("test-producer", config, TestBindings.of(resources));

        assertEquals(IService.State.STOPPED, service.getCurrentState());
        service.start();
        assertEquals(IService.State.RUNNING, service.getCurrentState());
        service.pause();
        assertEquals(IService.State.PAUSED, service.getCurrentState());
        service.resume();
        assertEquals(IService.State.RUNNING, service.getCurrentState());
        service.stop();
        await().atMost(5, TimeUnit.SECONDS)
            .until(() -> service.getCurrentState() == IService.State.STOPPED);
    }

    @Test
    void testMetrics() throws InterruptedException {
        Config config = ConfigFactory.parseString("max-messages=5, interval-ms=10, "
            + "message-prefix=\"Message\", metrics-window-seconds=30, shutdown-timeout=5");
        DummyProducerService service = new DummyProducerService("test-producer", config, TestBindings.of(resources));

        service.start();

        await().atMost(5, TimeUnit.SECONDS)
            .until(() -> service.getCurrentState() == IService.State.STOPPED);

        Map<String, Number> metrics = service.getMetrics();
        assertEquals(5L, metrics.get("messages_sent").longValue());
        assertTrue(metrics.get("throughput_per_sec").doubleValue() >= 0);
    }

    @Test
    void testMaxMessages() throws InterruptedException {
        Config config = ConfigFactory.parseString("max-messages=2, interval-ms=1, "
            + "message-prefix=\"Message\", metrics-window-seconds=30, shutdown-timeout=5");
        DummyProducerService service = new DummyProducerService("test-producer", config, TestBindings.of(resources));
        service.start();
        await().atMost(5, TimeUnit.SECONDS)
            .until(() -> service.getCurrentState() == IService.State.STOPPED);
        verify(mockOutputQueue, times(2)).put(any(DummyMessage.class));
    }

    /** The throughput is an average over the window: the same two messages count for less in a longer one. */
    @ParameterizedTest
    @ValueSource(ints = {1000, 4000})
    void theThroughputIsAveragedOverTheMetricsWindow(int windowSeconds) {
        Config config = ConfigFactory.parseString("max-messages=2, interval-ms=1, message-prefix=\"Message\", "
            + "shutdown-timeout=5, metrics-window-seconds=" + windowSeconds);
        DummyProducerService service = new DummyProducerService("test-producer", config, TestBindings.of(resources));

        service.start();
        await().atMost(5, TimeUnit.SECONDS)
            .until(() -> service.getCurrentState() == IService.State.STOPPED);

        assertEquals(2.0 / windowSeconds, service.getMetrics().get("throughput_per_sec").doubleValue());
    }
}
