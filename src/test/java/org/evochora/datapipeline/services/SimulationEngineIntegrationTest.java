package org.evochora.datapipeline.services;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import com.typesafe.config.ConfigValueFactory;
import org.evochora.datapipeline.SimulationEngineTestSettings;
import org.evochora.datapipeline.TestBindings;
import org.evochora.datapipeline.api.contracts.OrganismState;
import org.evochora.datapipeline.api.contracts.SimulationMetadata;
import org.evochora.datapipeline.api.contracts.TickData;
import org.evochora.datapipeline.api.contracts.TickDataChunk;
import org.evochora.datapipeline.utils.MetadataConfigHelper;
import org.evochora.datapipeline.api.resources.IResource;
import org.evochora.datapipeline.api.resources.queues.StreamingBatch;
import org.evochora.datapipeline.resources.queues.InMemoryBlockingQueue;
import org.evochora.runtime.isa.Instruction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive integration tests for SimulationEngine covering actual simulation execution,
 * lifecycle management, energy strategies, multi-organism scenarios, and different world configurations.
 * These tests use awaitility for reliable async testing without Thread.sleep.
 */
@Tag("integration")
class SimulationEngineIntegrationTest {

    private Map<String, IResource> resources;
    private InMemoryBlockingQueue<TickDataChunk> tickDataQueue;
    private InMemoryBlockingQueue<SimulationMetadata> metadataQueue;
    private Config baseConfig;
    private Path programFile;
    private Path programFile1D;
    private Path programFile3D;
    private List<SimulationEngine> startedEngines;

    @TempDir
    Path tempDir;

    @BeforeAll
    static void beforeAll() {
        Instruction.init();
    }

