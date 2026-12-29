package org.evochora.datapipeline.services;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.evochora.util.TestKeys.keys;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import java.io.IOException;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;
import org.evochora.datapipeline.SimulationEngineTestSettings;
import org.evochora.datapipeline.TestBindings;
import org.evochora.datapipeline.TestMetadataHelper;
import org.evochora.datapipeline.api.contracts.CellDataColumns;
import org.evochora.datapipeline.api.contracts.OrganismState;
import org.evochora.datapipeline.api.contracts.SimulationMetadata;
import org.evochora.datapipeline.api.contracts.TickData;
import org.evochora.datapipeline.api.contracts.TickDataChunk;
import org.evochora.datapipeline.api.memory.EstimateAssumptions;
import org.evochora.datapipeline.api.resources.IResource;
import org.evochora.datapipeline.api.resources.queues.IOutputQueueResource;
import org.evochora.datapipeline.api.resources.storage.BatchFileListResult;
import org.evochora.datapipeline.api.resources.storage.CheckedConsumer;
import org.evochora.datapipeline.api.resources.storage.ChunkFieldFilter;
import org.evochora.datapipeline.api.resources.storage.RawChunk;
import org.evochora.datapipeline.api.resources.storage.IBatchStorageRead;
import org.evochora.datapipeline.api.resources.storage.StoragePath;
import org.evochora.datapipeline.resume.ResumeException;
import org.evochora.junit.extensions.logging.AllowLog;
import org.evochora.junit.extensions.logging.LogLevel;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.evochora.runtime.isa.Instruction;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import org.evochora.test.utils.ProtoTestUtils;

/**
 * Unit tests for SimulationEngine resume mode (config-driven).
 * <p>
 * Tests verify that SimulationEngine correctly initializes from a checkpoint
 * when resume mode is enabled via configuration.
 * <p>
 * Resume always happens from a snapshot (chunk start), which simplifies
 * the storage interface (read-only access is sufficient).
 */
@Tag("unit")
@ExtendWith(LogWatchExtension.class)
@AllowLog(level = LogLevel.WARN, loggerPattern = ".*SimulationEngine.*", messagePattern = "Run .* was written by .* and is read by .*")
class SimulationEngineResumeTest {

    private static final String TEST_RUN_ID = "20250127-123456-test-run";

    @BeforeAll
    static void init() {
        Instruction.init();
    }

    private IOutputQueueResource<TickDataChunk> mockTickDataResource;
    private IOutputQueueResource<SimulationMetadata> mockMetadataResource;
    private StorageResourceMock mockStorageResource;
    private Map<String, IResource> resources;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        mockTickDataResource = mock(IOutputQueueResource.class);
        mockMetadataResource = mock(IOutputQueueResource.class);
        mockStorageResource = new StorageResourceMock();

