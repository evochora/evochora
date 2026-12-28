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

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link GeneLabelInsertionPlugin}.
 * <p>
 * Tests use realistic genome layouts: boundary CODE molecules owned by the child
 * define scan line extent, with naturally empty (moleculeInt == 0, owner == 0) cells
 * between them providing empty stretches for mutation insertion.
 */
@Tag("unit")
class GeneLabelInsertionPluginTest {

    private Simulation simulation;
    private Environment environment;
    private Organism child;

    private static final int LABEL_HASH_A = 11111;

    /**
     * A value that differs from {@link #LABEL_HASH_A} in three bits, one more than the label
     * index's default Hamming tolerance, so that a reference to it does not address A.
     */
    private static final int LABEL_HASH_X = LABEL_HASH_A ^ 0b0000111;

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

    /**
     * The value of the label or label reference at the given position, read as the bit pattern a
     * label is matched by rather than as a signed number.
     */
    private int labelValueAt(int x, int y) {
        return Molecule.extractTypedValue(environment.getMolecule(x, y).toInt());
    }

    /**
     * Places a molecule of the given type and value at the given position, owned by the child.
     */
    private void place(int x, int y, int type, int value) {
        environment.setMolecule(new Molecule(type, value), child.getId(), new int[]{x, y});
    }

    /** The opcode of the instruction most tests insert. */
    private static int setiId() {
        Integer id = Instruction.getInstructionIdByName("SETI");
        assertThat(id).isNotNull();
        return id;
    }

    /** The opcode of the jump the chain ends with. */
    private static int jmpiId() {
        Integer id = Instruction.getInstructionIdByName("JMPI");
        assertThat(id).isNotNull();
        return id;
    }

    /**
     * Settings under which every newborn receives a SETI, so that the chain is six cells long:
     * LABEL, CODE, REGISTER, DATA, CODE, LABELREF.
     */
    private static String setiSettings() {
        return InsertionSettings.of(1.0, "register { range = [0, 7] }, data { range = [0, 255] }", "SETI");
    }

    private static GeneLabelInsertionPlugin insertion(IRandomProvider rng, String settings) {
        return new GeneLabelInsertionPlugin(rng, ConfigFactory.parseString(settings));
    }

    /** Length of the chain {@link #setiSettings} produces. */
    private static final int LABEL_CHAIN_LENGTH = 6;

    /** Places a jump to the given value, two cells. */
    private void placeJump(int x, int y, int target) {
        place(x, y, Config.TYPE_CODE, jmpiId());
        place(x + 1, y, Config.TYPE_LABELREF, target);
    }

    /**
     * Runs the plugin with {@link #setiSettings} and returns the record it wrote, or null if it placed nothing.
     */
    private MutationRecord insertBeforeLabel(long seed) {
        IRandomProvider rng = new SeededRandomProvider(seed);
        GeneLabelInsertionPlugin plugin = insertion(rng, setiSettings());
        TestBirth.run(plugin::onBirth, child, environment);
        List<MutationRecord> records = child.getBirthMutations();
        return records == null ? null : records.get(0);
    }

    /**
     * Asserts that the chain stands at the given start and that the label it copied,
     * at {@code labelX}, now carries the value the chain jumps to, one bit from the copied one.
     *
     * @return The value the copied label was renamed to.
     */
    private int assertInsertedBeforeLabel(MutationRecord record, int startX, int labelX, int copiedValue) {
        assertThat(record).isNotNull();
        assertThat(record.params()).hasSize(2);
        assertThat(record.params()[0]).isEqualTo(copiedValue);
        int renamed = (int) record.params()[1];
        assertThat(Integer.bitCount(renamed ^ copiedValue)).as("the renamed value is one bit away").isEqualTo(1);
        assertThat(record.cells()).containsExactly(
                flatIndex(startX, Y), flatIndex(startX + 1, Y), flatIndex(startX + 2, Y),
                flatIndex(startX + 3, Y), flatIndex(startX + 4, Y), flatIndex(startX + 5, Y),
                flatIndex(labelX, Y));
        assertThat(record.dv()).isEqualTo(child.getDv());

        assertThat(environment.getMolecule(startX, Y).type()).isEqualTo(Config.TYPE_LABEL);
        assertThat(environment.getMolecule(startX, Y).value()).isEqualTo(copiedValue);
        assertThat(environment.getMolecule(startX + 1, Y).type()).isEqualTo(Config.TYPE_CODE);
        assertThat(environment.getMolecule(startX + 1, Y).value()).isEqualTo(setiId());
        assertThat(environment.getMolecule(startX + 2, Y).type()).isEqualTo(Config.TYPE_REGISTER);
        assertThat(environment.getMolecule(startX + 3, Y).type()).isEqualTo(Config.TYPE_DATA);
        assertThat(environment.getMolecule(startX + 4, Y).type()).isEqualTo(Config.TYPE_CODE);
        assertThat(environment.getMolecule(startX + 4, Y).value()).isEqualTo(jmpiId());
        assertThat(environment.getMolecule(startX + 5, Y).type()).isEqualTo(Config.TYPE_LABELREF);
        assertThat(labelValueAt(startX + 5, Y)).isEqualTo(renamed);

        assertThat(environment.getMolecule(labelX, Y).type()).isEqualTo(Config.TYPE_LABEL);
        assertThat(labelValueAt(labelX, Y)).as("the block's label").isEqualTo(renamed);
        return renamed;
    }

