package org.evochora.runtime.worldgen;

import org.evochora.runtime.Config;
import org.evochora.runtime.Simulation;
import org.evochora.runtime.internal.services.SeededRandomProvider;
import org.evochora.runtime.isa.Instruction;
import org.evochora.runtime.isa.Instruction.OperandSource;
import org.evochora.runtime.isa.RegisterBank;
import org.evochora.runtime.model.Environment;
import org.evochora.runtime.model.Molecule;
import org.evochora.runtime.model.MutationRecord;
import org.evochora.runtime.model.Organism;
import org.evochora.runtime.spi.IRandomProvider;
import org.evochora.runtime.thermodynamics.ThermodynamicPolicyManager;
import org.evochora.test.utils.EnvironmentTestUtils;
import org.evochora.test.utils.SimulationTestUtils;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.ConfigFactory;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link GeneInstructionInsertionPlugin}.
 * <p>
 * Tests use realistic genome layouts: boundary CODE molecules owned by the child
 * define scan line extent, with naturally empty (moleculeInt == 0, owner == 0) cells
 * between them providing empty stretches for mutation insertion.
 */
@Tag("unit")
class GeneInstructionInsertionPluginTest {

    private Simulation simulation;
    private Environment environment;
    private Organism child;

    private static final int LABEL_HASH_A = 11111;

    /** Left boundary x-coordinate for the standard scan line. */
    private static final int LEFT = 2;
    /**
     * Right boundary x-coordinate for the standard scan line. The two boundaries must span at
     * most half the 32-cell axis: beyond that the plugin takes the arc wrapping around the world
     * edge as the body, and the empty stretch between them would count as outside.
     */
    private static final int RIGHT = 16;
    /** Y-coordinate for the standard scan line. */
    private static final int Y = 5;

    @BeforeAll
    static void initInstructions() {
        Instruction.init();
    }

    @BeforeEach
    void setUp() {
        environment = EnvironmentTestUtils.createEnvironment(new int[]{32, 32}, true);

        String thermoConfigStr = """
            default {
              class-name = "org.evochora.runtime.thermodynamics.impl.UniversalThermodynamicPolicy"
              settings {
                base-energy = 1
                base-entropy = 1
              }
            }
            overrides {
              instructions {}
              families {}
            }
            """;
        ThermodynamicPolicyManager policyManager = new ThermodynamicPolicyManager(
                ConfigFactory.parseString(thermoConfigStr));

        com.typesafe.config.Config organismConfig = SimulationTestUtils.organismConfig();

        simulation = new Simulation(environment, policyManager, organismConfig, 1);

        Organism parent = Organism.create(simulation, new int[]{0, 0}, 10000);
        simulation.addOrganism(parent);

        child = Organism.restore(2, 9)
                .parentId(parent.getId())
                .ip(new int[]{0, 0})
                .dv(new int[]{1, 0})
                .initialPosition(new int[]{0, 0})
                .energy(5000)
                .build(simulation);
        simulation.addOrganism(child);
    }

    /**
     * Creates a scan line at the given y coordinate with empty stretch between boundary cells.
     * Places CODE molecules at leftX and rightX, owned by the child.
     * Cells between leftX+1 and rightX-1 are naturally empty (moleculeInt == 0).
     */
    private void createScanLine(int leftX, int rightX, int y) {
        placeCode(leftX, y);
        placeCode(rightX, y);
    }

    /**
     * Clears the empty stretch between boundary cells, resetting to empty/unowned state.
     * Used in multi-iteration tests to reset between calls.
     */
    private void clearEmptyStretch(int leftX, int rightX, int y) {
        Molecule empty = new Molecule(Config.TYPE_CODE, 0);
        for (int x = leftX + 1; x < rightX; x++) {
            environment.setMolecule(empty, 0, new int[]{x, y});
        }
    }

    /**
     * Places a LABEL molecule at the given position, owned by the child.
     */
    private void placeLabel(int x, int y, int hash) {
        environment.setMolecule(new Molecule(Config.TYPE_LABEL, hash), child.getId(), new int[]{x, y});
    }

    /**
     * Places a CODE molecule (non-NOP) at the given position, owned by the child.
     */
    private void placeCode(int x, int y) {
        environment.setMolecule(new Molecule(Config.TYPE_CODE, 42), child.getId(), new int[]{x, y});
    }

    /** The arguments of SETI, a register and a literal. */
    private static final String SETI_ARGS = "register { range = [0, 7] }, data { range = [0, 255] }";