        resources = new HashMap<>();
        resources.put("tick-data", mockTickDataResource);
        resources.put("metadata-output", mockMetadataResource);
        resources.put("resume-storage", mockStorageResource);
    }

    @Test
    void resumeMode_InitializesFromCheckpoint() throws IOException {
        // Setup mock storage with checkpoint data (snapshot at tick 1000)
        setupValidCheckpoint(1000);

        Config settings = createResumeSettings(TEST_RUN_ID);

        // Create engine in resume mode
        SimulationEngine engine = new SimulationEngine("test-engine", settings, TestBindings.of(resources));

        // Verify engine is in STOPPED state (not started yet)
        assertThat(engine.getCurrentState()).isEqualTo(AbstractService.State.STOPPED);
    }

    @Test
    void resumeMode_WithoutRunId_ThrowsException() {
        // Settings with resume.enabled = true but no resume.run-id
        Config settings = ConfigFactory.parseString("""
            resume {
                enabled = true
            }
            sampling-interval = 1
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
            accumulated-delta-interval = 40
            snapshot-interval = 1000
            chunk-interval = 100
            metrics-window-seconds = 1
            pause-ticks = []
            """).withFallback(SimulationEngineTestSettings.complete());

        assertThatThrownBy(() -> new SimulationEngine("test-engine", settings, TestBindings.of(resources)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'resume.run-id' is missing, but 'enabled' is true");
    }

    @Test
    void resumeMode_WithoutTheStorageToResumeFrom_NamesThePortAndTheSettingThatNeedsIt() {
        resources.remove("resume-storage");

        assertThatThrownBy(() -> new SimulationEngine("test-engine", createResumeSettings(TEST_RUN_ID), TestBindings.of(resources)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'resources.resume-storage' is missing, but setting 'resume.enabled' needs it");
    }

    @Test
    void resumeMode_WithMissingCheckpoint_ThrowsException() throws IOException {
        // Setup mock storage with no checkpoint data
        mockStorageResource.setMetadataPath(Optional.empty());

        Config settings = createResumeSettings(TEST_RUN_ID);

        // ResumeException is thrown by SnapshotLoader when metadata is not found
        assertThatThrownBy(() -> new SimulationEngine("test-engine", settings, TestBindings.of(resources)))
            .isInstanceOf(ResumeException.class)
            .hasMessageContaining("Metadata not found");
    }

    /** A setting that is wrong in the configuration recorded with the run is not one the user can look up in his own. */
    @Test
    void resumeMode_FaultInTheRecordedConfiguration_NamesTheRun() throws IOException {
        setupValidCheckpoint(1000);
        SimulationMetadata metadata = createTestMetadata();
        mockStorageResource.setMetadata(metadata.toBuilder().setResolvedConfigJson(
            ConfigFactory.parseString(metadata.getResolvedConfigJson()).withoutPath("sampling-interval")
                .root().render(com.typesafe.config.ConfigRenderOptions.concise())).build());

        assertThatThrownBy(() -> new SimulationEngine("test-engine", createResumeSettings(TEST_RUN_ID), TestBindings.of(resources)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("configuration recorded with run '" + TEST_RUN_ID + "': setting 'sampling-interval' is missing");
    }

    @Test
    void forkMode_TickInsideCheckpointChunk_InitializesFromThatCheckpoint() throws IOException {
        setupValidCheckpoint(1000);

        Config settings = createForkSettings(TEST_RUN_ID, 1050, 1100, 100);

        SimulationEngine engine = new SimulationEngine("test-engine", settings, TestBindings.of(resources));

        assertThat(engine.getCurrentState()).isEqualTo(AbstractService.State.STOPPED);
    }

    /** A fork may be asked for a single tick: the window ends with the tick it begins with. */
    @Test
    void forkMode_WindowOfOneTick_IsAccepted() throws IOException {
        setupValidCheckpoint(1000);

        assertThatCode(() -> new SimulationEngine("test-engine", createForkSettings(TEST_RUN_ID, 1050, 1050, 100), TestBindings.of(resources)))
            .doesNotThrowAnyException();
    }

    @Test
    void forkMode_TickOffTheForkChunkGrid_StartsOnTheGridBoundaryBefore() throws IOException {
        setupValidCheckpoint(1000);

        // The fork records 1 × 40 × 1 × 1 = 40 ticks per chunk, which divides the parent's
        // 1 × 40 × 1000 × 100. Its chunk grid starts at the checkpoint, tick 1000, so the
        // requested tick 1090 is rounded down to 1080.
        Config settings = ConfigFactory.parseString("""
            resume {
                enabled = true
                run-id = "%s"
                fork {
                    from-tick = 1090
                    to-tick = 1095
                }
            }
            sampling-interval = 1
            shutdown-timeout = 5
            memory-estimate {
                organism-density-factor = 0.0002
                cell-occupancy = 0.25
                cell-changes-per-organism-tick = 0.3
                avg-call-stack-depth = 1.5
                avg-persistent-state-procedures = 4
                avg-data-stack-depth = 3
                avg-location-stack-depth = 0
                generation-ticks = 500
                max-cells-per-organism = 1000
            }
            accumulated-delta-interval = 40
            snapshot-interval = 1
            chunk-interval = 1
            metrics-window-seconds = 1
            pause-ticks = []
            """.formatted(TEST_RUN_ID)).withFallback(SimulationEngineTestSettings.complete());

        SimulationEngine engine = new SimulationEngine("test-engine", settings, TestBindings.of(resources));

        // The window a fork records is what its metadata announces, and the metadata is sent
        // before the first tick is simulated
        ArgumentCaptor<SimulationMetadata> announced = ArgumentCaptor.forClass(SimulationMetadata.class);
        engine.start();
        try {
            await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(10))
                .untilAsserted(() -> verify(mockMetadataResource).put(announced.capture()));
        } finally {
            engine.stop();
        }

        assertThat(announced.getValue().getFork().getFirstTick()).isEqualTo(1080);
        // The metadata carry the assumptions of the fork's memory estimate, not the parent's
        Config recorded = ConfigFactory.parseString(announced.getValue().getResolvedConfigJson());
        assertThat(EstimateAssumptions.read(ConfigReader.ofEntry(
                recorded.withOnlyPath("memory-estimate"), keys("memory-estimate")), "memory-estimate"))
            .isEqualTo(new EstimateAssumptions(0.0002, 0.25, 0.3, 1.5, 4, 3, 0, 500, 1_000));
    }

    @Test
    void forkMode_TickBeyondRecordedData_NamesWhereTheDataEnds() throws IOException {
        setupValidCheckpoint(1000);

        Config settings = createForkSettings(TEST_RUN_ID, 5000, 6000, 100);

        assertThatThrownBy(() -> new SimulationEngine("test-engine", settings, TestBindings.of(resources)))
            .isInstanceOf(ResumeException.class)
            .hasMessageContaining("tick 5000")
            .hasMessageContaining("covers ticks 1000 to 1099");
    }

    @Test
    void forkMode_WindowEndBeforeStart_ThrowsException() throws IOException {
        setupValidCheckpoint(1000);

        Config settings = createForkSettings(TEST_RUN_ID, 1100, 1050, 100);

        assertThatThrownBy(() -> new SimulationEngine("test-engine", settings, TestBindings.of(resources)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'resume.fork.to-tick' must not be smaller than 'from-tick', but was 1050 and 1100");
    }

    @Test
    void forkMode_WithoutWindowEnd_ThrowsException() throws IOException {
        setupValidCheckpoint(1000);

        Config settings = ConfigFactory.parseString("""
            resume {
                enabled = true
                run-id = "%s"
                fork { from-tick = 1050 }
            }
            sampling-interval = 1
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
            accumulated-delta-interval = 40
            snapshot-interval = 1000
            chunk-interval = 100
            metrics-window-seconds = 1
            pause-ticks = []
            """.formatted(TEST_RUN_ID)).withFallback(SimulationEngineTestSettings.complete());

        assertThatThrownBy(() -> new SimulationEngine("test-engine", settings, TestBindings.of(resources)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'resume.fork.to-tick' is missing");
    }

    @Test
    void forkMode_ChunksNotDividingTheParents_ThrowsException() throws IOException {
        setupValidCheckpoint(1000);

        // The checkpoint's run records 1 × 40 × 1000 × 100 ticks per chunk; 1 × 40 × 1000 × 3 does not divide that
        Config settings = createForkSettings(TEST_RUN_ID, 1050, 1100, 3);

        assertThatThrownBy(() -> new SimulationEngine("test-engine", settings, TestBindings.of(resources)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("must divide the parent's")
            .hasMessageContaining("120000")
            .hasMessageContaining("4000000");
    }

    // ==================== Helper Methods ====================

    private void setupValidCheckpoint(long snapshotTick) throws IOException {
        // Setup metadata path
        StoragePath metadataPath = StoragePath.of("runs/" + TEST_RUN_ID + "/metadata.pb");
        mockStorageResource.setMetadataPath(Optional.of(metadataPath));
        mockStorageResource.setMetadata(createTestMetadata());

        // Setup batch file
        StoragePath batchPath = StoragePath.of("runs/" + TEST_RUN_ID + "/000/000/batch.pb");
        mockStorageResource.setBatchPath(batchPath);
        mockStorageResource.setChunk(createTestChunk(snapshotTick));
    }

    private SimulationMetadata createTestMetadata() {
        String configJson = """
            {
              "memory-estimate": {
                "organism-density-factor": 0.0001,
                "cell-occupancy": 0.5,
                "cell-changes-per-organism-tick": 0.1,
                "avg-call-stack-depth": 2,
                "avg-persistent-state-procedures": 8,
                "avg-data-stack-depth": 2,
                "avg-location-stack-depth": 1,
                "generation-ticks": 10000,
                "max-cells-per-organism": 20000
              },
              "runtime": {
                "organism": {
                  "max-energy": 32767,
                  "max-entropy": 8191,
                  "max-skips": 100,
                  "error-penalty": 10,
                  "genome-exclude": ["STATE", "STRUCTURE:10"]
                },
                "label-matching": {
                  "class-name": "org.evochora.runtime.label.HammingLabelMatchingStrategy",
                  "settings": {
                    "tolerance": 2, "selection-spread": 0, "foreign-reach": 250, "foreign-reach-deduction-per-bit": 50,
                    "namespace-flip-rate": 0.05, "namespace-bits": 8
                  }
                },
                "thermodynamics": {
                  "default": {
                    "class-name": "org.evochora.runtime.thermodynamics.impl.UniversalThermodynamicPolicy",
                    "settings": {
                      "base-energy": 1,
                      "base-entropy": 1
                    }
                  },
                  "overrides": {
                    "instructions": {},
                    "families": {}
                  }
                }
              }
            }
            """;

        // Build the full resolvedConfigJson with environment and runtime
        String fullConfigJson = TestMetadataHelper.builder()
            .shape(64, 64)
            .toroidal(true)
            .samplingInterval(1)
            .accumulatedDeltaInterval(40)
            .snapshotInterval(1000)
            .chunkInterval(100)
            .build();

        // Parse and merge with runtime config
        com.typesafe.config.Config parsedConfig = com.typesafe.config.ConfigFactory.parseString(fullConfigJson);
        com.typesafe.config.Config runtimeConfig = com.typesafe.config.ConfigFactory.parseString(configJson);
        String mergedJson = parsedConfig.withFallback(runtimeConfig).withFallback(SimulationEngineTestSettings.complete())
            .root().render(com.typesafe.config.ConfigRenderOptions.concise());

        return SimulationMetadata.newBuilder()
            .setSimulationRunId(TEST_RUN_ID)
            .setStartTimeMs(System.currentTimeMillis())
            .setInitialSeed(42)
            .setResolvedConfigJson(mergedJson)
            .build();
    }

    private TickDataChunk createTestChunk(long snapshotTick) {
        // Resume always uses the snapshot at chunk start
        TickData snapshot = TickData.newBuilder()
            .setSimulationRunId(TEST_RUN_ID)
            .setTickNumber(snapshotTick)
            .setCaptureTimeMs(System.currentTimeMillis())
            .setTotalOrganismsCreated(100)
            .setCellColumns(CellDataColumns.newBuilder().build())
            .addOrganisms(createOrganismState(1, 500))
            .setRngState(ProtoTestUtils.rngState(42))
            .build();

        return TickDataChunk.newBuilder()
            .setSimulationRunId(TEST_RUN_ID)
            .setFirstTick(snapshotTick)
            .setLastTick(snapshotTick + 99)
            .setTickCount(100)
            .setSamplingInterval(1)
            .setSnapshot(snapshot)
            .build();
    }

    private OrganismState createOrganismState(int id, int energy) {
        return ProtoTestUtils.wellFormedOrganism(id, energy, 10, 10).build();
    }

    private Config createResumeSettings(String runId) {
        return ConfigFactory.parseString("""
            resume {
                enabled = true
                run-id = "%s"
            }
            sampling-interval = 1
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
            accumulated-delta-interval = 40
            snapshot-interval = 1000
            chunk-interval = 100
            metrics-window-seconds = 1
            pause-ticks = []
            """.formatted(runId)).withFallback(SimulationEngineTestSettings.complete());
    }

    private Config createForkSettings(String runId, long fromTick, long toTick, int chunkInterval) {
        return ConfigFactory.parseString("""
            resume {
                enabled = true
                run-id = "%s"
                fork {
                    from-tick = %d
                    to-tick = %d
                }
            }
            sampling-interval = 1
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
            accumulated-delta-interval = 40
            snapshot-interval = 1000
            chunk-interval = %d
            metrics-window-seconds = 1
            pause-ticks = []
            """.formatted(runId, fromTick, toTick, chunkInterval)).withFallback(SimulationEngineTestSettings.complete());
    }

    /**
     * Simple mock storage resource for resume mode (read-only).
     */
    private static class StorageResourceMock implements IBatchStorageRead {
        private Optional<StoragePath> metadataPath = Optional.empty();
        private SimulationMetadata metadata;
        private StoragePath batchPath;
        private TickDataChunk chunk;

        void setMetadataPath(Optional<StoragePath> path) {
            this.metadataPath = path;
        }

        void setMetadata(SimulationMetadata metadata) {
            this.metadata = metadata;
        }

        void setBatchPath(StoragePath path) {
            this.batchPath = path;
        }

        void setChunk(TickDataChunk chunk) {
            this.chunk = chunk;
        }

        @Override
        public String getResourceName() {
            return "mock-storage";
        }

        @Override
        public UsageState getUsageState() {
            return UsageState.ACTIVE;
        }

        @Override
        public Optional<StoragePath> findMetadataPath(String runId) {
            return metadataPath;
        }

        @Override
        public Optional<StoragePath> findLastBatchFile(String runId) {
            return Optional.ofNullable(batchPath);
        }

        @Override
        public Optional<StoragePath> findBatchFileContaining(String runId, long tick) {
            // The storage answers from the file names: the one file covers every tick from its first on
            if (chunk == null || tick < chunk.getFirstTick()) {
                return Optional.empty();
            }
            return Optional.ofNullable(batchPath);
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T extends com.google.protobuf.MessageLite> T readMessage(StoragePath path,
                com.google.protobuf.Parser<T> parser) {
            return (T) metadata;
        }

        @Override
        public BatchFileListResult listBatchFiles(String runId, String continuationToken, int maxResults,
                long startTick, long endTick, SortOrder sortOrder) {
            return new BatchFileListResult(batchPath != null ? List.of(batchPath) : List.of(), null, false);
        }

        @Override
        public void forEachRawChunk(StoragePath path,
                                    CheckedConsumer<RawChunk> consumer) throws Exception {
            if (chunk != null) {
                consumer.accept(new RawChunk(
                    chunk.getFirstTick(), chunk.getLastTick(),
                    chunk.getTickCount(), chunk.getSamplingInterval(), chunk.toByteArray()));
            }
        }

        @Override
        public void forEachChunk(StoragePath path, ChunkFieldFilter filter,
                                 CheckedConsumer<TickDataChunk> consumer) throws Exception {
            if (chunk != null) {
                consumer.accept(chunk);
            }
        }

        @Override
        public List<String> listRunIds(java.time.Instant afterTimestamp) {
            return List.of(TEST_RUN_ID);
        }

        @Override
        public Optional<String> findRunId(String name) {
            return Optional.empty();
        }
    }
}