    /** Asserts that the cells from {@code fromX} up to but not including {@code toX} are empty. */
    private void assertEmpty(int fromX, int toX) {
        for (int x = fromX; x < toX; x++) {
            assertThat(environment.getMolecule(x, Y).isEmpty())
                    .as("Cell (%d,%d) should remain empty", x, Y).isTrue();
        }
    }

    /** The flat index the environment persists the cell at the given coordinate by. */
    private int flatIndex(int x, int y) {
        return environment.getProperties().toFlatIndex(new int[]{x, y});
    }

    @Test
    void putsAnInstructionInFrontOfABlock() {
        // LABEL A heads a block that jumps back to A; the empty stretch behind that jump holds the chain.
        placeLabel(2, Y, LABEL_HASH_A);
        placeJump(3, Y, LABEL_HASH_A);
        placeCode(15, Y);

        MutationRecord record = insertBeforeLabel(42L);

        // x=5..14 is the only empty stretch, so the chain starts at its first cell
        assertInsertedBeforeLabel(record, 5, 2, LABEL_HASH_A);
        assertThat(environment.getMolecule(4, Y).value())
                .as("the reference to A is untouched and now finds the new label").isEqualTo(LABEL_HASH_A);
    }

    /**
     * An inserted instruction that takes a label operand refers to the renamed block, never to the
     * label the chain opens with: a call of that label would call itself without end.
     */
    @Test
    void anInsertedCallRefersToTheRenamedBlock() {
        placeLabel(2, Y, LABEL_HASH_A);
        placeJump(3, Y, LABEL_HASH_A);
        placeCode(15, Y);
        Integer call = Instruction.getInstructionIdByName("CALL");
        assertThat(call).isNotNull();
        String settings = InsertionSettings.of(1.0, "label-ref = \"existing\"", "CALL");
        GeneLabelInsertionPlugin plugin = insertion(new SeededRandomProvider(42L), settings);

        TestBirth.run(plugin::onBirth, child, environment);

        // The chain LABEL A, CALL, LABELREF, JMPI, LABELREF starts at x=5; both references carry A'
        List<MutationRecord> records = child.getBirthMutations();
        assertThat(records).hasSize(1);
        int renamed = (int) records.get(0).params()[1];
        assertThat(environment.getMolecule(5, Y).value()).isEqualTo(LABEL_HASH_A);
        assertThat(environment.getMolecule(7, Y).type()).isEqualTo(Config.TYPE_LABELREF);
        assertThat(labelValueAt(7, Y)).as("the inserted call's target").isEqualTo(renamed);
        assertThat(labelValueAt(9, Y)).as("the closing jump's target").isEqualTo(renamed);
    }

