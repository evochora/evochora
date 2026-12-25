package org.evochora.datapipeline.services;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.evochora.compiler.api.CompilerOptions;
import org.evochora.compiler.api.FlagSetting;
import org.evochora.compiler.api.ProgramArtifact;
import org.evochora.runtime.label.HammingLabelMatchingStrategy;
import org.evochora.runtime.model.EnvironmentProperties;
import org.evochora.datapipeline.api.contracts.SimulationMetadata;
import org.evochora.datapipeline.api.contracts.TickData;
import org.evochora.datapipeline.api.resources.IResource;
import org.evochora.datapipeline.api.resources.queues.IOutputQueueResource;
import org.evochora.runtime.isa.Instruction;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.typesafe.config.Config;
import org.evochora.datapipeline.api.memory.EstimateAssumptions;
import org.evochora.datapipeline.api.memory.MemoryEstimate;
import org.evochora.datapipeline.api.memory.ObjectLayout;
import org.evochora.datapipeline.api.memory.SimulationParameters;
import org.evochora.util.InvalidConfigurationException;
import com.typesafe.config.ConfigFactory;
import com.typesafe.config.ConfigValueFactory;

/**
 * Comprehensive unit tests for SimulationEngine focusing on constructor validation,
 * configuration parsing, metadata generation, and metrics calculation.
 * These tests are fast and isolated from actual simulation execution.
 */
@Tag("unit")
class SimulationEngineTest {

    private Map<String, List<IResource>> resources;
    private IOutputQueueResource<TickData> mockTickDataOutput;
    private IOutputQueueResource<SimulationMetadata> mockMetadataOutput;
    private Path programFile;

    @TempDir
    Path tempDir;

    @BeforeAll
    static void beforeAll() {
        Instruction.init();
    }

    @BeforeEach
    void setUp() throws IOException {
        @SuppressWarnings("unchecked")
        IOutputQueueResource<TickData> tickQueue = mock(IOutputQueueResource.class);
        mockTickDataOutput = tickQueue;
        
        @SuppressWarnings("unchecked")
        IOutputQueueResource<SimulationMetadata> metadataQueue = mock(IOutputQueueResource.class);
        mockMetadataOutput = metadataQueue;

        resources = new HashMap<>();
        resources.put("tick-data", Collections.singletonList(mockTickDataOutput));
        resources.put("metadata-output", Collections.singletonList(mockMetadataOutput));

        Path sourceProgram = Path.of("src/test/resources/org/evochora/datapipeline/services/simple.evo");
        programFile = tempDir.resolve("simple.evo");
        Files.copy(sourceProgram, programFile, StandardCopyOption.REPLACE_EXISTING);
    }