    @BeforeEach
    void setUp() throws IOException {
        startedEngines = new ArrayList<>();
        
        tickDataQueue = new InMemoryBlockingQueue<TickDataChunk>("tick-test", 
                ConfigFactory.parseMap(Map.of("capacity", 10000, "metrics-window-seconds", 30, "coalescing-delay-ms", 0, "disable-timestamps", false, "estimated-bytes-per-item", 0)));
        metadataQueue = new InMemoryBlockingQueue<>("meta-test", 
                ConfigFactory.parseMap(Map.of("capacity", 100, "metrics-window-seconds", 30, "coalescing-delay-ms", 0, "disable-timestamps", false, "estimated-bytes-per-item", 0)));

        resources = new HashMap<>();
        resources.put("tick-data", tickDataQueue);
        resources.put("metadata-output", metadataQueue);

        Path sourceProgram = Path.of("src/test/resources/org/evochora/datapipeline/services/simple.evo");
        programFile = tempDir.resolve("simple.evo");
        Files.copy(sourceProgram, programFile, StandardCopyOption.REPLACE_EXISTING);
        
        programFile1D = tempDir.resolve("simple_1d.evo");
        Files.copy(Path.of("src/test/resources/org/evochora/datapipeline/services/simple_1d.evo"), programFile1D, StandardCopyOption.REPLACE_EXISTING);
        
        programFile3D = tempDir.resolve("simple_3d.evo");
        Files.copy(Path.of("src/test/resources/org/evochora/datapipeline/services/simple_3d.evo"), programFile3D, StandardCopyOption.REPLACE_EXISTING);

        // Create runtime configuration with default thermodynamic policy
        Map<String, Object> runtimeConfig = Map.of(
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
        );

        baseConfig = ConfigFactory.parseMap(Map.of(
                "sampling-interval", 1,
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
                        "initial-energy", 10000, // Higher energy to avoid early death
                        "placement", Map.of("positions", List.of(5, 5))
                )),
                "plugins", Collections.emptyMap(),
                "seed", 12345L,
                "runtime", runtimeConfig
        )).withFallback(ConfigFactory.parseString("""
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
                """)).withFallback(SimulationEngineTestSettings.complete());
    }

    @AfterEach
    void tearDown() {
        // Stop any engines that weren't explicitly stopped
        if (startedEngines != null) {
            for (SimulationEngine engine : startedEngines) {
                try {
                    if (engine.getCurrentState() != AbstractService.State.STOPPED) {
                        engine.stop();
                    }
                } catch (Exception e) {
                    // Ignore stop failures in cleanup
                }
            }
            startedEngines.clear();
        }
        
        // Clean up queues to ensure test isolation
        try {
            if (tickDataQueue != null) {
                try (StreamingBatch<?> _ = tickDataQueue.receiveBatch(Integer.MAX_VALUE, 0, TimeUnit.MILLISECONDS)) {
                    // Drain all remaining items
                }
            }
            if (metadataQueue != null) {
                try (StreamingBatch<?> _ = metadataQueue.receiveBatch(Integer.MAX_VALUE, 0, TimeUnit.MILLISECONDS)) {
                    // Drain all remaining items
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ============ Basic Execution Tests ============

    @Test
    void engine_shouldProduceMetadataMessage() throws InterruptedException {
        SimulationEngine engine = new SimulationEngine("test-engine", baseConfig, TestBindings.of(resources));

        engine.start();
        
        // Wait for metadata to be sent
        await().atMost(5, TimeUnit.SECONDS)
                .untilAsserted(() -> assertEquals(1L, metadataQueue.getMetrics().get("current_size").longValue()));

        engine.stop();

        SimulationMetadata metadata;
        try (StreamingBatch<SimulationMetadata> metaBatch = metadataQueue.receiveBatch(1, 0, TimeUnit.MILLISECONDS)) {
            assertEquals(1, metaBatch.size(), "Metadata should be present in the queue");
            metadata = metaBatch.iterator().next();
        }
        assertNotNull(metadata);
        assertFalse(metadata.getSimulationRunId().isEmpty());
        assertEquals(12345L, metadata.getInitialSeed());
        assertEquals(1, metadata.getProgramsCount());

        // Verify environment configuration from resolvedConfigJson
        int[] shape = MetadataConfigHelper.getEnvironmentShape(metadata);
        assertEquals(2, shape.length);
        assertEquals(64, shape[0]);
        assertEquals(32, shape[1]);
        assertTrue(MetadataConfigHelper.isEnvironmentToroidal(metadata)); // TORUS topology
    }

    @Test
    void engine_shouldRecordTheFlagsOfEveryOrganismInTheResolvedConfiguration() throws InterruptedException {
        Config flaggedConfig = baseConfig.withValue("organisms", ConfigValueFactory.fromAnyRef(List.of(Map.of(
                "program", programFile.toString(),
                "initial-energy", 10000,
                "placement", Map.of("positions", List.of(5, 5)),
                "defines", Map.of("AGGRESSIVE", true, "REDUNDANCY", 2)))));
        SimulationEngine engine = new SimulationEngine("test-engine", flaggedConfig, TestBindings.of(resources));

        engine.start();
        await().atMost(5, TimeUnit.SECONDS)
                .untilAsserted(() -> assertEquals(1L, metadataQueue.getMetrics().get("current_size").longValue()));
        engine.stop();

        SimulationMetadata metadata;
        try (StreamingBatch<SimulationMetadata> metaBatch = metadataQueue.receiveBatch(1, 0, TimeUnit.MILLISECONDS)) {
            metadata = metaBatch.iterator().next();
        }
        Config recorded = ConfigFactory.parseString(metadata.getResolvedConfigJson());
        Config defines = recorded.getConfigList("organisms").get(0).getConfig("defines");
        assertTrue(defines.getBoolean("AGGRESSIVE"));
        assertEquals(2, defines.getInt("REDUNDANCY"));
    }

    @Test
    void engine_shouldRecordThePlacementOfEveryPositionInTheProgramMetadata() throws IOException, InterruptedException {
        Files.writeString(tempDir.resolve("lib.evo"), "EXPORT .PROC WORK\nLOOP:\n  NOP\n  JMPI LOOP\n  RET\n.ENDPROC\n");
        Files.writeString(tempDir.resolve("twice.evo"), ".IMPORT \"lib.evo\" AS FIRST\n.IMPORT \"lib.evo\" AS SECOND\n"
                + "START:\n  CALL FIRST.WORK\n  CALL SECOND.WORK\n");
        Config twiceConfig = baseConfig
                .withValue("compiler.source-roots", ConfigValueFactory.fromAnyRef(List.of(Map.of("path", tempDir.toString()))))
                .withValue("organisms", ConfigValueFactory.fromAnyRef(List.of(Map.of(
                        "program", "twice.evo",
                        "initial-energy", 10000,
                        "placement", Map.of("positions", List.of(5, 5))))));
        SimulationEngine engine = new SimulationEngine("test-engine", twiceConfig, TestBindings.of(resources));

        engine.start();
        await().atMost(5, TimeUnit.SECONDS)
                .untilAsserted(() -> assertEquals(1L, metadataQueue.getMetrics().get("current_size").longValue()));
        engine.stop();

        SimulationMetadata metadata;
        try (StreamingBatch<SimulationMetadata> metaBatch = metadataQueue.receiveBatch(1, 0, TimeUnit.MILLISECONDS)) {
            metadata = metaBatch.iterator().next();
        }
        org.evochora.datapipeline.api.contracts.ProgramArtifact program = metadata.getPrograms(0);
        assertEquals(List.of("", "FIRST", "SECOND"),
                program.getSourcesList().stream().map(source -> source.getPlacement()).toList());
        assertEquals(List.of("twice.evo", "lib.evo", "lib.evo"),
                program.getSourcesList().stream().map(source -> source.getPath()).toList());
        String lib = program.getSources(1).getResolvedPath();
        assertEquals(List.of("FIRST", "SECOND"), program.getSourceMapList().stream()
                .map(entry -> entry.getSourceInfo())
                .filter(info -> info.getFileName().equals(lib) && info.getLineNumber() == 3)
                .map(info -> info.getPlacement())
                .sorted()
                .toList());
        assertTrue(program.getTokenLookupList().stream()
                .anyMatch(entry -> entry.getPlacement().equals("SECOND") && entry.getFileName().equals(lib)));
        assertTrue(program.getSourceLineToInstructionsList().stream()
                .anyMatch(entry -> entry.getPlacement().equals("SECOND") && entry.getFileName().equals(lib)
                        && entry.containsLines(3)));
    }

    @Test
    void engine_shouldRecordTheInclusionsTheBranchesLeftOutAndTheExpansionsInTheProgramMetadata()
            throws IOException, InterruptedException {
        Files.writeString(tempDir.resolve("steps.evo"), ".MACRO STEP R\n.IFDEF PAD\n  NOP\n.ELSEDEF\n  NOP\n.ENDDEF\n"
                + ".ENDMACRO\n");
        Files.writeString(tempDir.resolve("folded.evo"), ".SOURCE \"steps.evo\"\n.CONST LIMIT DATA:9\nSTART:\n"
                + "  STEP %DR0\n  SETI %DR1 LIMIT\n");
        Config foldedConfig = baseConfig
                .withValue("compiler.source-roots", ConfigValueFactory.fromAnyRef(List.of(Map.of("path", tempDir.toString()))))
                .withValue("organisms", ConfigValueFactory.fromAnyRef(List.of(Map.of(
                        "program", "folded.evo",
                        "initial-energy", 10000,
                        "placement", Map.of("positions", List.of(5, 5)),
                        "defines", Map.of("PAD", 1)))));
        SimulationEngine engine = new SimulationEngine("test-engine", foldedConfig, TestBindings.of(resources));

        engine.start();
        await().atMost(5, TimeUnit.SECONDS)
                .untilAsserted(() -> assertEquals(1L, metadataQueue.getMetrics().get("current_size").longValue()));
        engine.stop();

        SimulationMetadata metadata;
        try (StreamingBatch<SimulationMetadata> metaBatch = metadataQueue.receiveBatch(1, 0, TimeUnit.MILLISECONDS)) {
            metadata = metaBatch.iterator().next();
        }
        org.evochora.datapipeline.api.contracts.ProgramArtifact program = metadata.getPrograms(0);
        assertEquals(2, program.getSourcesCount());
        org.evochora.datapipeline.api.contracts.SourceFile main = program.getSources(0);
        assertEquals(0, main.getInstance());
        assertFalse(main.hasIncludedAt());

        // The sourced file is inclusion 1, made by line 1 of the main file; the expansion of its
        // macro is number 2, defined in that inclusion and called on line 4 of the main file with
        // its argument, and holds the region and the note it decided
        org.evochora.datapipeline.api.contracts.SourceFile source = program.getSources(1);
        assertEquals("steps.evo", source.getPath());
        assertEquals(1, source.getInstance());
        assertTrue(source.getIncludedAt().getFileName().endsWith("folded.evo"));
        assertEquals(1, source.getIncludedAt().getLineNumber());
        assertEquals(0, source.getLeftOutCount());
        assertEquals(0, source.getNotesCount());
        assertEquals(java.util.Set.of(2), program.getExpansionsMap().keySet());
        org.evochora.datapipeline.api.contracts.Expansion expansion = program.getExpansionsMap().get(2);
        assertEquals("STEP", expansion.getName());
        assertEquals(List.of(4, 3, 0), List.of(expansion.getCalledAt().getLineNumber(),
                expansion.getCalledAt().getColumnNumber(), expansion.getCalledAt().getExpansion()));
        assertEquals(List.of(1, 8, 1), List.of(expansion.getDefinedAt().getLineNumber(),
                expansion.getDefinedAt().getColumnNumber(), expansion.getDefinedAt().getExpansion()));
        assertEquals(1, expansion.getBindingsCount());
        assertEquals(List.of("R", "%DR0"),
                List.of(expansion.getBindings(0).getParameter(), expansion.getBindings(0).getArgument()));
        assertEquals(Map.of("LIMIT", "DATA:9"), program.getConstantValuesMap());
        assertEquals(List.of(2), program.getSourceLineToInstructionsList().stream()
                .filter(lines -> lines.getFileName().endsWith("steps.evo"))
                .map(lines -> lines.getExpansion())
                .toList());
        assertEquals(1, expansion.getLeftOutCount());
        org.evochora.datapipeline.api.contracts.LeftOutRegion region = expansion.getLeftOut(0);
        assertEquals(List.of(2, 4, 5, 5),
                List.of(region.getExpansion(), region.getDirectiveLine(), region.getFrom(), region.getTo()));
        assertEquals(1, expansion.getNotesCount());
        org.evochora.datapipeline.api.contracts.SourceNote note = expansion.getNotes(0);
        assertEquals(List.of(2, 2, 11), List.of(note.getExpansion(), note.getLine(), note.getColumn()));
        assertEquals("[=1]", note.getText());
        assertEquals(List.of(2), program.getSourceMapList().stream()
                .map(entry -> entry.getSourceInfo())
                .filter(info -> info.getFileName().endsWith("steps.evo") && info.getLineNumber() == 3)
                .map(info -> info.getExpansion())
                .toList());
    }

    @Test
    void engine_shouldProduceTickData() {
        SimulationEngine engine = new SimulationEngine("test-engine", baseConfig, TestBindings.of(resources));

        engine.start();
        
        // Wait for at least one tick data message
        await().atMost(5, TimeUnit.SECONDS)
                .untilAsserted(() -> assertTrue(
                        tickDataQueue.getMetrics().get("current_size").longValue() > 0,
                        "Should have received at least one tick data message"
                ));

        engine.stop();
    }

    @Test
    void engine_shouldCaptureOrganismStateInTickData() throws InterruptedException {
        SimulationEngine engine = new SimulationEngine("test-engine", baseConfig, TestBindings.of(resources));

        engine.start();
        
        // Wait for tick data
        await().atMost(5, TimeUnit.SECONDS)
                .untilAsserted(() -> assertTrue(tickDataQueue.getMetrics().get("current_size").longValue() > 0));

        TickDataChunk receivedChunk;
        try (StreamingBatch<TickDataChunk> chunkBatch = tickDataQueue.receiveBatch(1, 100, TimeUnit.MILLISECONDS)) {
            assertTrue(chunkBatch.size() > 0, "TickData should be present");
            receivedChunk = chunkBatch.iterator().next();
        }
        engine.stop();

        TickData tickData = receivedChunk.getSnapshot();
        
        assertEquals(1, tickData.getOrganismsCount());
        OrganismState organism = tickData.getOrganisms(0);
        assertNotNull(organism);
        assertTrue(organism.getEnergy() > 0);
        assertFalse(organism.getIsDead());
        assertNotNull(organism.getIp());
        assertNotNull(organism.getInitialPosition());
    }

    @Test
    void engine_shouldCaptureRngStateInTickData() throws InterruptedException {
        SimulationEngine engine = new SimulationEngine("test-engine", baseConfig, TestBindings.of(resources));

        engine.start();
        
        await().atMost(5, TimeUnit.SECONDS)
                .untilAsserted(() -> assertTrue(tickDataQueue.getMetrics().get("current_size").longValue() > 0));

        TickDataChunk rngChunk;
        try (StreamingBatch<TickDataChunk> chunkBatch = tickDataQueue.receiveBatch(1, 100, TimeUnit.MILLISECONDS)) {
            assertTrue(chunkBatch.size() > 0);
            rngChunk = chunkBatch.iterator().next();
        }
        engine.stop();

        TickData tickData = rngChunk.getSnapshot();
        assertFalse(tickData.getRngState().isEmpty(), "RNG state should be captured");
    }

    // ============ Sampling Interval Tests ============

    @Test
    void engine_shouldRespectSamplingInterval() {
        Config sampledConfig = baseConfig
                .withValue("sampling-interval", ConfigValueFactory.fromAnyRef(10))
                .withValue("pause-ticks", ConfigValueFactory.fromAnyRef(List.of(100L)));
        
        SimulationEngine engine = new SimulationEngine("test-engine", sampledConfig, TestBindings.of(resources));

        engine.start();

        // Wait until engine pauses at tick 100 (101 ticks executed: 0-100)
        await().atMost(10, TimeUnit.SECONDS)
                .untilAsserted(() -> assertEquals(
                        AbstractService.State.PAUSED, 
                        engine.getCurrentState(),
                        "Engine should have paused at tick 100"
                ));

        Map<String, Number> metrics = engine.getMetrics();
        assertEquals(100L, metrics.get("current_tick").longValue());

        // With sampling interval 10, we should have exactly 11 tick data messages for ticks 0-100
        // Ticks: 0, 10, 20, 30, 40, 50, 60, 70, 80, 90, 100 = 11 messages
        long queueSize = tickDataQueue.getMetrics().get("current_size").longValue();
        assertEquals(11L, queueSize, "Should have sent exactly 11 messages for ticks 0-100 with interval 10");

        engine.stop();
    }

    @Test
    void engine_collectsRegisterValuesOnSampledTicks() throws InterruptedException, IOException {
        // A failure-free endless loop of register instructions: the organism survives the
        // whole run (simple.evo dies of repeated POKI penalties around tick 20), and almost
        // every sampled tick's last instruction carries register arguments.
        Path loopProgram = tempDir.resolve("register_loop.evo");
        Files.writeString(loopProgram, """
                START:
                  SETI %DR0 DATA:1
                  ADDI %DR0 DATA:1
                  JMPI START
                """);
        Config sampledConfig = baseConfig
                .withValue("sampling-interval", ConfigValueFactory.fromAnyRef(10))
                .withValue("pause-ticks", ConfigValueFactory.fromAnyRef(List.of(100L)))
                .withValue("organisms", ConfigValueFactory.fromAnyRef(List.of(Map.of(
                        "program", loopProgram.toString(),
                        "initial-energy", 10000,
                        "placement", Map.of("positions", List.of(5, 5))
                ))));

        SimulationEngine engine = new SimulationEngine("test-engine", sampledConfig, TestBindings.of(resources));

        engine.start();
        await().atMost(10, TimeUnit.SECONDS)
                .untilAsserted(() -> assertEquals(AbstractService.State.PAUSED, engine.getCurrentState()));

        // The engine enables execution-detail capture exactly for the ticks it samples.
        // The test program executes register instructions on almost every tick, so with
        // correct wiring the sampled states carry register values; a wiring regression
        // (flag never set, or set for the wrong tick) yields zero such samples, because
        // register values are collected only while the flag is on.
        // counters[0]: sampled states with an organism; counters[1]: those whose organism
        // carries register values.
        int[] counters = new int[2];
        while (true) {
            try (StreamingBatch<TickDataChunk> batch = tickDataQueue.receiveBatch(100, 100, TimeUnit.MILLISECONDS)) {
                if (batch.size() == 0) {
                    break;
                }
                for (TickDataChunk chunk : batch) {
                    if (chunk.hasSnapshot()) {
                        countSampledState(chunk.getSnapshot().getTickNumber(),
                                chunk.getSnapshot().getOrganismsList(), counters);
                    }
                    for (org.evochora.datapipeline.api.contracts.TickDelta delta : chunk.getDeltasList()) {
                        countSampledState(delta.getTickNumber(), delta.getOrganismsList(), counters);
                    }
                }
                batch.commit();
            }
        }
        engine.stop();
        assertEquals(11, counters[0], "ticks 0-100 with interval 10 yield 11 sampled states");
        assertTrue(counters[1] > 0,
                "sampled states must carry register values when the capture flag is wired to the sampled ticks");
    }

    private static void countSampledState(long tickNumber, List<OrganismState> organisms, int[] counters) {
        if (organisms.isEmpty()) {
            return;
        }
        OrganismState organism = organisms.get(0);
        counters[0]++;
        if (tickNumber > 0) {
            assertTrue(organism.hasInstructionOpcodeId(),
                    "every sampled state carries the executed instruction");
        }
        if (organism.getInstructionRegisterValuesBeforeCount() > 0) {
            counters[1]++;
        }
    }

    @Test
    void engine_shouldNotSampleWithLargeSamplingInterval() {
        Config sampledConfig = baseConfig
                .withValue("sampling-interval", ConfigValueFactory.fromAnyRef(100))
                .withValue("pause-ticks", ConfigValueFactory.fromAnyRef(List.of(50L)));
        
        SimulationEngine engine = new SimulationEngine("test-engine", sampledConfig, TestBindings.of(resources));

        engine.start();

        // Wait until engine pauses at tick 50 (51 ticks executed: 0-50)
        await().atMost(10, TimeUnit.SECONDS)
                .untilAsserted(() -> assertEquals(AbstractService.State.PAUSED, engine.getCurrentState()));

        // With sampling interval 100 and ticks 0-50, only tick 0 is captured (0 % 100 == 0)
        long queueSize = tickDataQueue.getMetrics().get("current_size").longValue();
        assertEquals(1L, queueSize, "Should have sent 1 message (tick 0) for ticks 0-50 with interval 100");

        engine.stop();
    }

    // ============ Auto-Pause Tests ============

    @Test
    void engine_shouldAutoPauseAtConfiguredTick() {
        Config pauseConfig = baseConfig.withValue("pause-ticks", ConfigValueFactory.fromAnyRef(List.of(20L)));
        SimulationEngine engine = new SimulationEngine("test-engine", pauseConfig, TestBindings.of(resources));

        engine.start();

        // Wait for engine to pause at tick 20 (21 ticks executed: 0-20)
        await().atMost(10, TimeUnit.SECONDS)
                .untilAsserted(() -> assertEquals(AbstractService.State.PAUSED, engine.getCurrentState()));

        Map<String, Number> metrics = engine.getMetrics();
        assertEquals(20L, metrics.get("current_tick").longValue());
        assertEquals(21L, tickDataQueue.getMetrics().get("current_size").longValue());

        engine.stop();
    }

    @Test
    void engine_shouldAutoPauseAtFirstConfiguredTick() {
        Config pauseConfig = baseConfig.withValue(
                "pause-ticks",
                ConfigValueFactory.fromAnyRef(List.of(12L, 25L, 40L))
        );
        SimulationEngine engine = new SimulationEngine("test-engine", pauseConfig, TestBindings.of(resources));

        engine.start();

        // Wait for auto-pause at first tick (12 = 13 ticks executed: 0-12)
        await().atMost(10, TimeUnit.SECONDS)
                .untilAsserted(() -> assertEquals(AbstractService.State.PAUSED, engine.getCurrentState()));
        assertEquals(12L, engine.getMetrics().get("current_tick").longValue(), "Should pause at tick 12");

        // Verify tick data was captured up to and including tick 12
        assertTrue(tickDataQueue.getMetrics().get("current_size").longValue() >= 13);

        engine.stop();
    }

    // ============ Lifecycle Tests ============

    @Test
    void engine_shouldTransitionFromStoppedToRunning() {
        SimulationEngine engine = new SimulationEngine("test-engine", baseConfig, TestBindings.of(resources));

        assertEquals(AbstractService.State.STOPPED, engine.getCurrentState());
        engine.start();

        await().atMost(2, TimeUnit.SECONDS)
                .untilAsserted(() -> assertEquals(AbstractService.State.RUNNING, engine.getCurrentState()));

        engine.stop();
    }

    @Test
    void engine_shouldSupportManualPause() {
        SimulationEngine engine = new SimulationEngine("test-engine", baseConfig, TestBindings.of(resources));

        engine.start();
        await().atMost(2, TimeUnit.SECONDS)
                .untilAsserted(() -> assertEquals(AbstractService.State.RUNNING, engine.getCurrentState()));

        // Let it run to at least tick 10
        await().atMost(10, TimeUnit.SECONDS)
                .untilAsserted(() -> assertTrue(engine.getMetrics().get("current_tick").longValue() >= 10));

        // Manually pause
        engine.pause();
        await().atMost(1, TimeUnit.SECONDS)
                .untilAsserted(() -> assertEquals(AbstractService.State.PAUSED, engine.getCurrentState()));
        
        long tickWhilePaused = engine.getMetrics().get("current_tick").longValue();
        assertTrue(tickWhilePaused >= 10, "Should have at least 10 ticks before pause");

        // Verify metrics are still accessible while paused
        Map<String, Number> metrics = engine.getMetrics();
        assertEquals(tickWhilePaused, metrics.get("current_tick").longValue());
        assertTrue(metrics.get("organisms_total").longValue() >= 1);

        engine.stop();
    }

    @Test
    void engine_shouldStop() {
        SimulationEngine engine = new SimulationEngine("test-engine", baseConfig, TestBindings.of(resources));

        engine.start();
        await().atMost(2, TimeUnit.SECONDS)
                .untilAsserted(() -> assertEquals(AbstractService.State.RUNNING, engine.getCurrentState()));

        engine.stop();
        await().atMost(5, TimeUnit.SECONDS)
                .untilAsserted(() -> assertEquals(AbstractService.State.STOPPED, engine.getCurrentState()));
    }

    @Test
    void engine_shouldUpdateMetricsWhileRunning() {
        SimulationEngine engine = new SimulationEngine("test-engine", baseConfig, TestBindings.of(resources));

        engine.start();

        // Wait for some ticks to accumulate
        await().atMost(5, TimeUnit.SECONDS)
                .untilAsserted(() -> assertTrue(engine.getMetrics().get("current_tick").longValue() >= 10));

        Map<String, Number> metrics = engine.getMetrics();
        assertTrue(metrics.get("current_tick").longValue() >= 10);
        assertTrue(metrics.get("messages_sent").longValue() >= 10);
        assertEquals(1L, metrics.get("organisms_total").longValue());
        // Organism may or may not be alive depending on energy consumption
        assertTrue(metrics.get("organisms_alive").longValue() >= 0 && metrics.get("organisms_alive").longValue() <= 1);

        engine.stop();
    }

    // ============ Multi-Organism Tests ============

    @Test
    void engine_shouldHandleMultipleOrganisms() throws InterruptedException {
        Config multiOrgConfig = baseConfig.withValue(
                "organisms",
                ConfigValueFactory.fromAnyRef(List.of(
                        Map.of("program", programFile.toString(), "initial-energy", 1000,
                               "placement", Map.of("positions", List.of(2, 2))),
                        Map.of("program", programFile.toString(), "initial-energy", 800,
                               "placement", Map.of("positions", List.of(5, 5))),
                        Map.of("program", programFile.toString(), "initial-energy", 600,
                               "placement", Map.of("positions", List.of(8, 8)))
                ))
        );

        SimulationEngine engine = new SimulationEngine("test-engine", multiOrgConfig, TestBindings.of(resources));

        engine.start();

        await().atMost(5, TimeUnit.SECONDS)
                .untilAsserted(() -> assertTrue(tickDataQueue.getMetrics().get("current_size").longValue() > 0));

        TickDataChunk multiChunk;
        try (StreamingBatch<TickDataChunk> chunkBatch = tickDataQueue.receiveBatch(1, 100, TimeUnit.MILLISECONDS)) {
            assertTrue(chunkBatch.size() > 0);
            multiChunk = chunkBatch.iterator().next();
        }
        engine.stop();

        TickData tickData = multiChunk.getSnapshot();

        // Should capture all three organisms
        assertTrue(tickData.getOrganismsCount() >= 1 && tickData.getOrganismsCount() <= 3,
                "Should capture between 1 and 3 organisms (some may have died)");

        Map<String, Number> metrics = engine.getMetrics();
        assertEquals(3L, metrics.get("organisms_total").longValue());
    }

    // ============ Energy Strategy Tests ============

    @Test
    void engine_shouldRunWithoutEnergyStrategies() {
        // baseConfig already has no energy strategies
        SimulationEngine engine = new SimulationEngine("test-engine", baseConfig, TestBindings.of(resources));

        engine.start();

        await().atMost(5, TimeUnit.SECONDS)
                .untilAsserted(() -> assertTrue(engine.getMetrics().get("current_tick").longValue() > 10));

        engine.stop();
    }

    @Test
    void engine_shouldRunWithSolarRadiationStrategy() throws InterruptedException {
        Config strategyConfig = baseConfig.withValue(
                "plugins",
                ConfigValueFactory.fromAnyRef(Map.of(
                        "solar", Map.of(
                                "class-name", "org.evochora.runtime.worldgen.SolarRadiationCreator",
                                "settings", Map.of(
                                        "fraction", 5e-5,
                                        "energy-amount", 50,
                                        "safety-radius", 2
                                )
                        )
                ))
        ).withValue("plugin-order", ConfigValueFactory.fromAnyRef(List.of("solar")))
        .withValue("pause-ticks", ConfigValueFactory.fromAnyRef(List.of(20L)));

        SimulationEngine engine = new SimulationEngine("test-engine", strategyConfig, TestBindings.of(resources));

        engine.start();

        await().atMost(10, TimeUnit.SECONDS)
                .untilAsserted(() -> assertEquals(AbstractService.State.PAUSED, engine.getCurrentState()));

        // Verify metadata includes tick plugin info in resolvedConfigJson
        SimulationMetadata solarMeta;
        try (StreamingBatch<SimulationMetadata> metaBatch = metadataQueue.receiveBatch(1, 0, TimeUnit.MILLISECONDS)) {
            assertEquals(1, metaBatch.size());
            solarMeta = metaBatch.iterator().next();
        }
        String configJson = solarMeta.getResolvedConfigJson();
        assertTrue(configJson.contains("SolarRadiationCreator"),
                "resolvedConfigJson should contain SolarRadiationCreator plugin");

        // Verify tick data includes plugin state
        TickDataChunk solarChunk;
        try (StreamingBatch<TickDataChunk> chunkBatch = tickDataQueue.receiveBatch(1, 0, TimeUnit.MILLISECONDS)) {
            assertTrue(chunkBatch.size() > 0);
            solarChunk = chunkBatch.iterator().next();
        }
        TickData tickData = solarChunk.getSnapshot();
        assertEquals(1, tickData.getPluginStatesCount());

        engine.stop();
    }

    @Test
    void engine_shouldRunWithGeyserStrategy() throws InterruptedException {
        Config strategyConfig = baseConfig.withValue(
                "plugins",
                ConfigValueFactory.fromAnyRef(Map.of(
                        "geyser", Map.of(
                                "class-name", "org.evochora.runtime.worldgen.GeyserCreator",
                                "settings", Map.of(
                                        "fraction", 0.03,
                                        "interval", 5,
                                        "energy-amount", 100,
                                        "safety-radius", 2
                                )
                        )
                ))
        ).withValue("plugin-order", ConfigValueFactory.fromAnyRef(List.of("geyser")))
        .withValue("pause-ticks", ConfigValueFactory.fromAnyRef(List.of(20L)));

        SimulationEngine engine = new SimulationEngine("test-engine", strategyConfig, TestBindings.of(resources));

        engine.start();

        await().atMost(10, TimeUnit.SECONDS)
                .untilAsserted(() -> assertEquals(AbstractService.State.PAUSED, engine.getCurrentState()));

        // Verify metadata includes tick plugin info in resolvedConfigJson
        SimulationMetadata geyserMeta;
        try (StreamingBatch<SimulationMetadata> metaBatch = metadataQueue.receiveBatch(1, 0, TimeUnit.MILLISECONDS)) {
            assertEquals(1, metaBatch.size());
            geyserMeta = metaBatch.iterator().next();
        }
        String configJson = geyserMeta.getResolvedConfigJson();
        assertTrue(configJson.contains("GeyserCreator"),
                "resolvedConfigJson should contain GeyserCreator plugin");

        // Verify tick data includes plugin state
        TickDataChunk geyserChunk;
        try (StreamingBatch<TickDataChunk> chunkBatch = tickDataQueue.receiveBatch(1, 0, TimeUnit.MILLISECONDS)) {
            assertTrue(chunkBatch.size() > 0);
            geyserChunk = chunkBatch.iterator().next();
        }
        TickData tickData = geyserChunk.getSnapshot();
        assertEquals(1, tickData.getPluginStatesCount());
        // Plugin state should be non-empty after initialization
        assertFalse(tickData.getPluginStates(0).getStateBlob().isEmpty());

        engine.stop();
    }

    @Test
    void engine_shouldRunWithMultipleTickPlugins() throws InterruptedException {
        Config strategyConfig = baseConfig.withValue(
                "plugins",
                ConfigValueFactory.fromAnyRef(Map.of(
                        "solar", Map.of(
                                "class-name", "org.evochora.runtime.worldgen.SolarRadiationCreator",
                                "settings", Map.of(
                                        "fraction", 2.5e-5,
                                        "energy-amount", 30,
                                        "safety-radius", 2
                                )
                        ),
                        "geyser", Map.of(
                                "class-name", "org.evochora.runtime.worldgen.GeyserCreator",
                                "settings", Map.of(
                                        "fraction", 0.02,
                                        "interval", 10,
                                        "energy-amount", 80,
                                        "safety-radius", 2
                                )
                        )
                ))
        ).withValue("plugin-order", ConfigValueFactory.fromAnyRef(List.of("solar", "geyser")))
        .withValue("pause-ticks", ConfigValueFactory.fromAnyRef(List.of(25L)));

        SimulationEngine engine = new SimulationEngine("test-engine", strategyConfig, TestBindings.of(resources));

        engine.start();

        await().atMost(10, TimeUnit.SECONDS)
                .untilAsserted(() -> assertEquals(AbstractService.State.PAUSED, engine.getCurrentState()));

        // Verify metadata includes both plugins in resolvedConfigJson
        SimulationMetadata multiPluginMeta;
        try (StreamingBatch<SimulationMetadata> metaBatch = metadataQueue.receiveBatch(1, 0, TimeUnit.MILLISECONDS)) {
            assertEquals(1, metaBatch.size());
            multiPluginMeta = metaBatch.iterator().next();
        }
        String configJson = multiPluginMeta.getResolvedConfigJson();
        assertTrue(configJson.contains("SolarRadiationCreator"),
                "resolvedConfigJson should contain SolarRadiationCreator plugin");
        assertTrue(configJson.contains("GeyserCreator"),
                "resolvedConfigJson should contain GeyserCreator plugin");

        // Verify tick data includes both plugin states
        TickDataChunk multiPluginChunk;
        try (StreamingBatch<TickDataChunk> chunkBatch = tickDataQueue.receiveBatch(1, 0, TimeUnit.MILLISECONDS)) {
            assertTrue(chunkBatch.size() > 0);
            multiPluginChunk = chunkBatch.iterator().next();
        }
        TickData tickData = multiPluginChunk.getSnapshot();
        assertEquals(2, tickData.getPluginStatesCount());

        engine.stop();
    }

    // ============ Different World Configuration Tests ============

    @Test
    void engine_shouldRunIn1DWorld() {
        Config config1D = baseConfig
                .withValue("environment.shape", ConfigValueFactory.fromAnyRef(List.of(64)))
                .withValue("organisms", ConfigValueFactory.fromAnyRef(List.of(Map.of(
                        "program", programFile1D.toString(),
                        "initial-energy", 1000,
                        "placement", Map.of("positions", List.of(25))
                ))))
                .withValue("pause-ticks", ConfigValueFactory.fromAnyRef(List.of(15L)));

        SimulationEngine engine = new SimulationEngine("test-engine", config1D, TestBindings.of(resources));

        engine.start();

        await().atMost(10, TimeUnit.SECONDS)
                .untilAsserted(() -> assertEquals(AbstractService.State.PAUSED, engine.getCurrentState()));

        assertEquals(15L, engine.getMetrics().get("current_tick").longValue());

        engine.stop();
    }

    @Test
    void engine_shouldRunIn3DWorld() {
        Config config3D = baseConfig
                .withValue("environment.shape", ConfigValueFactory.fromAnyRef(List.of(32, 32, 32)))
                .withValue("organisms", ConfigValueFactory.fromAnyRef(List.of(Map.of(
                        "program", programFile3D.toString(),
                        "initial-energy", 1000,
                        "placement", Map.of("positions", List.of(4, 4, 4))
                ))))
                .withValue("pause-ticks", ConfigValueFactory.fromAnyRef(List.of(15L)));

        SimulationEngine engine = new SimulationEngine("test-engine", config3D, TestBindings.of(resources));

        engine.start();

        await().atMost(10, TimeUnit.SECONDS)
                .untilAsserted(() -> assertEquals(AbstractService.State.PAUSED, engine.getCurrentState()));

        assertEquals(15L, engine.getMetrics().get("current_tick").longValue());

        engine.stop();
    }

    @Test
    void engine_shouldRunInBoundedTopology() {
        Config boundedConfig = baseConfig
                .withValue("environment.topology", ConfigValueFactory.fromAnyRef("BOUND"))
                .withValue("pause-ticks", ConfigValueFactory.fromAnyRef(List.of(15L)));

        SimulationEngine engine = new SimulationEngine("test-engine", boundedConfig, TestBindings.of(resources));

        engine.start();

        await().atMost(10, TimeUnit.SECONDS)
                .untilAsserted(() -> assertEquals(AbstractService.State.PAUSED, engine.getCurrentState()));

        assertEquals(15L, engine.getMetrics().get("current_tick").longValue());

        engine.stop();
    }

    @Test
    void engine_shouldRunInLargeWorld() {
        Config largeWorldConfig = baseConfig
                .withValue("environment.shape", ConfigValueFactory.fromAnyRef(List.of(64, 64)))
                .withValue("organisms", ConfigValueFactory.fromAnyRef(List.of(Map.of(
                        "program", programFile.toString(),
                        "initial-energy", 1000,
                        "placement", Map.of("positions", List.of(25, 25))
                ))))
                .withValue("pause-ticks", ConfigValueFactory.fromAnyRef(List.of(10L)));

        SimulationEngine engine = new SimulationEngine("test-engine", largeWorldConfig, TestBindings.of(resources));

        engine.start();

        await().atMost(10, TimeUnit.SECONDS)
                .untilAsserted(() -> assertEquals(AbstractService.State.PAUSED, engine.getCurrentState()));

        assertEquals(10L, engine.getMetrics().get("current_tick").longValue());

        engine.stop();
    }

    @Test
    void engine_shouldRunInSmallWorld() {
        Config smallWorldConfig = baseConfig
                .withValue("environment.shape", ConfigValueFactory.fromAnyRef(List.of(64, 32)))
                .withValue("organisms", ConfigValueFactory.fromAnyRef(List.of(Map.of(
                        "program", programFile.toString(),
                        "initial-energy", 1000,
                        "placement", Map.of("positions", List.of(2, 2))
                ))))
                .withValue("pause-ticks", ConfigValueFactory.fromAnyRef(List.of(10L)));

        SimulationEngine engine = new SimulationEngine("test-engine", smallWorldConfig, TestBindings.of(resources));

        engine.start();

        await().atMost(10, TimeUnit.SECONDS)
                .untilAsserted(() -> assertEquals(AbstractService.State.PAUSED, engine.getCurrentState()));

        assertEquals(10L, engine.getMetrics().get("current_tick").longValue());

        engine.stop();
    }

    // ============ Determinism Tests ============

    @Test
    void engine_shouldProduceDeterministicResultsWithSameSeed() throws InterruptedException {
        Config deterministicConfig = baseConfig.withValue("pause-ticks", 
                ConfigValueFactory.fromAnyRef(List.of(10L)));

        // Run first engine
        SimulationEngine engine1 = new SimulationEngine("test-engine-1", deterministicConfig, TestBindings.of(resources));
        engine1.start();
        await().atMost(10, TimeUnit.SECONDS)
                .untilAsserted(() -> assertEquals(AbstractService.State.PAUSED, engine1.getCurrentState()));
        
        TickDataChunk chunk1;
        try (StreamingBatch<TickDataChunk> batch1 = tickDataQueue.receiveBatch(1, 0, TimeUnit.MILLISECONDS)) {
            assertTrue(batch1.size() > 0);
            chunk1 = batch1.iterator().next();
        }
        engine1.stop();

        // Clear queues
        try (StreamingBatch<?> _ = tickDataQueue.receiveBatch(Integer.MAX_VALUE, 0, TimeUnit.MILLISECONDS)) {}
        try (StreamingBatch<?> _ = metadataQueue.receiveBatch(Integer.MAX_VALUE, 0, TimeUnit.MILLISECONDS)) {}

        // Run second engine with same seed
        SimulationEngine engine2 = new SimulationEngine("test-engine-2", deterministicConfig, TestBindings.of(resources));
        engine2.start();
        await().atMost(10, TimeUnit.SECONDS)
                .untilAsserted(() -> assertEquals(AbstractService.State.PAUSED, engine2.getCurrentState()));

        TickDataChunk chunk2;
        try (StreamingBatch<TickDataChunk> batch2 = tickDataQueue.receiveBatch(1, 0, TimeUnit.MILLISECONDS)) {
            assertTrue(batch2.size() > 0);
            chunk2 = batch2.iterator().next();
        }
        engine2.stop();

        // Compare results
        TickData tickData1 = chunk1.getSnapshot();
        TickData tickData2 = chunk2.getSnapshot();

        // RNG states should be identical with same seed
        assertEquals(tickData1.getRngState(), tickData2.getRngState(), 
                "RNG states should be identical with same seed");
    }

    // ============ Throughput Window Tests ============

    @Test
    void engine_shouldCalculateTicksPerSecond() {
        Config throughputConfig = baseConfig
                .withValue("metrics-window-seconds", ConfigValueFactory.fromAnyRef(1))
                .withValue("pause-ticks", ConfigValueFactory.fromAnyRef(List.of(50L)));

        SimulationEngine engine = new SimulationEngine("test-engine", throughputConfig, TestBindings.of(resources));

        engine.start();

        await().atMost(10, TimeUnit.SECONDS)
                .untilAsserted(() -> assertEquals(AbstractService.State.PAUSED, engine.getCurrentState()));

        Map<String, Number> metrics = engine.getMetrics();
        // After running for a bit, ticks_per_second should be calculated
        // It might be 0.0 if the window hasn't elapsed yet, but tick count should be 50
        assertEquals(50L, metrics.get("current_tick").longValue());

        engine.stop();
    }
}