    /**
     * The inserted instruction may be a conditional jump. Its label operand refers to the renamed block, as
     * the closing jump does, so execution reaches the block whether the condition holds or not: the
     * jump is neutral when it is inserted and changes the program only once its reference drifts.
     */
    @Test
    void anInsertedConditionalJumpRefersToTheRenamedBlock() {
        placeLabel(2, Y, LABEL_HASH_A);
        placeJump(3, Y, LABEL_HASH_A);
        placeCode(15, Y);
        Integer jfer = Instruction.getInstructionIdByName("JFER");
        assertThat(jfer).isNotNull();
        String settings = InsertionSettings.of(1.0, "label-ref = \"existing\"", "JFER");
        GeneLabelInsertionPlugin plugin = insertion(new SeededRandomProvider(42L), settings);

        TestBirth.run(plugin::onBirth, child, environment);

        // The chain LABEL A, JFER, LABELREF, JMPI, LABELREF starts at x=5; both references carry A'
        List<MutationRecord> records = child.getBirthMutations();
        assertThat(records).hasSize(1);
        int renamed = (int) records.get(0).params()[1];
        assertThat(environment.getMolecule(6, Y).value()).isEqualTo(jfer.intValue());
        assertThat(labelValueAt(7, Y)).as("the inserted jump's target").isEqualTo(renamed);
        assertThat(labelValueAt(9, Y)).as("the closing jump's target").isEqualTo(renamed);
    }

    @Test
    void aLabelALocationInstructionAddressesIsNotCopied() {
        // A is where SKJI sends the data pointer, so moving its value would move that place
        Integer skji = Instruction.getInstructionIdByName("SKJI");
        assertThat(skji).isNotNull();
        placeLabel(2, Y, LABEL_HASH_A);
        place(3, Y, Config.TYPE_CODE, skji);
        place(4, Y, Config.TYPE_LABELREF, LABEL_HASH_A);
        placeJump(5, Y, LABEL_HASH_X);
        placeCode(16, Y);

        assertThat(insertBeforeLabel(42L)).isNull();
        assertEmpty(7, 16);
        assertThat(environment.getMolecule(2, Y).value()).isEqualTo(LABEL_HASH_A);
    }

    @Test
    void aLabelNoJumpAddressesIsNotCopied() {
        placeLabel(2, Y, LABEL_HASH_A);
        placeJump(3, Y, LABEL_HASH_X);
        placeCode(15, Y);

        assertThat(insertBeforeLabel(42L)).isNull();
        assertEmpty(5, 15);
        assertThat(environment.getMolecule(2, Y).value()).isEqualTo(LABEL_HASH_A);
    }

    @Test
    void theChainGoesWhereExecutionDoesNotRunOnInto() {
        // x=6..11 lies behind an ordinary instruction; x=14..20 lies behind the unconditional jump
        for (long seed = 0; seed < 20; seed++) {
            setUp();
            placeLabel(2, Y, LABEL_HASH_A);
            place(3, Y, Config.TYPE_CODE, setiId());
            place(4, Y, Config.TYPE_REGISTER, 0);
            place(5, Y, Config.TYPE_DATA, 1);
            placeJump(12, Y, LABEL_HASH_A);
            placeCode(21, Y);

            MutationRecord record = insertBeforeLabel(seed);

            assertInsertedBeforeLabel(record, 14, 2, LABEL_HASH_A);
            assertEmpty(6, 12);
        }
    }

    @Test
    void anEmptyStretchTheNewbornStartsInGetsNothing() {
        // x=6..11 lies behind an ordinary instruction; x=14..20 lies behind the unconditional jump,
        // and the newborn's instruction pointer starts inside it
        child = Organism.restore(3, 9)
                .parentId(child.getParentId())
                .ip(new int[]{17, Y})
                .dv(new int[]{1, 0})
                .initialPosition(new int[]{17, Y})
                .energy(5000)
                .build(simulation);
        simulation.addOrganism(child);
        placeLabel(2, Y, LABEL_HASH_A);
        place(3, Y, Config.TYPE_CODE, setiId());
        place(4, Y, Config.TYPE_REGISTER, 0);
        place(5, Y, Config.TYPE_DATA, 1);
        placeJump(12, Y, LABEL_HASH_A);
        placeCode(21, Y);

        assertThat(insertBeforeLabel(42L)).isNull();
        assertEmpty(6, 12);
        assertEmpty(14, 21);
    }

    @Test
    void aBodyWhoseOnlyEmptyStretchExecutionPassesThroughGetsNothing() {
        // The only empty stretch lies between an ordinary instruction and the jump behind it
        placeLabel(2, Y, LABEL_HASH_A);
        place(3, Y, Config.TYPE_CODE, setiId());
        place(4, Y, Config.TYPE_REGISTER, 0);
        place(5, Y, Config.TYPE_DATA, 1);
        placeJump(12, Y, LABEL_HASH_A);

        assertThat(insertBeforeLabel(42L)).isNull();
        assertEmpty(6, 12);
        assertThat(environment.getMolecule(2, Y).value())
                .as("a chain that found no room leaves the label as it is").isEqualTo(LABEL_HASH_A);
    }

