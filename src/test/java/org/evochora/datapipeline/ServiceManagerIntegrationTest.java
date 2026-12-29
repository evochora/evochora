package org.evochora.datapipeline;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import org.evochora.datapipeline.api.services.IService;
import org.evochora.junit.extensions.logging.AllowLog;
import org.evochora.junit.extensions.logging.LogLevel;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("integration")
@ExtendWith(LogWatchExtension.class)
public class ServiceManagerIntegrationTest {

    private Config createIntegrationTestConfig() {
        return ConfigFactory.parseString("""
            startup.auto-start = false
            startup.sequence = ["consumer", "producer"]
            startup.excluded-resources = []
            resources {
              "message-queue" {
                class-name = "org.evochora.datapipeline.resources.queues.InMemoryBlockingQueue"
                settings { capacity = 100, metrics-window-seconds = 30, coalescing-delay-ms = 0, disable-timestamps = false, estimated-bytes-per-item = 0 }
              }
              "consumer-dlq" {
                class-name = "org.evochora.datapipeline.resources.queues.NullDeadLetterQueue"
                settings {}
              }
              "consumer-idempotency-tracker" {
                class-name = "org.evochora.datapipeline.resources.idempotency.InMemoryIdempotencyTracker"
                settings {
                  maxKeys = 1000
                  initialCapacity = 1000
                }
              }
            }
            services {
              producer {
                class-name = "org.evochora.datapipeline.services.DummyProducerService"
                resources { output { resource = message-queue } }
                settings { interval-ms = 10, max-messages = 50, message-prefix = "Message", metrics-window-seconds = 30, shutdown-timeout = 5 }
              }
              consumer {
                class-name = "org.evochora.datapipeline.services.DummyConsumerService"
                resources {
                  input { resource = message-queue }
                  idempotency-tracker { resource = consumer-idempotency-tracker }
                  dlq { resource = consumer-dlq }
                }
                settings { processing-delay-ms = 5, max-messages = 50, log-received-messages = false, metrics-window-seconds = 30, max-retries = 3, shutdown-timeout = 5 }
              }
            }
        """);
    }

    @Test
    @AllowLog(level = LogLevel.WARN, messagePattern = ".* is not running or paused\\. Stop command ignored")
    void testEndToEndPipelineFlow() {
        Config config = createIntegrationTestConfig();
        ServiceManager serviceManager = new ServiceManager(config);

        serviceManager.startAll();

        await().atMost(5, TimeUnit.SECONDS).until(() ->
            serviceManager.getServiceStatus("producer").state() == IService.State.STOPPED &&
            serviceManager.getServiceStatus("consumer").state() == IService.State.STOPPED
        );

        long messagesReceived = (long) serviceManager.getServiceStatus("consumer").metrics().get("messages_received");
        assertEquals(50, messagesReceived, "Consumer should have received all messages.");

        long messagesSent = (long) serviceManager.getServiceStatus("producer").metrics().get("messages_sent");
        assertEquals(50, messagesSent, "Producer should have sent all messages.");

        assertTrue(serviceManager.isHealthy(), "Pipeline should be healthy after a successful run.");

        // The services stop on their own after reaching max-messages.
        // Calling stopAll() again would (and should) throw an exception with the new strict lifecycle rules.
        // The await block above has already confirmed they are stopped.
    }
}