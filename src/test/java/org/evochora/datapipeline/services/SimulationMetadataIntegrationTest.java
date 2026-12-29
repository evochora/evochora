package org.evochora.datapipeline.services;

import static org.awaitility.Awaitility.await;
import static org.evochora.test.utils.FileUtils.readAllTicksFromBatches;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.UUID;
import java.util.stream.Stream;

import org.evochora.datapipeline.SimulationEngineTestSettings;
import org.evochora.datapipeline.ServiceManager;
import org.evochora.datapipeline.api.contracts.SimulationMetadata;
import org.evochora.datapipeline.api.resources.storage.StoragePath;
import org.evochora.datapipeline.resources.storage.FileSystemStorageConfigs;
import org.evochora.datapipeline.utils.MetadataConfigHelper;
import org.evochora.datapipeline.resources.storage.FileSystemStorageResource;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.evochora.runtime.isa.Instruction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Integration tests for end-to-end metadata persistence flow with real resources.
 * Tests the complete pipeline: SimulationEngine → context-data queue → MetadataPersistenceService → Storage.
 */
@Tag("integration")
@ExtendWith(LogWatchExtension.class)
class SimulationMetadataIntegrationTest {

    @TempDir
    Path tempDir;

    private Path tempStorageDir;
    private Path programFile;
    private ServiceManager serviceManager;

    @BeforeAll
    static void setUpClass() {
        // Initialize instruction set
        Instruction.init();
    }

    @BeforeEach
    void setUp() throws IOException {
        tempStorageDir = tempDir.resolve("storage");
        Files.createDirectories(tempStorageDir);

        // Copy a valid assembly program for testing
        Path sourceProgram = Path.of("src/test/resources/org/evochora/datapipeline/services/simple.evo");
        programFile = tempDir.resolve("simple.evo");
        Files.copy(sourceProgram, programFile, StandardCopyOption.REPLACE_EXISTING);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (serviceManager != null) {
            // Stops the services and closes the resources, the topics' connection pools among them
            serviceManager.shutdown();
        }
    }

    @Test
    void testEndToEndMetadataPersistence() throws IOException {
        Config config = createIntegrationConfig();
        serviceManager = new ServiceManager(config);

        // Start all services
        serviceManager.startAll();

        // Wait for metadata file to be created
        await().atMost(30, java.util.concurrent.TimeUnit.SECONDS)
            .until(() -> findMetadataFile(tempStorageDir) != null);

        Path metadataFile = findMetadataFile(tempStorageDir);
        assertNotNull(metadataFile, "Metadata file should exist");

        // Verify file naming convention: runs/{simulationRunId}/metadata.pb
        assertTrue(metadataFile.getFileName().toString().equals("metadata.pb"));

        // Verify file is readable and contains valid SimulationMetadata
        SimulationMetadata metadata = readMetadataFile(metadataFile);
        assertNotNull(metadata);
        assertNotNull(metadata.getSimulationRunId());
        assertFalse(metadata.getSimulationRunId().isEmpty());
        assertEquals(42, metadata.getInitialSeed()); // From config
        assertTrue(metadata.getStartTimeMs() > 0);
    }

