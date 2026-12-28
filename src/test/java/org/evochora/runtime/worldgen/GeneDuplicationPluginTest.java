package org.evochora.runtime.worldgen;

import org.evochora.runtime.Config;
import org.evochora.runtime.Simulation;
import org.evochora.runtime.internal.services.SeededRandomProvider;
import org.evochora.runtime.isa.Instruction;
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
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link GeneDuplicationPlugin}.
 */
@Tag("unit")
class GeneDuplicationPluginTest {

    private Simulation simulation;
    private Environment environment;

    /** The child organism that was just born. */
    private Organism child;

    /** ADDR opcode: two register operands, so an ADDR instruction occupies three cells. */
    private static int ADDR_OPCODE;

    /** SETV opcode: a register and a vector operand, so it occupies four cells in a 2D world. */
    private static int SETV_OPCODE;

    /** JMPI opcode: one label operand, so a jump occupies two cells. */
    private static int JMPI_OPCODE;

    /** RET opcode: no operand, one cell. */
    private static int RET_OPCODE;

    /** IFI opcode, a conditional: a register and an immediate operand, three cells. */
    private static int IFI_OPCODE;

    /** The value every label of the block tests carries. */
    private static final int BLOCK_LABEL_VALUE = 12345;

    @BeforeAll
    static void initInstructions() {
        Instruction.init();
        ADDR_OPCODE = Instruction.getInstructionIdByName("ADDR");
        SETV_OPCODE = Instruction.getInstructionIdByName("SETV");
        JMPI_OPCODE = Instruction.getInstructionIdByName("JMPI");
        RET_OPCODE = Instruction.getInstructionIdByName("RET");
        IFI_OPCODE = Instruction.getInstructionIdByName("IFI");
    }