    /** Settings under which every newborn receives a SETI. */
    private static String setiSettings() {
        return InsertionSettings.of(1.0, SETI_ARGS, "SETI");
    }

    /** Settings under which every newborn receives an ADDR, which takes two registers. */
    private static String addrSettings() {
        return InsertionSettings.of(1.0, "register { range = [0, 7] }", "ADDR");
    }

    private static GeneInstructionInsertionPlugin insertion(IRandomProvider rng, String settings) {
        return new GeneInstructionInsertionPlugin(rng, ConfigFactory.parseString(settings));
    }

    @Test
    void insertsInstructionIntoEmptyStretch() {
        createScanLine(LEFT, RIGHT, Y);

        IRandomProvider rng = new SeededRandomProvider(42L);
        GeneInstructionInsertionPlugin plugin = insertion(rng, setiSettings());
        TestBirth.run(plugin::onBirth, child, environment);

        // At least one cell in the empty stretch should now be non-empty
        boolean foundNonEmpty = false;
        for (int x = LEFT + 1; x < RIGHT; x++) {
            if (!environment.getMolecule(x, Y).isEmpty()) {
                foundNonEmpty = true;
                break;
            }
        }
        assertThat(foundNonEmpty).as("Instruction chain should be inserted into empty stretch").isTrue();
    }

    /**
     * An inserted NOP is the empty cell, and the empty cell has no owner: the insertion changes
     * nothing, so the cells of the empty stretch stay empty and unowned and no record is left.
     */
    @Test
    void anInsertedNopChangesNothingAndLeavesNoRecord() {
        createScanLine(LEFT, RIGHT, Y);

        GeneInstructionInsertionPlugin plugin = insertion(new SeededRandomProvider(42L), InsertionSettings.of(1.0, "", "NOP"));
        TestBirth.run(plugin::onBirth, child, environment);

        assertThat(child.getBirthMutations()).isNull();
        for (int x = LEFT + 1; x < RIGHT; x++) {
            assertThat(environment.getMolecule(x, Y).isEmpty()).as("cell %d", x).isTrue();
            assertThat(environment.getOwnerId(x, Y)).as("owner of cell %d", x).isZero();
        }
    }

    @Test
    void instructionHasCorrectMoleculeTypes() {
        // SETI has operands: REGISTER, IMMEDIATE -> chain = [CODE, REGISTER, DATA]
        createScanLine(LEFT, RIGHT, Y);

        IRandomProvider rng = new SeededRandomProvider(42L);
        GeneInstructionInsertionPlugin plugin = insertion(rng, setiSettings());
        TestBirth.run(plugin::onBirth, child, environment);

        // Find the inserted chain: a CODE molecule followed by REGISTER and DATA
        int chainStart = -1;
        for (int x = LEFT + 1; x < RIGHT; x++) {
            Molecule mol = environment.getMolecule(x, Y);
            if (mol.type() == Config.TYPE_CODE && mol.value() != 0) {
                chainStart = x;
                break;
            }
        }
        assertThat(chainStart).as("Should find a CODE opcode molecule").isGreaterThan(LEFT);

        // Verify the chain: CODE, REGISTER, DATA
        assertThat(environment.getMolecule(chainStart, Y).type()).isEqualTo(Config.TYPE_CODE);
        assertThat(environment.getMolecule(chainStart + 1, Y).type()).isEqualTo(Config.TYPE_REGISTER);
        assertThat(environment.getMolecule(chainStart + 2, Y).type()).isEqualTo(Config.TYPE_DATA);
    }

    @Test
    void respectsRegisterBankConfig() {
        createScanLine(LEFT, RIGHT, Y);

        // Run many times, check DR bank values are 0-7
        for (int seed = 0; seed < 50; seed++) {
            clearEmptyStretch(LEFT, RIGHT, Y);

            IRandomProvider rng = new SeededRandomProvider(seed);
            GeneInstructionInsertionPlugin plugin = insertion(rng, addrSettings());
            TestBirth.run(plugin::onBirth, child, environment);

            // Find REGISTER molecules
            for (int x = LEFT + 1; x < RIGHT; x++) {
                Molecule mol = environment.getMolecule(x, Y);
                if (mol.type() == Config.TYPE_REGISTER) {
                    assertThat(mol.value()).as("DR bank register should be 0-7 (seed=%d)", seed).isBetween(0, 7);
                }
            }
        }
    }