    /**
     * The renamed value keeps clear of the body's other labels and of the references to them.
     * Labels A and X stand three bits apart, in bits 0 to 2: flipping one of those bits in either
     * would bring it within the tolerance of the references to the other.
     */
    @Test
    void theRenamedValueDrawsNoReferenceAwayFromAnotherLabel() {
        for (long seed = 0; seed < 40; seed++) {
            setUp();
            placeLabel(2, Y, LABEL_HASH_A);
            placeJump(3, Y, LABEL_HASH_X);
            placeLabel(5, Y, LABEL_HASH_X);
            placeJump(6, Y, LABEL_HASH_A);
            placeCode(18, Y);

            MutationRecord record = insertBeforeLabel(seed);

            assertThat(record).isNotNull();
            int flipped = (int) (record.params()[0] ^ record.params()[1]);
            assertThat(Integer.bitCount(flipped)).isEqualTo(1);
            assertThat(flipped & 0b111).as("seed %d flipped one of the bits A and X differ in", seed).isZero();
        }
    }

    /**
     * The walk that asks whether execution runs on into an empty stretch follows the direction vector around
     * the world edge, as the code it reads does.
     */
    @Test
    void anEmptyStretchBehindAJumpAcrossTheWorldEdgeIsUsed() {
        // A at x=28, its jump at x=30 with the reference at x=31; the body owns a cell at x=10, so
        // the arc runs from 28 around the edge to 10 and the empty stretch x=0..9 lies behind the jump.
        placeLabel(28, Y, LABEL_HASH_A);
        placeJump(30, Y, LABEL_HASH_A);
        placeCode(10, Y);

        MutationRecord record = insertBeforeLabel(42L);

        assertInsertedBeforeLabel(record, 0, 28, LABEL_HASH_A);
    }

    @Test
    void anEmptyStretchTooShortForTheWholeChainIsNotUsed() {
        // The empty stretch holds a bare label but not the chain of six cells
        placeLabel(2, Y, LABEL_HASH_A);
        placeJump(3, Y, LABEL_HASH_A);
        placeCode(8, Y);

        assertThat(LABEL_CHAIN_LENGTH).isGreaterThan(3);
        assertThat(insertBeforeLabel(42L)).isNull();
        assertEmpty(5, 8);
        assertThat(environment.getMolecule(2, Y).value()).isEqualTo(LABEL_HASH_A);
    }

    @Test
    void aLabelInsideAnOperandListIsNotCopied() {
        // The LABEL at x=5 stands in SETI's immediate slot, so it opens no block. It carries a value
        // of its own that a jump addresses, and still only A, which opens a block, is copied.
        for (long seed = 0; seed < 10; seed++) {
            setUp();
            placeLabel(2, Y, LABEL_HASH_A);
            place(3, Y, Config.TYPE_CODE, setiId());
            place(4, Y, Config.TYPE_REGISTER, 0);
            placeLabel(5, Y, LABEL_HASH_X);
            placeJump(6, Y, LABEL_HASH_A);
            placeJump(8, Y, LABEL_HASH_X);
            placeCode(20, Y);

            MutationRecord record = insertBeforeLabel(seed);

            assertThat(record).isNotNull();
            assertThat(record.params()[0]).as("seed %d", seed).isEqualTo(LABEL_HASH_A);
        }
    }

