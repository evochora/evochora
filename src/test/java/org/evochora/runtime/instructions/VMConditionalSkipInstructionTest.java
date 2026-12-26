package org.evochora.runtime.instructions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import org.evochora.runtime.Config;
import org.evochora.runtime.Simulation;
import org.evochora.runtime.isa.Instruction;
import org.evochora.runtime.isa.RegisterBank;
import org.evochora.runtime.isa.instructions.ConditionalSkipInstruction;
import org.evochora.runtime.model.Environment;
import org.evochora.runtime.model.LocationValue;
import org.evochora.runtime.model.Molecule;
import org.evochora.runtime.model.Organism;
import org.evochora.runtime.model.ValueBounds;
import org.evochora.test.utils.EnvironmentTestUtils;
import org.evochora.test.utils.SimulationTestUtils;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Contains low-level unit tests for the execution of conditional instructions by the virtual machine.
 * Each test verifies that an instruction correctly decides whether to execute or skip the following
 * instruction based on the condition being tested.
 * These tests operate on an in-memory simulation and do not require external resources.
 */
public class VMConditionalSkipInstructionTest {

    private Environment environment;
    private Organism org;
    private Simulation sim;
    private final int[] startPos = new int[]{5, 5};

    @BeforeAll
    static void init() {
        Instruction.init();
    }