    private Config createValidConfig() {
        // Create runtime configuration with default thermodynamic policy
        Map<String, Object> runtimeConfig = Map.of(
                "organism", Map.of(
                        "max-energy", 32767,
                        "max-entropy", 8191,
                        "error-penalty-cost", 500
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

        return ConfigFactory.parseMap(Map.of(
                "samplingInterval", 1,
                "environment", Map.of(
                        "shape", List.of(64, 32),
                        "topology", "TORUS"
                ),
                "organisms", List.of(Map.of(
                        "program", programFile.toString(),
                        "initialEnergy", 1000,
                        "placement", Map.of("positions", List.of(5, 5))
                )),
                "plugins", Collections.emptyList(),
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
                """));
    }

    // ============ Constructor Validation Tests ============

    @Test
    void constructor_shouldThrowException_whenOrganismsAreMissing() {
        Config emptyConfig = ConfigFactory.parseMap(Map.of(
                "organisms", Collections.emptyList(),
                "environment", Map.of("shape", List.of(32, 32), "topology", "TORUS"),
                "plugins", Collections.emptyList()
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
                """));
        IllegalArgumentException exception = assertThrows(
                IllegalArgumentException.class,
                () -> new SimulationEngine("test", emptyConfig, resources)
        );
        assertEquals("At least one organism must be configured.", exception.getMessage());
    }

    @Test
    void constructor_shouldThrowException_whenProgramFileIsMissing() {
        Config config = createValidConfig().withValue(
                "organisms.0.program",
                ConfigValueFactory.fromAnyRef("nonexistent/path/to/program.evo")
        );
        assertThrows(
                IllegalArgumentException.class,
                () -> new SimulationEngine("test", config, resources)
        );
    }

    @Test
    void constructor_shouldThrowException_whenProgramIsInvalid() throws IOException {
        Path invalidProgram = tempDir.resolve("invalid.evo");
        Files.writeString(invalidProgram, "INVALID SYNTAX HERE");
        
        Config config = createValidConfig().withValue(
                "organisms.0.program",
                ConfigValueFactory.fromAnyRef(invalidProgram.toString())
        );
        assertThrows(
                IllegalArgumentException.class,
                () -> new SimulationEngine("test", config, resources)
        );
    }

    /**
     * Energy an organism gains is held at max-energy, so a start energy above it would give the
     * organism more than it can ever hold: the contradiction is rejected before the run starts.
     */
    @Test
    void constructor_shouldThrowException_whenInitialEnergyExceedsMaxEnergy() {
        Config config = ConfigFactory.parseMap(Map.of("organisms", List.of(Map.of(
                        "program", programFile.toString(),
                        "initialEnergy", 32768,
                        "placement", Map.of("positions", List.of(5, 5))))))
                .withFallback(createValidConfig());
        IllegalArgumentException exception = assertThrows(
                IllegalArgumentException.class,
                () -> new SimulationEngine("test", config, resources)
        );
        assertTrue(exception.getMessage().contains("initialEnergy") && exception.getMessage().contains("32768")
                && exception.getMessage().contains("max-energy") && exception.getMessage().contains("32767"),
                exception.getMessage());
    }

    @Test
    void constructor_shouldThrowException_whenSamplingIntervalIsZero() {
        Config config = createValidConfig().withValue("samplingInterval", ConfigValueFactory.fromAnyRef(0));
        IllegalArgumentException exception = assertThrows(
                IllegalArgumentException.class,
                () -> new SimulationEngine("test", config, resources)
        );
        assertEquals("samplingInterval must be >= 1", exception.getMessage());
    }

    @Test
    void constructor_shouldThrowException_whenSamplingIntervalIsNegative() {
        Config config = createValidConfig().withValue("samplingInterval", ConfigValueFactory.fromAnyRef(-1));
        IllegalArgumentException exception = assertThrows(
                IllegalArgumentException.class,
                () -> new SimulationEngine("test", config, resources)
        );
        assertEquals("samplingInterval must be >= 1", exception.getMessage());
    }

    @Test
    void constructor_shouldThrowException_whenRequiredResourceIsMissing() {
        resources.remove("tick-data");
        Config config = createValidConfig();
        IllegalStateException exception = assertThrows(
                IllegalStateException.class,
                () -> new SimulationEngine("test", config, resources)
        );
        assertEquals("Resource port 'tick-data' is not configured.", exception.getMessage());
    }

    @Test
    void constructor_shouldThrowException_whenMetadataOutputIsMissing() {
        resources.remove("metadata-output");
        Config config = createValidConfig();
        IllegalStateException exception = assertThrows(
                IllegalStateException.class,
                () -> new SimulationEngine("test", config, resources)
        );
        assertEquals("Resource port 'metadata-output' is not configured.", exception.getMessage());
    }

    @Test
    void constructor_shouldThrowException_whenOrganismPlacementDimensionMismatch() {
        Config config = createValidConfig().withValue(
                "organisms",
                ConfigValueFactory.fromAnyRef(List.of(Map.of(
                        "program", programFile.toString(),
                        "initialEnergy", 1000,
                        "placement", Map.of("positions", List.of(5)) // 1D position for 2D world
                )))
        );
        IllegalArgumentException exception = assertThrows(
                IllegalArgumentException.class,
                () -> new SimulationEngine("test", config, resources)
        );
        assertTrue(exception.getMessage().contains("placement mismatch"));
        assertTrue(exception.getMessage().contains("2 dimensions"));
    }

    @Test
    void constructor_shouldSucceedWithValidConfiguration() {
        Config config = createValidConfig();
        assertDoesNotThrow(() -> new SimulationEngine("test-engine", config, resources));
    }

    @Test
    void constructor_shouldSucceedWithMultipleOrganisms() {
        Config config = createValidConfig().withValue(
                "organisms",
                ConfigValueFactory.fromAnyRef(List.of(
                        Map.of("program", programFile.toString(), "initialEnergy", 1000, 
                               "placement", Map.of("positions", List.of(2, 2))),
                        Map.of("program", programFile.toString(), "initialEnergy", 500,
                               "placement", Map.of("positions", List.of(7, 7)))
                ))
        );
        assertDoesNotThrow(() -> new SimulationEngine("test-engine", config, resources));
    }

    @Test
    void constructor_shouldUseDeterministicSeedWhenProvided() {
        Config config = createValidConfig().withValue("seed", ConfigValueFactory.fromAnyRef(42L));
        assertDoesNotThrow(() -> new SimulationEngine("test-engine", config, resources));
    }

    @Test
    void memoryEstimate_pricesTheOwnedCellVisitBuffersByTheAssumedLargestOrganism() {
        SimulationEngine engine = new SimulationEngine("test-engine", createValidConfig(), resources);
        SimulationParameters params = new SimulationParameters(new int[] {32, 32}, 1, 5, 10, 1,
                new EstimateAssumptions(0.01, 0.5, 0.1, 2, 8, 2, 1, 10_000, 50_000), ObjectLayout.COMPRESSED_REFERENCES);

        MemoryEstimate tracking = engine.estimateWorstCaseMemory(params).stream()
                .filter(e -> e.componentName().endsWith("(Environment tracking)"))
                .findFirst().orElseThrow();
        assertTrue(tracking.explanation().contains("owned-cell visit buffers (50000 cells per organism x 24 bytes)"),
                tracking.explanation());
        assertTrue(tracking.estimatedBytes() >= 50_000L * 24, "the buffers are part of the total");
    }

    @Test
    void estimateWorstCaseMemory_declaresTheLabelIndexForFivePercentOfTheCells() {
        SimulationEngine engine = new SimulationEngine("test-engine", createValidConfig(), resources);
        SimulationParameters params = new SimulationParameters(new int[] {2048, 1152}, 1, 5, 10, 1,
                new EstimateAssumptions(0.0001, 0.5, 0.1, 2, 8, 2, 1, 10_000, 20_000), ObjectLayout.COMPRESSED_REFERENCES);

        MemoryEstimate labelIndex = engine.estimateWorstCaseMemory(params).stream()
                .filter(e -> e.componentName().endsWith("(Label index)"))
                .findFirst().orElseThrow();
        // 5 percent of 2,359,296 cells, rounded up
        long labels = 117_965;
        assertEquals(new HammingLabelMatchingStrategy().estimateMemoryBytes(labels), labelIndex.estimatedBytes());
        assertTrue(labelIndex.explanation().contains(labels + " labels (5% of"), labelIndex.explanation());
    }

    @Test
    void estimateWorstCaseMemory_declaresTheBirthMutationRecords() {
        SimulationEngine engine = new SimulationEngine("test-engine", createValidConfig(), resources);
        SimulationParameters params = new SimulationParameters(new int[] {32, 32}, 1, 5, 10, 1,
                new EstimateAssumptions(0.01, 0.5, 0.1, 2, 8, 2, 1, 10_000, 20_000), ObjectLayout.COMPRESSED_REFERENCES);

        MemoryEstimate records = engine.estimateWorstCaseMemory(params).stream()
                .filter(e -> e.componentName().endsWith("(Birth mutation records)"))
                .findFirst().orElseThrow();
        assertEquals(params.maxOrganisms() * 500L, records.estimatedBytes());
        assertTrue(records.explanation().contains("500 bytes"), records.explanation());
    }

    @Test
    void constructor_shouldRejectEveryRunSettingOutsideItsRange() {
        assertRejected("accumulatedDeltaInterval", 0, "accumulatedDeltaInterval must be >= 1");
        assertRejected("snapshotInterval", 0, "snapshotInterval must be >= 1");
        assertRejected("chunkInterval", -1, "chunkInterval must be >= 1");
        assertRejected("memory-estimate.organism-density-factor", -0.5, "memory-estimate.organism-density-factor must be a number >= 0, got -0.5");
        assertRejected("memory-estimate.cell-occupancy", 1.5, "memory-estimate.cell-occupancy must lie between 0 and 1, got 1.5");
        assertRejected("memory-estimate.avg-call-stack-depth", -1, "memory-estimate.avg-call-stack-depth must be a number >= 0, got -1.0");
        assertRejected("memory-estimate.generation-ticks", 0, "memory-estimate.generation-ticks must be >= 1, got 0");
        Config overflowing = createValidConfig()
                .withValue("accumulatedDeltaInterval", ConfigValueFactory.fromAnyRef(Integer.MAX_VALUE))
                .withValue("snapshotInterval", ConfigValueFactory.fromAnyRef(2));
        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class,
                () -> new SimulationEngine("test-engine", overflowing, resources));
        assertTrue(exception.getMessage().startsWith("samplingInterval x accumulatedDeltaInterval"), exception.getMessage());
    }

    @Test
    void constructor_shouldRequireEveryAssumptionOfTheMemoryEstimate() {
        for (String key : List.of("memory-estimate.organism-density-factor", "memory-estimate.cell-occupancy",
                "memory-estimate.cell-changes-per-organism-tick", "memory-estimate.avg-call-stack-depth",
                "memory-estimate.avg-persistent-state-procedures", "memory-estimate.avg-data-stack-depth",
                "memory-estimate.avg-location-stack-depth", "memory-estimate.generation-ticks", "memory-estimate.max-cells-per-organism")) {
            Config config = createValidConfig().withoutPath(key);
            InvalidConfigurationException exception = assertThrows(InvalidConfigurationException.class,
                    () -> new SimulationEngine("test-engine", config, resources));
            assertEquals("setting '" + key + "' is missing", exception.getMessage());
        }
    }

    private void assertRejected(String setting, Object value, String expectedMessage) {
        Config config = createValidConfig().withValue(setting, ConfigValueFactory.fromAnyRef(value));
        IllegalArgumentException exception = assertThrows(
                IllegalArgumentException.class,
                () -> new SimulationEngine("test-engine", config, resources)
        );
        assertEquals(expectedMessage, exception.getMessage());
    }

    @Test
    void memoryEstimate_failsInsteadOfWrappingForAnAbsurdlyLongChunk() {
        SimulationEngine engine = new SimulationEngine("test-engine", createValidConfig(), resources);
        SimulationParameters absurd = new SimulationParameters(new int[] {32768, 65504}, 1, 1, 1, Integer.MAX_VALUE,
                new EstimateAssumptions(0.001, 0.5, 0.1, 2, 8, 2, 1, 10_000, 20_000), ObjectLayout.COMPRESSED_REFERENCES);
        assertThrows(ArithmeticException.class, () -> engine.estimateWorstCaseMemory(absurd));
    }

    @Test
    void constructor_shouldRejectAMaxCellsPerOrganismBelowOne() {
        Config config = createValidConfig().withValue("memory-estimate.max-cells-per-organism", ConfigValueFactory.fromAnyRef(0));
        IllegalArgumentException exception = assertThrows(
                IllegalArgumentException.class,
                () -> new SimulationEngine("test-engine", config, resources)
        );
        assertEquals("memory-estimate.max-cells-per-organism must be >= 1, got 0", exception.getMessage());
    }

    @Test
    void constructor_shouldRejectShapeTheEnvironmentCannotHold() {
        Config config = createValidConfig().withValue(
                "environment.shape",
                ConfigValueFactory.fromAnyRef(List.of(32, 40))
        );
        IllegalArgumentException exception = assertThrows(
                IllegalArgumentException.class,
                () -> new SimulationEngine("test-engine", config, resources)
        );
        assertEquals("environment.shape: World dimension 1 is 40, which is not a multiple of 32; "
                + "the nearest valid sizes are 32 and 64", exception.getMessage());
    }

    @Test
    void constructor_shouldAcceptBoundedTopology() {
        Config config = createValidConfig().withValue(
                "environment.topology",
                ConfigValueFactory.fromAnyRef("BOUND")
        );
        assertDoesNotThrow(() -> new SimulationEngine("test-engine", config, resources));
    }

    @Test
    void constructor_shouldAccept1DWorld() throws IOException {
        Path program1D = tempDir.resolve("simple_1d.evo");
        Files.copy(Path.of("src/test/resources/org/evochora/datapipeline/services/simple_1d.evo"), program1D, StandardCopyOption.REPLACE_EXISTING);
        
        Config config = createValidConfig()
                .withValue("environment.shape", ConfigValueFactory.fromAnyRef(List.of(32)))
                .withValue("organisms", ConfigValueFactory.fromAnyRef(List.of(Map.of(
                        "program", program1D.toString(),
                        "initialEnergy", 1000,
                        "placement", Map.of("positions", List.of(10))
                ))));
        assertDoesNotThrow(() -> new SimulationEngine("test-engine", config, resources));
    }

    @Test
    void constructor_shouldAccept3DWorld() throws IOException {
        Path program3D = tempDir.resolve("simple_3d.evo");
        Files.copy(Path.of("src/test/resources/org/evochora/datapipeline/services/simple_3d.evo"), program3D, StandardCopyOption.REPLACE_EXISTING);
        
        Config config = createValidConfig()
                .withValue("environment.shape", ConfigValueFactory.fromAnyRef(List.of(32, 32, 32)))
                .withValue("organisms", ConfigValueFactory.fromAnyRef(List.of(Map.of(
                        "program", program3D.toString(),
                        "initialEnergy", 1000,
                        "placement", Map.of("positions", List.of(5, 5, 5))
                ))));
        assertDoesNotThrow(() -> new SimulationEngine("test-engine", config, resources));
    }

    @Test
    void constructor_shouldAcceptPauseTicksConfiguration() {
        Config config = createValidConfig().withValue(
                "pauseTicks",
                ConfigValueFactory.fromAnyRef(List.of(10L, 20L, 30L))
        );
        assertDoesNotThrow(() -> new SimulationEngine("test-engine", config, resources));
    }

    @Test
    void constructor_shouldAcceptWithoutSeed() {
        Config config = createValidConfig().withoutPath("seed");
        assertDoesNotThrow(() -> new SimulationEngine("test-engine", config, resources));
    }

    @Test
    void constructor_shouldAcceptCustomSamplingInterval() {
        Config config = createValidConfig().withValue("samplingInterval", ConfigValueFactory.fromAnyRef(10));
        assertDoesNotThrow(() -> new SimulationEngine("test-engine", config, resources));
    }

    @Test
    void constructor_shouldDefaultSamplingIntervalTo1() {
        Config config = createValidConfig().withoutPath("samplingInterval");
        SimulationEngine engine = new SimulationEngine("test-engine", config, resources);
        assertEquals(1, engine.getMetrics().get("sampling_interval"));
    }

    @Test
    void constructor_shouldDefaultPauseTicksToEmpty() {
        Config config = createValidConfig().withoutPath("pauseTicks");
        assertDoesNotThrow(() -> new SimulationEngine("test-engine", config, resources));
    }

    // ============ Initial Placement Tests ============

    @Test
    void constructor_shouldRejectCodeBeyondTheEdgeOfABoundedWorld() throws IOException {
        Path program = writeProgram("seti.evo", "SETI %DR0 DATA:1\n");
        Config config = placementConfig("BOUND", organism(program, 31, 0));

        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class,
                () -> new SimulationEngine("test-engine", config, resources));
        assertTrue(exception.getMessage().contains("outside the bounded world"), exception.getMessage());
        assertTrue(exception.getMessage().contains("[32, 0]"), exception.getMessage());
    }