    @Test
    void respectsDataRange() {
        createScanLine(LEFT, RIGHT, Y);

        String settings = InsertionSettings.of(1.0, "register { range = [0, 7] }, data { range = [10, 50] }", "SETI");

        for (int seed = 0; seed < 50; seed++) {
            clearEmptyStretch(LEFT, RIGHT, Y);

            IRandomProvider rng = new SeededRandomProvider(seed);
            GeneInstructionInsertionPlugin plugin = insertion(rng, settings);
            TestBirth.run(plugin::onBirth, child, environment);

            for (int x = LEFT + 1; x < RIGHT; x++) {
                Molecule mol = environment.getMolecule(x, Y);
                if (mol.type() == Config.TYPE_DATA) {
                    assertThat(mol.value()).as("DATA value should be in [10, 50] (seed=%d)", seed).isBetween(10, 50);
                }
            }
        }
    }

    @Test
    void labelRefUsesExistingHash() {
        // Place a label as the left boundary of the scan line
        placeLabel(LEFT, Y, LABEL_HASH_A);
        placeCode(RIGHT, Y);

        Integer jmpiId = Instruction.getInstructionIdByName("JMPI");
        assertThat(jmpiId).isNotNull();

        String settings = InsertionSettings.of(1.0, "label-ref = \"existing\"", "JMPI");

        IRandomProvider rng = new SeededRandomProvider(42L);
        GeneInstructionInsertionPlugin plugin = insertion(rng, settings);
        TestBirth.run(plugin::onBirth, child, environment);

        // Find the LABELREF molecule
        boolean foundLabelRef = false;
        for (int x = LEFT + 1; x < RIGHT; x++) {
            Molecule mol = environment.getMolecule(x, Y);
            if (mol.type() == Config.TYPE_LABELREF) {
                assertThat(mol.value()).as("LABELREF should use existing label hash").isEqualTo(LABEL_HASH_A);
                foundLabelRef = true;
            }
        }
        assertThat(foundLabelRef).as("Should insert a LABELREF molecule").isTrue();
    }

    @Test
    void skipsWhenNoEmptyStretch() {
        // Fill entire scan line with non-empty code (no empty stretches)
        for (int x = 0; x < 25; x++) {
            placeCode(x, Y);
        }

        IRandomProvider rng = new SeededRandomProvider(42L);
        GeneInstructionInsertionPlugin plugin = insertion(rng, setiSettings());
        // Should not throw
        TestBirth.run(plugin::onBirth, child, environment);

        // Everything should still be CODE:42
        for (int x = 0; x < 25; x++) {
            assertThat(environment.getMolecule(x, Y).value()).as("Cell (%d,%d) should be unchanged", x, Y).isEqualTo(42);
        }
    }

    @Test
    void zeroRateNeverMutates() {
        createScanLine(LEFT, RIGHT, Y);

        IRandomProvider rng = new SeededRandomProvider(42L);
        GeneInstructionInsertionPlugin plugin = insertion(rng, InsertionSettings.of(0.0, SETI_ARGS, "SETI"));
        TestBirth.run(plugin::onBirth, child, environment);

        // empty stretch should remain empty
        for (int x = LEFT + 1; x < RIGHT; x++) {
            assertThat(environment.getMolecule(x, Y).isEmpty()).as("Cell (%d,%d) should remain empty", x, Y).isTrue();
        }
    }

    @Test
    void vectorArgumentGeneratesUnitVector() {
        createScanLine(LEFT, RIGHT, Y);

        // SEKI (VECTOR) — one vector operand
        Integer sekiId = Instruction.getInstructionIdByName("SEKI");
        assertThat(sekiId).isNotNull();
        List<OperandSource> sources = Instruction.getOperandSourcesById(sekiId);
        assertThat(sources).contains(OperandSource.VECTOR);

        String settings = InsertionSettings.of(1.0, "vector = \"unit\"", "SEKI");

        IRandomProvider rng = new SeededRandomProvider(42L);
        GeneInstructionInsertionPlugin plugin = insertion(rng, settings);
        TestBirth.run(plugin::onBirth, child, environment);

        // Find the CODE molecule (opcode), then read the 2 DATA molecules after it (2D environment)
        int chainStart = -1;
        for (int x = LEFT + 1; x < RIGHT; x++) {
            Molecule mol = environment.getMolecule(x, Y);
            if (mol.type() == Config.TYPE_CODE && mol.value() != 0) {
                chainStart = x;
                break;
            }
        }
        assertThat(chainStart).as("Should find opcode").isGreaterThan(LEFT);

        // Read 2D vector (2 DATA molecules after the opcode)
        Molecule v0 = environment.getMolecule(chainStart + 1, Y);
        Molecule v1 = environment.getMolecule(chainStart + 2, Y);
        assertThat(v0.type()).isEqualTo(Config.TYPE_DATA);
        assertThat(v1.type()).isEqualTo(Config.TYPE_DATA);

        // Decode values (two's complement in VALUE_MASK range)
        int val0 = decodeSignedValue(v0.value());
        int val1 = decodeSignedValue(v1.value());

        // Unit vector: exactly one component is +/-1, the other is 0
        int absSum = Math.abs(val0) + Math.abs(val1);
        assertThat(absSum).as("Unit vector should have exactly one +/-1 component").isEqualTo(1);
    }