    @Test
    void testMetadataCorrelatesWithTickData() throws IOException {
        Config config = createIntegrationConfig();
        serviceManager = new ServiceManager(config);

        serviceManager.startAll();

        // Wait for the metadata file to exist AND for all expected ticks to be readable.
        // Store the found path in a holder to reuse after await (avoids non-deterministic findFirst).
        final Path[] metadataHolder = new Path[1];
        await().atMost(30, java.util.concurrent.TimeUnit.SECONDS)
            .until(() -> {
                Path found = findMetadataFile(tempStorageDir);
                if (found == null) {
                    return false;
                }
                Path runDir = found.getParent();
                // In this config, 100 ticks are produced with sampling 10 = 10 ticks total.
                boolean ticksAreReadable = readAllTicksFromBatches(runDir).size() >= 10;
                if (ticksAreReadable) {
                    metadataHolder[0] = found;
                }
                return ticksAreReadable;
            });

        // Reuse the SAME metadataFile that satisfied the await condition
        Path metadataFile = metadataHolder[0];
        SimulationMetadata metadata = readMetadataFile(metadataFile);

        // Verify metadata and tick data are in the same directory (same simulationRunId)
        // Structure: runs/{runId}/metadata.pb, so parent = {runId}
        String simulationRunId = metadata.getSimulationRunId();
        Path simulationDir = metadataFile.getParent();  // runs/{runId}/
        assertTrue(simulationDir.getFileName().toString().equals(simulationRunId));
        assertTrue(simulationDir.getParent().getFileName().toString().equals("runs"));
        // Note: The await condition already verified that batch files exist and are readable.
        // No redundant assertion needed here - await guarantees the condition was met.
    }

    @Test
    void testServiceStopsAfterProcessing() {
        Config config = createIntegrationConfig();
        serviceManager = new ServiceManager(config);

        serviceManager.startAll();

        // Wait for metadata to be written
        await().atMost(30, java.util.concurrent.TimeUnit.SECONDS)
            .until(() -> findMetadataFile(tempStorageDir) != null);

        // Verify MetadataPersistenceService stopped itself (one-shot pattern)
        // Use ServiceManager API to check service status
        await().atMost(10, java.util.concurrent.TimeUnit.SECONDS)
            .until(() -> {
                var status = serviceManager.getServiceStatus("metadata-persistence-service");
                return status != null && status.state() == org.evochora.datapipeline.api.services.IService.State.STOPPED;
            });

        // Verify service metrics show successful write
        var status = serviceManager.getServiceStatus("metadata-persistence-service");
        assertNotNull(status);
        assertEquals(1, status.metrics().get("metadata_written").longValue());
    }

    @Test
    void testMetadataContentCompleteness() throws IOException {
        Config config = createIntegrationConfig();
        serviceManager = new ServiceManager(config);

        serviceManager.startAll();

        await().atMost(30, java.util.concurrent.TimeUnit.SECONDS)
            .until(() -> findMetadataFile(tempStorageDir) != null);

        Path metadataFile = findMetadataFile(tempStorageDir);
        SimulationMetadata metadata = readMetadataFile(metadataFile);

        // Verify all critical fields are populated
        assertNotNull(metadata.getSimulationRunId());
        assertEquals(42, metadata.getInitialSeed());
        assertTrue(metadata.getStartTimeMs() > 0);

        // Verify environment configuration from resolvedConfigJson
        int[] shape = MetadataConfigHelper.getEnvironmentShape(metadata);
        assertEquals(2, shape.length);
        assertEquals(96, shape[0]);
        assertEquals(96, shape[1]);

        // Verify programs
        assertTrue(metadata.getProgramsCount() > 0);

        // Verify resolved config JSON exists
        assertNotNull(metadata.getResolvedConfigJson());
        assertFalse(metadata.getResolvedConfigJson().isEmpty());
    }

    @Test
    void testGracefulShutdown() {
        Config config = createIntegrationConfig();
        serviceManager = new ServiceManager(config);

        serviceManager.startAll();

        // Wait for the services to reach RUNNING state, so that the shutdown below is the one
        // of a running pipeline. The limit is an upper bound only - the poll returns as soon as
        // the engine runs, and a loaded machine does not fail the test for taking longer.
        await().atMost(5, java.util.concurrent.TimeUnit.SECONDS)
            .until(() -> {
                var status = serviceManager.getServiceStatus("simulation-engine");
                return status != null && status.state() == org.evochora.datapipeline.api.services.IService.State.RUNNING;
            });

        serviceManager.stopAll();
        // The resources are closed here, because the field is cleared against a second stop in @AfterEach
        serviceManager.shutdown();
        serviceManager = null;

        // If metadata was queued, it should still be written during graceful shutdown
        // This test verifies no data loss during shutdown
        // Note: Timing-dependent - metadata might already be written or still in queue
    }

