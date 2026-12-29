package org.evochora.datapipeline.services;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import org.evochora.datapipeline.api.contracts.OrganismState;
import org.evochora.datapipeline.api.contracts.PluginState;
import org.evochora.datapipeline.api.contracts.TickDataChunk;
import org.evochora.runtime.model.Molecule;
import org.evochora.datapipeline.SimulationEngineTestSettings;
import org.evochora.datapipeline.TestBindings;
import org.evochora.datapipeline.api.contracts.ProgramArtifact;
import org.evochora.datapipeline.api.contracts.SimulationMetadata;
import org.evochora.datapipeline.api.contracts.TickData;
import org.evochora.datapipeline.api.resources.IResource;
import org.evochora.datapipeline.api.resources.queues.IOutputQueueResource;
import org.evochora.runtime.isa.Instruction;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.io.TempDir;

import com.typesafe.config.Config;
import org.evochora.datapipeline.api.memory.EstimateAssumptions;
import org.evochora.datapipeline.api.memory.MemoryEstimate;
import org.evochora.datapipeline.api.memory.ObjectLayout;
import org.evochora.datapipeline.api.memory.SimulationParameters;
import org.evochora.test.utils.EnvironmentTestUtils;
import org.evochora.util.InvalidConfigurationException;
import org.mockito.ArgumentCaptor;
import com.typesafe.config.ConfigFactory;
import com.typesafe.config.ConfigValueFactory;

/**
 * Comprehensive unit tests for SimulationEngine focusing on constructor validation,
 * configuration parsing, metadata generation, and metrics calculation.
 * These tests are fast and isolated from actual simulation execution.
 */
@Tag("unit")
class SimulationEngineTest {

    private Map<String, IResource> resources;
    private IOutputQueueResource<TickDataChunk> mockTickDataOutput;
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
        mockTickDataOutput = mock();
        mockMetadataOutput = mock();

        resources = new HashMap<>();
        resources.put("tick-data", mockTickDataOutput);
        resources.put("metadata-output", mockMetadataOutput);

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