    @Test
    void locationRegisterGeneratesLrBankValues() {
        createScanLine(LEFT, RIGHT, Y);

        // DPLR uses LOCATION_REGISTER operand
        Integer dplrId = Instruction.getInstructionIdByName("DPLR");
        assertThat(dplrId).isNotNull();

        String settings = InsertionSettings.of(1.0, "location-register { range = [0, 3] }", "DPLR");

        for (int seed = 0; seed < 50; seed++) {
            clearEmptyStretch(LEFT, RIGHT, Y);

            IRandomProvider rng = new SeededRandomProvider(seed);
            GeneInstructionInsertionPlugin plugin = insertion(rng, settings);
            TestBirth.run(plugin::onBirth, child, environment);

            for (int x = LEFT + 1; x < RIGHT; x++) {
                Molecule mol = environment.getMolecule(x, Y);
                if (mol.type() == Config.TYPE_REGISTER) {
                    assertThat(mol.value())
                            .as("LR register value should be in [LR_BASE, LR_BASE+3] (seed=%d)", seed)
                            .isBetween(RegisterBank.LR.base, RegisterBank.LR.base + 3);
                }
            }
        }
    }

    @Test
    void chainLengthMatchesInstructionLength() {
        // ADDR has 2 REGISTER operands -> chain = [CODE, REGISTER, REGISTER] = 3
        createScanLine(LEFT, RIGHT, Y);

        IRandomProvider rng = new SeededRandomProvider(42L);
        GeneInstructionInsertionPlugin plugin = insertion(rng, addrSettings());
        TestBirth.run(plugin::onBirth, child, environment);

        // Count non-empty cells in the empty stretch
        int nonEmpty = 0;
        for (int x = LEFT + 1; x < RIGHT; x++) {
            if (!environment.getMolecule(x, Y).isEmpty()) {
                nonEmpty++;
            }
        }
        // ADDR: CODE + REGISTER + REGISTER = 3
        assertThat(nonEmpty).as("Chain should be exactly 3 molecules (CODE + 2 REGISTER)").isEqualTo(3);
    }

    @Test
    void isStateless() {
        IRandomProvider rng = new SeededRandomProvider(42L);
        GeneInstructionInsertionPlugin plugin = insertion(rng, setiSettings());

        byte[] state = plugin.saveState();
        assertThat(state).isEmpty();

        // loadState should not throw
        plugin.loadState(new byte[0]);
    }

    @Test
    void labelRefGeneratesRandomHashWhenNoLabels() {
        // Only CODE molecules, no labels — LABELREF should use random hash
        createScanLine(LEFT, RIGHT, Y);

        Integer jmpiId = Instruction.getInstructionIdByName("JMPI");
        assertThat(jmpiId).isNotNull();

        String settings = InsertionSettings.of(1.0, "label-ref = \"existing\"", "JMPI");

        IRandomProvider rng = new SeededRandomProvider(42L);
        GeneInstructionInsertionPlugin plugin = insertion(rng, settings);
        TestBirth.run(plugin::onBirth, child, environment);

        // A LABELREF should be placed with a random hash
        boolean foundLabelRef = false;
        for (int x = LEFT + 1; x < RIGHT; x++) {
            Molecule mol = environment.getMolecule(x, Y);
            if (mol.type() == Config.TYPE_LABELREF) {
                assertThat(Molecule.extractTypedValue(mol.toInt()))
                        .as("LABELREF hash should lie within the value field")
                        .isBetween(0, Config.VALUE_MASK);
                foundLabelRef = true;
            }
        }
        assertThat(foundLabelRef).as("Should insert a LABELREF molecule even without existing labels").isTrue();
    }