    // ========== Helper Methods ==========

    private Config createIntegrationConfig() {
        // A database of its own for each topic: an H2 topic shuts its database down when it closes
        String topicJdbcUrl = "jdbc:h2:mem:test-topics-" + UUID.randomUUID();
        String batchTopicJdbcUrl = "jdbc:h2:mem:test-batch-topic-" + UUID.randomUUID();
        
        // Build config using HOCON string to avoid Map.of() size limit
        String hoconConfig = String.format("""
            startup.auto-start = false
            startup.sequence = ["metadata-persistence-service", "simulation-engine", "persistence-service"]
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

              dlq-queue {
                class-name = "org.evochora.datapipeline.resources.queues.InMemoryBlockingQueue"
                settings {
                  capacity = 100
                  metrics-window-seconds = 30
                  coalescing-delay-ms = 0
                  disable-timestamps = false
                  estimated-item-size = 0
                }
              }

              metadata-topic {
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

              batch-topic {
                class-name = "org.evochora.datapipeline.resources.topics.H2TopicResource"
                settings {
                  jdbc-url = "%4$s"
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
              metadata-persistence-service {
                class-name = "org.evochora.datapipeline.services.MetadataPersistenceService"
                resources {
                  input { resource = context-data }
                  storage { resource = tick-storage }
                  topic { resource = metadata-topic }
                }
                settings {
                  retry-backoff-ms = 100
                  max-retry-backoff-ms = 1000
                  shutdown-timeout = 5
                }
              }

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
                    shape = [96, 96]
                    topology = "TORUS"
                  }
                  plugins {
                    geyser {
                      class-name = "org.evochora.runtime.worldgen.GeyserCreator"
                      settings {
                        fraction = 0.0002
                        interval = 100
                        energy-amount = 1000
                        safety-radius = 2
                      }
                    }
                  }
                  plugin-order = [geyser]
                  organisms = [
                    {
                      program = "%s"
                      initial-energy = 10000
                      placement {
                        positions = [50, 50]
                      }
                    }
                  ]
                  metadata {
                    experiment = "test-run"
                    version = "1"
                  }
                }
              }

              persistence-service {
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
            programFile.toAbsolutePath().toString().replace("\\", "/"),
            batchTopicJdbcUrl
        );

        return ConfigFactory.parseString(hoconConfig)
            .withFallback(SimulationEngineTestSettings.complete().atPath("services.simulation-engine.settings"));
    }

    private Path findMetadataFile(Path storageRoot) throws IOException {
        if (!Files.exists(storageRoot)) {
            return null;
        }

        // Structure: runs/{runId}/metadata.pb
        Path runsDir = storageRoot.resolve("runs");
        if (!Files.exists(runsDir)) {
            return null;
        }
        try (Stream<Path> simulationDirs = Files.list(runsDir)) {
            return simulationDirs
                .filter(Files::isDirectory)
                .map(dir -> dir.resolve("metadata.pb"))
                .filter(Files::exists)
                .findFirst()
                .orElse(null);
        }
    }

    private SimulationMetadata readMetadataFile(Path metadataFile) throws IOException {
        // Read metadata using storage resource (same as production would)
        // readMessage() handles length-delimited protobuf format correctly
        Path storageRoot = metadataFile.getParent().getParent().getParent();

        Config storageConfig = FileSystemStorageConfigs.settings(storageRoot.toAbsolutePath());

        FileSystemStorageResource storage = new FileSystemStorageResource("test-storage", storageConfig);

        // Find actual metadata file (may have compression extension)
        Path relativePath = storageRoot.relativize(metadataFile);
        String physicalPath = relativePath.toString().replace(java.io.File.separatorChar, '/');
        
        // Use readMessage() - validates exactly one message in file
        return storage.readMessage(StoragePath.of(physicalPath), SimulationMetadata.parser());
    }
}
