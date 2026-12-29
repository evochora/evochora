package org.evochora.datapipeline.services;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import org.evochora.datapipeline.SimulationEngineTestSettings;
import org.evochora.datapipeline.ServiceManager;
import org.evochora.datapipeline.api.contracts.BatchInfo;
import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.api.resources.topics.IResourceTopicReader;
import org.evochora.datapipeline.api.resources.topics.ITopicReader;
import org.evochora.datapipeline.api.resources.topics.TopicMessage;
import org.evochora.datapipeline.resources.storage.FileSystemStorageConfigs;
import org.evochora.datapipeline.resources.topics.H2TopicResource;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.evochora.runtime.isa.Instruction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration test for PersistenceService batch notification feature.
 * <p>
 * Tests end-to-end flow: TickData → PersistenceService → Storage + Topic.
 * Uses real H2TopicResource (in-memory) for batch notifications.
 */
@Tag("integration")
@ExtendWith(LogWatchExtension.class)
class PersistenceServiceBatchNotificationIntegrationTest {
    
    @TempDir
    Path tempDir;
    
    private Path tempStorageDir;
    private Path programFile;
    private ServiceManager serviceManager;
    
    @BeforeAll
    static void setUpClass() {
        Instruction.init();
    }
    
    @BeforeEach
    void setUp() throws IOException {
        tempStorageDir = tempDir.resolve("storage");
        Files.createDirectories(tempStorageDir);
        
        Path sourceProgram = Path.of("src/test/resources/org/evochora/datapipeline/services/simple.evo");
        programFile = tempDir.resolve("simple.evo");
        Files.copy(sourceProgram, programFile, StandardCopyOption.REPLACE_EXISTING);
    }
    
    @AfterEach
    void tearDown() {
        if (serviceManager != null) {
            serviceManager.stopAll();
        }
    }
    
    @Test
    void shouldSendBatchNotificationToTopic() throws Exception {
        // Given
        Config config = createConfigWithTopic();
        serviceManager = new ServiceManager(config);
        
        // Start all services
        serviceManager.startAll();
        
        // Wait for at least one batch to be written
        await().atMost(30, TimeUnit.SECONDS)
            .until(() -> {
                var status = serviceManager.getServiceStatus("persistence-1");
                return status != null && status.metrics().get("batches_written").longValue() >= 1;
            });
        
        // Get batch-topic resource and create reader
        H2TopicResource<?> topicResource = (H2TopicResource<?>) serviceManager.getAllResourceStatus().get("batch-topic");
        assertNotNull(topicResource, "batch-topic resource should exist");
        
        @SuppressWarnings("unchecked")
        ITopicReader<BatchInfo, ?> reader = (ITopicReader<BatchInfo, ?>) topicResource.getWrappedResource(
            new ResourceContext("test-reader", "reader-port", IResourceTopicReader.class, "batch-topic", 
                ConfigFactory.parseMap(Map.of("consumer-group", "test-consumer")))).orElseThrow();
        
        // Then - Read notification from topic
        TopicMessage<BatchInfo, ?> message = reader.poll(5, TimeUnit.SECONDS);
        
        assertThat(message).isNotNull();
        assertThat(message.payload()).isNotNull();
        
        BatchInfo notification = message.payload();
        assertThat(notification.getSimulationRunId()).isNotEmpty();
        assertThat(notification.getStoragePath()).contains("batch_");
        assertThat(notification.getTickStart()).isGreaterThanOrEqualTo(0);
        assertThat(notification.getTickEnd()).isGreaterThanOrEqualTo(notification.getTickStart());
        assertThat(notification.getWrittenAtMs()).isPositive();
        
        // Verify metrics
        var persistenceStatus = serviceManager.getServiceStatus("persistence-1");
        assertThat(persistenceStatus.metrics().get("batches_written")).isNotNull();
        assertThat(persistenceStatus.metrics().get("notifications_sent")).isNotNull();
        assertThat(persistenceStatus.metrics().get("notifications_sent").longValue()).isGreaterThanOrEqualTo(1);
        
        // Cleanup
        reader.close();
    }
    
    @Test
    void shouldHandleMultiplePersistenceInstancesWithSharedTopic() throws Exception {
        // Given - Config with 2 competing persistence instances
        Config config = createMultiInstanceConfigWithTopic();
        serviceManager = new ServiceManager(config);
        
        // Start all services
        serviceManager.startAll();
        
        // Wait for batches to be written by both instances
        await().atMost(30, TimeUnit.SECONDS)
            .until(() -> {
                var status1 = serviceManager.getServiceStatus("persistence-1");
                var status2 = serviceManager.getServiceStatus("persistence-2");
                return status1 != null && status2 != null &&
                       (status1.metrics().get("batches_written").longValue() + 
                        status2.metrics().get("batches_written").longValue()) >= 2;
            });
        
        // Get batch-topic resource and create reader
        H2TopicResource<?> topicResource = (H2TopicResource<?>) serviceManager.getAllResourceStatus().get("batch-topic");
        assertNotNull(topicResource, "batch-topic resource should exist");
        
        @SuppressWarnings("unchecked")
        ITopicReader<BatchInfo, ?> reader = (ITopicReader<BatchInfo, ?>) topicResource.getWrappedResource(
            new ResourceContext("test-reader", "reader-port", IResourceTopicReader.class, "batch-topic", 
                ConfigFactory.parseMap(Map.of("consumer-group", "test-consumer")))).orElseThrow();
        
        // Then - Read at least 2 notifications from topic (one from each persistence instance)
        TopicMessage<BatchInfo, ?> msg1 = reader.poll(5, TimeUnit.SECONDS);
        assertThat(msg1).isNotNull();
        assertThat(msg1.payload()).isNotNull();
        
        TopicMessage<BatchInfo, ?> msg2 = reader.poll(5, TimeUnit.SECONDS);
        assertThat(msg2).isNotNull();
        assertThat(msg2.payload()).isNotNull();
        
        // Verify both messages are valid
        BatchInfo notification1 = msg1.payload();
        BatchInfo notification2 = msg2.payload();
        
        assertThat(notification1.getSimulationRunId()).isEqualTo(notification2.getSimulationRunId());
        assertThat(notification1.getStoragePath()).isNotEmpty();
        assertThat(notification2.getStoragePath()).isNotEmpty();
        
        // Verify metrics from both instances
        var status1 = serviceManager.getServiceStatus("persistence-1");
        var status2 = serviceManager.getServiceStatus("persistence-2");
        
        long totalNotifications = status1.metrics().get("notifications_sent").longValue() + 
                                 status2.metrics().get("notifications_sent").longValue();
        assertThat(totalNotifications).isGreaterThanOrEqualTo(2);
        
        // Cleanup
        reader.close();
    }
    