    @Test
    void labelRefRandomHashCanSetTheTopValueBit() {
        // Only CODE molecules, no labels — LABELREF uses a random hash across the whole value field
        createScanLine(LEFT, RIGHT, Y);

        Integer jmpiId = Instruction.getInstructionIdByName("JMPI");
        assertThat(jmpiId).isNotNull();

        String settings = InsertionSettings.of(1.0, "label-ref = \"existing\"", "JMPI");

        boolean foundTopBitSet = false;
        for (int seed = 0; seed < 50; seed++) {
            clearEmptyStretch(LEFT, RIGHT, Y);

            IRandomProvider rng = new SeededRandomProvider(seed);
            GeneInstructionInsertionPlugin plugin = insertion(rng, settings);
            TestBirth.run(plugin::onBirth, child, environment);

            for (int x = LEFT + 1; x < RIGHT; x++) {
                Molecule mol = environment.getMolecule(x, Y);
                if (mol.type() == Config.TYPE_LABELREF) {
                    int hash = Molecule.extractTypedValue(mol.toInt());
                    if ((hash & (1 << (Config.VALUE_BITS - 1))) != 0) {
                        foundTopBitSet = true;
                    }
                }
            }
        }
        assertThat(foundTopBitSet)
                .as("At least one invented LABELREF hash should set the value field's top bit")
                .isTrue();
    }

    @Test
    void insertsIntoInteriorEmptyStretchWhenWrapping() {
        // Organism wraps around the x=0/31 edge of the 32-wide world.
        // Owned cells at x=0, x=5, x=25, x=31 define a wrapping scan line at y=Y.
        // Shortest arc: x=25→26→...→31→0→...→5. Interior empty stretches: x=26..30 and x=1..4.
        // External space: x=6..24 (must remain empty).
        placeCode(0, Y);
        placeCode(5, Y);
        placeCode(25, Y);
        placeCode(31, Y);

        IRandomProvider rng = new SeededRandomProvider(42L);
        GeneInstructionInsertionPlugin plugin = insertion(rng, setiSettings());
        TestBirth.run(plugin::onBirth, child, environment);

        // External space must remain empty
        for (int x = 6; x <= 24; x++) {
            assertThat(environment.getMolecule(x, Y).isEmpty())
                    .as("External cell (%d,%d) should remain empty", x, Y)
                    .isTrue();
        }

        // Chain should be placed somewhere in the interior empty stretch
        boolean foundChain = false;
        for (int x : new int[]{26, 27, 28, 29, 30, 1, 2, 3, 4}) {
            if (!environment.getMolecule(x, Y).isEmpty()) {
                foundChain = true;
                break;
            }
        }
        assertThat(foundChain).as("Chain should be placed in interior empty stretch").isTrue();
    }

    @Test
    void insertsIntoEmptyStretchAtTheWorldEdgeOfASmallWrappingBody() {
        // A small body crossing the x=0/31 edge with its empty stretch exactly at the edge:
        // CODE at x=27,28,29 and x=2,3; the interior empty stretch is x=30,31,0,1.
        // The raw span 2..29 is shorter than the axis, yet the shortest arc wraps.
        // External space: x=4..26 (must remain empty).
        placeCode(27, Y);
        placeCode(28, Y);
        placeCode(29, Y);
        placeCode(2, Y);
        placeCode(3, Y);

        IRandomProvider rng = new SeededRandomProvider(42L);
        GeneInstructionInsertionPlugin plugin = insertion(rng, setiSettings());
        TestBirth.run(plugin::onBirth, child, environment);

        for (int x = 4; x <= 26; x++) {
            assertThat(environment.getMolecule(x, Y).isEmpty())
                    .as("External cell (%d,%d) should remain empty", x, Y)
                    .isTrue();
        }
        boolean foundChain = false;
        for (int x : new int[]{30, 31, 0, 1}) {
            if (!environment.getMolecule(x, Y).isEmpty()) {
                foundChain = true;
                break;
            }
        }
        assertThat(foundChain).as("Chain should be placed in the empty stretch at the world edge").isTrue();
    }