    @BeforeEach
    void setUp() {
        // 32x32 toroidal environment
        environment = EnvironmentTestUtils.createEnvironment(new int[]{32, 32}, true);

        // Minimal thermodynamic config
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

        // Create parent organism (born at tick 0, no parent)
        Organism parent = Organism.create(simulation, new int[]{0, 0}, 10000);
        simulation.addOrganism(parent);

        // Create child organism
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
     * Places a row of molecules owned by the child at the given y coordinate.
     * Simulates a code row with a LABEL at position (labelX, y) and code elsewhere.
     */
    private void placeCodeRow(int y, int fromX, int toX, int labelX) {
        for (int x = fromX; x <= toX; x++) {
            Molecule mol;
            if (x == labelX) {
                mol = new Molecule(Config.TYPE_LABEL, 12345);
            } else {
                mol = new Molecule(Config.TYPE_CODE, 42); // some instruction
            }
            environment.setMolecule(mol, child.getId(), new int[]{x, y});
        }
    }

    /**
     * Places an empty row owned by the child (CODE:0 cells with ownership).
     * This simulates an empty code row between structure edges.
     */
    private void placeEmptyOwnedRow(int y, int fromX, int toX) {
        for (int x = fromX; x <= toX; x++) {
            environment.setMolecule(new Molecule(Config.TYPE_CODE, 0), child.getId(), new int[]{x, y});
        }
    }

    /** Builds the duplication plugin from its configuration. */
    private static GeneDuplicationPlugin duplication(IRandomProvider rng, double duplicationRate, int minNopSize) {
        return new GeneDuplicationPlugin(rng, ConfigFactory.parseMap(Map.of(
                "duplication-rate", duplicationRate, "min-nop-size", minNopSize)));
    }

    @Test
    void duplicatesCodeBlockIntoEmptyStretch() {
        // Code row at y=2: empty stretch from x=0..6, code from x=7..14 with a label at x=12, so that
        // the block from that label is short enough for either empty stretch
        placeEmptyOwnedRow(2, 0, 6); // empty stretch on same row as code
        placeCodeRow(2, 7, 14, 12);

        // Second scan line: entirely empty (another possible target)
        placeEmptyOwnedRow(4, 0, 14);

        IRandomProvider rng = new SeededRandomProvider(42L);
        GeneDuplicationPlugin plugin = duplication(rng, 1.0, 3);
        TestBirth.run(plugin::onBirth, child, environment);

        // Verify that some non-empty molecules were copied to an empty stretch
        // (either y=2 x=0..6 or y=4 x=0..14)
        int copiedCount = 0;
        for (int y : new int[]{2, 4}) {
            int endX = (y == 2) ? 6 : 14;
            for (int x = 0; x <= endX; x++) {
                Molecule mol = environment.getMolecule(x, y);
                if (!mol.isEmpty()) {
                    // Verify owner is the child
                    assertThat(environment.getOwnerId(x, y)).isEqualTo(child.getId());
                    copiedCount++;
                }
            }
        }
        assertThat(copiedCount).as("At least some molecules should be copied into an empty stretch").isGreaterThan(0);
    }

    @Test
    void skipsOrganismWithNoLabels() {
        // Code row WITHOUT any labels
        for (int x = 0; x <= 14; x++) {
            environment.setMolecule(new Molecule(Config.TYPE_CODE, 42), child.getId(), new int[]{x, 2});
        }
        placeEmptyOwnedRow(4, 0, 14);

        IRandomProvider rng = new SeededRandomProvider(42L);
        GeneDuplicationPlugin plugin = duplication(rng, 1.0, 3);
        TestBirth.run(plugin::onBirth, child, environment);

        // Empty row should remain empty
        for (int x = 0; x <= 14; x++) {
            assertThat(environment.getMolecule(x, 4).value()).isEqualTo(0);
        }
    }

    @Test
    void skipsWhenEmptyStretchTooSmall() {
        // Code row with label
        placeCodeRow(2, 0, 14, 5);

        // Row with only 2 empty cells (less than min-nop-size = 5)
        for (int x = 0; x <= 14; x++) {
            if (x >= 7 && x <= 8) {
                environment.setMolecule(new Molecule(Config.TYPE_CODE, 0), child.getId(), new int[]{x, 4});
            } else {
                environment.setMolecule(new Molecule(Config.TYPE_CODE, 42), child.getId(), new int[]{x, 4});
            }
        }

        IRandomProvider rng = new SeededRandomProvider(42L);
        GeneDuplicationPlugin plugin = duplication(rng, 1.0, 5); // min-nop-size = 5
        TestBirth.run(plugin::onBirth, child, environment);

        // The two empty cells should still be empty
        assertThat(environment.getMolecule(7, 4).isEmpty()).isTrue();
        assertThat(environment.getMolecule(8, 4).isEmpty()).isTrue();
    }

    @Test
    void zeroDuplicationRateNeverDuplicates() {
        placeCodeRow(2, 0, 14, 5);
        placeEmptyOwnedRow(4, 0, 14);

        IRandomProvider rng = new SeededRandomProvider(42L);
        GeneDuplicationPlugin plugin = duplication(rng, 0.0, 3); // rate=0
        TestBirth.run(plugin::onBirth, child, environment);

        // Empty row should remain empty
        for (int x = 0; x <= 14; x++) {
            assertThat(environment.getMolecule(x, 4).value()).isEqualTo(0);
        }
    }

    @Test
    void copiedMoleculesHaveCorrectOwner() {
        // Set up a scenario where duplication will definitely happen
        // One code row with label at x=0, one completely empty row
        placeCodeRow(2, 0, 14, 0);
        placeEmptyOwnedRow(4, 0, 14);

        IRandomProvider rng = new SeededRandomProvider(123L);
        GeneDuplicationPlugin plugin = duplication(rng, 1.0, 3);
        TestBirth.run(plugin::onBirth, child, environment);

        // All non-empty cells should have child as owner
        for (int y = 0; y < 20; y++) {
            for (int x = 0; x < 30; x++) {
                if (!environment.getMolecule(x, y).isEmpty()) {
                    int owner = environment.getOwnerId(x, y);
                    if (owner != 0) {
                        assertThat(owner).isEqualTo(child.getId());
                    }
                }
            }
        }
    }

    @Test
    void copyLengthLimitedBySourceEdge() {
        // Short code row: label at x=10, code ends at x=12 (only 3 molecules from label)
        for (int x = 10; x <= 12; x++) {
            Molecule mol = (x == 10)
                    ? new Molecule(Config.TYPE_LABEL, 99999)
                    : new Molecule(Config.TYPE_CODE, 42);
            environment.setMolecule(mol, child.getId(), new int[]{x, 2});
        }

        // Large empty row (20 cells) - much bigger than source
        placeEmptyOwnedRow(4, 0, 19);

        IRandomProvider rng = new SeededRandomProvider(42L);
        GeneDuplicationPlugin plugin = duplication(rng, 1.0, 2);
        TestBirth.run(plugin::onBirth, child, environment);

        // Count non-empty cells copied to y=4
        int copiedCount = 0;
        for (int x = 0; x <= 19; x++) {
            if (!environment.getMolecule(x, 4).isEmpty()) {
                copiedCount++;
            }
        }
        // Should copy at most 3 molecules (label + 2 code cells)
        assertThat(copiedCount).isLessThanOrEqualTo(3);
    }

    @Test
    void duplicatesIntoEmptyStretchAtTheWorldEdgeOfASmallWrappingBody() {
        // y=2: source gene, LABEL at x=28, CODE at x=27,29,30,31,0,1.
        // y=4: owned cells at x=27,28,29 and x=4,5 only; the unowned empty stretch x=30,31,0,1,2,3 is
        // the interior empty stretch, lying exactly on the world edge and holding the whole block. The raw
        // span 4..29 is shorter than the axis, yet the shortest arc wraps. External space: x=6..26.
        int id = child.getId();
        environment.setMolecule(new Molecule(Config.TYPE_LABEL, 12345), id, new int[]{28, 2});
        for (int x : new int[]{27, 29, 30, 31, 0, 1}) {
            environment.setMolecule(new Molecule(Config.TYPE_CODE, 42), id, new int[]{x, 2});
        }
        for (int x : new int[]{27, 28, 29, 4, 5}) {
            environment.setMolecule(new Molecule(Config.TYPE_CODE, 42), id, new int[]{x, 4});
        }

        IRandomProvider rng = new SeededRandomProvider(42L);
        GeneDuplicationPlugin plugin = duplication(rng, 1.0, 3);
        TestBirth.run(plugin::onBirth, child, environment);

        for (int x = 6; x <= 26; x++) {
            assertThat(environment.getMolecule(x, 4).isEmpty())
                    .as("External cell (%d,4) should remain empty", x).isTrue();
        }
        int copiedCount = 0;
        for (int x : new int[]{30, 31, 0, 1, 2, 3}) {
            if (!environment.getMolecule(x, 4).isEmpty()) {
                copiedCount++;
            }
        }
        assertThat(copiedCount).as("Should copy molecules into the empty stretch at the world edge").isGreaterThan(0);
    }

    @Test
    void duplicatesIntoInteriorEmptyStretchWhenWrapping() {
        // Organism wraps around the x=0/31 boundary of the 32-wide world.
        // y=2: LABEL at x=30, CODE at x=29,31,0,1,2 (source gene wrapping through boundary).
        // y=4: Empty owned cells at x=29..31,0..3 (empty target within interior).
        // External space on y=4: x=4..28 (must remain empty).
        int id = child.getId();
        environment.setMolecule(new Molecule(Config.TYPE_LABEL, 12345), id, new int[]{30, 2});
        for (int x : new int[]{29, 31, 0, 1, 2}) {
            environment.setMolecule(new Molecule(Config.TYPE_CODE, 42), id, new int[]{x, 2});
        }

        // Owned empty stretch wrapping through boundary
        for (int x : new int[]{29, 30, 31, 0, 1, 2, 3}) {
            environment.setMolecule(new Molecule(Config.TYPE_CODE, 0), id, new int[]{x, 4});
        }

        IRandomProvider rng = new SeededRandomProvider(42L);
        GeneDuplicationPlugin plugin = duplication(rng, 1.0, 3);
        TestBirth.run(plugin::onBirth, child, environment);

        // External space on y=4 must remain empty
        for (int x = 4; x <= 28; x++) {
            assertThat(environment.getMolecule(x, 4).isEmpty())
                    .as("External cell (%d,4) should remain empty", x).isTrue();
        }

        // Some molecules should be copied into the interior empty stretch
        int copiedCount = 0;
        for (int x : new int[]{29, 30, 31, 0, 1, 2, 3}) {
            if (!environment.getMolecule(x, 4).isEmpty()) {
                copiedCount++;
            }
        }
        assertThat(copiedCount).as("Should copy molecules into interior empty stretch").isGreaterThan(0);
    }

    @Test
    void negativeDvCopiesWithinEmptyStretch() {
        // Child with DV=(-1, 0).
        // y=2: LABEL at x=10, CODE at x=7,8,9,11,12. Source extends from label leftward (4 cells).
        // y=4: Empty owned cells from x=5 to x=15 (empty target).
        // Without the negative-DV fix, the copy would overwrite cells to the left of the empty stretch.
        Organism negChild = Organism.restore(3, 9)
                .parentId(1)
                .ip(new int[]{0, 0})
                .dv(new int[]{-1, 0})
                .initialPosition(new int[]{0, 0})
                .energy(5000)
                .build(simulation);
        simulation.addOrganism(negChild);

        int negId = negChild.getId();
        environment.setMolecule(new Molecule(Config.TYPE_LABEL, 12345), negId, new int[]{10, 2});
        for (int x : new int[]{7, 8, 9, 11, 12}) {
            environment.setMolecule(new Molecule(Config.TYPE_CODE, 42), negId, new int[]{x, 2});
        }

        // Owned empty stretch at y=4
        for (int x = 5; x <= 15; x++) {
            environment.setMolecule(new Molecule(Config.TYPE_CODE, 0), negId, new int[]{x, 4});
        }

        IRandomProvider rng = new SeededRandomProvider(42L);
        GeneDuplicationPlugin plugin = duplication(rng, 1.0, 3);
        TestBirth.run(plugin::onBirth, negChild, environment);

        // External space on y=4 must remain empty
        for (int x = 0; x < 5; x++) {
            assertThat(environment.getMolecule(x, 4).isEmpty())
                    .as("Cell (%d,4) outside empty stretch should be empty", x).isTrue();
        }
        for (int x = 16; x < 30; x++) {
            assertThat(environment.getMolecule(x, 4).isEmpty())
                    .as("Cell (%d,4) outside empty stretch should be empty", x).isTrue();
        }

        // Some molecules should be copied into the empty stretch
        int copiedCount = 0;
        for (int x = 5; x <= 15; x++) {
            if (!environment.getMolecule(x, 4).isEmpty()) {
                copiedCount++;
            }
        }
        assertThat(copiedCount).as("Should copy molecules into empty stretch").isGreaterThan(0);
    }

    // ---- Mutation record tests ----

    /** The flat index the environment persists the cell at the given coordinate by. */
    private int flatIndex(int x, int y) {
        return environment.getProperties().toFlatIndex(new int[]{x, y});
    }

    @Test
    void aShellCellAtTheEndOfTheLineIsNotCarriedIntoTheBody() {
        // A gene at y=2 whose scan line ends in the organism's shell, and one empty row as the
        // target
        environment.setMolecule(new Molecule(Config.TYPE_LABEL, 12345), child.getId(), new int[]{10, 2});
        environment.setMolecule(new Molecule(Config.TYPE_CODE, ADDR_OPCODE), child.getId(), new int[]{11, 2});
        environment.setMolecule(new Molecule(Config.TYPE_REGISTER, 0), child.getId(), new int[]{12, 2});
        environment.setMolecule(new Molecule(Config.TYPE_REGISTER, 1), child.getId(), new int[]{13, 2});
        environment.setMolecule(new Molecule(Config.TYPE_STRUCTURE, 100), child.getId(), new int[]{14, 2});
        placeEmptyOwnedRow(4, 0, 19);

        IRandomProvider rng = new SeededRandomProvider(42L);
        GeneDuplicationPlugin plugin = duplication(rng, 1.0, 3);
        TestBirth.run(plugin::onBirth, child, environment);

        assertThat(environment.getMolecule(0, 4).type()).as("the label opens the copy").isEqualTo(Config.TYPE_LABEL);
        assertThat(environment.getMolecule(1, 4).toInt())
                .as("the instruction is carried")
                .isEqualTo(new Molecule(Config.TYPE_CODE, ADDR_OPCODE).toInt());
        assertThat(environment.getMolecule(4, 4).toInt())
                .as("the shell at the end of the line is not carried into the body")
                .isZero();
    }

    @Test
    void anOccupiedCellThatIsNoCodeIsCarriedAsAnEmptyOne() {
        // A gene at y=2 with a data cell between two instructions: the data leaves an empty cell,
        // the instruction behind it is still carried
        environment.setMolecule(new Molecule(Config.TYPE_LABEL, 12345), child.getId(), new int[]{10, 2});
        environment.setMolecule(new Molecule(Config.TYPE_STRUCTURE, 100), child.getId(), new int[]{11, 2});
        environment.setMolecule(new Molecule(Config.TYPE_CODE, ADDR_OPCODE), child.getId(), new int[]{12, 2});
        environment.setMolecule(new Molecule(Config.TYPE_REGISTER, 0), child.getId(), new int[]{13, 2});
        environment.setMolecule(new Molecule(Config.TYPE_REGISTER, 1), child.getId(), new int[]{14, 2});
        placeEmptyOwnedRow(4, 0, 19);

        IRandomProvider rng = new SeededRandomProvider(42L);
        GeneDuplicationPlugin plugin = duplication(rng, 1.0, 3);
        TestBirth.run(plugin::onBirth, child, environment);

        assertThat(environment.getMolecule(1, 4).toInt())
                .as("the occupied cell that is no code leaves an empty one")
                .isZero();
        assertThat(environment.getMolecule(2, 4).toInt())
                .as("what follows it is carried")
                .isEqualTo(new Molecule(Config.TYPE_CODE, ADDR_OPCODE).toInt());
    }

    @Test
    void anAppliedCopyIsRecordedWithItsTargetCellsAndItsSource() {
        // One gene at y=2 (LABEL at x=10, an ADDR instruction at x=11 with its two register
        // operands) and one empty row at y=4 as the only scan line with an empty stretch: three molecules
        // land at x=0..3 of that row
        environment.setMolecule(new Molecule(Config.TYPE_LABEL, 12345), child.getId(), new int[]{10, 2});
        environment.setMolecule(new Molecule(Config.TYPE_CODE, ADDR_OPCODE), child.getId(), new int[]{11, 2});
        environment.setMolecule(new Molecule(Config.TYPE_REGISTER, 0), child.getId(), new int[]{12, 2});
        environment.setMolecule(new Molecule(Config.TYPE_REGISTER, 1), child.getId(), new int[]{13, 2});
        placeEmptyOwnedRow(4, 0, 19);

        IRandomProvider rng = new SeededRandomProvider(42L);
        GeneDuplicationPlugin plugin = duplication(rng, 1.0, 3);
        TestBirth.run(plugin::onBirth, child, environment);

        List<MutationRecord> records = child.getBirthMutations();
        assertThat(records).hasSize(1);
        MutationRecord record = records.get(0);
        assertThat(record.cells()).containsExactly(
                flatIndex(0, 4), flatIndex(1, 4), flatIndex(2, 4), flatIndex(3, 4));
        assertThat(record.oldValues()).containsExactly(0, 0, 0, 0);
        assertThat(record.newValues()).containsExactly(
                environment.getMolecule(0, 4).toInt(),
                environment.getMolecule(1, 4).toInt(),
                environment.getMolecule(2, 4).toInt(),
                environment.getMolecule(3, 4).toInt());
        assertThat(record.newValues()[0])
                .as("the first target cell holds the copied label")
                .isEqualTo(environment.getMolecule(10, 2).toInt());
        assertThat(record.params())
                .as("the flat index of the first source cell")
                .containsExactly(flatIndex(10, 2));
        assertThat(record.dv()).isEqualTo(child.getDv());
    }

    @Test
    void aCallThatFindsNoLabelRecordsNothing() {
        for (int x = 0; x <= 14; x++) {
            environment.setMolecule(new Molecule(Config.TYPE_CODE, 42), child.getId(), new int[]{x, 2});
        }
        placeEmptyOwnedRow(4, 0, 14);

        IRandomProvider rng = new SeededRandomProvider(42L);
        GeneDuplicationPlugin plugin = duplication(rng, 1.0, 3);
        TestBirth.run(plugin::onBirth, child, environment);

        assertThat(child.getBirthMutations()).isNull();
    }

    @Test
    void aCallThatFindsNoEmptyStretchLongEnoughRecordsNothing() {
        placeCodeRow(2, 0, 14, 5);
        for (int x = 0; x <= 14; x++) {
            Molecule mol = (x >= 7 && x <= 8)
                    ? new Molecule(Config.TYPE_CODE, 0)
                    : new Molecule(Config.TYPE_CODE, 42);
            environment.setMolecule(mol, child.getId(), new int[]{x, 4});
        }

        IRandomProvider rng = new SeededRandomProvider(42L);
        GeneDuplicationPlugin plugin = duplication(rng, 1.0, 5);
        TestBirth.run(plugin::onBirth, child, environment);

        assertThat(child.getBirthMutations()).isNull();
    }

    // ---- Whole-block tests ----

    /** The molecule a block begins with. */
    private static Molecule label() {
        return new Molecule(Config.TYPE_LABEL, BLOCK_LABEL_VALUE);
    }

    /** The molecule of a reference to the label the blocks begin with. */
    private static Molecule labelRef() {
        return new Molecule(Config.TYPE_LABELREF, BLOCK_LABEL_VALUE);
    }

    /** The molecule of a register operand cell. */
    private static Molecule reg() {
        return new Molecule(Config.TYPE_REGISTER, 1);
    }

    /** The molecule of an opcode cell. */
    private static Molecule opcode(int id) {
        return new Molecule(Config.TYPE_CODE, id);
    }

    /** Places one cell of an organism's body. */
    private void place(int ownerId, int x, int y, Molecule molecule) {
        environment.setMolecule(molecule, ownerId, new int[]{x, y});
    }

    /**
     * Places a block of four cells that execution cannot leave at its end — a label, a jump and a
     * return — running from {@code labelX} towards rising x.
     */
    private void placeRisingBlock(int ownerId, int labelX, int y) {
        place(ownerId, labelX, y, label());
        place(ownerId, labelX + 1, y, opcode(JMPI_OPCODE));
        place(ownerId, labelX + 2, y, labelRef());
        place(ownerId, labelX + 3, y, opcode(RET_OPCODE));
    }

    /**
     * Places a block of four cells that execution cannot leave at its end — a label, a jump and a
     * return — running from {@code labelX} towards falling x.
     */
    private void placeFallingBlock(int ownerId, int labelX, int y) {
        place(ownerId, labelX, y, label());
        place(ownerId, labelX - 1, y, opcode(JMPI_OPCODE));
        place(ownerId, labelX - 2, y, labelRef());
        place(ownerId, labelX - 3, y, opcode(RET_OPCODE));
    }

    /**
     * Places a block of four cells that execution runs on from — a label followed by one ADDR
     * instruction — running from {@code labelX} towards rising x.
     */
    private void placeOpenRisingBlock(int ownerId, int labelX, int y) {
        place(ownerId, labelX, y, label());
        place(ownerId, labelX + 1, y, opcode(ADDR_OPCODE));
        place(ownerId, labelX + 2, y, reg());
        place(ownerId, labelX + 3, y, reg());
    }

    /**
     * Places a target row: an empty stretch of {@code stretchLength} cells from x=0, closed off by
     * four owned structure cells so that the stretch is the row's longest and the row's extent ends
     * behind it.
     */
    private void placeTargetRow(int ownerId, int y, int stretchLength) {
        for (int x = 0; x < stretchLength; x++) {
            place(ownerId, x, y, new Molecule(Config.TYPE_CODE, 0));
        }
        for (int x = stretchLength; x < stretchLength + 4; x++) {
            place(ownerId, x, y, new Molecule(Config.TYPE_STRUCTURE, 1));
        }
    }

    /** The molecules of one block of {@link #placeRisingBlock}, in the order the copy writes them. */
    private void assertBlockAt(int x, int y) {
        assertThat(environment.getMolecule(x, y).toInt()).isEqualTo(label().toInt());
        assertThat(environment.getMolecule(x + 1, y).toInt()).isEqualTo(opcode(JMPI_OPCODE).toInt());
        assertThat(environment.getMolecule(x + 2, y).toInt()).isEqualTo(labelRef().toInt());
        assertThat(environment.getMolecule(x + 3, y).toInt()).isEqualTo(opcode(RET_OPCODE).toInt());
    }

    /** The molecules of one block of {@link #placeOpenRisingBlock}, in the order the copy writes them. */
    private void assertOpenBlockAt(int x, int y) {
        assertThat(environment.getMolecule(x, y).toInt()).isEqualTo(label().toInt());
        assertThat(environment.getMolecule(x + 1, y).toInt()).isEqualTo(opcode(ADDR_OPCODE).toInt());
        assertThat(environment.getMolecule(x + 2, y).toInt()).isEqualTo(reg().toInt());
        assertThat(environment.getMolecule(x + 3, y).toInt()).isEqualTo(reg().toInt());
    }

    /** Asserts that a jump to the blocks' label stands at the given cell and the one behind it. */
    private void assertClosingJumpAt(int x, int y) {
        assertThat(environment.getMolecule(x, y).toInt()).isEqualTo(opcode(JMPI_OPCODE).toInt());
        assertThat(environment.getMolecule(x + 1, y).toInt()).isEqualTo(labelRef().toInt());
    }

    @Test
    void aBlockThatFillsTheTargetStretchExactlyIsCopiedWhole() {
        // One block of four cells at y=2 and a target stretch of exactly four cells at y=4
        placeRisingBlock(child.getId(), 10, 2);
        placeTargetRow(child.getId(), 4, 4);

        IRandomProvider rng = new SeededRandomProvider(42L);
        GeneDuplicationPlugin plugin = duplication(rng, 1.0, 4);
        TestBirth.run(plugin::onBirth, child, environment);

        assertBlockAt(0, 4);
        List<MutationRecord> records = child.getBirthMutations();
        assertThat(records).hasSize(1);
        assertThat(records.get(0).cells())
                .containsExactly(flatIndex(0, 4), flatIndex(1, 4), flatIndex(2, 4), flatIndex(3, 4));
        assertThat(records.get(0).params()).containsExactly(flatIndex(10, 2));
    }

    @Test
    void anEmptyStretchThatHoldsTheFirstOfTwoBlocksExactlyCopiesTheFirst() {
        // Two blocks of four cells at y=2, a target stretch of exactly four cells at y=4: the second
        // block's label stands on the first cell past the room
        placeRisingBlock(child.getId(), 10, 2);
        placeRisingBlock(child.getId(), 14, 2);
        placeTargetRow(child.getId(), 4, 4);

        IRandomProvider rng = new SeededRandomProvider(42L);
        GeneDuplicationPlugin plugin = duplication(rng, 1.0, 4);
        TestBirth.run(plugin::onBirth, child, environment);

        assertBlockAt(0, 4);
        List<MutationRecord> records = child.getBirthMutations();
        assertThat(records).hasSize(1);
        assertThat(records.get(0).cells())
                .containsExactly(flatIndex(0, 4), flatIndex(1, 4), flatIndex(2, 4), flatIndex(3, 4));
    }

    @Test
    void anEmptyStretchThatHoldsTheFirstBlockAndPartOfTheSecondCopiesOnlyTheFirst() {
        // Two blocks of four cells at y=2, a target stretch of six cells at y=4
        placeRisingBlock(child.getId(), 10, 2);
        placeRisingBlock(child.getId(), 14, 2);
        placeTargetRow(child.getId(), 4, 6);

        IRandomProvider rng = new SeededRandomProvider(3L);
        GeneDuplicationPlugin plugin = duplication(rng, 1.0, 4);
        TestBirth.run(plugin::onBirth, child, environment);

        assertBlockAt(0, 4);
        assertThat(environment.getMolecule(4, 4).isEmpty())
                .as("the second block's label is not copied").isTrue();
        assertThat(environment.getMolecule(5, 4).isEmpty())
                .as("the rest of the stretch stays empty").isTrue();

        List<MutationRecord> records = child.getBirthMutations();
        assertThat(records).hasSize(1);
        assertThat(records.get(0).cells())
                .containsExactly(flatIndex(0, 4), flatIndex(1, 4), flatIndex(2, 4), flatIndex(3, 4));
        assertThat(records.get(0).params()).containsExactly(flatIndex(10, 2));
    }

    @Test
    void anEmptyStretchThatCannotHoldTheFirstBlockIsNotWrittenTo() {
        // Two blocks of four cells at y=2, a target stretch of three cells at y=4
        placeRisingBlock(child.getId(), 10, 2);
        placeRisingBlock(child.getId(), 14, 2);
        placeTargetRow(child.getId(), 4, 3);

        IRandomProvider rng = new SeededRandomProvider(42L);
        GeneDuplicationPlugin plugin = duplication(rng, 1.0, 3);
        TestBirth.run(plugin::onBirth, child, environment);

        for (int x = 0; x < 3; x++) {
            assertThat(environment.getMolecule(x, 4).isEmpty())
                    .as("cell (%d,4) of the target stretch stays empty", x).isTrue();
        }
        assertThat(child.getBirthMutations()).isNull();
    }

    @Test
    void anEmptyStretchThatHoldsTwoBlocksAndAHalfCopiesTwoBlocks() {
        // Three blocks of four cells at y=2, a target stretch of ten cells at y=4
        placeRisingBlock(child.getId(), 10, 2);
        placeRisingBlock(child.getId(), 14, 2);
        placeRisingBlock(child.getId(), 18, 2);
        placeTargetRow(child.getId(), 4, 10);

        IRandomProvider rng = new SeededRandomProvider(43L);
        GeneDuplicationPlugin plugin = duplication(rng, 1.0, 4);
        TestBirth.run(plugin::onBirth, child, environment);

        assertBlockAt(0, 4);
        assertBlockAt(4, 4);
        assertThat(environment.getMolecule(8, 4).isEmpty())
                .as("the third block does not fit and is not begun").isTrue();
        assertThat(environment.getMolecule(9, 4).isEmpty())
                .as("the rest of the stretch stays empty").isTrue();

        List<MutationRecord> records = child.getBirthMutations();
        assertThat(records).hasSize(1);
        assertThat(records.get(0).cells()).containsExactly(
                flatIndex(0, 4), flatIndex(1, 4), flatIndex(2, 4), flatIndex(3, 4),
                flatIndex(4, 4), flatIndex(5, 4), flatIndex(6, 4), flatIndex(7, 4));
        assertThat(records.get(0).params()).containsExactly(flatIndex(10, 2));
    }

    @Test
    void theCutFollowsADirectionVectorTowardsFallingCoordinates() {
        // The same three blocks and the same room, laid out for a DV of (-1, 0): the blocks run from
        // x=21 towards falling x, and the copy walks the target stretch from its far end downwards.
        Organism negChild = Organism.restore(3, 9)
                .parentId(1)
                .ip(new int[]{0, 0})
                .dv(new int[]{-1, 0})
                .initialPosition(new int[]{0, 0})
                .energy(5000)
                .build(simulation);
        simulation.addOrganism(negChild);
        int negId = negChild.getId();

        placeFallingBlock(negId, 21, 2);
        placeFallingBlock(negId, 17, 2);
        placeFallingBlock(negId, 13, 2);
        placeTargetRow(negId, 4, 10);

        IRandomProvider rng = new SeededRandomProvider(2L);
        GeneDuplicationPlugin plugin = duplication(rng, 1.0, 4);
        TestBirth.run(plugin::onBirth, negChild, environment);

        assertThat(environment.getMolecule(7, 4).toInt()).isEqualTo(label().toInt());
        assertThat(environment.getMolecule(6, 4).toInt()).isEqualTo(opcode(JMPI_OPCODE).toInt());
        assertThat(environment.getMolecule(5, 4).toInt()).isEqualTo(labelRef().toInt());
        assertThat(environment.getMolecule(4, 4).toInt()).isEqualTo(opcode(RET_OPCODE).toInt());
        assertThat(environment.getMolecule(3, 4).toInt()).isEqualTo(label().toInt());
        assertThat(environment.getMolecule(2, 4).toInt()).isEqualTo(opcode(JMPI_OPCODE).toInt());
        assertThat(environment.getMolecule(1, 4).toInt()).isEqualTo(labelRef().toInt());
        assertThat(environment.getMolecule(0, 4).toInt()).isEqualTo(opcode(RET_OPCODE).toInt());
        assertThat(environment.getMolecule(8, 4).isEmpty())
                .as("the third block does not fit and is not begun").isTrue();
        assertThat(environment.getMolecule(9, 4).isEmpty())
                .as("the rest of the stretch stays empty").isTrue();

        List<MutationRecord> records = negChild.getBirthMutations();
        assertThat(records).hasSize(1);
        assertThat(records.get(0).cells()).containsExactly(
                flatIndex(7, 4), flatIndex(6, 4), flatIndex(5, 4), flatIndex(4, 4),
                flatIndex(3, 4), flatIndex(2, 4), flatIndex(1, 4), flatIndex(0, 4));
        assertThat(records.get(0).params()).containsExactly(flatIndex(21, 2));
    }

    @Test
    void aLabelInsideAnOperandListIsNoBlockBoundary() {
        // y=2: one block at x=10..13, then a block whose SETV carries a LABEL molecule as the
        // first component of its vector operand (x=17). The target stretch of eight cells ends at that
        // very cell, in the middle of the SETV, so the copy is cut back to the block before it.
        int id = child.getId();
        placeRisingBlock(id, 10, 2);
        place(id, 14, 2, label());
        place(id, 15, 2, opcode(SETV_OPCODE));
        place(id, 16, 2, reg());
        place(id, 17, 2, label());
        place(id, 18, 2, new Molecule(Config.TYPE_DATA, 7));
        placeTargetRow(id, 4, 8);

        IRandomProvider rng = new SeededRandomProvider(4L);
        GeneDuplicationPlugin plugin = duplication(rng, 1.0, 4);
        TestBirth.run(plugin::onBirth, child, environment);

        assertBlockAt(0, 4);
        for (int x = 4; x < 8; x++) {
            assertThat(environment.getMolecule(x, 4).isEmpty())
                    .as("cell (%d,4) is not written: the label in the vector operand begins no block", x)
                    .isTrue();
        }

        List<MutationRecord> records = child.getBirthMutations();
        assertThat(records).hasSize(1);
        assertThat(records.get(0).cells())
                .containsExactly(flatIndex(0, 4), flatIndex(1, 4), flatIndex(2, 4), flatIndex(3, 4));
        assertThat(records.get(0).params()).containsExactly(flatIndex(10, 2));
    }

    @Test
    void anEmptyStretchLongerThanTheRestOfTheLineTakesItAsItStands() {
        // One block of four cells at y=2, a target stretch of eight cells at y=4
        placeRisingBlock(child.getId(), 10, 2);
        placeTargetRow(child.getId(), 4, 8);

        IRandomProvider rng = new SeededRandomProvider(42L);
        GeneDuplicationPlugin plugin = duplication(rng, 1.0, 4);
        TestBirth.run(plugin::onBirth, child, environment);

        assertBlockAt(0, 4);
        for (int x = 4; x < 8; x++) {
            assertThat(environment.getMolecule(x, 4).isEmpty())
                    .as("cell (%d,4) beyond the source stays empty", x).isTrue();
        }

        List<MutationRecord> records = child.getBirthMutations();
        assertThat(records).hasSize(1);
        assertThat(records.get(0).cells())
                .containsExactly(flatIndex(0, 4), flatIndex(1, 4), flatIndex(2, 4), flatIndex(3, 4));
        assertThat(records.get(0).params()).containsExactly(flatIndex(10, 2));
    }

    @Test
    void isStateless() {
        IRandomProvider rng = new SeededRandomProvider(42L);
        GeneDuplicationPlugin plugin = duplication(rng, 0.1, 5);

        byte[] state = plugin.saveState();
        assertThat(state).isEmpty();

        // loadState should not throw
        plugin.loadState(new byte[0]);
    }

    /**
     * A body whose blocks run across the world edge: the walk that cuts a copy back to a block
     * boundary follows the direction vector around the edge like the copy itself, and every copy
     * it allows is a whole block.
     */
    @Test
    void aCutBackToABlockBoundaryFollowsTheWalkAroundTheWorldEdge() {
        int id = child.getId();
        int copies = 0;
        for (int seed = 0; seed < 20; seed++) {
            setUp();
            // Three blocks on y=2: x=26..29, x=30,31,0,1 across the edge, and x=2..5; the arc runs
            // from 26 around the edge to 5. The target stretch on y=4 holds six cells, so a copy that
            // starts at the first or the second label is cut back at a boundary beyond the edge.
            placeRisingBlock(id, 26, 2);
            place(id, 30, 2, label());
            place(id, 31, 2, opcode(JMPI_OPCODE));
            place(id, 0, 2, labelRef());
            place(id, 1, 2, opcode(RET_OPCODE));
            placeRisingBlock(id, 2, 2);
            placeTargetRow(id, 4, 6);

            TestBirth.run(duplication(new SeededRandomProvider(seed), 1.0, 4)::onBirth, child, environment);

            List<MutationRecord> records = child.getBirthMutations();
            assertThat(records).as("seed=%d", seed).hasSize(1);
            assertThat(records.get(0).cells()).as("seed=%d: one whole block", seed).hasSize(4);
            assertBlockAt(0, 4);
            copies++;
        }
        assertThat(copies).isEqualTo(20);
    }

    // ---- How a cut-back copy ends ----

    @Test
    void aCutBackCopyThatExecutionCanLeaveIsClosedWithAJumpToTheLabelItWasCutAt() {
        // Two blocks of four cells that execution runs on from, a target stretch of six cells: the
        // first block fits with the two cells of the jump, the second does not
        placeOpenRisingBlock(child.getId(), 10, 2);
        placeOpenRisingBlock(child.getId(), 14, 2);
        placeTargetRow(child.getId(), 4, 6);

        TestBirth.run(duplication(new SeededRandomProvider(3L), 1.0, 4)::onBirth, child, environment);

        assertOpenBlockAt(0, 4);
        assertClosingJumpAt(4, 4);
        List<MutationRecord> records = child.getBirthMutations();
        assertThat(records).hasSize(1);
        assertThat(records.get(0).cells()).containsExactly(
                flatIndex(0, 4), flatIndex(1, 4), flatIndex(2, 4), flatIndex(3, 4),
                flatIndex(4, 4), flatIndex(5, 4));
        assertThat(records.get(0).params()).containsExactly(flatIndex(10, 2));
    }

    @Test
    void aJumpBehindAConditionalLeavesTheCopyOpenAndIsClosedToo() {
        // The first block ends in a jump a conditional can skip: label, IFI, jump — six cells.
        // A closed block follows, and the stretch of eight cells holds the first with its closing jump.
        for (int seed = 0; seed < 10; seed++) {
            setUp();
            int id = child.getId();
            place(id, 10, 2, label());
            place(id, 11, 2, opcode(IFI_OPCODE));
            place(id, 12, 2, reg());
            place(id, 13, 2, new Molecule(Config.TYPE_DATA, 0));
            place(id, 14, 2, opcode(JMPI_OPCODE));
            place(id, 15, 2, labelRef());
            placeRisingBlock(id, 16, 2);
            placeTargetRow(id, 4, 8);

            TestBirth.run(duplication(new SeededRandomProvider(seed), 1.0, 4)::onBirth, child, environment);

            List<MutationRecord> records = child.getBirthMutations();
            assertThat(records).as("seed=%d", seed).hasSize(1);
            if (records.get(0).params()[0] != flatIndex(10, 2)) {
                continue; // the copy began at the second block, which the stretch holds whole
            }
            assertThat(environment.getMolecule(1, 4).toInt()).isEqualTo(opcode(IFI_OPCODE).toInt());
            assertThat(environment.getMolecule(4, 4).toInt()).isEqualTo(opcode(JMPI_OPCODE).toInt());
            assertClosingJumpAt(6, 4);
            assertThat(records.get(0).cells()).hasSize(8);
            return;
        }
        throw new AssertionError("no seed began the copy at the first block");
    }

    @Test
    void anEmptyStretchThatHoldsABlockButNotItsClosingJumpIsCutBackFurther() {
        // A block execution cannot leave, then two it runs on from; the stretch of nine cells holds
        // two blocks but not the jump behind them, so the copy ends behind the first
        for (int seed = 0; seed < 10; seed++) {
            setUp();
            int id = child.getId();
            placeRisingBlock(id, 10, 2);
            placeOpenRisingBlock(id, 14, 2);
            placeOpenRisingBlock(id, 18, 2);
            placeTargetRow(id, 4, 9);

            TestBirth.run(duplication(new SeededRandomProvider(seed), 1.0, 4)::onBirth, child, environment);

            List<MutationRecord> records = child.getBirthMutations();
            if (records == null || records.get(0).params()[0] != flatIndex(10, 2)) {
                continue;
            }
            assertBlockAt(0, 4);
            for (int x = 4; x < 9; x++) {
                assertThat(environment.getMolecule(x, 4).isEmpty())
                        .as("cell (%d,4): neither a second block nor a jump", x).isTrue();
            }
            assertThat(records.get(0).cells()).hasSize(4);
            return;
        }
        throw new AssertionError("no seed began the copy at the first block");
    }

    @Test
    void anEmptyStretchThatHoldsTheOnlyFittingBlockButNotItsClosingJumpIsNotWrittenTo() {
        // Two blocks execution runs on from, an empty stretch of exactly four cells
        placeOpenRisingBlock(child.getId(), 10, 2);
        placeOpenRisingBlock(child.getId(), 14, 2);
        placeTargetRow(child.getId(), 4, 4);

        TestBirth.run(duplication(new SeededRandomProvider(3L), 1.0, 4)::onBirth, child, environment);

        for (int x = 0; x < 4; x++) {
            assertThat(environment.getMolecule(x, 4).isEmpty())
                    .as("cell (%d,4) of the target stretch stays empty", x).isTrue();
        }
        assertThat(child.getBirthMutations()).isNull();
    }

    @Test
    void aCopyThatReachesTheEndOfTheSourceLineIsNotClosed() {
        // One block execution runs on from and nothing behind it: the source ends there as well
        placeOpenRisingBlock(child.getId(), 10, 2);
        placeTargetRow(child.getId(), 4, 8);

        TestBirth.run(duplication(new SeededRandomProvider(42L), 1.0, 4)::onBirth, child, environment);

        assertOpenBlockAt(0, 4);
        for (int x = 4; x < 8; x++) {
            assertThat(environment.getMolecule(x, 4).isEmpty()).as("cell (%d,4)", x).isTrue();
        }
        assertThat(child.getBirthMutations().get(0).cells()).hasSize(4);
    }

    /**
     * The closing jump is written along the direction vector like the copy before it, around the
     * world edge: the target stretch lies at x=27..31 and x=0, so the copy ends at x=30, the jump's
     * opcode stands on the last cell before the edge and its label reference on the first behind it.
     */
    @Test
    void aClosingJumpIsWrittenAcrossTheWorldEdge() {
        int id = child.getId();
        placeOpenRisingBlock(id, 10, 2);
        placeOpenRisingBlock(id, 14, 2);
        for (int x = 23; x < 27; x++) {
            place(id, x, 4, new Molecule(Config.TYPE_STRUCTURE, 1));
        }
        for (int x = 1; x < 5; x++) {
            place(id, x, 4, new Molecule(Config.TYPE_STRUCTURE, 1));
        }

        TestBirth.run(duplication(new SeededRandomProvider(3L), 1.0, 4)::onBirth, child, environment);

        assertOpenBlockAt(27, 4);
        assertThat(environment.getMolecule(31, 4).toInt()).isEqualTo(opcode(JMPI_OPCODE).toInt());
        assertThat(environment.getMolecule(0, 4).toInt()).isEqualTo(labelRef().toInt());
        assertThat(environment.getMolecule(1, 4).toInt())
                .as("the cell behind the stretch is untouched")
                .isEqualTo(new Molecule(Config.TYPE_STRUCTURE, 1).toInt());
        assertThat(child.getBirthMutations().get(0).cells()).containsExactly(
                flatIndex(27, 4), flatIndex(28, 4), flatIndex(29, 4), flatIndex(30, 4),
                flatIndex(31, 4), flatIndex(0, 4));
    }

    // ---- Where a copy goes ----

    @Test
    void anEmptyStretchExecutionRunsOnIntoIsNoTarget() {
        // y=2: the source. y=4: a label, an ADDR and behind it an empty stretch of eight cells, which
        // execution runs on into. y=6: an empty stretch of eight cells with nothing before it.
        int written = 0;
        for (int seed = 0; seed < 10; seed++) {
            setUp();
            int id = child.getId();
            placeRisingBlock(id, 10, 2);
            place(id, 0, 4, new Molecule(Config.TYPE_LABEL, 777));
            place(id, 1, 4, opcode(ADDR_OPCODE));
            place(id, 2, 4, reg());
            place(id, 3, 4, reg());
            for (int x = 4; x < 12; x++) {
                place(id, x, 4, new Molecule(Config.TYPE_CODE, 0));
            }
            place(id, 12, 4, new Molecule(Config.TYPE_STRUCTURE, 1));
            placeTargetRow(id, 6, 8);

            TestBirth.run(duplication(new SeededRandomProvider(seed), 1.0, 4)::onBirth, child, environment);

            for (int x = 4; x < 12; x++) {
                assertThat(environment.getMolecule(x, 4).isEmpty())
                        .as("seed=%d cell (%d,4) lies where execution runs on into", seed, x).isTrue();
            }
            if (child.getBirthMutations() != null) {
                written++;
            }
        }
        assertThat(written).as("copies that went to the other stretch").isPositive();
    }

    @Test
    void anEmptyStretchTheNewbornStartsInIsNoTarget() {
        // y=2: the source. y=4: an empty stretch of eight cells the newborn's instruction pointer starts in.
        // y=6: an empty stretch of eight cells with nothing before it.
        int written = 0;
        for (int seed = 0; seed < 10; seed++) {
            setUp();
            child = Organism.restore(3, 9)
                    .parentId(child.getParentId())
                    .ip(new int[]{3, 4})
                    .dv(new int[]{1, 0})
                    .initialPosition(new int[]{3, 4})
                    .energy(5000)
                    .build(simulation);
            simulation.addOrganism(child);
            int id = child.getId();
            placeRisingBlock(id, 10, 2);
            placeTargetRow(id, 4, 8);
            placeTargetRow(id, 6, 8);

            TestBirth.run(duplication(new SeededRandomProvider(seed), 1.0, 4)::onBirth, child, environment);

            for (int x = 0; x < 8; x++) {
                assertThat(environment.getMolecule(x, 4).isEmpty())
                        .as("seed=%d cell (%d,4) lies in the stretch the newborn starts in", seed, x).isTrue();
            }
            if (child.getBirthMutations() != null) {
                written++;
            }
        }
        assertThat(written).as("copies that went to the other stretch").isPositive();
    }

    @Test
    void emptyCellsUpToAnInitialPositionBehindTheSourceDoNotCutTheCopy() {
        // y=2: the source block, and behind it, along the direction vector, empty cells up to the
        // newborn's initial position. y=6: an empty stretch that holds the block exactly.
        child = Organism.restore(3, 9)
                .parentId(child.getParentId())
                .ip(new int[]{20, 2})
                .dv(new int[]{1, 0})
                .initialPosition(new int[]{20, 2})
                .energy(5000)
                .build(simulation);
        simulation.addOrganism(child);
        int id = child.getId();
        placeRisingBlock(id, 10, 2);
        placeTargetRow(id, 6, 4);

        TestBirth.run(duplication(new SeededRandomProvider(42L), 1.0, 4)::onBirth, child, environment);

        assertBlockAt(0, 6);
    }
}