    @BeforeEach
    void setUp() {
        environment = EnvironmentTestUtils.createEnvironment(new int[]{96, 96}, true);
        sim = SimulationTestUtils.createSimulation(environment);
        // Create a dummy organism to ensure the main test organism does not have ID 0
        Organism.create(sim, new int[]{-1, -1}, 1);
        org = Organism.create(sim, startPos, 1000);
        sim.addOrganism(org);
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 0).toInt());
    }

    private void placeInstruction(String name, Integer... args) {
        int opcode = Instruction.getInstructionIdByName(name);
        environment.setMolecule(new Molecule(Config.TYPE_CODE, opcode), org.getIp());
        int[] currentPos = org.getIp();
        for (int arg : args) {
            currentPos = org.getNextInstructionPosition(currentPos, org.getDv(), environment);
            environment.setMolecule(new Molecule(Config.TYPE_DATA, arg), currentPos);
        }
    }

    private void placeInstructionWithVector(String name, int... vector) {
        int opcode = Instruction.getInstructionIdByName(name);
        environment.setMolecule(new Molecule(Config.TYPE_CODE, opcode), org.getIp());
        int[] currentPos = org.getIp();
        for (int val : vector) {
            currentPos = org.getNextInstructionPosition(currentPos, org.getDv(), environment);
            environment.setMolecule(new Molecule(Config.TYPE_DATA, val), currentPos);
        }
    }

    /**
     * Helper method to place a standard "marker" instruction (ADDI %DR0, 1)
     * after the instruction being tested, followed by a WAIT to stop instant-skip.
     * This allows tests to easily check if the marker instruction was executed or skipped.
     * @param instructionLength The length of the preceding instruction, to calculate placement.
     */
    private void placeFollowingAddi(int instructionLength) {
        int[] nextIp = org.getIp();
        for (int i = 0; i < instructionLength; i++) {
            nextIp = org.getNextInstructionPosition(nextIp, org.getDv(), environment);
        }

        int addiOpcode = Instruction.getInstructionIdByName("ADDI");
        environment.setMolecule(new Molecule(Config.TYPE_CODE, addiOpcode), nextIp);
        int[] arg1Ip = org.getNextInstructionPosition(nextIp, org.getDv(), environment);
        environment.setMolecule(new Molecule(Config.TYPE_DATA, 0), arg1Ip);
        int[] arg2Ip = org.getNextInstructionPosition(arg1Ip, org.getDv(), environment);
        environment.setMolecule(new Molecule(Config.TYPE_DATA, 1), arg2Ip);

        // Place WAIT after ADDI to stop instant-skip loop (NOP/empty cells are instant-skip)
        int[] waitIp = org.getNextInstructionPosition(arg2Ip, org.getDv(), environment);
        int waitOpcode = Instruction.getInstructionIdByName("WAIT");
        environment.setMolecule(new Molecule(Config.TYPE_CODE, waitOpcode), waitIp);
    }

    private void assertNoInstructionFailure() {
        assertThat(org.isInstructionFailed()).as("Instruction failed: " + org.getFailureReason()).isFalse();
    }

    /**
     * Tests that IFR (If Equal Register) executes the next instruction when the condition is true.
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testIfr_TrueCondition_ExecutesNext() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 0).toInt());
        org.writeOperand(1, new Molecule(Config.TYPE_DATA, 0).toInt());
        placeInstruction("IFR", 0, 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("IFR"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 1).toInt());
        assertNoInstructionFailure();
    }

    /**
     * Tests that IFR (If Equal Register) skips the next instruction when the condition is false.
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testIfr_FalseCondition_SkipsNext() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 0).toInt());
        org.writeOperand(1, new Molecule(Config.TYPE_DATA, 1).toInt());
        placeInstruction("IFR", 0, 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("IFR"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 0).toInt());
        assertNoInstructionFailure();
    }

    /**
     * Tests that IFI (If Equal Immediate) executes the next instruction when the condition is true.
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testIfi_TrueCondition_ExecutesNext() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 0).toInt());
        placeInstruction("IFI", 0, 0);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("IFI"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 1).toInt());
        assertNoInstructionFailure();
    }

    /**
     * Tests that IFI (If Equal Immediate) skips the next instruction when the condition is false.
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testIfi_FalseCondition_SkipsNext() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 1).toInt());
        placeInstruction("IFI", 0, 0);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("IFI"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 1).toInt());
        assertNoInstructionFailure();
    }

    /**
     * Tests that IFS (If Equal Stack) executes the next instruction when the condition is true.
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testIfs_TrueCondition_ExecutesNext() {
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 5).toInt());
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 5).toInt());
        placeInstruction("IFS");
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("IFS"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 1).toInt());
        assertNoInstructionFailure();
    }

    /**
     * Tests that IFS (If Equal Stack) skips the next instruction when the condition is false.
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testIfs_FalseCondition_SkipsNext() {
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 10).toInt());
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 5).toInt());
        placeInstruction("IFS");
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("IFS"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 0).toInt());
        assertNoInstructionFailure();
    }

    /**
     * Tests that LTR (Less Than Register) executes the next instruction when the condition is true.
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testLtr_TrueCondition_ExecutesNext() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 1).toInt());
        org.writeOperand(1, new Molecule(Config.TYPE_DATA, 2).toInt());
        placeInstruction("LTR", 0, 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("LTR"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 2).toInt());
        assertNoInstructionFailure();
    }

    /**
     * Tests that LTR (Less Than Register) skips the next instruction when the condition is false.
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testLtr_FalseCondition_SkipsNext() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 2).toInt());
        org.writeOperand(1, new Molecule(Config.TYPE_DATA, 1).toInt());
        placeInstruction("LTR", 0, 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("LTR"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 2).toInt());
        assertNoInstructionFailure();
    }

    /**
     * Tests that LTI (Less Than Immediate) executes the next instruction when the condition is true.
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testLti_TrueCondition_ExecutesNext() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 1).toInt());
        placeInstruction("LTI", 0, 2);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("LTI"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 2).toInt());
        assertNoInstructionFailure();
    }

    /**
     * Tests that LTI (Less Than Immediate) skips the next instruction when the condition is false.
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testLti_FalseCondition_SkipsNext() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 2).toInt());
        placeInstruction("LTI", 0, 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("LTI"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 2).toInt());
        assertNoInstructionFailure();
    }

    /**
     * Tests that LTS (Less Than Stack) executes the next instruction when the condition is true.
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testLts_TrueCondition_ExecutesNext() {
        // op1 (top) < op2 -> true: push 2, then 1 -> op1=1, op2=2
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 2).toInt());
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 1).toInt());
        placeInstruction("LTS");
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("LTS"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 1).toInt());
        assertNoInstructionFailure();
    }

    /**
     * Tests that LTS (Less Than Stack) skips the next instruction when the condition is false.
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testLts_FalseCondition_SkipsNext() {
        // op1 (top) < op2 -> false: push 1, then 2 -> op1=2, op2=1
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 1).toInt());
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 2).toInt());
        placeInstruction("LTS");
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("LTS"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 0).toInt());
        assertNoInstructionFailure();
    }

    /**
     * Tests that GTR (Greater Than Register) executes the next instruction when the condition is true.
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testGtr_TrueCondition_ExecutesNext() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 3).toInt());
        org.writeOperand(1, new Molecule(Config.TYPE_DATA, 2).toInt());
        placeInstruction("GTR", 0, 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("GTR"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 4).toInt());
        assertNoInstructionFailure();
    }

    /**
     * Tests that GTR (Greater Than Register) skips the next instruction when the condition is false.
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testGtr_FalseCondition_SkipsNext() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 1).toInt());
        org.writeOperand(1, new Molecule(Config.TYPE_DATA, 2).toInt());
        placeInstruction("GTR", 0, 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("GTR"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 1).toInt());
        assertNoInstructionFailure();
    }

    /**
     * Tests that GTI (Greater Than Immediate) executes the next instruction when the condition is true.
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testGti_TrueCondition_ExecutesNext() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 2).toInt());
        placeInstruction("GTI", 0, 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("GTI"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 3).toInt());
        assertNoInstructionFailure();
    }

    /**
     * Tests that GTI (Greater Than Immediate) skips the next instruction when the condition is false.
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testGti_FalseCondition_SkipsNext() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 1).toInt());
        placeInstruction("GTI", 0, 2);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("GTI"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 1).toInt());
        assertNoInstructionFailure();
    }

    /**
     * Tests that GTS (Greater Than Stack) executes the next instruction when the condition is true.
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testGts_TrueCondition_ExecutesNext() {
        // op1 (top) > op2 -> true: push 1, then 2 -> op1=2, op2=1
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 1).toInt());
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 2).toInt());
        placeInstruction("GTS");
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("GTS"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 1).toInt());
        assertNoInstructionFailure();
    }

    /**
     * Tests that GTS (Greater Than Stack) skips the next instruction when the condition is false.
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testGts_FalseCondition_SkipsNext() {
        // op1 (top) > op2 -> false: push 2, then 1 -> op1=1, op2=2
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 2).toInt());
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 1).toInt());
        placeInstruction("GTS");
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("GTS"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 0).toInt());
        assertNoInstructionFailure();
    }

    /**
     * Tests that IFTR (If Type Equal Register) executes the next instruction when the condition is true.
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testIftr_TrueCondition_ExecutesNext() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 7).toInt());
        org.writeOperand(1, new Molecule(Config.TYPE_DATA, 9).toInt());
        placeInstruction("IFTR", 0, 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("IFTR"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 8).toInt());
        assertNoInstructionFailure();
    }

    /**
     * Tests that IFTR (If Type Equal Register) skips the next instruction when the condition is false.
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testIftr_FalseCondition_SkipsNext() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 0).toInt());
        org.writeOperand(1, new Molecule(Config.TYPE_CODE, 2).toInt());
        placeInstruction("IFTR", 0, 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("IFTR"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 0).toInt());
        assertNoInstructionFailure();
    }

    /**
     * Tests that IFTI (If Type Equal Immediate) executes the next instruction when the condition is true.
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testIfti_TrueCondition_ExecutesNext() {
        // Register TYPE_DATA, Immediate TYPE_DATA (von placeInstruction) -> true
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 0).toInt());
        placeInstruction("IFTI", 0, 123);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("IFTI"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 1).toInt());
        assertNoInstructionFailure();
    }

    /**
     * Tests that IFTI (If Type Equal Immediate) skips the next instruction when the condition is false.
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testIfti_FalseCondition_SkipsNext() {
        // Register TYPE_CODE, Immediate TYPE_DATA -> false
        org.writeOperand(0, new Molecule(Config.TYPE_CODE, 5).toInt());
        placeInstruction("IFTI", 0, 123);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("IFTI"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_CODE, 5).toInt());
        assertNoInstructionFailure();
    }

    /**
     * Tests that IFTS (If Type Equal Stack) executes the next instruction when the condition is true.
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testIfts_TrueCondition_ExecutesNext() {
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 1).toInt());
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 2).toInt());
        placeInstruction("IFTS");
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("IFTS"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 1).toInt());
        assertNoInstructionFailure();
    }

    /**
     * Tests that IFMR (If Memory owned Register) skips the next instruction when the target is not owned.
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testIfmr_NotOwned_SkipsNext() {
        org.writeOperand(1, new int[]{0, 1}); // unit vector
        placeInstruction("IFMR", 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("IFMR"), environment));
        sim.tick();
        sim.tick();
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 0).toInt());
        assertNoInstructionFailure();
    }

    /**
     * Tests that IFMR (If Memory owned Register) executes the next instruction when the target is owned.
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testIfmr_Owned_ExecutesNext() {
        org.writeOperand(1, new int[]{0, 1}); // unit vector
        int[] target = org.getTargetCoordinate(org.getDp(0), new int[]{0, 1}, environment);        environment.setOwnerId(org.getId(), target);
        placeInstruction("IFMR", 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("IFMR"), environment));
        sim.tick();
        sim.tick();
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 1).toInt());
        assertNoInstructionFailure();
    }

    /**
     * Tests that IFMI (If Memory owned Immediate) skips the next instruction when the target is not owned.
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testIfmi_NotOwned_SkipsNext() {
        placeInstructionWithVector("IFMI", 0, 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("IFMI"), environment));
        sim.tick();
        sim.tick();
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 0).toInt());
        assertNoInstructionFailure();
    }

    /**
     * Tests that IFMS (If Memory owned Stack) skips the next instruction when the target is not owned.
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testIfms_NotOwned_SkipsNext() {
        org.getDataStack().push(new int[]{0, 1});
        placeInstruction("IFMS");
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("IFMS"), environment));
        sim.tick();
        sim.tick();
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 0).toInt());
        assertNoInstructionFailure();
    }

    /**
     * A vector that names no neighbour is a displacement like any other: it is mapped to the nearest
     * cell and the condition is evaluated there, rather than the instruction failing. Two axes are
     * equally near for 1|-1, and the one negative component among them sends it to the negative
     * second axis. The cell there belongs to nobody, so the condition does not hold and the
     * following instruction is skipped.
     */
    @Test
    @Tag("unit")
    void testIfmr_NonUnitVector_EvaluatesAtTheNearestNeighbour() {
        org.writeOperand(1, new int[]{1, -1});
        placeInstruction("IFMR", 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("IFMR"), environment));
        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0))
                .as("the condition does not hold, so the next instruction is skipped")
                .isEqualTo(new Molecule(Config.TYPE_DATA, 0).toInt());
        assertNoInstructionFailure();
    }

    /**
     * The counterpart: with the cell the mapping selects owned by the organism, the same condition
     * holds and the following instruction runs. Together with the previous test this shows the
     * condition is evaluated at that cell rather than merely not failing.
     */
    @Test
    @Tag("unit")
    void testIfmr_NonUnitVector_HoldsWhenTheNearestNeighbourIsOwned() {
        org.writeOperand(1, new int[]{1, -1});
        int[] nearest = org.getTargetCoordinate(org.getDp(0), new int[]{0, -1}, environment);
        environment.setOwnerId(org.getId(), nearest);

        placeInstruction("IFMR", 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("IFMR"), environment));
        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0))
                .as("the condition holds, so the next instruction runs")
                .isNotEqualTo(new Molecule(Config.TYPE_DATA, 0).toInt());
        assertNoInstructionFailure();
    }

    /**
     * The passability test maps its vector like the ownership test does. Two axes are equally near
     * for 1|-1, and the one negative component among them selects the negative second axis; a cell
     * another organism holds is not passable, so the following instruction is skipped.
     */
    @Test
    @Tag("unit")
    void testIfpr_NonUnitVector_EvaluatesAtTheNearestNeighbour() {
        org.writeOperand(1, new int[]{1, -1});
        int[] nearest = org.getTargetCoordinate(org.getDp(0), new int[]{0, -1}, environment);
        environment.setMolecule(new Molecule(Config.TYPE_STRUCTURE, 1), 4242, nearest);

        placeInstruction("IFPR", 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("IFPR"), environment));
        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0))
                .as("the cell is held by someone else, so the next instruction is skipped")
                .isEqualTo(new Molecule(Config.TYPE_DATA, 0).toInt());
        assertNoInstructionFailure();
    }

    /**
     * The counterpart: with the cell the mapping selects left empty, the same condition holds and
     * the following instruction runs.
     */
    @Test
    @Tag("unit")
    void testIfpr_NonUnitVector_HoldsWhenTheNearestNeighbourIsEmpty() {
        org.writeOperand(1, new int[]{1, -1});

        placeInstruction("IFPR", 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("IFPR"), environment));
        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0))
                .as("an empty cell is passable, so the next instruction runs")
                .isNotEqualTo(new Molecule(Config.TYPE_DATA, 0).toInt());
        assertNoInstructionFailure();
    }

    /**
     * A condition without a displacement asks about the cell the data pointer stands on.
     */
    @Test
    @Tag("unit")
    void testIfmr_WithoutADisplacement_TestsTheCellUnderTheDataPointer() {
        org.writeOperand(1, new int[]{0, 0});
        environment.setOwnerId(org.getId(), org.getDp(0));

        placeInstruction("IFMR", 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("IFMR"), environment));
        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0))
                .as("the organism owns the cell it stands on, so the next instruction runs")
                .isNotEqualTo(new Molecule(Config.TYPE_DATA, 0).toInt());
        assertNoInstructionFailure();
    }

    /**
     * Tests that IFTS (If Type Equal Stack) skips the next instruction when the condition is false.
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testIfts_FalseCondition_SkipsNext() {
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 1).toInt());
        org.getDataStack().push(new Molecule(Config.TYPE_CODE, 2).toInt());
        placeInstruction("IFTS");
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("IFTS"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 0).toInt());
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testInr_TrueCondition_ExecutesNext() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 0).toInt());
        org.writeOperand(1, new Molecule(Config.TYPE_DATA, 1).toInt());
        placeInstruction("INR", 0, 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("INR"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 1).toInt());
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testInr_FalseCondition_SkipsNext() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 0).toInt());
        org.writeOperand(1, new Molecule(Config.TYPE_DATA, 0).toInt());
        placeInstruction("INR", 0, 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("INR"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 0).toInt());
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testIni_TrueCondition_ExecutesNext() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 1).toInt());
        placeInstruction("INI", 0, 0);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("INI"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 2).toInt());
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testIni_FalseCondition_SkipsNext() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 0).toInt());
        placeInstruction("INI", 0, 0);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("INI"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 0).toInt());
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testIns_TrueCondition_ExecutesNext() {
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 10).toInt());
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 5).toInt());
        placeInstruction("INS");
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("INS"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 1).toInt());
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testIns_FalseCondition_SkipsNext() {
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 5).toInt());
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 5).toInt());
        placeInstruction("INS");
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("INS"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 0).toInt());
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testGetr_TrueCondition_ExecutesNext() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 2).toInt());
        org.writeOperand(1, new Molecule(Config.TYPE_DATA, 1).toInt());
        placeInstruction("GETR", 0, 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("GETR"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 3).toInt());
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testGetr_FalseCondition_SkipsNext() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 1).toInt());
        org.writeOperand(1, new Molecule(Config.TYPE_DATA, 2).toInt());
        placeInstruction("GETR", 0, 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("GETR"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 1).toInt());
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testGeti_TrueCondition_ExecutesNext() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 2).toInt());
        placeInstruction("GETI", 0, 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("GETI"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 3).toInt());
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testGeti_FalseCondition_SkipsNext() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 1).toInt());
        placeInstruction("GETI", 0, 2);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("GETI"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 1).toInt());
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testGets_TrueCondition_ExecutesNext() {
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 1).toInt());
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 2).toInt());
        placeInstruction("GETS");
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("GETS"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 1).toInt());
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testGets_FalseCondition_SkipsNext() {
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 2).toInt());
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 1).toInt());
        placeInstruction("GETS");
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("GETS"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 0).toInt());
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testLetr_TrueCondition_ExecutesNext() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 1).toInt());
        org.writeOperand(1, new Molecule(Config.TYPE_DATA, 2).toInt());
        placeInstruction("LETR", 0, 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("LETR"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 2).toInt());
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testLetr_FalseCondition_SkipsNext() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 2).toInt());
        org.writeOperand(1, new Molecule(Config.TYPE_DATA, 1).toInt());
        placeInstruction("LETR", 0, 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("LETR"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 2).toInt());
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testLeti_TrueCondition_ExecutesNext() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 1).toInt());
        placeInstruction("LETI", 0, 2);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("LETI"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 2).toInt());
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testLeti_FalseCondition_SkipsNext() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 2).toInt());
        placeInstruction("LETI", 0, 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("LETI"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 2).toInt());
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testLets_TrueCondition_ExecutesNext() {
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 2).toInt());
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 1).toInt());
        placeInstruction("LETS");
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("LETS"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 1).toInt());
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testLets_FalseCondition_SkipsNext() {
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 1).toInt());
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 2).toInt());
        placeInstruction("LETS");
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("LETS"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 0).toInt());
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testIntr_TrueCondition_ExecutesNext() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 0).toInt());
        org.writeOperand(1, new Molecule(Config.TYPE_CODE, 2).toInt());
        placeInstruction("INTR", 0, 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("INTR"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 1).toInt());
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testIntr_FalseCondition_SkipsNext() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 7).toInt());
        org.writeOperand(1, new Molecule(Config.TYPE_DATA, 9).toInt());
        placeInstruction("INTR", 0, 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("INTR"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 7).toInt());
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testInti_TrueCondition_ExecutesNext() {
        org.writeOperand(0, new Molecule(Config.TYPE_CODE, 5).toInt());
        placeInstruction("INTI", 0, 123);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("INTI"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_CODE, 6).toInt());
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testInti_FalseCondition_SkipsNext() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 0).toInt());
        placeInstruction("INTI", 0, 123);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("INTI"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 0).toInt());
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testInts_TrueCondition_ExecutesNext() {
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 1).toInt());
        org.getDataStack().push(new Molecule(Config.TYPE_CODE, 2).toInt());
        placeInstruction("INTS");
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("INTS"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 1).toInt());
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testInts_FalseCondition_SkipsNext() {
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 1).toInt());
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 2).toInt());
        placeInstruction("INTS");
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("INTS"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 0).toInt());
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testInmr_NotOwned_ExecutesNext() {
        org.writeOperand(1, new int[]{0, 1}); // unit vector
        placeInstruction("INMR", 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("INMR"), environment));
        sim.tick();
        sim.tick();
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 1).toInt());
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testInmr_Owned_SkipsNext() {
        org.writeOperand(1, new int[]{0, 1}); // unit vector
        int[] target = org.getTargetCoordinate(org.getDp(0), new int[]{0, 1}, environment);
        environment.setOwnerId(org.getId(), target);
        placeInstruction("INMR", 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("INMR"), environment));
        sim.tick();
        sim.tick();
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 0).toInt());
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testInmi_NotOwned_ExecutesNext() {
        placeInstructionWithVector("INMI", 0, 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("INMI"), environment));
        sim.tick();
        sim.tick();
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 1).toInt());
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testInmi_Owned_SkipsNext() {
        int[] target = org.getTargetCoordinate(org.getDp(0), new int[]{0, 1}, environment);
        environment.setOwnerId(org.getId(), target);
        placeInstructionWithVector("INMI", 0, 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("INMI"), environment));
        sim.tick();
        sim.tick();
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 0).toInt());
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testInms_NotOwned_ExecutesNext() {
        org.getDataStack().push(new int[]{0, 1});
        placeInstruction("INMS");
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("INMS"), environment));
        sim.tick();
        sim.tick();
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 1).toInt());
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testInms_Owned_SkipsNext() {
        int[] target = org.getTargetCoordinate(org.getDp(0), new int[]{0, 1}, environment);
        environment.setOwnerId(org.getId(), target);
        org.getDataStack().push(new int[]{0, 1});
        placeInstruction("INMS");
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("INMS"), environment));
        sim.tick();
        sim.tick();
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 0).toInt());
        assertNoInstructionFailure();
    }

    // ===== Foreign Ownership Tests (IFF*, INF*) =====

    @Test
    @Tag("unit")
    void testIffr_Foreign_ExecutesNext() {
        org.writeOperand(1, new int[]{0, 1}); // unit vector
        int[] target = org.getTargetCoordinate(org.getDp(0), new int[]{0, 1}, environment);
        environment.setOwnerId(999, target); // Foreign owner
        placeInstruction("IFFR", 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("IFFR"), environment));
        sim.tick();
        sim.tick();
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 1).toInt());
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testIffr_NotForeign_SkipsNext() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 0).toInt());
        org.writeOperand(1, new int[]{0, 1}); // unit vector
        // Vacant (no owner) - not foreign
        placeInstruction("IFFR", 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("IFFR"), environment));
        sim.tick();
        sim.tick();
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 0).toInt());
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testIffr_Own_SkipsNext() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 0).toInt());
        org.writeOperand(1, new int[]{0, 1}); // unit vector
        int[] target = org.getTargetCoordinate(org.getDp(0), new int[]{0, 1}, environment);
        environment.setOwnerId(org.getId(), target); // Own
        placeInstruction("IFFR", 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("IFFR"), environment));
        sim.tick();
        sim.tick();
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 0).toInt());
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testInfr_Foreign_SkipsNext() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 0).toInt());
        org.writeOperand(1, new int[]{0, 1}); // unit vector
        int[] target = org.getTargetCoordinate(org.getDp(0), new int[]{0, 1}, environment);
        environment.setOwnerId(999, target); // Foreign owner
        placeInstruction("INFR", 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("INFR"), environment));
        sim.tick();
        sim.tick();
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 0).toInt());
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testInfr_NotForeign_ExecutesNext() {
        org.writeOperand(1, new int[]{0, 1}); // unit vector
        // Vacant (no owner) - should execute next
        placeInstruction("INFR", 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("INFR"), environment));
        sim.tick();
        sim.tick();
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 1).toInt());
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testIffi_Foreign_ExecutesNext() {
        int[] target = org.getTargetCoordinate(org.getDp(0), new int[]{0, 1}, environment);
        environment.setOwnerId(999, target); // Foreign owner
        placeInstructionWithVector("IFFI", 0, 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("IFFI"), environment));
        sim.tick();
        sim.tick();
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 1).toInt());
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testInfi_Foreign_SkipsNext() {
        int[] target = org.getTargetCoordinate(org.getDp(0), new int[]{0, 1}, environment);
        environment.setOwnerId(999, target); // Foreign owner - INFI should skip when foreign
        placeInstructionWithVector("INFI", 0, 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("INFI"), environment));
        sim.tick();
        sim.tick();
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 0).toInt());
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testIffs_Foreign_ExecutesNext() {
        org.getDataStack().push(new int[]{0, 1});
        int[] target = org.getTargetCoordinate(org.getDp(0), new int[]{0, 1}, environment);
        environment.setOwnerId(999, target); // Foreign owner
        placeInstruction("IFFS");
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("IFFS"), environment));
        sim.tick();
        sim.tick();
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 1).toInt());
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testInfs_Foreign_SkipsNext() {
        org.getDataStack().push(new int[]{0, 1});
        int[] target = org.getTargetCoordinate(org.getDp(0), new int[]{0, 1}, environment);
        environment.setOwnerId(999, target); // Foreign owner - INFS should skip when foreign
        placeInstruction("INFS");
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("INFS"), environment));
        sim.tick();
        sim.tick();
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 0).toInt());
        assertNoInstructionFailure();
    }

    // ===== Location Register State Tests (IFSL, INSL) =====

    @Test
    @Tag("unit")
    void testIfsl_Set_ExecutesNext() {
        org.writeLocationOperand(RegisterBank.LR.base, new int[]{3, 4});
        placeInstruction("IFSL", RegisterBank.LR.base);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("IFSL"), environment));
        sim.tick();
        sim.tick();
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 1).toInt());
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testIfsl_NoPosition_SkipsNext() {
        placeInstruction("IFSL", RegisterBank.LR.base);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("IFSL"), environment));
        sim.tick();
        sim.tick();
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 0).toInt());
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testInsl_NoPosition_ExecutesNext() {
        placeInstruction("INSL", RegisterBank.LR.base);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("INSL"), environment));
        sim.tick();
        sim.tick();
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 1).toInt());
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testInsl_Set_SkipsNext() {
        org.writeLocationOperand(RegisterBank.LR.base, new int[]{3, 4});
        placeInstruction("INSL", RegisterBank.LR.base);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("INSL"), environment));
        sim.tick();
        sim.tick();
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 0).toInt());
        assertNoInstructionFailure();
    }

    /**
     * The zero vector is an ordinary position, so a register holding it counts as set.
     */
    @Test
    @Tag("unit")
    void testIfsl_ZeroVector_CountsAsSet() {
        org.writeLocationOperand(RegisterBank.LR.base, new int[]{0, 0});
        placeInstruction("IFSL", RegisterBank.LR.base);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("IFSL"), environment));
        sim.tick();
        sim.tick();
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 1).toInt());
        assertNoInstructionFailure();
    }

    /**
     * INS compares the two top values of the data stack. The generic path reads any name beginning
     * with "IN" as a negated comparison, so an instruction whose name starts the same way and means
     * something else has to be matched by its full name before that path is reached.
     */
    @Test
    @Tag("unit")
    void testIns_StillComparesTwoStackValues() {
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 7).toInt());
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 8).toInt());
        placeInstruction("INS");
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("INS"), environment));
        sim.tick();
        sim.tick();
        assertThat(org.readOperand(0))
                .as("INS executes the next instruction when the two values differ")
                .isEqualTo(new Molecule(Config.TYPE_DATA, 1).toInt());
        assertNoInstructionFailure();
    }

    // ===== Vacant Ownership Tests (IFV*, INV*) =====

    @Test
    @Tag("unit")
    void testIfvr_Vacant_ExecutesNext() {
        org.writeOperand(1, new int[]{0, 1}); // unit vector
        // Vacant (no owner, ownerId == 0)
        placeInstruction("IFVR", 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("IFVR"), environment));
        sim.tick();
        sim.tick();
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 1).toInt());
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testIfvr_NotVacant_SkipsNext() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 0).toInt());
        org.writeOperand(1, new int[]{0, 1}); // unit vector
        int[] target = org.getTargetCoordinate(org.getDp(0), new int[]{0, 1}, environment);
        environment.setOwnerId(999, target); // Foreign owner
        placeInstruction("IFVR", 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("IFVR"), environment));
        sim.tick();
        sim.tick();
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 0).toInt());
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testIfvr_Own_SkipsNext() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 0).toInt());
        org.writeOperand(1, new int[]{0, 1}); // unit vector
        int[] target = org.getTargetCoordinate(org.getDp(0), new int[]{0, 1}, environment);
        environment.setOwnerId(org.getId(), target); // Own
        placeInstruction("IFVR", 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("IFVR"), environment));
        sim.tick();
        sim.tick();
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 0).toInt());
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testInvr_Vacant_SkipsNext() {
        org.writeOperand(1, new int[]{0, 1}); // unit vector
        // Vacant (no owner)
        placeInstruction("INVR", 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("INVR"), environment));
        sim.tick();
        sim.tick();
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 0).toInt());
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testInvr_NotVacant_ExecutesNext() {
        org.writeOperand(1, new int[]{0, 1}); // unit vector
        int[] target = org.getTargetCoordinate(org.getDp(0), new int[]{0, 1}, environment);
        environment.setOwnerId(999, target); // Foreign owner
        placeInstruction("INVR", 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("INVR"), environment));
        sim.tick();
        sim.tick();
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 1).toInt());
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testIfvi_Vacant_ExecutesNext() {
        // Vacant (no owner) - IFVI should execute next when vacant
        placeInstructionWithVector("IFVI", 0, 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("IFVI"), environment));
        sim.tick();
        sim.tick();
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 1).toInt());
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testInvi_Vacant_SkipsNext() {
        // Vacant (no owner) - INVI should skip when vacant
        placeInstructionWithVector("INVI", 0, 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("INVI"), environment));
        sim.tick();
        sim.tick();
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 0).toInt());
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testIfvs_Vacant_ExecutesNext() {
        org.getDataStack().push(new int[]{0, 1});
        // Vacant (no owner) - IFVS should execute next when vacant
        placeInstruction("IFVS");
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("IFVS"), environment));
        sim.tick();
        sim.tick();
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 1).toInt());
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testInvs_Vacant_SkipsNext() {
        org.getDataStack().push(new int[]{0, 1});
        // Vacant (no owner) - INVS should skip when vacant
        placeInstruction("INVS");
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("INVS"), environment));
        sim.tick();
        sim.tick();
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 0).toInt());
        assertNoInstructionFailure();
    }

    // ===== Error State Tests (IFER, INER) =====

    /**
     * Tests that IFER (If Error) executes the next instruction when the previous instruction failed.
     * Simulates a prior failure via {@code instructionFailed()}, then verifies IFER treats the
     * condition as true and does not skip.
     */
    @Test
    @Tag("unit")
    void testIfer_PreviousFailed_ExecutesNext() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 0).toInt());
        org.instructionFailed("simulated failure for test");

        placeInstruction("IFER");
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("IFER"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 1).toInt());
    }

    /**
     * Tests that IFER (If Error) skips the next instruction when the previous instruction did not fail.
     * No prior failure is set, so IFER should skip.
     */
    @Test
    @Tag("unit")
    void testIfer_PreviousSucceeded_SkipsNext() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 0).toInt());

        placeInstruction("IFER");
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("IFER"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 0).toInt());
        assertNoInstructionFailure();
    }

    /**
     * Tests that INER (If No Error) executes the next instruction when the previous instruction did not fail.
     * No prior failure is set, so INER should execute the next instruction.
     */
    @Test
    @Tag("unit")
    void testIner_PreviousSucceeded_ExecutesNext() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 0).toInt());

        placeInstruction("INER");
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("INER"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 1).toInt());
        assertNoInstructionFailure();
    }

    /**
     * Tests that INER (If No Error) skips the next instruction when the previous instruction failed.
     * Simulates a prior failure via {@code instructionFailed()}, then verifies INER skips.
     */
    @Test
    @Tag("unit")
    void testIner_PreviousFailed_SkipsNext() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 0).toInt());
        org.instructionFailed("simulated failure for test");

        placeInstruction("INER");
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("INER"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 0).toInt());
    }

    /**
     * Tests IFER across real tick boundaries using DIVI by zero as the failing instruction,
     * followed by IFER in the subsequent tick.
     */
    @Test
    @Tag("unit")
    void testIfer_afterRealFailingDivi_executesNext() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 0).toInt());

        // Tick 1: DIVI %DR0 DATA:0 (division by zero → fails)
        placeInstruction("DIVI", 0, 0);
        int diviLength = Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("DIVI"), environment);

        // Tick 2: IFER at position after DIVI
        int[] iferPos = org.getIp();
        for (int i = 0; i < diviLength; i++) {
            iferPos = org.getNextInstructionPosition(iferPos, org.getDv(), environment);
        }
        int iferOpcode = Instruction.getInstructionIdByName("IFER");
        environment.setMolecule(new Molecule(Config.TYPE_CODE, iferOpcode), iferPos);
        int iferLength = Instruction.getInstructionLengthById(iferOpcode, environment);

        // Tick 3: ADDI %DR0 DATA:1 as marker after IFER
        int[] addiPos = iferPos;
        for (int i = 0; i < iferLength; i++) {
            addiPos = org.getNextInstructionPosition(addiPos, org.getDv(), environment);
        }
        int addiOpcode = Instruction.getInstructionIdByName("ADDI");
        environment.setMolecule(new Molecule(Config.TYPE_CODE, addiOpcode), addiPos);
        int[] arg1Pos = org.getNextInstructionPosition(addiPos, org.getDv(), environment);
        environment.setMolecule(new Molecule(Config.TYPE_DATA, 0), arg1Pos);
        int[] arg2Pos = org.getNextInstructionPosition(arg1Pos, org.getDv(), environment);
        environment.setMolecule(new Molecule(Config.TYPE_DATA, 1), arg2Pos);
        int[] waitPos = org.getNextInstructionPosition(arg2Pos, org.getDv(), environment);
        environment.setMolecule(new Molecule(Config.TYPE_CODE, Instruction.getInstructionIdByName("WAIT")), waitPos);

        sim.tick(); // Tick 1: DIVI by zero → fails
        sim.tick(); // Tick 2: IFER → previousFailed=true → execute next
        sim.tick(); // Tick 3: ADDI → DR0 = 1

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 1).toInt());
    }

    // ===== DATA/STATE Value Compatibility Tests =====

    /**
     * Tests that IFI compares a STATE register against a DATA immediate by value and executes the
     * next instruction when the values are equal.
     */
    @Test
    @Tag("unit")
    void testIfi_StateRegisterAgainstDataImmediate_ExecutesNext() {
        org.writeOperand(0, new Molecule(Config.TYPE_STATE, 0).toInt());
        placeInstruction("IFI", 0, 0);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("IFI"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_STATE, 1).toInt());
        assertNoInstructionFailure();
    }

    /**
     * Tests that GTI compares a STATE register against a DATA immediate by value and executes the
     * next instruction when the register value is greater.
     */
    @Test
    @Tag("unit")
    void testGti_StateRegisterAgainstDataImmediate_ExecutesNext() {
        org.writeOperand(0, new Molecule(Config.TYPE_STATE, 5).toInt());
        placeInstruction("GTI", 0, 3);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("GTI"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_STATE, 6).toInt());
        assertNoInstructionFailure();
    }

    /**
     * Tests that IFR compares a STATE register against a DATA register by value and executes the
     * next instruction when the values are equal.
     */
    @Test
    @Tag("unit")
    void testIfr_StateAndDataRegisters_ExecutesNext() {
        org.writeOperand(0, new Molecule(Config.TYPE_STATE, 7).toInt());
        org.writeOperand(1, new Molecule(Config.TYPE_DATA, 7).toInt());
        placeInstruction("IFR", 0, 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("IFR"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_STATE, 8).toInt());
        assertNoInstructionFailure();
    }

    /**
     * Tests that IFTI compares types exactly: a STATE register does not match a DATA literal, so
     * the next instruction is skipped.
     */
    @Test
    @Tag("unit")
    void testIfti_StateRegisterAgainstDataLiteral_SkipsNext() {
        org.writeOperand(0, new Molecule(Config.TYPE_STATE, 5).toInt());
        placeInstruction("IFTI", 0, 123);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("IFTI"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_STATE, 5).toInt());
        assertNoInstructionFailure();
    }

    /**
     * Tests that a value comparison between types that are not value-compatible is still false, so
     * the next instruction is skipped.
     */
    @Test
    @Tag("unit")
    void testIfr_IncompatibleTypes_SkipsNext() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 7).toInt());
        org.writeOperand(1, new Molecule(Config.TYPE_ENERGY, 7).toInt());
        placeInstruction("IFR", 0, 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("IFR"), environment));

        sim.tick();
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 7).toInt());
        assertNoInstructionFailure();
    }

    // ===== Vector Operands in Value Comparisons =====

    /**
     * Two vectors are ordered by their Manhattan magnitudes, so the greater-than test and its
     * negation are complements on them.
     */
    @Test
    @Tag("unit")
    void testGtrAndLetr_TwoVectors_OrderThemByManhattanMagnitude() {
        int[] five = new int[]{3, -2};
        int[] four = new int[]{0, 4};

        assertThat(holds("GTR", Map.of(1, five, 3, four), 1, 3)).as("5 > 4").isTrue();
        assertThat(holds("LETR", Map.of(1, five, 3, four), 1, 3)).as("5 <= 4").isFalse();
        assertThat(holds("GTR", Map.of(1, four, 3, five), 1, 3)).as("4 > 5").isFalse();
        assertThat(holds("LETR", Map.of(1, four, 3, five), 1, 3)).as("4 <= 5").isTrue();
        assertThat(holds("GTR", Map.of(1, new int[]{2, 2}, 3, four), 1, 3)).as("4 > 4").isFalse();
        assertThat(holds("LETR", Map.of(1, new int[]{2, 2}, 3, four), 1, 3)).as("4 <= 4").isTrue();
        assertThat(holds("LTR", Map.of(1, four, 3, five), 1, 3)).as("4 < 5").isTrue();
        assertThat(holds("LTR", Map.of(1, five, 3, four), 1, 3)).as("5 < 4").isFalse();
        assertThat(holds("GETR", Map.of(1, five, 3, four), 1, 3)).as("5 >= 4").isTrue();
        assertThat(holds("GETR", Map.of(1, four, 3, five), 1, 3)).as("4 >= 5").isFalse();
        assertThat(holds("GETR", Map.of(1, new int[]{2, 2}, 3, four), 1, 3)).as("4 >= 4").isTrue();
    }

    /**
     * The soft order comparisons take two vectors by magnitude as well: the first magnitude is
     * compared against a draw below the second one, so a first magnitude at or above the second is
     * decided without regard to the draw, and a first magnitude of zero likewise.
     */
    @Test
    @Tag("unit")
    void testSoftOrderComparisons_TwoVectors_OrderThemByManhattanMagnitude() {
        int[] five = new int[]{3, -2};
        int[] four = new int[]{0, 4};
        int[] none = new int[]{0, 0};

        assertThat(holds("PGTR", Map.of(1, five, 3, four), 1, 3)).as("5 > U from [0, 4)").isTrue();
        assertThat(holds("PLER", Map.of(1, five, 3, four), 1, 3)).as("5 <= U from [0, 4)").isFalse();
        assertThat(holds("PLTR", Map.of(1, five, 3, four), 1, 3)).as("5 < U from [0, 4)").isFalse();
        assertThat(holds("PGER", Map.of(1, five, 3, four), 1, 3)).as("5 >= U from [0, 4)").isTrue();
        assertThat(holds("PGTR", Map.of(1, none, 3, four), 1, 3)).as("0 > U from [0, 4)").isFalse();
        assertThat(holds("PLER", Map.of(1, none, 3, four), 1, 3)).as("0 <= U from [0, 4)").isTrue();
    }

    /**
     * Two vectors of an equality test are compared component by component, so two positions of the
     * same magnitude are not equal unless they are the same position.
     */
    @Test
    @Tag("unit")
    void testIfr_TwoVectors_ComparesComponentwise() {
        assertThat(holds("IFR", Map.of(1, new int[]{1, 2}, 3, new int[]{1, 2}), 1, 3)).isTrue();
        assertThat(holds("IFR", Map.of(1, new int[]{1, 2}, 3, new int[]{2, 1}), 1, 3)).isFalse();
        assertThat(holds("INR", Map.of(1, new int[]{1, 2}, 3, new int[]{2, 1}), 1, 3)).isTrue();
    }

    /**
     * A vector against a scalar enters the comparison with its magnitude, for equality as for
     * order, in either operand position.
     */
    @Test
    @Tag("unit")
    void testValueComparisons_VectorAgainstScalar_CompareMagnitudeAgainstTheScalar() {
        int[] three = new int[]{2, -1};

        assertThat(holds("IFR", Map.of(1, three, 3, molecule(3)), 1, 3)).as("|(2,-1)| == 3").isTrue();
        assertThat(holds("IFR", Map.of(1, three, 3, molecule(4)), 1, 3)).as("|(2,-1)| == 4").isFalse();
        assertThat(holds("GTR", Map.of(1, three, 3, molecule(2)), 1, 3)).as("|(2,-1)| > 2").isTrue();
        assertThat(holds("GTR", Map.of(1, molecule(2), 3, three), 1, 3)).as("2 > |(2,-1)|").isFalse();
        assertThat(holds("LTR", Map.of(1, molecule(2), 3, three), 1, 3)).as("2 < |(2,-1)|").isTrue();
        assertThat(holds("LTR", Map.of(1, three, 3, molecule(3)), 1, 3)).as("|(2,-1)| < 3").isFalse();
    }

    /**
     * The magnitude of a vector is a DATA value: for an equality test the scalar it is compared with
     * has to be value-compatible with DATA, and "not equal" holds against every other type. An
     * order comparison looks at the numbers alone.
     */
    @Test
    @Tag("unit")
    void testValueComparisons_VectorAgainstScalar_EqualityNeedsDataAndOrderIgnoresTheType() {
        int[] three = new int[]{2, -1};
        int energyThree = new Molecule(Config.TYPE_ENERGY, 3).toInt();
        int stateThree = new Molecule(Config.TYPE_STATE, 3).toInt();

        assertThat(holds("IFR", Map.of(1, three, 3, stateThree), 1, 3)).as("STATE is compatible with DATA").isTrue();
        assertThat(holds("IFR", Map.of(1, three, 3, energyThree), 1, 3)).as("ENERGY:3 == |(2,-1)|").isFalse();
        assertThat(holds("INR", Map.of(1, three, 3, energyThree), 1, 3)).as("ENERGY:3 != |(2,-1)|").isTrue();
        assertThat(holds("GTR", Map.of(1, three, 3, energyThree), 1, 3)).as("|(2,-1)| > ENERGY:3").isFalse();
        assertThat(holds("LETR", Map.of(1, energyThree, 3, three), 1, 3)).as("ENERGY:3 <= |(2,-1)|").isTrue();
    }

    /**
     * Two scalars of types that are not value-compatible are never equal, so "not equal" holds,
     * and an order comparison between them compares the numbers as if the types were the same.
     */
    @Test
    @Tag("unit")
    void testValueComparisons_IncompatibleScalars_AreUnequalAndOrderedByNumber() {
        int dataSeven = new Molecule(Config.TYPE_DATA, 7).toInt();
        int energySeven = new Molecule(Config.TYPE_ENERGY, 7).toInt();
        int energyNine = new Molecule(Config.TYPE_ENERGY, 9).toInt();

        assertThat(holds("IFR", Map.of(1, dataSeven, 3, energySeven), 1, 3)).as("DATA:7 == ENERGY:7").isFalse();
        assertThat(holds("INR", Map.of(1, dataSeven, 3, energySeven), 1, 3)).as("DATA:7 != ENERGY:7").isTrue();
        assertThat(holds("LTR", Map.of(1, dataSeven, 3, energyNine), 1, 3)).as("DATA:7 < ENERGY:9").isTrue();
        assertThat(holds("GETR", Map.of(1, dataSeven, 3, energyNine), 1, 3)).as("DATA:7 >= ENERGY:9").isFalse();
        assertThat(holds("GTR", Map.of(1, energyNine, 3, dataSeven), 1, 3)).as("ENERGY:9 > DATA:7").isTrue();
        assertThat(holds("LETR", Map.of(1, energyNine, 3, dataSeven), 1, 3)).as("ENERGY:9 <= DATA:7").isFalse();
    }

    /**
     * A value comparison and its registered negation are exact opposites: whatever the operands,
     * exactly one of the two holds. The compiler relies on this when it replaces a condition by
     * its negation. The second operand is kept at magnitude 0 or 1 so that the probabilistic
     * comparisons draw 0 and decide deterministically.
     */
    @Test
    @Tag("unit")
    void testValueComparisons_EveryPairIsAnExactNegation() {
        Object[][] operandPairs = {
                {scalar(Config.TYPE_DATA, 1), scalar(Config.TYPE_DATA, 1)},
                {scalar(Config.TYPE_DATA, 1), scalar(Config.TYPE_STATE, 1)},
                {scalar(Config.TYPE_DATA, 0), scalar(Config.TYPE_DATA, 1)},
                {scalar(Config.TYPE_DATA, 5), scalar(Config.TYPE_DATA, 1)},
                {scalar(Config.TYPE_DATA, -5), scalar(Config.TYPE_DATA, 0)},
                {scalar(Config.TYPE_DATA, 1), scalar(Config.TYPE_ENERGY, 1)},
                {scalar(Config.TYPE_ENERGY, 5), scalar(Config.TYPE_DATA, 1)},
                {scalar(Config.TYPE_ENERGY, 0), scalar(Config.TYPE_DATA, 1)},
                {scalar(Config.TYPE_STRUCTURE, 1), scalar(Config.TYPE_ENERGY, 1)},
                {new int[]{1, 0}, scalar(Config.TYPE_DATA, 1)},
                {new int[]{1, 0}, scalar(Config.TYPE_ENERGY, 1)},
                {scalar(Config.TYPE_DATA, 1), new int[]{0, -1}},
                {scalar(Config.TYPE_ENERGY, 1), new int[]{0, -1}},
                {new int[]{1, 0}, new int[]{1, 0}},
                {new int[]{1, 0}, new int[]{0, 1}},
                {new int[]{2, 3}, new int[]{0, 0}},
        };
        String[] conditionals = {"IFR", "INR", "LTR", "GETR", "GTR", "LETR", "PGTR", "PLER", "PLTR", "PGER"};

        for (String name : conditionals) {
            String negation = ConditionalSkipInstruction.negationOf(name).orElseThrow();
            for (Object[] operands : operandPairs) {
                Map<Integer, Object> registers = Map.of(1, operands[0], 3, operands[1]);
                assertThat(holds(negation, registers, 1, 3))
                        .as("%s negates %s for %s and %s", negation, name, describe(operands[0]), describe(operands[1]))
                        .isNotEqualTo(holds(name, registers, 1, 3));
            }
        }
    }

    private static int scalar(int type, int value) {
        return new Molecule(type, value).toInt();
    }

    private static String describe(Object operand) {
        return operand instanceof int[] vector ? Arrays.toString(vector) : Molecule.fromInt((Integer) operand).toString();
    }

    /**
     * A location value that holds no position has no components: its magnitude is 0 and it equals
     * only another location value that holds no position, the zero position included.
     */
    @Test
    @Tag("unit")
    void testValueComparisons_LocationValueWithoutPosition_IsZeroInMagnitudeAndEqualsOnlyItself() {
        int locationOne = RegisterBank.LR.base;
        int locationTwo = RegisterBank.LR.base + 1;

        assertThat(holds("IFR", Map.of(locationOne, LocationValue.NONE, locationTwo, LocationValue.NONE),
                locationOne, locationTwo)).as("no position equals no position").isTrue();
        assertThat(holds("IFR", Map.of(locationOne, LocationValue.NONE, locationTwo, new int[]{0, 0}),
                locationOne, locationTwo)).as("no position equals the zero position").isFalse();
        assertThat(holds("INR", Map.of(locationOne, LocationValue.NONE, locationTwo, new int[]{0, 0}),
                locationOne, locationTwo)).as("no position differs from the zero position").isTrue();
        assertThat(holds("LTR", Map.of(locationOne, LocationValue.NONE, locationTwo, new int[]{0, 1}),
                locationOne, locationTwo)).as("magnitude 0 < magnitude 1").isTrue();
        assertThat(holds("IFR", Map.of(locationOne, LocationValue.NONE, 3, molecule(0)),
                locationOne, 3)).as("magnitude 0 equals the scalar 0").isTrue();
    }

    // ===== Probabilistic Conditional Instructions (PGT*, PLE*, PLT*, PGE*) =====

    /**
     * A probabilistic conditional holds with the probability its operands describe. The rate is
     * measured over ten thousand executions at the fixed seed of the test simulation, which keeps
     * the tolerance of two percentage points about four standard deviations wide.
     */
    @Test
    @Tag("unit")
    void testPgti_ValueAtHalfTheBound_HoldsInHalfOfTheExecutions() {
        int hits = countHits("PGTI", Map.of(1, molecule(50_000)), 100_000, HIT_RATE_SAMPLES);

        assertThat(hits / (double) HIT_RATE_SAMPLES)
                .as("PGTI with A = 50000 and B = 100000 holds with probability A / B")
                .isCloseTo(0.5, within(0.02));
    }

    /**
     * The draw is never negative, so a value of zero is never greater than it.
     */
    @Test
    @Tag("unit")
    void testPgti_ValueZero_NeverHolds() {
        assertThat(countHits("PGTI", Map.of(1, molecule(0)), 100_000, 200)).isZero();
    }

    /**
     * The draw stays below the bound, so a value at or above the bound is greater than every draw.
     */
    @Test
    @Tag("unit")
    void testPgti_ValueAtOrAboveTheBound_AlwaysHolds() {
        assertThat(countHits("PGTI", Map.of(1, molecule(100_000)), 100_000, 200)).isEqualTo(200);
        assertThat(countHits("PGTI", Map.of(1, molecule(150_000)), 100_000, 200)).isEqualTo(200);
    }

    /**
     * With the bound at one the draw is always zero, which makes a probabilistic conditional and
     * its negation decide oppositely on every value.
     */
    @Test
    @Tag("unit")
    void testPgtiAndPlei_BoundOne_AreExactComplements() {
        for (int value : new int[]{-1, 0, 1, 5}) {
            boolean greater = holds("PGTI", Map.of(1, molecule(value)), 1, 1);
            assertThat(greater).as("PGTI holds for A = %d against bound 1", value).isEqualTo(value > 0);
            assertThat(holds("PLEI", Map.of(1, molecule(value)), 1, 1))
                    .as("PLEI is the complement of PGTI at A = %d", value)
                    .isNotEqualTo(greater);
        }
    }

    /**
     * A bound of zero or less takes no draw and leaves the comparison against zero.
     */
    @Test
    @Tag("unit")
    void testProbabilisticConditionals_BoundZeroOrLess_CompareAgainstZero() {
        for (int bound : new int[]{0, -5}) {
            for (int value : new int[]{-3, 0, 4}) {
                assertThat(holds("PGTI", Map.of(1, molecule(value)), 1, bound))
                        .as("PGTI with A = %d and B = %d tests A > 0", value, bound).isEqualTo(value > 0);
                assertThat(holds("PLEI", Map.of(1, molecule(value)), 1, bound))
                        .as("PLEI with A = %d and B = %d tests A <= 0", value, bound).isEqualTo(value <= 0);
                assertThat(holds("PLTI", Map.of(1, molecule(value)), 1, bound))
                        .as("PLTI with A = %d and B = %d tests A < 0", value, bound).isEqualTo(value < 0);
                assertThat(holds("PGEI", Map.of(1, molecule(value)), 1, bound))
                        .as("PGEI with A = %d and B = %d tests A >= 0", value, bound).isEqualTo(value >= 0);
            }
        }
    }

    /**
     * With two vector operands the draw is taken below the magnitude of the second one, and the
     * magnitude of the first one is what it is compared against.
     */
    @Test
    @Tag("unit")
    void testPgtr_TwoVectors_DrawsBelowTheMagnitudeOfTheSecond() {
        int hits = countHits("PGTR", Map.of(1, new int[]{1, 0}, 3, new int[]{0, -4}), 3, HIT_RATE_SAMPLES);

        assertThat(hits / (double) HIT_RATE_SAMPLES)
                .as("magnitude 1 against a draw from [0, 4) holds with probability 1/4")
                .isCloseTo(0.25, within(0.02));
    }

    // ===== Helpers for the comparison and probability tests =====

    /** Number of executions the hit-rate tests average a probability over. */
    private static final int HIT_RATE_SAMPLES = 10_000;

    /** The side length of the world the hit-rate runs live on. */
    private static final int LOOP_WORLD_SIDE = 96;

    /**
     * The cells one program of a hit-rate run occupies: three instructions of three cells each and
     * three empty cells, which the instruction pointer walks over without spending a tick, so that
     * the programs tile the row exactly.
     */
    private static final int LOOP_PROGRAM_CELLS = 12;

    /** The integer representation of a DATA molecule, the form a data register holds a scalar in. */
    private static int molecule(int value) {
        return new Molecule(Config.TYPE_DATA, value).toInt();
    }

    /** The scalar value behind the contents of a data register. */
    private static int scalarOf(Object registerValue) {
        return Molecule.fromInt((Integer) registerValue).toScalarValue();
    }

    /** Writes the given values into the registers named by the map keys. */
    private static void installRegisters(Organism target, Map<Integer, Object> registers) {
        registers.forEach((id, value) -> {
            if (Organism.isLocationBank(id)) {
                target.writeLocationOperand(id, (int[]) value);
            } else {
                target.writeOperand(id, value);
            }
        });
    }

    /**
     * Executes one conditional once on a fresh world and reports whether its condition held.
     * <p>
     * The instruction is followed by {@code ADDI %DR0 DATA:1}, so the marker register carries 1
     * exactly when the condition held and the following instruction was not skipped.
     *
     * @param opName    the conditional to execute
     * @param registers the register values to install before the execution, by register ID
     * @param arguments the contents of the instruction's argument cells: register IDs for the
     *                  register variants, a literal in the last cell for the immediate variants
     * @return {@code true} if the condition held
     */
    private boolean holds(String opName, Map<Integer, Object> registers, Integer... arguments) {
        setUp();
        installRegisters(org, registers);
        placeInstruction(opName, arguments);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName(opName), environment));

        sim.tick();
        sim.tick();

        assertNoInstructionFailure();
        return scalarOf(org.readOperand(0)) == 1;
    }

    /**
     * Executes one two-operand conditional repeatedly and counts how often its condition held.
     * <p>
     * The organism runs a line of {@code <conditional> %DR1 <second argument>},
     * {@code ADDI %DR0 DATA:1} and {@code ADDI %DR2 DATA:1} that wraps around the row it lives on:
     * the first counter is reached only when the condition holds, the second one counts the
     * executions. Every execution falls into a tick of its own, so each draw of a probabilistic
     * conditional comes from a different stream of the organism's random source.
     *
     * @param opName         the conditional to execute
     * @param registers      the register values to install before the run, by register ID
     * @param secondArgument the content of the conditional's second argument cell: a literal for an
     *                       immediate variant, a register ID for a register variant
     * @param samples        the number of executions to run
     * @return how often the condition held
     */
    private int countHits(String opName, Map<Integer, Object> registers, int secondArgument, int samples) {
        Environment loopWorld = EnvironmentTestUtils.createEnvironment(new int[]{LOOP_WORLD_SIDE, LOOP_WORLD_SIDE}, true);
        Simulation loopSim = SimulationTestUtils.createSimulation(loopWorld, ValueBounds.MAX_VALUE, ValueBounds.MAX_VALUE, 10);
        Organism runner = Organism.create(loopSim, new int[]{0, 0}, ValueBounds.MAX_VALUE);
        loopSim.addOrganism(runner);
        runner.writeOperand(0, molecule(0));
        runner.writeOperand(2, molecule(0));
        installRegisters(runner, registers);

        int conditional = Instruction.getInstructionIdByName(opName);
        int addi = Instruction.getInstructionIdByName("ADDI");
        int[] position = runner.getIp();
        for (int program = 0; program < LOOP_WORLD_SIDE / LOOP_PROGRAM_CELLS; program++) {
            position = place(loopWorld, runner, position, Config.TYPE_CODE, conditional);
            position = place(loopWorld, runner, position, Config.TYPE_DATA, 1);
            position = place(loopWorld, runner, position, Config.TYPE_DATA, secondArgument);
            position = place(loopWorld, runner, position, Config.TYPE_CODE, addi);
            position = place(loopWorld, runner, position, Config.TYPE_DATA, 0);
            position = place(loopWorld, runner, position, Config.TYPE_DATA, 1);
            position = place(loopWorld, runner, position, Config.TYPE_CODE, addi);
            position = place(loopWorld, runner, position, Config.TYPE_DATA, 2);
            position = place(loopWorld, runner, position, Config.TYPE_DATA, 1);
            for (int empty = 0; empty < 3; empty++) {
                position = runner.getNextInstructionPosition(position, runner.getDv(), loopWorld);
            }
        }

        int executions = 0;
        for (int tick = 0; tick < samples * 6 && executions < samples; tick++) {
            loopSim.tick();
            executions = scalarOf(runner.readOperand(2));
        }
        assertThat(runner.isInstructionFailed()).as("Instruction failed: " + runner.getFailureReason()).isFalse();
        assertThat(executions).as("executions of %s", opName).isEqualTo(samples);
        return scalarOf(runner.readOperand(0));
    }

    /** Writes one molecule of a program and returns the position of the next cell. */
    private static int[] place(Environment world, Organism runner, int[] position, int type, int value) {
        world.setMolecule(new Molecule(type, value), position);
        return runner.getNextInstructionPosition(position, runner.getDv(), world);
    }

    // ===== Body Tests (IFB*, INB*) =====
    //
    // The organism's data pointer stands on {5, 5}. A body is built by giving single cells to the
    // organism: cells on the row y = 5 bound it along the x axis, cells on the column x = 5 along
    // the y axis.

    /** Gives one cell to the test organism. */
    private void own(int x, int y) {
        environment.setOwnerId(org.getId(), new int[]{x, y});
    }

    /** Gives one cell to the test organism, marked as a cell it is building for a child. */
    private void ownMarked(int x, int y) {
        environment.setMolecule(new Molecule(Config.TYPE_STRUCTURE, 100, 1), org.getId(), new int[]{x, y});
    }

    /** Reads the marker the following ADDI writes when it is not skipped. */
    private int marker() {
        return scalarOf(org.readOperand(0));
    }

    /** Runs the placed instruction and the marker behind it. */
    private void runInstructionAndMarker() {
        sim.tick();
        sim.tick();
    }

    @Test
    @Tag("unit")
    void testIfbr_WithinBodyOnTheLine_ExecutesNext() {
        own(3, 5);
        own(8, 5);
        org.writeOperand(1, new int[]{1, 0});
        placeInstruction("IFBR", 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("IFBR"), environment));

        runInstructionAndMarker();

        assertThat(marker()).as("the data pointer lies between two cells of the body").isEqualTo(1);
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testIfbr_OutsideTheBodyOnTheLine_SkipsNext() {
        own(3, 5);
        own(4, 5);
        org.writeOperand(1, new int[]{1, 0});
        placeInstruction("IFBR", 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("IFBR"), environment));

        runInstructionAndMarker();

        assertThat(marker()).as("the body ends before the data pointer").isZero();
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testInbr_OutsideTheBodyOnTheLine_ExecutesNext() {
        own(3, 5);
        own(4, 5);
        org.writeOperand(1, new int[]{1, 0});
        placeInstruction("INBR", 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("INBR"), environment));

        runInstructionAndMarker();

        assertThat(marker()).as("the negation holds where the data pointer is outside").isEqualTo(1);
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testIfbi_AVectorThatIsNoUnitVectorNamesTheNearestAxis() {
        own(3, 5);
        own(8, 5);
        placeInstructionWithVector("IFBI", 3, 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("IFBI"), environment));

        runInstructionAndMarker();

        assertThat(marker()).as("3|1 is nearest to the x axis, where the body encloses the pointer").isEqualTo(1);
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testIfbi_TheSignOfTheVectorDoesNotMatter() {
        own(3, 5);
        own(8, 5);
        placeInstructionWithVector("IFBI", -1, 0);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("IFBI"), environment));

        runInstructionAndMarker();

        assertThat(marker()).as("a line has no direction, so -1|0 names the same line as 1|0").isEqualTo(1);
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testIfbs_TakesTheVectorFromTheStack() {
        own(5, 2);
        own(5, 9);
        org.getDataStack().push(new int[]{0, 1});
        placeInstruction("IFBS");
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("IFBS"), environment));

        runInstructionAndMarker();

        assertThat(marker()).as("the body encloses the pointer along the y axis").isEqualTo(1);
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testIfbi_TheZeroVectorAsksEveryAxis_SkipsWhenOneAxisIsOutside() {
        own(3, 5);
        own(8, 5);
        own(5, 2);
        placeInstructionWithVector("IFBI", 0, 0);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("IFBI"), environment));

        runInstructionAndMarker();

        assertThat(marker()).as("inside along x, but the column holds one cell only").isZero();
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testIfbi_TheZeroVectorAsksEveryAxis_ExecutesWhenAllAxesAreWithin() {
        own(3, 5);
        own(8, 5);
        own(5, 2);
        own(5, 9);
        placeInstructionWithVector("IFBI", 0, 0);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("IFBI"), environment));

        runInstructionAndMarker();

        assertThat(marker()).as("the body encloses the pointer on both axes").isEqualTo(1);
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testInbi_TheZeroVectorAsksEveryAxis_ExecutesWhenOneAxisIsOutside() {
        own(3, 5);
        own(8, 5);
        own(5, 2);
        placeInstructionWithVector("INBI", 0, 0);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("INBI"), environment));

        runInstructionAndMarker();

        assertThat(marker()).as("the negation holds as soon as one axis is outside").isEqualTo(1);
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testIfbr_OnACellOfTheOwnBody_ExecutesNext() {
        own(5, 5);
        org.writeOperand(1, new int[]{1, 0});
        placeInstruction("IFBR", 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("IFBR"), environment));

        runInstructionAndMarker();

        assertThat(marker()).as("a pointer standing on an own cell is always within the body").isEqualTo(1);
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testIfbr_CellsMarkedForAChildAreNotTheOwnBody() {
        ownMarked(3, 5);
        ownMarked(8, 5);
        org.writeOperand(1, new int[]{1, 0});
        placeInstruction("IFBR", 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("IFBR"), environment));

        runInstructionAndMarker();

        assertThat(marker()).as("a body built for a child does not enclose the pointer").isZero();
        assertNoInstructionFailure();
    }

    @Test
    @Tag("unit")
    void testIfbr_AScalarOperandFailsTheInstruction() {
        org.writeOperand(1, new Molecule(Config.TYPE_DATA, 3).toInt());
        placeInstruction("IFBR", 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("IFBR"), environment));

        sim.tick();

        assertThat(org.isInstructionFailed()).as("the body test needs a vector").isTrue();
        assertThat(org.getFailureReason()).contains("requires a vector argument");

        // The test could not be evaluated, so it does not hold: the skip skips.
        sim.tick();
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 0).toInt());
    }

    @Test
    @Tag("unit")
    void testInbr_AScalarOperandFailsTheInstruction_ExecutesNext() {
        org.writeOperand(1, new Molecule(Config.TYPE_DATA, 3).toInt());
        placeInstruction("INBR", 1);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("INBR"), environment));

        sim.tick();
        assertThat(org.getFailureReason()).contains("requires a vector argument");

        // The negation of a test that could not be evaluated holds: the next instruction runs.
        sim.tick();
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 1).toInt());
    }

    // ==================== A test that cannot be evaluated does not hold ====================

    /**
     * Returns the position the instruction pointer will stand on after a conditional of the given
     * length has skipped the ADDI behind it: the WAIT that {@link #placeFollowingAddi(int)} places.
     * Asked before the tick, while the pointer still stands on the conditional.
     */
    private int[] waitBehindAddi(int conditionalLength) {
        int[] pos = org.getIp();
        for (int i = 0; i < conditionalLength + 3; i++) {
            pos = org.getNextInstructionPosition(pos, org.getDv(), environment);
        }
        return pos;
    }

    /**
     * An operand that names no register cannot be read, so the test does not hold: the skip
     * passes over the next instruction, with both instructions behind it, and the failure is
     * booked with its penalty, once.
     */
    @Test
    @Tag("unit")
    void testIfi_RegisterThatNamesNoRegister_SkipsNext() {
        // A second organism runs the same skip with a sound register and the same decision, so
        // that the two differ in energy by the penalty alone.
        Organism reference = Organism.create(sim, new int[]{5, 20}, 1000);
        sim.addOrganism(reference);
        reference.writeOperand(0, new Molecule(Config.TYPE_DATA, 0).toInt());
        environment.setMolecule(new Molecule(Config.TYPE_CODE, Instruction.getInstructionIdByName("IFI")), new int[]{5, 20});
        environment.setMolecule(new Molecule(Config.TYPE_DATA, 0), new int[]{6, 20});
        environment.setMolecule(new Molecule(Config.TYPE_DATA, 5), new int[]{7, 20});

        placeInstruction("IFI", -1, 5);
        int length = Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("IFI"), environment);
        placeFollowingAddi(length);
        int[] waitBehindAddi = waitBehindAddi(length);
        int penalty = SimulationTestUtils.organismConfig().getInt("error-penalty");

        sim.tick();

        assertThat(org.isInstructionFailed()).isTrue();
        assertThat(org.getFailureReason()).isEqualTo("Invalid register ID: -1");
        assertThat(reference.isInstructionFailed()).as("reference failed: " + reference.getFailureReason()).isFalse();
        assertThat(org.getEr()).isEqualTo(reference.getEr() - penalty);
        assertThat(org.getIp()).isEqualTo(waitBehindAddi);

        sim.tick();
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 0).toInt());
    }

    /**
     * The negation of a test that cannot be evaluated holds: the next instruction runs, and the
     * failure is booked all the same.
     */
    @Test
    @Tag("unit")
    void testIni_RegisterThatNamesNoRegister_ExecutesNext() {
        placeInstruction("INI", -1, 5);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("INI"), environment));

        sim.tick();
        assertThat(org.isInstructionFailed()).isTrue();
        assertThat(org.getFailureReason()).isEqualTo("Invalid register ID: -1");

        sim.tick();
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 1).toInt());
    }

    @Test
    @Tag("unit")
    void testIfs_EmptyStack_SkipsNext() {
        placeInstruction("IFS");
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("IFS"), environment));

        sim.tick();
        assertThat(org.getFailureReason()).isEqualTo("Data stack underflow for IFS");

        sim.tick();
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 0).toInt());
    }

    /**
     * A stack with one value where two are needed: the one that is there is consumed, as every
     * processed instruction consumes its stack operands, and the negation runs the next instruction.
     */
    @Test
    @Tag("unit")
    void testIns_StackWithOneValue_ConsumesItAndExecutesNext() {
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 5).toInt());
        placeInstruction("INS");
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName("INS"), environment));

        sim.tick();
        assertThat(org.getFailureReason()).isEqualTo("Data stack underflow for INS");
        assertThat(org.getDataStack()).isEmpty();

        sim.tick();
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 1).toInt());
    }

    /**
     * Of a conditional skip and its negation exactly one skips, on a test that cannot be
     * evaluated too. Every pair whose operands can fail to be read is run with every register
     * operand naming no register and an empty stack; the vector operands are sound. Which of the
     * two is the positive form, and that the positive one skips, the tests above show for one
     * pair of each kind.
     */
    @Test
    @Tag("unit")
    void testEveryPair_TestThatCannotBeEvaluated_ExactlyOneSkips() {
        List<String> examined = new ArrayList<>();
        for (Map.Entry<Integer, String> entry : Instruction.getAllInstructions().entrySet()) {
            if (Instruction.getInstructionClassById(entry.getKey()) != ConditionalSkipInstruction.class) {
                continue;
            }
            String name = entry.getValue();
            String negation = ConditionalSkipInstruction.negationOf(name).orElseThrow();
            if (name.compareTo(negation) > 0) {
                continue;
            }
            List<Integer> args = new ArrayList<>();
            boolean canFail = false;
            for (Instruction.OperandSource source : Instruction.getOperandSourcesById(entry.getKey())) {
                switch (source) {
                    case REGISTER, LOCATION_REGISTER -> { args.add(-1); canFail = true; }
                    case STACK -> canFail = true;
                    case IMMEDIATE, LABEL -> args.add(5);
                    case VECTOR -> { args.add(0); args.add(1); }
                }
            }
            if (!canFail) {
                continue;
            }
            boolean oneSkips = skipsOnFailure(name, args.toArray(Integer[]::new));
            boolean otherSkips = skipsOnFailure(negation, args.toArray(Integer[]::new));
            assertThat(oneSkips).as("exactly one of %s and %s skips on a test that cannot be evaluated", name, negation)
                    .isNotEqualTo(otherSkips);
            examined.add(name);
        }
        assertThat(examined).contains("IFR", "IFI", "IFS", "IFMR", "IFMS", "IFSL", "GETR", "IFBR", "IFXR");
    }

    /** Runs one skip with the given arguments in a fresh simulation and tells whether it skipped. */
    private boolean skipsOnFailure(String name, Integer... args) {
        setUp();
        placeInstruction(name, args);
        placeFollowingAddi(Instruction.getInstructionLengthById(Instruction.getInstructionIdByName(name), environment));

        sim.tick();
        assertThat(org.isInstructionFailed()).as("%s failed", name).isTrue();
        sim.tick();
        return org.readOperand(0).equals(new Molecule(Config.TYPE_DATA, 0).toInt());
    }

    /**
     * In a bounded world the argument cells of a skip on the last cells can lie beyond the edge.
     * The test cannot be evaluated, and the skip, as the next instruction, would lie beyond the
     * edge too: the pointer is recovered in the same tick, to the birth position when no frame
     * holds a return address, with the one penalty of the failure.
     */
    @Test
    @Tag("unit")
    void testIfi_ArgumentCellsBeyondTheEdge_RecoversThePointer() {
        assertRecoveredAtTheEdge("IFI");
    }

    @Test
    @Tag("unit")
    void testIni_ArgumentCellsBeyondTheEdge_RecoversThePointer() {
        assertRecoveredAtTheEdge("INI");
    }

    private void assertRecoveredAtTheEdge(String name) {
        environment = EnvironmentTestUtils.createEnvironment(new int[]{96, 96}, false);
        sim = SimulationTestUtils.createSimulation(environment);
        Organism.create(sim, new int[]{-1, -1}, 1);
        int[] lastCell = new int[]{95, 5};
        org = Organism.create(sim, lastCell.clone(), 1000);
        sim.addOrganism(org);
        environment.setMolecule(new Molecule(Config.TYPE_CODE, Instruction.getInstructionIdByName(name)), lastCell);
        int penalty = SimulationTestUtils.organismConfig().getInt("error-penalty");

        sim.tick();

        assertThat(org.getFailureReason()).isEqualTo(Instruction.ARGUMENT_CELL_BEYOND_THE_EDGE);
        assertThat(org.getIp()).isEqualTo(lastCell);
        assertThat(org.getCallStack()).isEmpty();
        // The base cost of a conditional is below the penalty, so exactly one penalty was paid.
        assertThat(org.getEr()).isStrictlyBetween(1000 - 2 * penalty, 1000 - penalty + 1);
    }
}
