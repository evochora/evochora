package org.evochora.datapipeline.services;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import org.evochora.datapipeline.SimulationEngineTestSettings;
import org.evochora.datapipeline.ServiceManager;
import org.evochora.datapipeline.api.contracts.TickData;
import org.evochora.datapipeline.api.services.IService.State;
import org.evochora.datapipeline.resources.storage.FileSystemStorageConfigs;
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
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.evochora.test.utils.FileUtils.readAllTicksFromBatches;

/**
 * Integration tests for end-to-end persistence flow with real resources.
 * Tests the complete pipeline: SimulationEngine → Queue → PersistenceService → Storage.
 */
@Tag("integration")
@ExtendWith(LogWatchExtension.class)
class SimulationToPersistenceIntegrationTest {

    private static final int SAMPLING_INTERVAL = 10;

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

        // Copy an existing valid assembly program for testing
        Path sourceProgram = Path.of("src/test/resources/org/evochora/datapipeline/services/simple.evo");
        programFile = tempDir.resolve("simple.evo");
        Files.copy(sourceProgram, programFile, StandardCopyOption.REPLACE_EXISTING);
    }

    @AfterEach
    void tearDown() {
        if (serviceManager != null) {
            // Stops the services and closes the resources, the topic's connection pool among them
            serviceManager.shutdown();
        }
    }

    @Test
    void testEndToEndPersistence() {
        Config config = createIntegrationConfig();
        serviceManager = new ServiceManager(config);
        serviceManager.startAll();

        await().atMost(20, java.util.concurrent.TimeUnit.SECONDS)
            .until(() -> !readAllTicksFromBatches(tempStorageDir).isEmpty());

        assertStoredExactlySentOncePaused();
    }

    @Test
    void testMultiplePersistenceInstances() {
        Config config = createMultiInstanceConfig();
        serviceManager = new ServiceManager(config);
        serviceManager.startAll();

        await().atMost(20, java.util.concurrent.TimeUnit.SECONDS)
            .until(() -> readAllTicksFromBatches(tempStorageDir).size() >= 10);

        // Competing consumers share the ticks between them: none may be lost or stored twice
        assertStoredExactlySentOncePaused();
    }

    /**
     * A restart of the persistence service while the simulation keeps producing loses no tick and
     * stores none twice.
     * <p>
     * The restart happens while data flows, which is where a stop could lose what the service has
     * taken from the queue but not yet written.
     */
    @Test
    void testGracefulShutdown() {
        Config config = createIntegrationConfig();
        serviceManager = new ServiceManager(config);
        serviceManager.startAll();

        await().atMost(20, java.util.concurrent.TimeUnit.SECONDS)
            .until(() -> !readAllTicksFromBatches(tempStorageDir).isEmpty());

        // Restart the persistence service while the simulation keeps producing
        serviceManager.stopService("persistence-1");
        await().atMost(5, java.util.concurrent.TimeUnit.SECONDS)
            .until(() -> serviceManager.getServiceStatus("persistence-1").state() == State.STOPPED);
        long sentBeforeRestart = sentTicks();
        serviceManager.startService("persistence-1");

        // Data has to pass the restart: the new instance stores ticks sent after it began
        await().atMost(20, java.util.concurrent.TimeUnit.SECONDS)
            .until(() -> readAllTicksFromBatches(tempStorageDir).stream()
                .anyMatch(tick -> tick.getTickNumber() > sentBeforeRestart * SAMPLING_INTERVAL));

        assertStoredExactlySentOncePaused();
    }

    /**
     * Pauses the simulation and waits until the stored ticks are exactly the ticks it sent, each
     * once, all of one run.
     * <p>
     * The comparison needs a fixed state: storage read while it is being written may list a file
     * and miss an older one. A check for gaps alone would also pass a loss at the end. A tick on
     * its way when the pause came may still be sent, so the count is read anew in every attempt;
     * once everything sent is stored, the two agree.
     */
    private void assertStoredExactlySentOncePaused() {
        serviceManager.pauseService("simulation-engine");
        await().atMost(20, java.util.concurrent.TimeUnit.SECONDS)
            .pollInterval(200, java.util.concurrent.TimeUnit.MILLISECONDS)
            .untilAsserted(() -> {
                long sent = sentTicks();
                List<TickData> ticks = readAllTicksFromBatches(tempStorageDir);
                List<Long> stored = ticks.stream()
                    .map(TickData::getTickNumber)
                    .sorted()
                    .collect(Collectors.toList());
                List<Long> expected = java.util.stream.LongStream.range(0, sent)
                    .map(i -> i * SAMPLING_INTERVAL)
                    .boxed()
                    .collect(Collectors.toList());
                assertEquals(expected, stored, "the stored ticks are not exactly the " + sent + " ticks sent");
                assertEquals(1, ticks.stream().map(TickData::getSimulationRunId).distinct().count(),
                    "the stored ticks belong to more than one run");
            });
    }

    /** The number of sampled ticks the simulation has sent to the queue. */
    private long sentTicks() {
        return serviceManager.getServiceStatus("simulation-engine").metrics().get("messages_sent").longValue();
    }

    private Config createIntegrationConfig() {
        return ConfigFactory.parseString("""
            services.simulation-engine.settings {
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
            """).withFallback(ConfigFactory.parseMap(Map.of(
                // The tests start the services themselves; an automatic start would make
                // their own start a second one.
                "startup", Map.of(
                    "auto-start", false,
                    "sequence", java.util.List.of("simulation-engine", "persistence-1"),
                    "excluded-resources", java.util.List.of()
                ),
                "resources", Map.of(
                    "storage-main", Map.of(
                        "class-name", "org.evochora.datapipeline.resources.storage.FileSystemStorageResource",
                        "settings", FileSystemStorageConfigs.settings(tempStorageDir).root().unwrapped()
                    ),
                    "raw-tick-data", Map.of(
                        "class-name", "org.evochora.datapipeline.resources.queues.InMemoryBlockingQueue",
                        "settings", Map.of("capacity", 1000, "metrics-window-seconds", 30, "coalescing-delay-ms", 0, "disable-timestamps", false, "estimated-item-size", 0)
                    ),
                    "metadata-queue", Map.of(
                        "class-name", "org.evochora.datapipeline.resources.queues.InMemoryBlockingQueue",
                        "settings", Map.of("capacity", 100, "metrics-window-seconds", 30, "coalescing-delay-ms", 0, "disable-timestamps", false, "estimated-item-size", 0)
                    ),
                    "persistence-idempotency", Map.of(
                        "class-name", "org.evochora.datapipeline.resources.idempotency.InMemoryIdempotencyTracker",
                        "settings", Map.of(
                            "max-keys", 1000,
                            "initial-capacity", 1000
                        )
                    )
                ),
                "services", Map.of(
                    "simulation-engine", Map.of(
                        "class-name", "org.evochora.datapipeline.services.SimulationEngine",
                        "resources", Map.of(
                            "tick-data", Map.of("resource", "raw-tick-data"),
                            "metadata-output", Map.of("resource", "metadata-queue")
                        ),
                        "settings", Map.of(
                            "runtime", Map.of(
                                "organism", Map.of(
                                    "max-energy", 32767,
                                    "max-entropy", 8191,
                                    "error-penalty", 500
                                ),
                                "thermodynamics", Map.of(
                                    "default", Map.of(
                                        "class-name", "org.evochora.runtime.thermodynamics.impl.UniversalThermodynamicPolicy",
                                        "settings", Map.of(
                                            "base-energy", 1,
                                            "base-entropy", 1
                                        )
                                    ),
                                    "overrides", Map.of(
                                        "instructions", Map.of(),
                                        "families", Map.of()
                                    )
                                )
                            ),
                            "sampling-interval", SAMPLING_INTERVAL,
                            // Delta compression: 1 sample = 1 chunk for testing
                            "accumulated-delta-interval", 1,
                            "snapshot-interval", 1,
                            "chunk-interval", 1,
                            "environment", Map.of(
                                "shape", List.of(64, 32),
                                "topology", "TORUS"
                            ),
                            "organisms", List.of(Map.of(
                                "program", programFile.toString(),
                                "initial-energy", 10000,
                                "placement", Map.of("positions", List.of(5, 5))
                            )),
                            "plugins", Collections.emptyMap()
                        )
                    ),
                    "persistence-1", Map.of(
                        "class-name", "org.evochora.datapipeline.services.PersistenceService",
                        "resources", Map.of(
                            "input", Map.of("resource", "raw-tick-data"),
                            "storage", Map.of("resource", "storage-main"),
                            "topic", Map.of("resource", "batch-topic"),
                            "idempotency-tracker", Map.of("resource", "persistence-idempotency")
                        ),
                        "settings", Map.of(
                            "max-batch-size", 50,
                            "batch-timeout-seconds", 2,
                            "retry-backoff-ms", 100,
                            "max-retry-backoff-ms", 1000,
                            "shutdown-timeout", 5
                        )
                    )
                )
        )).withFallback(ConfigFactory.parseString("""
            resources.batch-topic {
              class-name = "org.evochora.datapipeline.resources.topics.H2TopicResource"
              settings {
                jdbc-url = "jdbc:h2:mem:test-batch-topic-%s"
                username = "sa"
                password = ""
                max-pool-size = 10
                min-idle = 1
                metrics-window-seconds = 30
                claim-timeout = 300
                poll-interval-ms = 500
              }
            }
            """.formatted(java.util.UUID.randomUUID()))))
            .withFallback(SimulationEngineTestSettings.complete().atPath("services.simulation-engine.settings"));
    }

    private Config createMultiInstanceConfig() {
        Config baseConfig = createIntegrationConfig();
        return baseConfig.withValue("services.persistence-2",
            ConfigFactory.parseMap(Map.of(
                "class-name", "org.evochora.datapipeline.services.PersistenceService",
                "resources", Map.of(
                    "input", Map.of("resource", "raw-tick-data"),
                    "storage", Map.of("resource", "storage-main"),
                    "topic", Map.of("resource", "batch-topic"),
                    "idempotency-tracker", Map.of("resource", "persistence-idempotency")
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
