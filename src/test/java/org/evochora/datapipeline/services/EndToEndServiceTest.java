package org.evochora.datapipeline.services;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import java.util.concurrent.TimeUnit;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.evochora.datapipeline.api.contracts.SystemContracts.DummyMessage;
import org.evochora.datapipeline.api.resources.IIdempotencyTracker;
import org.evochora.datapipeline.api.resources.IResource;
import org.evochora.datapipeline.api.resources.queues.IDeadLetterQueueResource;
import org.evochora.datapipeline.api.services.IService;
import org.evochora.datapipeline.resources.idempotency.InMemoryIdempotencyTracker;
import org.evochora.datapipeline.resources.queues.InMemoryBlockingQueue;
import org.evochora.datapipeline.resources.queues.NullDeadLetterQueue;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

@Tag("integration")
public class EndToEndServiceTest {

    @Test
    void testProducerToConsumerFlow() {
        Config producerConfig = ConfigFactory.parseString("max-messages=20, interval-ms=10, message-prefix=\"E2E\", "
            + "metrics-window-seconds=30, shutdown-timeout=5");
        Config consumerConfig = ConfigFactory.parseString("max-messages=20, processing-delay-ms=5, "
            + "log-received-messages=false, metrics-window-seconds=30, max-retries=3, shutdown-timeout=5");

        InMemoryBlockingQueue<DummyMessage> queue = new InMemoryBlockingQueue<>("e2e-queue", ConfigFactory.parseString("capacity=10, metrics-window-seconds=30, coalescing-delay-ms=0, disable-timestamps=false, estimated-bytes-per-item=0"));
        IDeadLetterQueueResource<DummyMessage> dlq = new NullDeadLetterQueue<>("e2e-dlq", ConfigFactory.empty());
        Config trackerConfig = ConfigFactory.parseString("maxKeys=1000\ninitialCapacity=100");
        IIdempotencyTracker<Integer> idempotencyTracker = new InMemoryIdempotencyTracker<>("e2e-tracker", trackerConfig);

        Map<String, List<IResource>> producerResources = new HashMap<>();
        producerResources.put("output", Collections.singletonList(queue));
        DummyProducerService producer = new DummyProducerService("test-producer", producerConfig, producerResources);

        Map<String, List<IResource>> consumerResources = new HashMap<>();
        consumerResources.put("input", Collections.singletonList(queue));
        consumerResources.put("dlq", Collections.singletonList(dlq));
        consumerResources.put("idempotency-tracker", Collections.singletonList(idempotencyTracker));
        DummyConsumerService<DummyMessage> consumer = new DummyConsumerService<>("test-consumer", consumerConfig, consumerResources);

        consumer.start();
        producer.start();

        await().atMost(2, TimeUnit.SECONDS).until(() ->
            producer.getCurrentState() == IService.State.STOPPED
                && consumer.getCurrentState() == IService.State.STOPPED);

        assertEquals(IService.State.STOPPED, producer.getCurrentState(), "Producer should have stopped on its own.");
        assertEquals(IService.State.STOPPED, consumer.getCurrentState(), "Consumer should have stopped on its own.");

        Map<String, Number> producerMetrics = producer.getMetrics();
        Map<String, Number> consumerMetrics = consumer.getMetrics();

        assertEquals(20L, producerMetrics.get("messages_sent").longValue());
        assertEquals(20L, consumerMetrics.get("messages_received").longValue());
    }

    @Test
    void testPauseAndResume() {
        Config producerConfig = ConfigFactory.parseString("interval-ms=10, message-prefix=\"PauseTest\", "
            + "max-messages=-1, metrics-window-seconds=30, shutdown-timeout=5");
        Config consumerConfig = ConfigFactory.parseString("max-messages=-1, processing-delay-ms=0, "
            + "log-received-messages=false, metrics-window-seconds=30, max-retries=3, shutdown-timeout=5");

        InMemoryBlockingQueue<DummyMessage> queue = new InMemoryBlockingQueue<>("pause-queue", ConfigFactory.parseString("capacity=100, metrics-window-seconds=30, coalescing-delay-ms=0, disable-timestamps=false, estimated-bytes-per-item=0"));
        IDeadLetterQueueResource<DummyMessage> dlq = new NullDeadLetterQueue<>("pause-dlq", ConfigFactory.empty());
        Config trackerConfig = ConfigFactory.parseString("maxKeys=1000\ninitialCapacity=100");
        IIdempotencyTracker<Integer> idempotencyTracker = new InMemoryIdempotencyTracker<>("e2e-tracker", trackerConfig);

        Map<String, List<IResource>> producerResources = new HashMap<>();
        producerResources.put("output", Collections.singletonList(queue));
        DummyProducerService producer = new DummyProducerService("test-producer", producerConfig, producerResources);

        Map<String, List<IResource>> consumerResources = new HashMap<>();
        consumerResources.put("input", Collections.singletonList(queue));
        consumerResources.put("dlq", Collections.singletonList(dlq));
        consumerResources.put("idempotency-tracker", Collections.singletonList(idempotencyTracker));
        DummyConsumerService<DummyMessage> consumer = new DummyConsumerService<>("test-consumer", consumerConfig, consumerResources);

        consumer.start();
        producer.start();

        await().atMost(5, TimeUnit.SECONDS).until(() ->
            ((Number) consumer.getMetrics().get("messages_received")).longValue() > 0);

        producer.pause();
        consumer.pause();

        await().atMost(5, TimeUnit.SECONDS).until(() ->
            producer.getCurrentState() == IService.State.PAUSED
                && consumer.getCurrentState() == IService.State.PAUSED);

        long messagesSentWhilePaused = ((Number) producer.getMetrics().get("messages_sent")).longValue();
        long messagesReceivedWhilePaused = ((Number) consumer.getMetrics().get("messages_received")).longValue();

        // The claim is that nothing happens, and only time can show that. The counters have to hold
        // still for a stretch rather than merely match at its end, so they are read throughout it:
        // a paused service that kept working would raise them within a fraction of it.
        await().pollInterval(10, TimeUnit.MILLISECONDS)
            .during(100, TimeUnit.MILLISECONDS)
            .atMost(1, TimeUnit.SECONDS)
            .untilAsserted(() -> {
                assertEquals(messagesSentWhilePaused,
                    ((Number) producer.getMetrics().get("messages_sent")).longValue());
                assertEquals(messagesReceivedWhilePaused,
                    ((Number) consumer.getMetrics().get("messages_received")).longValue());
            });

        producer.resume();
        consumer.resume();

        await().atMost(5, TimeUnit.SECONDS).until(() ->
            ((Number) producer.getMetrics().get("messages_sent")).longValue() > messagesSentWhilePaused
                && ((Number) consumer.getMetrics().get("messages_received")).longValue() > messagesReceivedWhilePaused);

        producer.stop();
        consumer.stop();
    }
}