    @Test
    void constructor_shouldRejectAStartPositionOutsideABoundedWorld() throws IOException {
        Path program = writeProgram("seti.evo", "SETI %DR0 DATA:1\n");
        Config config = placementConfig("BOUND", organism(program, 40, 0));

        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class,
                () -> new SimulationEngine("test-engine", config, resources));
        assertTrue(exception.getMessage().contains("start position [40, 0]"), exception.getMessage());
    }

    @Test
    void constructor_shouldWrapAStartPositionOutsideAToroidalWorld() throws IOException {
        Path program = writeProgram("seti.evo", "SETI %DR0 DATA:1\n");
        Config config = placementConfig("TORUS", organism(program, 40, 0));

        assertDoesNotThrow(() -> new SimulationEngine("test-engine", config, resources));
    }


    @Test
    void constructor_shouldRejectOrganismsWhoseCodeOverlaps() throws IOException {
        Path program = writeProgram("seti.evo", "SETI %DR0 DATA:1\n");
        Config config = placementConfig("TORUS", organism(program, 0, 0), organism(program, 1, 0));

        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class,
                () -> new SimulationEngine("test-engine", config, resources));
        assertTrue(exception.getMessage().contains("organism 2 at [1, 0]"), exception.getMessage());
        assertTrue(exception.getMessage().contains("owned by organism 1"), exception.getMessage());
    }

    @Test
    void constructor_shouldAllowCodeOnTheEmptyCellsOfAnotherOrganism() throws IOException {
        Path nops = writeProgram("nops.evo", "NOP\nNOP\nNOP\n");
        Path seti = writeProgram("seti.evo", "SETI %DR0 DATA:1\n");
        Config config = placementConfig("TORUS", organism(nops, 0, 0), organism(seti, 0, 0));

        assertDoesNotThrow(() -> new SimulationEngine("test-engine", config, resources));
    }

    @Test
    void constructor_shouldAcceptOrganismsOnSeparateCells() throws IOException {
        Path program = writeProgram("seti.evo", "SETI %DR0 DATA:1\n");
        Config config = placementConfig("TORUS", organism(program, 0, 0), organism(program, 0, 1));

        assertDoesNotThrow(() -> new SimulationEngine("test-engine", config, resources));
    }

    // ============ Preprocessor Flags Tests ============

    private static final String FLAGGED_PROGRAM = """
            NOP
            .IFDEF EXTRA
            SETI %DR0 DATA:1
            .ENDDEF
            """;

    @Test
    void compileOrganismPrograms_compilesOneProgramWithFlagsThatChangeTheCodeIntoTwoArtifacts() throws IOException {
        Path program = writeProgram("flagged.evo", FLAGGED_PROGRAM);

        List<ProgramArtifact> artifacts = compileOrganismPrograms(
                organismEntry(program, Map.of("EXTRA", true)),
                organismEntry(program, Map.of()));

        assertNotSame(artifacts.get(0), artifacts.get(1));
        assertNotEquals(artifacts.get(0).programId(), artifacts.get(1).programId());
        assertTrue(artifacts.get(0).machineCodeLayout().size() > artifacts.get(1).machineCodeLayout().size());
    }

    /**
     * A flag that changes no code still makes a variant of its own: the run keeps its artifacts
     * by program ID, and the artifact of one variant folds branches and notes flags the other
     * was not compiled with.
     */
    @Test
    void compileOrganismPrograms_compilesFlagsThatDoNotChangeTheCodeIntoTwoArtifacts() throws IOException {
        Path program = writeProgram("flagged.evo", FLAGGED_PROGRAM);

        List<ProgramArtifact> artifacts = compileOrganismPrograms(
                organismEntry(program, Map.of("UNUSED", true)),
                organismEntry(program, Map.of()));

        assertEquals(List.copyOf(artifacts.get(1).machineCodeLayout().values()),
                List.copyOf(artifacts.get(0).machineCodeLayout().values()));
        assertNotEquals(artifacts.get(0).programId(), artifacts.get(1).programId());
    }

    @Test
    void compileOrganismPrograms_compilesOneProgramWithEqualFlagsOnce() throws IOException {
        Path program = writeProgram("flagged.evo", FLAGGED_PROGRAM);

        List<ProgramArtifact> artifacts = compileOrganismPrograms(
                organismEntry(program, Map.of("EXTRA", 1)),
                organismEntry(program, Map.of("EXTRA", 1)));

        assertSame(artifacts.get(0), artifacts.get(1));
    }

    @Test
    void compileOrganismPrograms_takesFlagNamesThatDifferOnlyInCaseAsEqual() throws IOException {
        Path program = writeProgram("flagged.evo", FLAGGED_PROGRAM);

        List<ProgramArtifact> artifacts = compileOrganismPrograms(
                organismEntry(program, Map.of("x", 1)),
                organismEntry(program, Map.of("X", 1)));

        assertSame(artifacts.get(0), artifacts.get(1));
    }

    /**
     * A flag switched off is a decision about the flag that a flag the entry does not name lacks:
     * the program's default definition yields to it, so the two entries are two variants.
     */
    @Test
    void compileOrganismPrograms_compilesAFalseFlagAndAnAbsentFlagIntoTwoArtifacts() throws IOException {
        Path program = writeProgram("flagged.evo", FLAGGED_PROGRAM);

        List<ProgramArtifact> artifacts = compileOrganismPrograms(
                organismEntry(program, Map.of("EXTRA", false)),
                organismEntry(program, Map.of()));

        assertNotSame(artifacts.get(0), artifacts.get(1));
    }

    @Test
    void readDefines_readsTrueAsAFlagWithoutValueAnIntegerAsAFlagWithThatValueAndFalseAsAFlagSwitchedOff() {
        Config entry = ConfigFactory.parseString("defines { AGGRESSIVE = true, REDUNDANCY = 2, OFF = false }");

        assertEquals(Map.of("AGGRESSIVE", FlagSetting.set(), "REDUNDANCY", FlagSetting.set(2),
                        "OFF", FlagSetting.off()),
                SimulationEngine.readDefines(entry, 0));
    }

    @Test
    void constructor_shouldRejectTwoFlagsThatAreOneNameIgnoringCase() throws IOException {
        Path program = writeProgram("flagged.evo", FLAGGED_PROGRAM);
        Config config = placementConfig("TORUS", organismWithDefines(program, Map.of("a", 1, "A", 2)));

        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class,
                () -> new SimulationEngine("test-engine", config, resources));
        assertTrue(exception.getMessage().contains("organisms[0]: Defines"), exception.getMessage());
        assertTrue(exception.getMessage().contains("case-insensitive"), exception.getMessage());
    }

    @Test
    void constructor_shouldRejectAFlagThatIsNeitherABooleanNorAnInteger() throws IOException {
        Path program = writeProgram("flagged.evo", FLAGGED_PROGRAM);
        Config text = placementConfig("TORUS", organismWithDefines(program, Map.of("EXTRA", "yes")));
        Config fraction = placementConfig("TORUS", organismWithDefines(program, Map.of("EXTRA", 2.5)));

        IllegalArgumentException textException = assertThrows(IllegalArgumentException.class,
                () -> new SimulationEngine("test-engine", text, resources));
        assertTrue(textException.getMessage().contains("organisms[0].defines.EXTRA"), textException.getMessage());
        IllegalArgumentException fractionException = assertThrows(IllegalArgumentException.class,
                () -> new SimulationEngine("test-engine", fraction, resources));
        assertTrue(fractionException.getMessage().contains("organisms[0].defines.EXTRA"), fractionException.getMessage());
    }

    @Test
    void constructor_shouldPlaceOrganismsOfOneProgramWithDifferentFlags() throws IOException {
        Path program = writeProgram("flagged.evo", FLAGGED_PROGRAM);
        Config config = placementConfig("TORUS",
                organismWithDefines(program, Map.of("EXTRA", true)),
                organism(program, 0, 5));

        assertDoesNotThrow(() -> new SimulationEngine("test-engine", config, resources));
    }

    // ============ Configured Values Tests ============

    private static final String VALUED_PROGRAM = """
            .REQUIRE VALUE STEPS DATA:10
            SETI %DR0 STEPS
            """;

    @Test
    void readValues_readsTheTextOfEveryValue() {
        Config entry = ConfigFactory.parseString("values { STEPS = \"DATA:20\", LIMIT = \"1|0\" }");

        assertEquals(Map.of("STEPS", "DATA:20", "LIMIT", "1|0"), SimulationEngine.readValues(entry, 0));
    }

    @Test
    void readValues_rejectsAValuesEntryThatIsNoObject() {
        Config entry = ConfigFactory.parseString("values = \"DATA:20\"");

        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class,
                () -> SimulationEngine.readValues(entry, 0));
        assertTrue(exception.getMessage().contains("organisms[0].values must be an object"), exception.getMessage());
    }

    @Test
    void constructor_shouldRejectTwoValuesThatAreOneNameIgnoringCase() throws IOException {
        Path program = writeProgram("valued.evo", VALUED_PROGRAM);
        Config config = placementConfig("TORUS", organismWithValues(program, Map.of("steps", "DATA:1", "STEPS", "DATA:2")));

        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class,
                () -> new SimulationEngine("test-engine", config, resources));
        assertTrue(exception.getMessage().contains("organisms[0]: Values"), exception.getMessage());
        assertTrue(exception.getMessage().contains("case-insensitive"), exception.getMessage());
    }

    @Test
    void constructor_resolvesARelativeSourceRootAgainstTheBaseDirectory() throws IOException {
        Path project = tempDir.resolve("project");
        Path ancestor = Files.createDirectories(project.resolve("ancestors").resolve("mine"));
        Files.copy(programFile, ancestor.resolve("main.evo"));
        Config config = createValidConfig()
                .withValue("compiler.base-directory", ConfigValueFactory.fromAnyRef(project.toString()))
                .withValue("compiler.source-roots", ConfigValueFactory.fromAnyRef(List.of(Map.of("path", "ancestors"))))
                .withValue("organisms", ConfigValueFactory.fromAnyRef(List.of(Map.of("program", "mine/main.evo",
                        "initialEnergy", 1000, "placement", Map.of("positions", List.of(0, 0))))));

        assertDoesNotThrow(() -> new SimulationEngine("test-engine", config, resources));
    }

    @Test
    void readValues_rejectsAValueThatIsNoString() {
        Config entry = ConfigFactory.parseString("values { STEPS = 20 }");

        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class,
                () -> SimulationEngine.readValues(entry, 0));
        assertTrue(exception.getMessage().contains("organisms[0].values.STEPS"), exception.getMessage());
    }

    @Test
    void compileOrganismPrograms_compilesOneProgramWithDifferentValuesIntoTwoArtifacts() throws IOException {
        Path program = writeProgram("valued.evo", VALUED_PROGRAM);

        List<ProgramArtifact> artifacts = compileOrganismPrograms(
                organismEntryWithValues(program, Map.of("STEPS", "DATA:20")),
                organismEntryWithValues(program, Map.of("STEPS", "DATA:30")));

        assertNotSame(artifacts.get(0), artifacts.get(1));
        assertNotEquals(artifacts.get(0).programId(), artifacts.get(1).programId());
    }

    @Test
    void compileOrganismPrograms_compilesOneProgramWithEqualValuesOnce() throws IOException {
        Path program = writeProgram("valued.evo", VALUED_PROGRAM);

        List<ProgramArtifact> artifacts = compileOrganismPrograms(
                organismEntryWithValues(program, Map.of("STEPS", "DATA:20")),
                organismEntryWithValues(program, Map.of("STEPS", "DATA:20")));

        assertSame(artifacts.get(0), artifacts.get(1));
    }

    private static Config organismEntryWithValues(Path program, Map<String, Object> values) {
        return ConfigFactory.parseMap(Map.of("program", program.toString(), "values", values));
    }

    private static List<ProgramArtifact> compileOrganismPrograms(Config... entries) {
        return SimulationEngine.compileOrganismPrograms(List.of(entries),
                CompilerOptions.defaults().sourceRoots(), Path.of(""),
                new EnvironmentProperties(new int[]{32, 32}, true));
    }

    private static Config organismEntry(Path program, Map<String, Object> defines) {
        return ConfigFactory.parseMap(Map.of("program", program.toString(), "defines", defines));
    }

    private static Map<String, Object> organismWithValues(Path program, Map<String, Object> values) {
        return Map.of("program", program.toString(), "initialEnergy", 1000,
                "placement", Map.of("positions", List.of(0, 0)), "values", values);
    }

    private static Map<String, Object> organismWithDefines(Path program, Map<String, Object> defines) {
        return Map.of("program", program.toString(), "initialEnergy", 1000,
                "placement", Map.of("positions", List.of(0, 0)), "defines", defines);
    }

    private Path writeProgram(String fileName, String source) throws IOException {
        Path program = tempDir.resolve(fileName);
        Files.writeString(program, source);
        return program;
    }

    private static Map<String, Object> organism(Path program, int x, int y) {
        return Map.of("program", program.toString(), "initialEnergy", 1000,
                "placement", Map.of("positions", List.of(x, y)));
    }

    @SafeVarargs
    private Config placementConfig(String topology, Map<String, Object>... organisms) {
        return createValidConfig()
                .withValue("environment.shape", ConfigValueFactory.fromAnyRef(List.of(32, 32)))
                .withValue("environment.topology", ConfigValueFactory.fromAnyRef(topology))
                .withValue("organisms", ConfigValueFactory.fromAnyRef(List.of(organisms)));
    }

    // ============ Metrics Tests ============

    @Test
    void getMetrics_shouldReturnInitialMetrics() {
        Config config = createValidConfig();
        SimulationEngine engine = new SimulationEngine("test-engine", config, resources);
        
        Map<String, Number> metrics = engine.getMetrics();
        
        assertNotNull(metrics);
        assertEquals(-1L, metrics.get("current_tick").longValue(), "Initial tick should be -1");
        assertEquals(1L, metrics.get("organisms_total").longValue());
        assertEquals(1L, metrics.get("organisms_alive").longValue());
        assertEquals(0L, metrics.get("messages_sent").longValue());
        assertEquals(1, metrics.get("sampling_interval").intValue());
        assertEquals(0.0, metrics.get("ticks_per_second").doubleValue());
        assertEquals(0, metrics.get("error_count").intValue());
        assertEquals(-1L, metrics.get("start_tick").longValue(), "A new run starts before tick 0");
        assertEquals(SimulationParameters.DEFAULT_ACCUMULATED_DELTA_INTERVAL
                * SimulationParameters.DEFAULT_SNAPSHOT_INTERVAL * SimulationParameters.DEFAULT_CHUNK_INTERVAL,
            metrics.get("ticks_per_chunk").intValue(), "With sampling every tick a chunk spans its samples");
    }

    @Test
    void getMetrics_shouldReturnCorrectOrganismCount() {
        Config config = createValidConfig().withValue(
                "organisms",
                ConfigValueFactory.fromAnyRef(List.of(
                        Map.of("program", programFile.toString(), "initialEnergy", 1000,
                               "placement", Map.of("positions", List.of(2, 2))),
                        Map.of("program", programFile.toString(), "initialEnergy", 500,
                               "placement", Map.of("positions", List.of(7, 7))),
                        Map.of("program", programFile.toString(), "initialEnergy", 750,
                               "placement", Map.of("positions", List.of(5, 5)))
                ))
        );
        SimulationEngine engine = new SimulationEngine("test-engine", config, resources);
        
        Map<String, Number> metrics = engine.getMetrics();
        
        assertEquals(3L, metrics.get("organisms_total").longValue());
        assertEquals(3L, metrics.get("organisms_alive").longValue());
    }

    // ============ Health and Error Management Tests ============

    @Test
    void isHealthy_shouldReturnTrueInitially() {
        Config config = createValidConfig();
        SimulationEngine engine = new SimulationEngine("test-engine", config, resources);
        
        assertTrue(engine.isHealthy());
    }

    @Test
    void getErrors_shouldReturnEmptyListInitially() {
        Config config = createValidConfig();
        SimulationEngine engine = new SimulationEngine("test-engine", config, resources);
        
        assertTrue(engine.getErrors().isEmpty());
    }

    @Test
    void clearErrors_shouldNotThrow() {
        Config config = createValidConfig();
        SimulationEngine engine = new SimulationEngine("test-engine", config, resources);
        
        assertDoesNotThrow(engine::clearErrors);
    }

    // ============ State Management Tests ============

    @Test
    void getCurrentState_shouldReturnStoppedInitially() {
        Config config = createValidConfig();
        SimulationEngine engine = new SimulationEngine("test-engine", config, resources);
        
        assertEquals(AbstractService.State.STOPPED, engine.getCurrentState());
    }
}