    private Config createConfigWithTopic() {
        String topicJdbcUrl = "jdbc:h2:mem:test-batch-notification-" + UUID.randomUUID();
        
        String hoconConfig = String.format("""
            startup.auto-start = false
            startup.sequence = ["simulation-engine", "persistence-1"]
            startup.excluded-resources = []
            
            resources {
              tick-storage {
                class-name = "org.evochora.datapipeline.resources.storage.FileSystemStorageResource"
                settings = %s
              }
              
              raw-tick-data {
                class-name = "org.evochora.datapipeline.resources.queues.InMemoryBlockingQueue"
                settings {
                  capacity = 1000
                  metrics-window-seconds = 30
                  coalescing-delay-ms = 0
                  disable-timestamps = false
                  estimated-item-size = 0
                }
              }
              
              context-data {
                class-name = "org.evochora.datapipeline.resources.queues.InMemoryBlockingQueue"
                settings {
                  capacity = 10
                  metrics-window-seconds = 30
                  coalescing-delay-ms = 0
                  disable-timestamps = false
                  estimated-item-size = 0
                }
              }
              
              batch-topic {
                class-name = "org.evochora.datapipeline.resources.topics.H2TopicResource"
                settings {
                  jdbc-url = "%s"
                  username = "sa"
                  password = ""
                  max-pool-size = 10
                  min-idle = 1
                  metrics-window-seconds = 30
                  claim-timeout = 300
                  poll-interval-ms = 500
                }
              }
            }
            
            services {
              simulation-engine {
                class-name = "org.evochora.datapipeline.services.SimulationEngine"
                resources {
                  tick-data { resource = raw-tick-data }
                  metadata-output { resource = context-data }
                }
                settings {
                  runtime {
                    organism {
                      max-energy = 32767
                      max-entropy = 8191
                      error-penalty = 500
                    }
                    thermodynamics {
                      default: {
                        class-name = "org.evochora.runtime.thermodynamics.impl.UniversalThermodynamicPolicy"
                        settings: { base-energy = 1, base-entropy = 1 }
                      }
                      overrides: {
                        instructions: {}
                        families: {}
                      }
                    }
                  }
                  sampling-interval = 10
                  seed = 42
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
                  environment {
                    shape = [64, 32]
                    topology = "TORUS"
                  }
                  organisms = [
                    {
                      program = "%s"
                      initial-energy = 10000
                      placement {
                        positions = [5, 5]
                      }
                    }
                  ]
                  plugins {}
                  plugin-order = []
                }
              }
              
              persistence-1 {
                class-name = "org.evochora.datapipeline.services.PersistenceService"
                resources {
                  input { resource = raw-tick-data }
                  storage { resource = tick-storage }
                  topic { resource = batch-topic }
                }
                settings {
                  max-batch-size = 100
                  batch-timeout-seconds = 2
                  retry-backoff-ms = 100
                  max-retry-backoff-ms = 1000
                  shutdown-timeout = 5
                }
              }
            }
            """,
            FileSystemStorageConfigs.block(tempStorageDir.toAbsolutePath()),
            topicJdbcUrl,
            programFile.toAbsolutePath().toString().replace("\\", "/")
        );
        
        return ConfigFactory.parseString(hoconConfig)
            .withFallback(SimulationEngineTestSettings.complete().atPath("services.simulation-engine.settings"));
    }
    
    private Config createMultiInstanceConfigWithTopic() {
        Config baseConfig = createConfigWithTopic();
        
        // Add persistence-2 service
        return baseConfig.withValue("services.persistence-2",
            ConfigFactory.parseMap(Map.of(
                "class-name", "org.evochora.datapipeline.services.PersistenceService",
                "resources", Map.of(
                    "input", Map.of("resource", "raw-tick-data"),
                    "storage", Map.of("resource", "tick-storage"),
                    "topic", Map.of("resource", "batch-topic")
                ),
                "settings", Map.of(
                    "max-batch-size", 50,
                    "batch-timeout-seconds", 2,
                    "retry-backoff-ms", 100,
                    "max-retry-backoff-ms", 1000,
                    "shutdown-timeout", 5
                )
            )).root()
        ).withValue("startup.sequence",
            ConfigFactory.parseString("startup.sequence=[\"simulation-engine\", \"persistence-1\", \"persistence-2\"]").getValue("startup.sequence")
        );
    }
}