        return ConfigFactory.parseMap(Map.of(
                "sampling-interval", 1,
                "environment", Map.of(
                        "shape", List.of(64, 32),
                        "topology", "TORUS"
                ),
                "organisms", List.of(Map.of(
                        "program", programFile.toString(),
                        "initial-energy", 1000,
                        "placement", Map.of("positions", List.of(5, 5))
                )),
                "plugins", Collections.emptyMap(),
                "seed", 12345L,
                "runtime", runtimeConfig
        )).withFallback(ConfigFactory.parseString("""
                shutdown-timeout = 5s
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

    // ============ Constructor Validation Tests ============

    @Test
    void constructor_shouldThrowException_whenProgramFileIsMissing() {
        Path missing = tempDir.resolve("nonexistent.evo");
        Config config = placementConfig("TORUS", organism(missing, 0, 0));

        IllegalArgumentException exception = assertThrows(
                IllegalArgumentException.class,
                () -> new SimulationEngine("test", config, TestBindings.of(resources))
        );
        assertTrue(exception.getMessage().endsWith("program file: " + missing), exception.getMessage());
    }

    @Test
    void constructor_shouldThrowException_whenProgramIsInvalid() throws IOException {
        Path invalidProgram = writeProgram("invalid.evo", "INVALID SYNTAX HERE");
        Config config = placementConfig("TORUS", organism(invalidProgram, 0, 0));

        IllegalArgumentException exception = assertThrows(
                IllegalArgumentException.class,
                () -> new SimulationEngine("test", config, TestBindings.of(resources))
        );
        assertEquals("Failed to compile program: " + invalidProgram, exception.getMessage());
    }

    @Test
    void constructor_shouldThrowException_whenRequiredResourceIsMissing() {
        resources.remove("tick-data");
        Config config = createValidConfig();
        InvalidConfigurationException exception = assertThrows(
                InvalidConfigurationException.class,
                () -> new SimulationEngine("test", config, TestBindings.of(resources))
        );
        assertEquals("setting 'resources.tick-data' is missing", exception.getMessage());
    }

    @Test
    void constructor_shouldThrowException_whenMetadataOutputIsMissing() {
        resources.remove("metadata-output");
        Config config = createValidConfig();
        InvalidConfigurationException exception = assertThrows(
                InvalidConfigurationException.class,
                () -> new SimulationEngine("test", config, TestBindings.of(resources))
        );
        assertEquals("setting 'resources.metadata-output' is missing", exception.getMessage());
    }

    @Test
    void constructor_shouldSucceedWithValidConfiguration() {
        Config config = createValidConfig();
        assertDoesNotThrow(() -> new SimulationEngine("test-engine", config, TestBindings.of(resources)));
    }

    @Test
    void constructor_shouldSucceedWithMultipleOrganisms() {
        Config config = createValidConfig().withValue(
                "organisms",
                ConfigValueFactory.fromAnyRef(List.of(
                        Map.of("program", programFile.toString(), "initial-energy", 1000, 
                               "placement", Map.of("positions", List.of(2, 2))),
                        Map.of("program", programFile.toString(), "initial-energy", 500,
                               "placement", Map.of("positions", List.of(7, 7)))
                ))
        );
        assertDoesNotThrow(() -> new SimulationEngine("test-engine", config, TestBindings.of(resources)));
    }

    @Test
    void constructor_shouldUseDeterministicSeedWhenProvided() {
        Config config = createValidConfig().withValue("seed", ConfigValueFactory.fromAnyRef(42L));
        assertDoesNotThrow(() -> new SimulationEngine("test-engine", config, TestBindings.of(resources)));
    }

    @Test
    void memoryEstimate_pricesTheOwnedCellVisitBuffersByTheAssumedLargestOrganism() {
        SimulationEngine engine = new SimulationEngine("test-engine", createValidConfig(), TestBindings.of(resources));
        SimulationParameters params = new SimulationParameters(new int[] {32, 32}, 1, 5, 10, 1,
                new EstimateAssumptions(0.01, 0.5, 0.1, 2, 8, 2, 1, 10_000, 50_000), ObjectLayout.COMPRESSED_REFERENCES, 0);

        MemoryEstimate tracking = engine.estimateWorstCaseMemory(params).stream()
                .filter(e -> e.componentName().endsWith("(Environment tracking)"))
                .findFirst().orElseThrow();
        assertTrue(tracking.explanation().contains("owned-cell visit buffers (50000 cells per organism x 24 bytes)"),
                tracking.explanation());
        assertTrue(tracking.estimatedBytes() >= 50_000L * 24, "the buffers are part of the total");
    }

    @Test
    void estimateWorstCaseMemory_declaresTheLabelIndexForFivePercentOfTheCells() {
        SimulationEngine engine = new SimulationEngine("test-engine", createValidConfig(), TestBindings.of(resources));
        SimulationParameters params = new SimulationParameters(new int[] {2048, 1152}, 1, 5, 10, 1,
                new EstimateAssumptions(0.0001, 0.5, 0.1, 2, 8, 2, 1, 10_000, 20_000), ObjectLayout.COMPRESSED_REFERENCES, 0);

        MemoryEstimate labelIndex = engine.estimateWorstCaseMemory(params).stream()
                .filter(e -> e.componentName().endsWith("(Label index)"))
                .findFirst().orElseThrow();
        // 5 percent of 2,359,296 cells, rounded up
        long labels = 117_965;
        assertEquals(EnvironmentTestUtils.createLabelMatching().estimateMemoryBytes(labels), labelIndex.estimatedBytes());
        assertTrue(labelIndex.explanation().contains(labels + " labels (5% of"), labelIndex.explanation());
    }

    @Test
    void estimateWorstCaseMemory_declaresTheBirthMutationRecords() {
        SimulationEngine engine = new SimulationEngine("test-engine", createValidConfig(), TestBindings.of(resources));
        SimulationParameters params = new SimulationParameters(new int[] {32, 32}, 1, 5, 10, 1,
                new EstimateAssumptions(0.01, 0.5, 0.1, 2, 8, 2, 1, 10_000, 20_000), ObjectLayout.COMPRESSED_REFERENCES, 0);

        MemoryEstimate records = engine.estimateWorstCaseMemory(params).stream()
                .filter(e -> e.componentName().endsWith("(Birth mutation records)"))
                .findFirst().orElseThrow();
        assertEquals(params.maxOrganisms() * 500L, records.estimatedBytes());
        assertTrue(records.explanation().contains("500 bytes"), records.explanation());
    }

    @Test
    void constructor_shouldRejectEveryAssumptionOfTheMemoryEstimateOutsideItsRange() {
        assertRejected("memory-estimate.organism-density-factor", -0.5, "setting 'memory-estimate.organism-density-factor' must be a finite number of at least 0, but was -0.5");
        assertRejected("memory-estimate.cell-occupancy", 1.5, "setting 'memory-estimate.cell-occupancy' must lie between 0 and 1, but was 1.5");
        assertRejected("memory-estimate.avg-call-stack-depth", -1, "setting 'memory-estimate.avg-call-stack-depth' must be a finite number of at least 0, but was -1.0");
        assertRejected("memory-estimate.generation-ticks", 0, "setting 'memory-estimate.generation-ticks' must be at least 1, but was 0");
    }

    @Test
    void constructor_shouldRequireEveryAssumptionOfTheMemoryEstimate() {
        for (String key : List.of("memory-estimate.organism-density-factor", "memory-estimate.cell-occupancy",
                "memory-estimate.cell-changes-per-organism-tick", "memory-estimate.avg-call-stack-depth",
                "memory-estimate.avg-persistent-state-procedures", "memory-estimate.avg-data-stack-depth",
                "memory-estimate.avg-location-stack-depth", "memory-estimate.generation-ticks", "memory-estimate.max-cells-per-organism")) {
            Config config = createValidConfig().withoutPath(key);
            InvalidConfigurationException exception = assertThrows(InvalidConfigurationException.class,
                    () -> new SimulationEngine("test-engine", config, TestBindings.of(resources)));
            assertEquals("setting '" + key + "' is missing", exception.getMessage());
        }
    }

    private void assertRejected(String setting, Object value, String expectedMessage) {
        Config config = createValidConfig().withValue(setting, ConfigValueFactory.fromAnyRef(value));
        InvalidConfigurationException exception = assertThrows(
                InvalidConfigurationException.class,
                () -> new SimulationEngine("test-engine", config, TestBindings.of(resources))
        );
        assertEquals(expectedMessage, exception.getMessage());
    }

    @Test
    void memoryEstimate_failsInsteadOfWrappingForAnAbsurdlyLongChunk() {
        SimulationEngine engine = new SimulationEngine("test-engine", createValidConfig(), TestBindings.of(resources));
        SimulationParameters absurd = new SimulationParameters(new int[] {32768, 65504}, 1, 1, 1, Integer.MAX_VALUE,
                new EstimateAssumptions(0.001, 0.5, 0.1, 2, 8, 2, 1, 10_000, 20_000), ObjectLayout.COMPRESSED_REFERENCES, 0);
        assertThrows(ArithmeticException.class, () -> engine.estimateWorstCaseMemory(absurd));
    }

    @Test
    void constructor_shouldRejectAMaxCellsPerOrganismBelowOne() {
        Config config = createValidConfig().withValue("memory-estimate.max-cells-per-organism", ConfigValueFactory.fromAnyRef(0));
        InvalidConfigurationException exception = assertThrows(
                InvalidConfigurationException.class,
                () -> new SimulationEngine("test-engine", config, TestBindings.of(resources))
        );
        assertEquals("setting 'memory-estimate.max-cells-per-organism' must be at least 1, but was 0", exception.getMessage());
    }

    @Test
    void constructor_shouldAcceptBoundedTopology() {
        Config config = createValidConfig().withValue(
                "environment.topology",
                ConfigValueFactory.fromAnyRef("BOUND")
        );
        assertDoesNotThrow(() -> new SimulationEngine("test-engine", config, TestBindings.of(resources)));
    }

    @Test
    void constructor_shouldAccept1DWorld() throws IOException {
        Path program1D = tempDir.resolve("simple_1d.evo");
        Files.copy(Path.of("src/test/resources/org/evochora/datapipeline/services/simple_1d.evo"), program1D, StandardCopyOption.REPLACE_EXISTING);
        
        Config config = createValidConfig()
                .withValue("environment.shape", ConfigValueFactory.fromAnyRef(List.of(32)))
                .withValue("organisms", ConfigValueFactory.fromAnyRef(List.of(Map.of(
                        "program", program1D.toString(),
                        "initial-energy", 1000,
                        "placement", Map.of("positions", List.of(10))
                ))));
        assertDoesNotThrow(() -> new SimulationEngine("test-engine", config, TestBindings.of(resources)));
    }

    @Test
    void constructor_shouldAccept3DWorld() throws IOException {
        Path program3D = tempDir.resolve("simple_3d.evo");
        Files.copy(Path.of("src/test/resources/org/evochora/datapipeline/services/simple_3d.evo"), program3D, StandardCopyOption.REPLACE_EXISTING);
        
        Config config = createValidConfig()
                .withValue("environment.shape", ConfigValueFactory.fromAnyRef(List.of(32, 32, 32)))
                .withValue("organisms", ConfigValueFactory.fromAnyRef(List.of(Map.of(
                        "program", program3D.toString(),
                        "initial-energy", 1000,
                        "placement", Map.of("positions", List.of(5, 5, 5))
                ))));
        assertDoesNotThrow(() -> new SimulationEngine("test-engine", config, TestBindings.of(resources)));
    }

    @Test
    void constructor_shouldAcceptPauseTicksConfiguration() {
        Config config = createValidConfig().withValue(
                "pause-ticks",
                ConfigValueFactory.fromAnyRef(List.of(10L, 20L, 30L))
        );
        assertDoesNotThrow(() -> new SimulationEngine("test-engine", config, TestBindings.of(resources)));
    }

    @Test
    void constructor_shouldAcceptWithoutSeed() {
        Config config = createValidConfig().withoutPath("seed");
        assertDoesNotThrow(() -> new SimulationEngine("test-engine", config, TestBindings.of(resources)));
    }

    @Test
    void constructor_shouldAcceptCustomSamplingInterval() {
        Config config = createValidConfig().withValue("sampling-interval", ConfigValueFactory.fromAnyRef(10));
        assertDoesNotThrow(() -> new SimulationEngine("test-engine", config, TestBindings.of(resources)));
    }

    @Test
    void constructor_shouldAcceptWithoutPauseTicks() {
        Config config = createValidConfig().withoutPath("pause-ticks");
        assertDoesNotThrow(() -> new SimulationEngine("test-engine", config, TestBindings.of(resources)));
    }

    // ============ Initial Placement Tests ============

    @Test
    void constructor_shouldRejectCodeBeyondTheEdgeOfABoundedWorld() throws IOException {
        Path program = writeProgram("seti.evo", "SETI %DR0 DATA:1\n");
        Config config = placementConfig("BOUND", organism(program, 31, 0));

        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class,
                () -> new SimulationEngine("test-engine", config, TestBindings.of(resources)));
        assertTrue(exception.getMessage().contains("outside the bounded environment"), exception.getMessage());
        assertTrue(exception.getMessage().contains("[32, 0]"), exception.getMessage());
    }

    /** A start position outside a toroidal environment is led around its edges, and the organism runs from there. */
    @ParameterizedTest
    @CsvSource({"40, 0, 8, 0", "0, -1, 0, 31", "-33, 70, 31, 6"})
    void anOrganismStartsWhereItsPositionLiesAfterWrappingAroundAToroidalEnvironment(
            int x, int y, int wrappedX, int wrappedY) throws Exception {
        Path program = writeProgram("seti.evo", "SETI %DR0 DATA:1\n");
        Config config = placementConfig("TORUS", organism(program, x, y));

        OrganismState organism = firstRecordedTick(config).getOrganismsList().get(0);

        assertEquals(List.of(wrappedX, wrappedY), organism.getInitialPosition().getComponentsList());
    }

    @Test
    void constructor_shouldAcceptAnOrganismThatStartsWithAsMuchEnergyAsOneHolds() {
        Config config = createValidConfig().withValue("runtime.organism.max-energy", ConfigValueFactory.fromAnyRef(1000));

        assertEquals(1000, config.getConfigList("organisms").get(0).getInt("initial-energy"));
        assertDoesNotThrow(() -> new SimulationEngine("test-engine", config, TestBindings.of(resources)));
    }

    @Test
    void constructor_shouldRejectOrganismsWhoseCodeOverlaps() throws IOException {
        Path program = writeProgram("seti.evo", "SETI %DR0 DATA:1\n");
        Config config = placementConfig("TORUS", organism(program, 0, 0), organism(program, 1, 0));

        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class,
                () -> new SimulationEngine("test-engine", config, TestBindings.of(resources)));
        assertTrue(exception.getMessage().contains("organism 2 at [1, 0]"), exception.getMessage());
        assertTrue(exception.getMessage().contains("owned by organism 1"), exception.getMessage());
    }

    @Test
    void constructor_shouldAllowCodeOnTheEmptyCellsOfAnotherOrganism() throws IOException {
        Path nops = writeProgram("nops.evo", "NOP\nNOP\nNOP\n");
        Path seti = writeProgram("seti.evo", "SETI %DR0 DATA:1\n");
        Config config = placementConfig("TORUS", organism(nops, 0, 0), organism(seti, 0, 0));

        assertDoesNotThrow(() -> new SimulationEngine("test-engine", config, TestBindings.of(resources)));
    }

    @Test
    void constructor_shouldAcceptOrganismsOnSeparateCells() throws IOException {
        Path program = writeProgram("seti.evo", "SETI %DR0 DATA:1\n");
        Config config = placementConfig("TORUS", organism(program, 0, 0), organism(program, 0, 1));

        assertDoesNotThrow(() -> new SimulationEngine("test-engine", config, TestBindings.of(resources)));
    }

    // ============ Preprocessor Flags Tests ============

    private static final String FLAGGED_PROGRAM = """
            NOP
            .IFDEF EXTRA
            SETI %DR0 DATA:1
            .ENDDEF
            """;

    @Test
    void theProgramOfTwoEntriesWithFlagsThatChangeTheCodeIsRecordedTwice() throws Exception {
        Path program = writeProgram("flagged.evo", FLAGGED_PROGRAM);

        List<ProgramArtifact> programs = programsOf(
                organismWithDefines(program, Map.of("EXTRA", true)), organismWithDefines(program, Map.of()));

        assertEquals(2, programs.size());
        assertNotEquals(programs.get(0).getMachineCodeLayoutCount(), programs.get(1).getMachineCodeLayoutCount());
    }

    /**
     * A flag that changes no code still makes a variant of its own: the run keeps its artifacts
     * by program ID, and the artifact of one variant folds branches and notes flags the other
     * was not compiled with.
     */
    @Test
    void theProgramOfTwoEntriesWithFlagsThatDoNotChangeTheCodeIsRecordedTwice() throws Exception {
        Path program = writeProgram("flagged.evo", FLAGGED_PROGRAM);

        List<ProgramArtifact> programs = programsOf(
                organismWithDefines(program, Map.of("UNUSED", true)), organismWithDefines(program, Map.of()));

        assertEquals(2, programs.size());
        assertEquals(programs.get(0).getMachineCodeLayoutList(), programs.get(1).getMachineCodeLayoutList());
    }

    @Test
    void theProgramOfTwoEntriesWithEqualFlagsIsRecordedOnce() throws Exception {
        Path program = writeProgram("flagged.evo", FLAGGED_PROGRAM);

        assertEquals(1, programsOf(organismWithDefines(program, Map.of("EXTRA", 1)),
                organismWithDefines(program, Map.of("EXTRA", 1))).size());
    }

    @Test
    void flagNamesThatDifferOnlyInCaseAreEqual() throws Exception {
        Path program = writeProgram("flagged.evo", FLAGGED_PROGRAM);

        assertEquals(1, programsOf(organismWithDefines(program, Map.of("x", 1)),
                organismWithDefines(program, Map.of("X", 1))).size());
    }

    /**
     * A flag switched off is a decision about the flag that a flag the entry does not name lacks:
     * the program's default definition yields to it, so the two entries are two variants.
     */
    @Test
    void theProgramOfAnEntryWithAFalseFlagAndOfOneWithoutTheFlagIsRecordedTwice() throws Exception {
        Path program = writeProgram("flagged.evo", FLAGGED_PROGRAM);

        assertEquals(2, programsOf(organismWithDefines(program, Map.of("EXTRA", false)),
                organismWithDefines(program, Map.of())).size());
    }

    /** True sets a flag, an integer gives it a value, and false switches off the one the program sets by default. */
    @Test
    void aProgramIsCompiledWithTheFlagsOfItsEntry() throws Exception {
        Path program = writeProgram("flags.evo", """
                .DEFINE DEFAULT OFF
                .IFDEF AGGRESSIVE
                SETI %DR0 DATA:1
                .ENDDEF
                .IFDEF REDUNDANCY = 2
                SETI %DR0 DATA:2
                .ENDDEF
                .IFDEF OFF
                SETI %DR0 DATA:3
                .ENDDEF
                """);

        ProgramArtifact compiled = programsOf(
                organismWithDefines(program, Map.of("AGGRESSIVE", true, "REDUNDANCY", 2, "OFF", false))).get(0);

        assertEquals(Set.of(1, 2), dataIn(compiled));
    }

    /**
     * The quotation marks make a name with a dot the name of one flag, which the compiler then refuses as
     * a whole; without them it is a block in the block, which is no value of a flag.
     */
    @Test
    void aFlagWhoseNameInQuotationMarksHoldsADotIsOneFlag() throws IOException {
        Path program = writeProgram("flagged.evo", FLAGGED_PROGRAM);
        Config quoted = placementConfig("TORUS", organismWithDefines(program, flags("\"dotted.name\" = 4")));
        Config unquoted = placementConfig("TORUS", organismWithDefines(program, flags("dotted.name = 4")));

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> new SimulationEngine("test-engine", quoted, TestBindings.of(resources)));
        assertTrue(refused.getCause().getMessage().contains("Configured flag 'DOTTED.NAME' is not a valid name"),
                refused.getCause().getMessage());
        InvalidConfigurationException noFlag = assertThrows(InvalidConfigurationException.class,
                () -> new SimulationEngine("test-engine", unquoted, TestBindings.of(resources)));
        assertEquals("organisms[0]: setting 'defines.dotted' must be true, false or an integer, but was {\"name\":4}",
                noFlag.getMessage());
    }

    /** An entry with a flag set to null is the entry without the flag, and not one that switches it off. */
    @Test
    void aFlagSetToNullIsNotThere() throws Exception {
        Path program = writeProgram("flagged.evo", FLAGGED_PROGRAM);

        assertEquals(1, programsOf(organismWithDefines(program, flags("UNSET = null")),
                organismWithDefines(program, Map.of())).size());
    }

    /** The flags as a configuration file states them. */
    private static Map<String, Object> flags(String defines) {
        return ConfigFactory.parseString(defines).root().unwrapped();
    }

    @Test
    void constructor_shouldPlaceOrganismsOfOneProgramWithDifferentFlags() throws IOException {
        Path program = writeProgram("flagged.evo", FLAGGED_PROGRAM);
        Config config = placementConfig("TORUS",
                organismWithDefines(program, Map.of("EXTRA", true)),
                organism(program, 0, 5));

        assertDoesNotThrow(() -> new SimulationEngine("test-engine", config, TestBindings.of(resources)));
    }

    // ============ Configured Values Tests ============

    private static final String VALUED_PROGRAM = """
            .REQUIRE VALUE STEPS DATA:10
            SETI %DR0 STEPS
            """;

    @Test
    void theProgramOfTwoEntriesWithDifferentValuesIsRecordedOnceWithEachValue() throws Exception {
        Path program = writeProgram("valued.evo", VALUED_PROGRAM);

        List<ProgramArtifact> programs = programsOf(organismWithValues(program, Map.of("STEPS", "DATA:20")),
                organismWithValues(program, Map.of("STEPS", "DATA:30")));

        assertEquals(Set.of(Set.of(20), Set.of(30)), Set.copyOf(programs.stream().map(SimulationEngineTest::dataIn).toList()));
    }

    @Test
    void theProgramOfTwoEntriesWithEqualValuesIsRecordedOnce() throws Exception {
        Path program = writeProgram("valued.evo", VALUED_PROGRAM);

        assertEquals(1, programsOf(organismWithValues(program, Map.of("STEPS", "DATA:20")),
                organismWithValues(program, Map.of("STEPS", "DATA:20"))).size());
    }

    @Test
    void theTextOfAValueReachesTheProgramAsItStands() throws Exception {
        Path program = writeProgram("vector.evo", """
                .REQUIRE VALUE LIMIT 0|1
                SETV %DR0 LIMIT
                """);

        assertEquals(Map.of("LIMIT", "1|0"),
                programsOf(organismWithValues(program, Map.of("LIMIT", "1|0"))).get(0).getConstantValuesMap());
    }

    /** A path that names a prefix begins at the source root with that prefix, every other path at the one without. */
    @Test
    void aPathWithThePrefixOfASourceRootBeginsAtThatRoot() throws Exception {
        Files.writeString(Files.createDirectories(tempDir.resolve("ancestors")).resolve("main.evo"),
                ".IMPORT \"LIB:walk.evo\" AS WALK\nNOP\n");
        Files.writeString(Files.createDirectories(tempDir.resolve("lib")).resolve("walk.evo"),
                "EXPORT .PROC STEP\n  SETI %DR0 DATA:3\n  RET\n.ENDPROC\n");
        Config roots = ConfigFactory.parseString("compiler.source-roots = [{ path = ancestors }, { path = lib, prefix = LIB }]")
                .withValue("compiler.base-directory", ConfigValueFactory.fromAnyRef(tempDir.toString()));
        Config config = roots.withFallback(placementConfig("TORUS", organism(Path.of("main.evo"), 0, 0)));

        assertEquals(Set.of(3), dataIn(recordedMetadata(config).getPrograms(0)));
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
                        "initial-energy", 1000, "placement", Map.of("positions", List.of(0, 0))))));

        assertDoesNotThrow(() -> new SimulationEngine("test-engine", config, TestBindings.of(resources)));
    }

    /** The programs recorded with a run of the given organisms, each moved to a separate row. */
    @SafeVarargs
    private List<ProgramArtifact> programsOf(Map<String, Object>... organisms) throws Exception {
        List<Map<String, Object>> placed = new ArrayList<>();
        for (Map<String, Object> organism : organisms) {
            Map<String, Object> moved = new HashMap<>(organism);
            moved.put("placement", Map.of("positions", List.of(0, 5 * placed.size())));
            placed.add(moved);
        }
        return recordedMetadata(placementConfig("TORUS").withValue("organisms", ConfigValueFactory.fromAnyRef(placed)))
                .getProgramsList();
    }

    /** Runs an engine until it has recorded the metadata of its run. */
    private SimulationMetadata recordedMetadata(Config config) throws InterruptedException {
        SimulationEngine engine = new SimulationEngine("test-engine", config, TestBindings.of(resources));
        ArgumentCaptor<SimulationMetadata> metadata = ArgumentCaptor.forClass(SimulationMetadata.class);

        engine.start();
        verify(mockMetadataOutput, timeout(5000)).put(metadata.capture());
        engine.stop();
        return metadata.getValue();
    }

    /** The values of the DATA molecules in the code of a program. */
    private static Set<Integer> dataIn(ProgramArtifact program) {
        return program.getMachineCodeLayoutList().stream().map(mapping -> Molecule.fromInt(mapping.getInstruction()))
                .filter(molecule -> molecule.type() == org.evochora.runtime.Config.TYPE_DATA)
                .map(Molecule::value).collect(Collectors.toSet());
    }

    private static Map<String, Object> organismWithValues(Path program, Map<String, Object> values) {
        return Map.of("program", program.toString(), "initial-energy", 1000,
                "placement", Map.of("positions", List.of(0, 0)), "values", values);
    }

    private static Map<String, Object> organismWithDefines(Path program, Map<String, Object> defines) {
        return Map.of("program", program.toString(), "initial-energy", 1000,
                "placement", Map.of("positions", List.of(0, 0)), "defines", defines);
    }

    private Path writeProgram(String fileName, String source) throws IOException {
        Path program = tempDir.resolve(fileName);
        Files.writeString(program, source);
        return program;
    }

    private static Map<String, Object> organism(Path program, int x, int y) {
        return Map.of("program", program.toString(), "initial-energy", 1000,
                "placement", Map.of("positions", List.of(x, y)));
    }

    @SafeVarargs
    private Config placementConfig(String topology, Map<String, Object>... organisms) {
        return createValidConfig()
                .withValue("environment.shape", ConfigValueFactory.fromAnyRef(List.of(32, 32)))
                .withValue("environment.topology", ConfigValueFactory.fromAnyRef(topology))
                .withValue("organisms", ConfigValueFactory.fromAnyRef(List.of(organisms)));
    }

    // ============ Recorded Run Tests ============

    @Test
    void theSeedOfTheSettingsIsTheSeedOfTheRun() throws Exception {
        assertEquals(42L, recordedMetadata(createValidConfig()
                .withValue("seed", ConfigValueFactory.fromAnyRef(42L))).getInitialSeed());
    }

    /** What the settings say about the recording and the world is what the memory of the run is estimated with. */
    @Test
    void theRecordingAndTheWorldOfTheSettingsAreTheParametersOfTheMemoryEstimate() {
        Config config = ConfigFactory.parseString("""
                sampling-interval = 2, accumulated-delta-interval = 3, snapshot-interval = 4, chunk-interval = 5
                environment.shape = [64, 96]
                memory-estimate {
                  organism-density-factor = 0.001, cell-occupancy = 0.25, cell-changes-per-organism-tick = 0.75
                  avg-call-stack-depth = 3, avg-persistent-state-procedures = 4, avg-data-stack-depth = 5
                  avg-location-stack-depth = 6, generation-ticks = 7, max-cells-per-organism = 8
                }
                """).withFallback(createValidConfig());

        SimulationParameters parameters = new SimulationEngine("test-engine", config, TestBindings.of(resources)).getMemoryEstimationParameters();

        assertEquals(List.of(2, 3, 4, 5), List.of(parameters.samplingInterval(), parameters.accumulatedDeltaInterval(),
                parameters.snapshotInterval(), parameters.chunkInterval()));
        assertArrayEquals(new int[]{64, 96}, parameters.environmentShape());
        assertEquals(new EstimateAssumptions(0.001, 0.25, 0.75, 3, 4, 5, 6, 7, 8), parameters.assumptions());
    }

    /**
     * A run holds the organisms in the order of the settings, each at its position and with its energy: two
     * organisms of one program have paid the same for the same instruction, so their energies differ
     * by what the settings gave them.
     */
    @Test
    void theOrganismsOfTheSettingsStartAtTheirPositionsWithTheirEnergy() throws Exception {
        Config config = createValidConfig().withValue("organisms", ConfigValueFactory.fromAnyRef(List.of(
                Map.of("program", programFile.toString(), "initial-energy", 1000, "placement", Map.of("positions", List.of(5, 6))),
                Map.of("program", programFile.toString(), "initial-energy", 1700, "placement", Map.of("positions", List.of(7, 20))))));

        List<OrganismState> organisms = firstRecordedTick(config).getOrganismsList();

        assertEquals(List.of(List.of(5, 6), List.of(7, 20)),
                organisms.stream().map(organism -> organism.getInitialPosition().getComponentsList()).toList());
        assertEquals(700, organisms.get(1).getEnergy() - organisms.get(0).getEnergy());
    }

    /** The plugins of a run are those the order names, in its order; an entry it does not name is not built. */
    @Test
    void thePluginsOfTheRunAreThoseTheOrderNamesInItsOrder() throws Exception {
        Config config = ConfigFactory.parseString("""
                plugins {
                  first { class-name = "org.evochora.runtime.worldgen.DecayOnDeath", settings { replacement = "CODE:0" } }
                  idle { class-name = "a.Plugin", settings {} }
                  second { class-name = "org.evochora.runtime.worldgen.DecayOnDeath", settings { replacement = "CODE:0" } }
                }
                plugin-order = [second, first]
                """).withFallback(createValidConfig());

        assertEquals(List.of("second", "first"),
                firstRecordedTick(config).getPluginStatesList().stream().map(PluginState::getName).toList());
    }

    /** The engine pauses at the least of the ticks, in whatever order they stand. */
    @Test
    void theEnginePausesItselfAtTheTicksOfTheSettings() {
        Config config = createValidConfig().withValue("pause-ticks", ConfigValueFactory.fromAnyRef(List.of(30L, 3L)));
        SimulationEngine engine = new SimulationEngine("test-engine", config, TestBindings.of(resources));

        engine.start();
        await().atMost(5, TimeUnit.SECONDS).until(() -> engine.getCurrentState() == AbstractService.State.PAUSED);

        assertEquals(3L, engine.getMetrics().get("current_tick").longValue());
        engine.stop();
    }

    /** Runs an engine that puts every tick into a separate chunk until it has recorded the first. */
    private TickData firstRecordedTick(Config config) throws InterruptedException {
        SimulationEngine engine = new SimulationEngine("test-engine", ConfigFactory.parseString(
                "accumulated-delta-interval = 1, snapshot-interval = 1, chunk-interval = 1").withFallback(config), TestBindings.of(resources));
        ArgumentCaptor<TickDataChunk> chunks = ArgumentCaptor.forClass(TickDataChunk.class);

        engine.start();
        verify(mockTickDataOutput, timeout(5000).atLeastOnce()).put(chunks.capture());
        engine.stop();
        return chunks.getAllValues().get(0).getSnapshot();
    }

    // ============ Metrics Tests ============

    @Test
    void getMetrics_shouldReturnInitialMetrics() {
        Config config = createValidConfig();
        SimulationEngine engine = new SimulationEngine("test-engine", config, TestBindings.of(resources));
        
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
                        Map.of("program", programFile.toString(), "initial-energy", 1000,
                               "placement", Map.of("positions", List.of(2, 2))),
                        Map.of("program", programFile.toString(), "initial-energy", 500,
                               "placement", Map.of("positions", List.of(7, 7))),
                        Map.of("program", programFile.toString(), "initial-energy", 750,
                               "placement", Map.of("positions", List.of(5, 5)))
                ))
        );
        SimulationEngine engine = new SimulationEngine("test-engine", config, TestBindings.of(resources));
        
        Map<String, Number> metrics = engine.getMetrics();
        
        assertEquals(3L, metrics.get("organisms_total").longValue());
        assertEquals(3L, metrics.get("organisms_alive").longValue());
    }

    // ============ Health and Error Management Tests ============

    @Test
    void isHealthy_shouldReturnTrueInitially() {
        Config config = createValidConfig();
        SimulationEngine engine = new SimulationEngine("test-engine", config, TestBindings.of(resources));
        
        assertTrue(engine.isHealthy());
    }

    @Test
    void getErrors_shouldReturnEmptyListInitially() {
        Config config = createValidConfig();
        SimulationEngine engine = new SimulationEngine("test-engine", config, TestBindings.of(resources));
        
        assertTrue(engine.getErrors().isEmpty());
    }

    @Test
    void clearErrors_shouldNotThrow() {
        Config config = createValidConfig();
        SimulationEngine engine = new SimulationEngine("test-engine", config, TestBindings.of(resources));
        
        assertDoesNotThrow(engine::clearErrors);
    }

    // ============ State Management Tests ============

    @Test
    void getCurrentState_shouldReturnStoppedInitially() {
        Config config = createValidConfig();
        SimulationEngine engine = new SimulationEngine("test-engine", config, TestBindings.of(resources));
        
        assertEquals(AbstractService.State.STOPPED, engine.getCurrentState());
    }
}