    @Test
    void negativeDvPlacesChainWithinEmptyStretch() {
        // Child with DV=(-1, 0). Boundaries at x=10 and x=14, empty stretch x=11,12,13.
        // Without the negative-DV fix, the chain would overwrite x=10 (the boundary).
        Organism negChild = Organism.restore(3, 9)
                .parentId(1)
                .ip(new int[]{0, 0})
                .dv(new int[]{-1, 0})
                .initialPosition(new int[]{0, 0})
                .energy(5000)
                .build(simulation);
        simulation.addOrganism(negChild);

        int negId = negChild.getId();
        environment.setMolecule(new Molecule(Config.TYPE_CODE, 42), negId, new int[]{10, Y});
        environment.setMolecule(new Molecule(Config.TYPE_CODE, 42), negId, new int[]{14, Y});

        IRandomProvider rng = new SeededRandomProvider(42L);
        GeneInstructionInsertionPlugin plugin = insertion(rng, setiSettings());
        TestBirth.run(plugin::onBirth, negChild, environment);

        // Boundaries must be preserved
        assertThat(environment.getMolecule(10, Y).value())
                .as("Left boundary should be preserved").isEqualTo(42);
        assertThat(environment.getMolecule(14, Y).value())
                .as("Right boundary should be preserved").isEqualTo(42);

        // Chain should be placed within the empty stretch (x=11..13)
        boolean foundChain = false;
        for (int x = 11; x <= 13; x++) {
            if (!environment.getMolecule(x, Y).isEmpty()) {
                foundChain = true;
                break;
            }
        }
        assertThat(foundChain).as("Chain should be placed in empty stretch").isTrue();

        // Nothing outside scan line extent
        for (int x = 0; x < 10; x++) {
            assertThat(environment.getMolecule(x, Y).isEmpty())
                    .as("Cell (%d,%d) outside scan line should be empty", x, Y).isTrue();
        }
        for (int x = 15; x < 30; x++) {
            assertThat(environment.getMolecule(x, Y).isEmpty())
                    .as("Cell (%d,%d) outside scan line should be empty", x, Y).isTrue();
        }
    }

    // ---- Mutation record tests ----

    /** The flat index the environment persists the cell at the given coordinate by. */
    private int flatIndex(int x, int y) {
        return environment.getProperties().toFlatIndex(new int[]{x, y});
    }

    @Test
    void aPlacedInstructionChainIsRecordedInPlacementOrder() {
        // The empty stretch between the two boundary cells is the only one, so the chain of three
        // molecules starts right behind the left boundary
        createScanLine(LEFT, RIGHT, Y);

        IRandomProvider rng = new SeededRandomProvider(42L);
        GeneInstructionInsertionPlugin plugin = insertion(rng, setiSettings());
        TestBirth.run(plugin::onBirth, child, environment);

        List<MutationRecord> records = child.getBirthMutations();
        assertThat(records).hasSize(1);
        MutationRecord record = records.get(0);
        assertThat(record.cells()).containsExactly(
                flatIndex(LEFT + 1, Y), flatIndex(LEFT + 2, Y), flatIndex(LEFT + 3, Y));
        assertThat(record.oldValues()).containsExactly(0, 0, 0);
        assertThat(record.newValues()).containsExactly(
                environment.getMolecule(LEFT + 1, Y).toInt(),
                environment.getMolecule(LEFT + 2, Y).toInt(),
                environment.getMolecule(LEFT + 3, Y).toInt());
        assertThat(record.params()).isEmpty();
        assertThat(record.dv()).isEqualTo(child.getDv());
    }

    @Test
    void aBodyWithoutAnEmptyStretchRecordsNothing() {
        for (int x = 0; x < 25; x++) {
            placeCode(x, Y);
        }

        IRandomProvider rng = new SeededRandomProvider(42L);
        GeneInstructionInsertionPlugin plugin = insertion(rng, setiSettings());
        TestBirth.run(plugin::onBirth, child, environment);

        assertThat(child.getBirthMutations()).isNull();
    }

    /**
     * Decodes a VALUE_MASK-encoded signed value (two's complement).
     */
    private static int decodeSignedValue(int encoded) {
        if (encoded > (Config.VALUE_MASK >> 1)) {
            return encoded - (Config.VALUE_MASK + 1);
        }
        return encoded;
    }

    /** An instruction that needs an argument no setting describes is not placed. */
    @Test
    void anInstructionWithoutOneOfItsArgumentsIsNotPlaced() {
        createScanLine(LEFT, RIGHT, Y);

        GeneInstructionInsertionPlugin plugin = insertion(new SeededRandomProvider(42L),
                InsertionSettings.of(1.0, "register { range = [0, 7] }", "SETI"));
        TestBirth.run(plugin::onBirth, child, environment);

        assertThat(child.getBirthMutations()).isNull();
        for (int x = LEFT + 1; x < RIGHT; x++) {
            assertThat(environment.getMolecule(x, Y).isEmpty()).as("cell %d", x).isTrue();
        }
    }
}