    @Test
    void followsANegativeDirectionVector() {
        // Execution runs from high x to low x: A at x=20, its jump at x=19 with the reference at
        // x=18, then the empty stretch x=6..17 down to the boundary at x=5.
        Organism negChild = Organism.restore(3, 9)
                .parentId(1)
                .ip(new int[]{0, 0})
                .dv(new int[]{-1, 0})
                .initialPosition(new int[]{0, 0})
                .energy(5000)
                .build(simulation);
        simulation.addOrganism(negChild);
        int negId = negChild.getId();
        environment.setMolecule(new Molecule(Config.TYPE_LABEL, LABEL_HASH_A), negId, new int[]{20, Y});
        environment.setMolecule(new Molecule(Config.TYPE_CODE, jmpiId()), negId, new int[]{19, Y});
        environment.setMolecule(new Molecule(Config.TYPE_LABELREF, LABEL_HASH_A), negId, new int[]{18, Y});
        environment.setMolecule(new Molecule(Config.TYPE_CODE, 42), negId, new int[]{5, Y});

        GeneLabelInsertionPlugin plugin = insertion(new SeededRandomProvider(42L), setiSettings());
        TestBirth.run(plugin::onBirth, negChild, environment);

        List<MutationRecord> records = negChild.getBirthMutations();
        assertThat(records).hasSize(1);
        int renamed = (int) records.get(0).params()[1];
        // The chain occupies the six cells of the stretch with the smallest coordinates and reads downwards
        assertThat(environment.getMolecule(11, Y).type()).isEqualTo(Config.TYPE_LABEL);
        assertThat(environment.getMolecule(11, Y).value()).isEqualTo(LABEL_HASH_A);
        assertThat(environment.getMolecule(10, Y).value()).isEqualTo(setiId());
        assertThat(environment.getMolecule(7, Y).value()).isEqualTo(jmpiId());
        assertThat(environment.getMolecule(6, Y).type()).isEqualTo(Config.TYPE_LABELREF);
        assertThat(labelValueAt(6, Y)).isEqualTo(renamed);
        assertThat(labelValueAt(20, Y)).isEqualTo(renamed);
    }

    /**
     * The plugin leaves out what execution does not go on behind, a conditional skip here,
     * whatever weight it is given, and draws only from the rest.
     */
    @Test
    void leavesOutAConditionalSkipWhateverItsWeight() {
        String text = """
                insertion-rate = 1.0
                instruction-weights {
                  default = 0
                  families {
                    "org.evochora.runtime.isa.instructions.DataInstruction" { weight = 1, default = 0, opcodes { SETI = 1 } }
                    "org.evochora.runtime.isa.instructions.ConditionalSkipInstruction" { weight = 100, default = 1 }
                  }
                }
                args { register { range = [0, 7] }, data { range = [0, 255] } }
                """;
        for (long seed = 0; seed < 20; seed++) {
            setUp();
            placeLabel(2, Y, LABEL_HASH_A);
            placeJump(3, Y, LABEL_HASH_A);
            placeCode(16, Y);
            GeneLabelInsertionPlugin plugin = insertion(new SeededRandomProvider(seed), text);

            TestBirth.run(plugin::onBirth, child, environment);

            assertThat(environment.getMolecule(6, Y).value()).as("seed %d", seed).isEqualTo(setiId());
        }
    }

    @Test
    void withEveryOpcodeWeightedInsertsOnlyWhatExecutionGoesOnBehind() {
        String text = """
                insertion-rate = 1.0
                instruction-weights { default = 1, families {} }
                args {
                  register { range = [0, 7] }, location-register { range = [0, 3] }, data { range = [0, 255] }
                  label-ref = "existing", vector = "unit"
                }
                """;
        for (long seed = 0; seed < 60; seed++) {
            setUp();
            placeLabel(2, Y, LABEL_HASH_A);
            placeJump(3, Y, LABEL_HASH_A);
            placeCode(16, Y);
            GeneLabelInsertionPlugin plugin = insertion(new SeededRandomProvider(seed), text);

            TestBirth.run(plugin::onBirth, child, environment);

            assertThat(child.getBirthMutations()).as("seed %d", seed).hasSize(1);
            int insertedOpcode = environment.getMolecule(6, Y).value();
            assertThat(Instruction.skipsNext(insertedOpcode))
                    .as("seed %d inserted %s", seed, Instruction.getInstructionNameById(insertedOpcode))
                    .isFalse();
            assertThat(Instruction.neverFallsThrough(insertedOpcode))
                    .as("seed %d inserted %s", seed, Instruction.getInstructionNameById(insertedOpcode))
                    .isFalse();
        }
    }

    @Test
    void isStateless() {
        GeneLabelInsertionPlugin plugin = insertion(new SeededRandomProvider(42L), setiSettings());

        assertThat(plugin.saveState()).isEmpty();
        plugin.loadState(new byte[0]);
    }

    @Test
    void zeroRateNeverMutates() {
        placeLabel(2, Y, LABEL_HASH_A);
        placeJump(3, Y, LABEL_HASH_A);
        placeCode(15, Y);

        GeneLabelInsertionPlugin plugin = insertion(new SeededRandomProvider(42L),
                InsertionSettings.of(0.0, "register { range = [0, 7] }", "ADDR"));
        TestBirth.run(plugin::onBirth, child, environment);

        assertThat(child.getBirthMutations()).isNull();
        assertEmpty(5, 15);
    }
}
