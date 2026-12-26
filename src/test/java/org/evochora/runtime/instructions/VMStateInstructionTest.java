package org.evochora.runtime.instructions;

import static org.assertj.core.api.Assertions.assertThat;

import org.evochora.runtime.Config;
import org.evochora.runtime.Simulation;
import org.evochora.test.utils.SimulationTestUtils;
import org.evochora.runtime.isa.Instruction;
import org.evochora.runtime.model.Environment;
import org.evochora.runtime.model.Molecule;
import org.evochora.runtime.model.Organism;
import org.evochora.runtime.model.ValueBounds;
import org.evochora.test.utils.EnvironmentTestUtils;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Contains low-level unit tests for the execution of various state-related instructions
 * by the virtual machine. Each test verifies that an instruction correctly reads or modifies
 * the organism's internal state (e.g., energy, position, direction).
 * These tests operate on an in-memory simulation and do not require external resources.
 */
public class VMStateInstructionTest {

    /** Base energy every instruction costs under the test simulation's default policy. */
    private static final int BASE_ENERGY_COST = 1;

    /** Energy penalty a failed instruction is charged, as {@link SimulationTestUtils} configures it. */
    private static final int ERROR_PENALTY_COST = 10;

    /**
     * Energy a fork that fails on the marker register costs: its own base cost and the error
     * penalty. Nothing is taken for a child, because none is created.
     */
    private static final int FAILED_FORK_ENERGY_COST = BASE_ENERGY_COST + ERROR_PENALTY_COST;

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
        org = Organism.create(sim, startPos, 1000);
        sim.addOrganism(org);
    }

    private void placeInstruction(String name, Integer... args) {
        int opcode = Instruction.getInstructionIdByName(name);
        environment.setMolecule(new Molecule(Config.TYPE_CODE, opcode), org.getIp());
        int[] currentPos = org.getIp();
        for (int arg : args) {
            currentPos = org.getNextInstructionPosition(currentPos, org.getDv(), environment);            environment.setMolecule(new Molecule(Config.TYPE_DATA, arg), currentPos);
        }
    }

    private void placeInstructionWithVector(String name, int reg, int[] vector) {
        int opcode = Instruction.getInstructionIdByName(name);
        environment.setMolecule(new Molecule(Config.TYPE_CODE, opcode), org.getIp());
        int[] currentPos = org.getIp();
        currentPos = org.getNextInstructionPosition(currentPos, org.getDv(), environment);        environment.setMolecule(new Molecule(Config.TYPE_DATA, reg), currentPos);
        for (int val : vector) {
            currentPos = org.getNextInstructionPosition(currentPos, org.getDv(), environment);            environment.setMolecule(new Molecule(Config.TYPE_DATA, val), currentPos);
        }
    }

    private void placeInstructionWithVectorOnly(String name, int[] vector) {
        int opcode = Instruction.getInstructionIdByName(name);
        environment.setMolecule(new Molecule(Config.TYPE_CODE, opcode), org.getIp());
        int[] currentPos = org.getIp();
        for (int val : vector) {
            currentPos = org.getNextInstructionPosition(currentPos, org.getDv(), environment);            environment.setMolecule(new Molecule(Config.TYPE_DATA, val), currentPos);
        }
    }

    /**
     * Tests the TURN instruction.
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testTurn() {
        int[] vec = new int[]{1, 0};
        org.writeOperand(0, vec);
        placeInstruction("TURN", 0);
        sim.tick();
        assertThat(org.getDv()).isEqualTo(vec);
    }

    /**
     * Tests the SYNC instruction.
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testSync() {
        int[] expected = org.getIp();
        placeInstruction("SYNC");
        sim.tick();
        assertThat(org.getDp(0)).isEqualTo(expected);    }

    /**
     * Tests the NRG instruction (get energy to register).
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testNrg() {
        placeInstruction("NRG", 0);
        sim.tick();
        int er = org.getEr();
        int regVal = (Integer) org.readOperand(0);
        assertThat(Molecule.fromInt(regVal).toScalarValue()).isEqualTo(er);
    }

    /**
     * Tests the NRGS instruction (get energy to stack).
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testNrgs() {
        placeInstruction("NRGS");
        sim.tick();
        int val = (Integer) org.getDataStack().pop();
        assertThat(Molecule.fromInt(val).toScalarValue()).isEqualTo(org.getEr());
    }

    /**
     * Tests the NTR instruction (get entropy to register).
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testNtr() {
        placeInstruction("NTR", 0);
        sim.tick();
        int sr = org.getSr();
        int regVal = (Integer) org.readOperand(0);
        assertThat(Molecule.fromInt(regVal).toScalarValue()).isEqualTo(sr);
    }

    /**
     * The entropy register may stand past the limit for the length of the instruction that pushed
     * it there, since the limit is checked at the end of the tick. With the limit at the largest
     * value, what the organism reads is that value and not the pattern from the other end.
     */
    @Test
    @Tag("unit")
    void ntrAtTheLargestEntropyLimitReadsTheLargestValue() {
        sim = SimulationTestUtils.createSimulation(environment, 32767, ValueBounds.MAX_VALUE, 10);
        org = Organism.create(sim, startPos, 1000);
        sim.addOrganism(org);
        org.addSr(ValueBounds.MAX_VALUE);
        placeInstruction("NTR", 0);
        sim.tick();
        assertThat(org.getSr()).isGreaterThan(ValueBounds.MAX_VALUE);
        assertThat(Molecule.fromInt((Integer) org.readOperand(0)).toScalarValue()).isEqualTo(ValueBounds.MAX_VALUE);
        // The read happened; the organism then dies at the end of the tick, as the limit demands.
        assertThat(org.isDead()).isTrue();
        org.resetTickState();
    }

    /**
     * Tests the NTRS instruction (get entropy to stack).
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testNtrs() {
        placeInstruction("NTRS");
        sim.tick();
        int val = (Integer) org.getDataStack().pop();
        assertThat(Molecule.fromInt(val).toScalarValue()).isEqualTo(org.getSr());
    }

    /**
     * Tests the DIFF instruction (get difference vector between DP and IP).
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testDiff() {
        org.setDp(0, org.getIp());        placeInstruction("DIFF", 0);
        sim.tick();
        assertThat(org.readOperand(0)).isEqualTo(new int[]{0, 0});
    }

    /**
     * Tests the POS instruction (get current position).
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testPos() {
        placeInstruction("POS", 0);
        sim.tick();
        assertThat(org.readOperand(0)).isEqualTo(new int[]{0,0});
    }

    /**
     * Tests the RAND instruction (get random number into register).
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testRand() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 10).toInt());
        placeInstruction("RAND", 0);
        sim.tick();
        int val = Molecule.fromInt((Integer) org.readOperand(0)).toScalarValue();
        assertThat(val).isGreaterThanOrEqualTo(0).isLessThan(10);
    }

    /**
     * Tests the RNDS instruction (get random number to stack).
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testRnds() {
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 5).toInt());
        placeInstruction("RNDS");
        sim.tick();
        int val = Molecule.fromInt((Integer) org.getDataStack().pop()).toScalarValue();
        assertThat(val).isGreaterThanOrEqualTo(0).isLessThan(5);
    }

    /**
     * Tests the TRNI instruction (turn to immediate vector).
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testTrniSetsDirection() {
        int[] vec = new int[]{0, 1};
        placeInstructionWithVectorOnly("TRNI", vec);
        sim.tick();
        assertThat(org.getDv()).isEqualTo(vec);
    }

    /**
     * Tests the TRNS instruction (turn to stack vector).
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testTrnsSetsDirectionFromStack() {
        int[] vec = new int[]{-1, 0};
        org.getDataStack().push(vec);
        placeInstruction("TRNS");
        sim.tick();
        assertThat(org.getDv()).isEqualTo(vec);
    }

    /**
     * A direction longer than one step still names an axis, and the organism turns along it instead
     * of failing.
     */
    @Test
    @Tag("unit")
    void testTrniSnapsALongVector() {
        placeInstructionWithVectorOnly("TRNI", new int[]{2, 0});
        sim.tick();

        assertThat(org.isInstructionFailed()).as(org.getFailureReason()).isFalse();
        assertThat(org.getDv()).isEqualTo(new int[]{1, 0});
    }

    /**
     * Two axes of equal magnitude are separated by the number of negative components among them, so
     * a direction of 1|-1 turns the organism along the negative second axis.
     */
    @Test
    @Tag("unit")
    void testTrniSnapsATiedVector() {
        placeInstructionWithVectorOnly("TRNI", new int[]{1, -1});
        sim.tick();

        assertThat(org.isInstructionFailed()).as(org.getFailureReason()).isFalse();
        assertThat(org.getDv()).isEqualTo(new int[]{0, -1});
    }

    /**
     * A vector without components names no direction at all, and the organism keeps the one it is
     * already travelling in.
     */
    @Test
    @Tag("unit")
    void testTrniWithoutADirectionKeepsTheCurrentOne() {
        int[] before = org.getDv();
        placeInstructionWithVectorOnly("TRNI", new int[]{0, 0});
        sim.tick();

        assertThat(org.isInstructionFailed()).as(org.getFailureReason()).isFalse();
        assertThat(org.getDv()).isEqualTo(before);
    }

    /**
     * The direction a fork gives its child is mapped like any other vector. Asked for none, the
     * child inherits the parent's, so it travels in a direction that exists rather than in the one
     * an unchecked operand would have left it with.
     */
    @Test
    @Tag("unit")
    void testFrkiGivesTheChildTheParentsDirectionWhenTheOperandNamesNone() {
        org.addEr(1000);
        org.setMr(1);
        org.setDp(0, org.getIp());
        int[] parentDv = org.getDv();

        placeInstruction("FRKI", 1, 0, 100, 0, 0);
        sim.tick();

        assertThat(org.isInstructionFailed()).as(org.getFailureReason()).isFalse();
        assertThat(sim.getOrganisms()).hasSize(2);
        Organism child = sim.getOrganisms().stream()
                .filter(o -> o.getId() != org.getId())
                .findFirst()
                .orElseThrow();
        assertThat(child.getDv()).isEqualTo(parentDv);
    }

    /**
     * The delta of a fork displaces the child from the data pointer, so a vector that names no
     * neighbour places the child at the nearest one rather than sterilising the parent. Two axes are
     * equally near for 1|1, and with no negative component among them the first axis wins.
     */
    @Test
    @Tag("unit")
    void testFrkiSnapsTheDelta() {
        org.addEr(1000);
        org.setMr(1);
        org.setDp(0, org.getIp());
        int[] expected = org.getTargetCoordinate(org.getDp(0), new int[]{1, 0}, environment);

        placeInstruction("FRKI", 1, 1, 100, 1, 0);
        sim.tick();

        assertThat(org.isInstructionFailed()).as(org.getFailureReason()).isFalse();
        assertThat(sim.getOrganisms()).hasSize(2);
        Organism child = sim.getOrganisms().stream()
                .filter(o -> o.getId() != org.getId())
                .findFirst()
                .orElseThrow();
        assertThat(child.getInitialPosition()).isEqualTo(expected);
    }

    /**
     * A delta of none places the child where the data pointer stands, which is a cell like any other
     * the fork may reach.
     */
    @Test
    @Tag("unit")
    void testFrkiWithoutADeltaPlacesTheChildUnderTheDataPointer() {
        org.addEr(1000);
        org.setMr(1);
        org.setDp(0, new int[]{org.getIp()[0], org.getIp()[1] + 1});
        int[] underPointer = org.getDp(0).clone();

        placeInstruction("FRKI", 0, 0, 100, 1, 0);
        sim.tick();

        assertThat(org.isInstructionFailed()).as(org.getFailureReason()).isFalse();
        assertThat(sim.getOrganisms()).hasSize(2);
        Organism child = sim.getOrganisms().stream()
                .filter(o -> o.getId() != org.getId())
                .findFirst()
                .orElseThrow();
        assertThat(child.getInitialPosition()).isEqualTo(underPointer);
    }

    /**
     * A child asked to travel two steps at a time travels one: the direction operand is mapped to
     * the nearest unit vector, which is what the instruction pointer is advanced along.
     */
    @Test
    @Tag("unit")
    void testFrkiSnapsTheChildsDirection() {
        org.addEr(1000);
        org.setMr(1);
        org.setDp(0, org.getIp());

        placeInstruction("FRKI", 1, 0, 100, 2, 0);
        sim.tick();

        assertThat(org.isInstructionFailed()).as(org.getFailureReason()).isFalse();
        assertThat(sim.getOrganisms()).hasSize(2);
        Organism child = sim.getOrganisms().stream()
                .filter(o -> o.getId() != org.getId())
                .findFirst()
                .orElseThrow();
        assertThat(child.getDv()).isEqualTo(new int[]{1, 0});
    }

    /**
     * Tests the POSS instruction (push current position to stack).
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testPossPushesRelativeIp() {
        placeInstruction("POSS");
        sim.tick();
        Object top = org.getDataStack().pop();
        assertThat(top).isInstanceOf(int[].class);
        assertThat((int[]) top).isEqualTo(new int[]{0,0});
    }

    /**
     * Tests the DIFS instruction (push difference vector to stack).
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testDifsPushesDeltaBetweenActiveDpAndIp() {
        // Ensure DP0 = IP then SEEK to move DP by +1 on Y
        placeInstruction("SYNC");
        sim.tick();
        int[] vec = new int[]{0, 1};
        org.writeOperand(0, vec);
        placeInstruction("SEEK", 0);
        sim.tick();
        placeInstruction("DIFS");
        sim.tick();
        Object top = org.getDataStack().pop();
        assertThat(top).isInstanceOf(int[].class);
        // IP advanced by length of SEEK (2 cells: opcode + 1 register argument)
        // so delta = DP(0,1) - IP(2,0) relative to start -> depends on instruction lengths
        // We only assert delta.y > 0 to avoid hard-coding exact IP shift
        int[] delta = (int[]) top;
        assertThat(delta[1]).isGreaterThan(0);
    }

    /**
     * Tests the ADPI instruction (set active data pointer from immediate).
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testAdpiSetsActiveDpIndex() {
        // Set active DP to 1, then SYNC should set DP1 to IP
        int dpIndexLiteral = new Molecule(Config.TYPE_DATA, 1).toInt();
        placeInstruction("ADPI", dpIndexLiteral);
        sim.tick();
        int[] expected = org.getIp();
        placeInstruction("SYNC");
        sim.tick();
        assertThat(org.getDp(1)).isEqualTo(expected);
        // DP0 should remain unchanged from default (startPos)
        assertThat(org.getDp(0)).isEqualTo(startPos);
    }

    /**
     * Tests the ADPR instruction (set active data pointer from register).
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testAdprSetsActiveDpIndexFromRegister() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 1).toInt());
        placeInstruction("ADPR", 0);
        sim.tick();
        int[] expected = org.getIp();
        placeInstruction("SYNC");
        sim.tick();
        assertThat(org.getDp(1)).isEqualTo(expected);
    }

    /**
     * Tests the ADPS instruction (set active data pointer from stack).
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testAdpsSetsActiveDpIndexFromStack() {
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 1).toInt());
        placeInstruction("ADPS");
        sim.tick();
        int[] expected = org.getIp();
        placeInstruction("SYNC");
        sim.tick();
        assertThat(org.getDp(1)).isEqualTo(expected);
    }

    /**
     * Tests the SEEK instruction (move DP by vector in register).
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testSeek() {
        org.setDp(0, org.getIp());        int[] vec = new int[]{0, 1};
        org.writeOperand(0, vec);
        int[] expected = org.getTargetCoordinate(org.getDp(0), vec, environment);        placeInstruction("SEEK", 0);
        sim.tick();
        assertThat(org.getDp(0)).isEqualTo(expected);    }

    /**
     * Tests the SEKI instruction (move DP by immediate vector).
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testSeki() {
        org.setDp(0, org.getIp());        int[] vec = new int[]{0, 1};
        int[] expected = org.getTargetCoordinate(org.getDp(0), vec, environment);        placeInstructionWithVectorOnly("SEKI", vec);
        sim.tick();
        assertThat(org.getDp(0)).isEqualTo(expected);    }

    /**
     * Tests the SEKS instruction (move DP by stack vector).
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testSeks() {
        org.setDp(0, org.getIp());        int[] vec = new int[]{-1, 0};
        int[] expected = org.getTargetCoordinate(org.getDp(0), vec, environment);        org.getDataStack().push(vec);
        placeInstruction("SEKS");
        sim.tick();
        assertThat(org.getDp(0)).isEqualTo(expected);    }

    /**
     * Tests the SCAN instruction (read cell content without consuming).
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testScan() {
        org.setDp(0, org.getIp());        int[] vec = new int[]{0, 1};
        int[] target = org.getTargetCoordinate(org.getDp(0), vec, environment);        int payload = new Molecule(Config.TYPE_STRUCTURE, 3).toInt();
        environment.setMolecule(Molecule.fromInt(payload), target);

        org.writeOperand(1, vec);
        placeInstruction("SCAN", 0, 1);
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(payload);
        assertThat(environment.getMolecule(target).toInt()).isEqualTo(payload);
    }

    /**
     * Tests the SCNI instruction (scan with immediate vector).
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testScni() {
        org.setDp(0, org.getIp());        int[] vec = new int[]{0, 1};
        int[] target = org.getTargetCoordinate(org.getDp(0), vec, environment);        int payload = new Molecule(Config.TYPE_CODE, 42).toInt();
        environment.setMolecule(Molecule.fromInt(payload), target);

        placeInstructionWithVector("SCNI", 0, vec);
        sim.tick();

        assertThat(org.readOperand(0)).isEqualTo(payload);
        assertThat(environment.getMolecule(target).toInt()).isEqualTo(payload);
    }

    /**
     * A scan reads a neighbouring cell, so a vector that names no neighbour is mapped to the nearest
     * one and the scan reads there. Two equally near axes are separated by the number of negative
     * components among them, which sends 1|1 along the first axis.
     */
    @Test
    @Tag("unit")
    void testScniSnapsANonUnitVector() {
        // Beside the row the instruction occupies, so the neighbour it scans holds what is placed.
        org.setDp(0, new int[]{org.getIp()[0], org.getIp()[1] + 1});
        int[] neighbour = org.getTargetCoordinate(org.getDp(0), new int[]{1, 0}, environment);
        int payload = new Molecule(Config.TYPE_CODE, 42).toInt();
        environment.setMolecule(Molecule.fromInt(payload), neighbour);

        placeInstructionWithVector("SCNI", 0, new int[]{1, 1});
        sim.tick();

        assertThat(org.isInstructionFailed()).as(org.getFailureReason()).isFalse();
        assertThat(org.readOperand(0)).isEqualTo(payload);
    }

    /**
     * A vector without components displaces the data pointer by nothing, so it stays where it is
     * instead of the instruction failing.
     */
    @Test
    @Tag("unit")
    void testSekiWithoutADisplacementLeavesTheDataPointerWhereItIs() {
        // Beside the row the instruction occupies, so the cell the pointer stands on is empty.
        org.setDp(0, new int[]{org.getIp()[0], org.getIp()[1] + 1});
        int[] before = org.getDp(0).clone();

        placeInstructionWithVectorOnly("SEKI", new int[]{0, 0});
        sim.tick();

        assertThat(org.isInstructionFailed()).as(org.getFailureReason()).isFalse();
        assertThat(org.getDp(0)).isEqualTo(before);
    }

    /**
     * A scan without a displacement reads the cell the data pointer stands on. That cell is never
     * foreign in a way the neighbours are not: the reach is one cell smaller than a step, not larger.
     */
    @Test
    @Tag("unit")
    void testScniWithoutADisplacementReadsTheCellUnderTheDataPointer() {
        org.setDp(0, new int[]{org.getIp()[0], org.getIp()[1] + 1});
        int payload = new Molecule(Config.TYPE_CODE, 42).toInt();
        environment.setMolecule(Molecule.fromInt(payload), org.getDp(0));

        placeInstructionWithVector("SCNI", 0, new int[]{0, 0});
        sim.tick();

        assertThat(org.isInstructionFailed()).as(org.getFailureReason()).isFalse();
        assertThat(org.readOperand(0)).isEqualTo(payload);
    }

    /**
     * Tests the SCNS instruction (scan with stack vector).
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testScns() {
        org.setDp(0, org.getIp());        int[] vec = new int[]{-1, 0};
        int[] target = org.getTargetCoordinate(org.getDp(0), vec, environment);        int payload = new Molecule(Config.TYPE_ENERGY, 5).toInt();
        environment.setMolecule(Molecule.fromInt(payload), target);

        org.getDataStack().push(vec);
        placeInstruction("SCNS");
        sim.tick();

        assertThat(org.getDataStack().pop()).isEqualTo(payload);
        assertThat(environment.getMolecule(target).toInt()).isEqualTo(payload);
    }

    /**
     * Tests the GDVR instruction (get DV to register).
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testGdvr() {
        int[] expectedDv = org.getDv();
        placeInstruction("GDVR", 0);
        sim.tick();
        assertThat(org.readOperand(0)).isEqualTo(expectedDv);
    }

    /**
     * Tests the GDVS instruction (get DV to stack).
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testGdvs() {
        int[] expectedDv = org.getDv();
        placeInstruction("GDVS");
        sim.tick();
        Object top = org.getDataStack().pop();
        assertThat(top).isInstanceOf(int[].class);
        assertThat((int[]) top).isEqualTo(expectedDv);
    }

    /**
     * Tests the FRKS instruction (fork from stack).
     * This test verifies the correct stack order: [delta, energy, childDv] (top to bottom).
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testFrks() {
        // Set up: ensure we have enough energy and a clear target location
        org.addEr(1000); // Give organism more energy for the fork operation
        org.setDp(0, org.getIp());
        // A fork hands the child the cells carrying the parent's marker and requires a non-zero
        // marker register.
        org.setMr(1);
        
        // Prepare stack with values in the order expected by assembly code:
        // Stack order (top to bottom): [childDv, energy, delta]
        // 1. Push delta vector (direction to place child) - goes to bottom
        int[] delta = new int[]{1, 0};
        org.getDataStack().push(delta);
        
        // 2. Push energy for child - goes to middle
        int energy = new Molecule(Config.TYPE_DATA, 100).toInt();
        org.getDataStack().push(energy);
        
        // 3. Push child direction vector (childDv) - goes to top
        int[] childDv = new int[]{0, 1};
        org.getDataStack().push(childDv);
        
        // Verify stack has 3 elements
        assertThat(org.getDataStack().size()).isEqualTo(3);
        
        // Execute FRKS
        placeInstruction("FRKS");
        sim.tick();
        
        // Verify instruction succeeded
        assertThat(org.isInstructionFailed()).isFalse();
        
        // Verify stack is empty
        assertThat(org.getDataStack().size()).isEqualTo(0);
        
        // Verify child was created (simulation should have 2 organisms now)
        assertThat(sim.getOrganisms().size()).isEqualTo(2);
        
        // Find the child organism
        Organism child = sim.getOrganisms().stream()
            .filter(o -> o.getId() != org.getId())
            .findFirst()
            .orElse(null);
        
        assertThat(child).isNotNull();
        assertThat(child.getDv()).isEqualTo(childDv);
        assertThat(child.getParentId()).isEqualTo(org.getId());
    }

    /**
     * A fork with marker register 0 fails: marker 0 is the ephemeral class, whose cells stay with
     * the organism that wrote them, so there is no set of cells to hand to a child.
     */
    @Test
    @Tag("unit")
    void testFork_FailsWithZeroMarkerRegister() {
        org.addEr(1000);
        org.setDp(0, org.getIp());
        int energyBefore = org.getEr();

        org.writeOperand(0, new int[]{1, 0});
        org.writeOperand(1, new Molecule(Config.TYPE_DATA, 100).toInt());
        org.writeOperand(2, new int[]{1, 0});
        placeInstruction("FORK", 0, 1, 2);
        sim.tick();

        assertThat(org.isInstructionFailed()).isTrue();
        assertThat(org.getFailureReason()).isEqualTo("FORK requires a non-zero molecule marker register");
        assertThat(sim.getOrganisms()).hasSize(1);
        // No child energy was taken: only the instruction's own cost and the error penalty apply.
        assertThat(energyBefore - org.getEr()).isEqualTo(FAILED_FORK_ENERGY_COST);

        org.resetTickState();
    }

    /**
     * FRKI with marker register 0 fails for the same reason as FORK, and names itself in the
     * failure message.
     */
    @Test
    @Tag("unit")
    void testFrki_FailsWithZeroMarkerRegister() {
        org.addEr(1000);
        org.setDp(0, org.getIp());
        int energyBefore = org.getEr();

        placeInstruction("FRKI", 1, 0, 100, 1, 0);
        sim.tick();

        assertThat(org.isInstructionFailed()).isTrue();
        assertThat(org.getFailureReason()).isEqualTo("FRKI requires a non-zero molecule marker register");
        assertThat(sim.getOrganisms()).hasSize(1);
        assertThat(energyBefore - org.getEr()).isEqualTo(FAILED_FORK_ENERGY_COST);

        org.resetTickState();
    }

    /**
     * FRKS with marker register 0 fails before any energy is handed over and before a child
     * organism is created. Its operands come off the data stack while the instruction is fetched,
     * so the stack is consumed as it is for a successful fork.
     */
    @Test
    @Tag("unit")
    void testFrks_FailsWithZeroMarkerRegister() {
        org.addEr(1000);
        org.setDp(0, org.getIp());
        int energyBefore = org.getEr();

        org.getDataStack().push(new int[]{1, 0});
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 100).toInt());
        org.getDataStack().push(new int[]{0, 1});

        placeInstruction("FRKS");
        sim.tick();

        assertThat(org.isInstructionFailed()).isTrue();
        assertThat(org.getFailureReason()).isEqualTo("FRKS requires a non-zero molecule marker register");
        assertThat(sim.getOrganisms()).hasSize(1);
        assertThat(org.getDataStack()).isEmpty();
        assertThat(energyBefore - org.getEr()).isEqualTo(FAILED_FORK_ENERGY_COST);

        org.resetTickState();
    }

    /**
     * A fork that fails on the marker register consumes no organism ID: the check runs before the
     * child is created, so the next successful fork's child carries the ID that would have gone to
     * the failed attempt. Organism IDs feed the per-tick conflict priority, which is why a
     * create-then-fail order would shift every later ID.
     */
    @Test
    @Tag("unit")
    void testAFailedForkConsumesNoOrganismId() {
        org.addEr(1000);
        org.setDp(0, org.getIp());

        org.writeOperand(0, new int[]{1, 0});
        org.writeOperand(1, new Molecule(Config.TYPE_DATA, 100).toInt());
        org.writeOperand(2, new int[]{1, 0});
        placeInstruction("FORK", 0, 1, 2);
        sim.tick();

        assertThat(org.isInstructionFailed()).isTrue();
        assertThat(sim.getOrganisms()).hasSize(1);

        org.setMr(1);
        org.setDp(0, org.getIp());
        org.writeOperand(0, new int[]{1, 0});
        org.writeOperand(1, new Molecule(Config.TYPE_DATA, 100).toInt());
        org.writeOperand(2, new int[]{1, 0});
        placeInstruction("FORK", 0, 1, 2);
        sim.tick();

        assertThat(org.isInstructionFailed()).isFalse();
        assertThat(sim.getOrganisms()).hasSize(2);

        Organism child = sim.getOrganisms().stream()
            .filter(o -> o.getId() != org.getId())
            .findFirst()
            .orElseThrow();
        assertThat(child.getId()).isEqualTo(org.getId() + 1);
    }

    // ==================== SMR Instruction Tests ====================

    @Test
    @Tag("unit")
    void testSmr_SetsMarkerRegisterFromDataRegister() {
        int markerValue = 7;
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, markerValue).toInt());
        
        placeInstruction("SMR", 0); // SMR %DR0
        sim.tick();
        
        assertThat(org.getMr()).isEqualTo(markerValue);
    }

    @Test
    @Tag("unit")
    void testSmri_SetsMarkerRegisterFromImmediate() {
        int markerValue = 12;
        
        placeInstruction("SMRI", new Molecule(Config.TYPE_DATA, markerValue).toInt());
        sim.tick();
        
        assertThat(org.getMr()).isEqualTo(markerValue);
    }

    @Test
    @Tag("unit")
    void testSmrs_SetsMarkerRegisterFromStack() {
        int markerValue = 9;
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, markerValue).toInt());
        
        placeInstruction("SMRS");
        sim.tick();
        
        assertThat(org.getMr()).isEqualTo(markerValue);
        assertThat(org.getDataStack().isEmpty()).isTrue();
    }

    @Test
    @Tag("unit")
    void testSmr_MasksValueTo4Bits() {
        // Value 20 = 0b10100, should be masked to 0b0100 = 4
        int largeValue = 20;
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, largeValue).toInt());
        
        placeInstruction("SMR", 0);
        sim.tick();
        
        assertThat(org.getMr()).isEqualTo(4); // 20 & 0xF = 4
    }

    @Test
    @Tag("unit")
    void testSmr_AcceptsStateOperand() {
        int markerValue = 7;
        org.writeOperand(0, new Molecule(Config.TYPE_STATE, markerValue).toInt());

        placeInstruction("SMR", 0); // SMR %DR0
        sim.tick();

        assertThat(org.getMr()).isEqualTo(markerValue);
    }

    @Test
    @Tag("unit")
    void testSmr_FailsWithNonDataType() {
        // Set register to ENERGY type instead of DATA
        org.writeOperand(0, new Molecule(Config.TYPE_ENERGY, 5).toInt());
        
        placeInstruction("SMR", 0);
        sim.tick();
        
        assertThat(org.isInstructionFailed()).isTrue();
        assertThat(org.getFailureReason()).contains("DATA");
        
        // Reset for afterEach check
        org.resetTickState();
    }

    // ==================== FORK with Ownership Transfer Tests ====================

    @Test
    @Tag("unit")
    void testFork_TransfersOwnershipBasedOnMarker() {
        // Setup: Parent organism places molecules with marker=3
        org.setMr(3);
        int[] moleculePos1 = new int[]{10, 10};
        int[] moleculePos2 = new int[]{11, 11};
        int[] moleculePos3 = new int[]{12, 12}; // Different marker
        
        // Place molecules owned by parent with marker 3
        Molecule mol1 = new Molecule(Config.TYPE_DATA, 100, 3);
        Molecule mol2 = new Molecule(Config.TYPE_STRUCTURE, 50, 3);
        Molecule mol3 = new Molecule(Config.TYPE_DATA, 200, 5); // Different marker
        
        environment.setMolecule(mol1, org.getId(), moleculePos1);
        environment.setMolecule(mol2, org.getId(), moleculePos2);
        environment.setMolecule(mol3, org.getId(), moleculePos3);
        
        // Prepare FORK: delta=1|0, energy=100, dv=1|0
        org.writeOperand(0, new int[]{1, 0}); // delta
        org.writeOperand(1, new Molecule(Config.TYPE_DATA, 100).toInt()); // energy
        org.writeOperand(2, new int[]{1, 0}); // childDv
        
        // Place empty cell for child IP
        int[] childIpPos = org.getTargetCoordinate(org.getActiveDp(), new int[]{1, 0}, environment);
        environment.setMolecule(new Molecule(Config.TYPE_CODE, 0), childIpPos);
        
        placeInstruction("FORK", 0, 1, 2);
        sim.tick();
        
        // Find child organism
        Organism child = sim.getOrganisms().stream()
            .filter(o -> o.getId() != org.getId())
            .findFirst()
            .orElse(null);
        assertThat(child).isNotNull();
        
        // Molecules with marker=3 should now be owned by child
        assertThat(environment.getOwnerId(moleculePos1)).isEqualTo(child.getId());
        assertThat(environment.getOwnerId(moleculePos2)).isEqualTo(child.getId());
        
        // Molecule with marker=5 should still be owned by parent
        assertThat(environment.getOwnerId(moleculePos3)).isEqualTo(org.getId());
        
        // Transferred molecules should have marker reset to 0
        assertThat(environment.getMolecule(moleculePos1).marker()).isEqualTo(0);
        assertThat(environment.getMolecule(moleculePos2).marker()).isEqualTo(0);
        
        // Non-transferred molecule keeps its marker
        assertThat(environment.getMolecule(moleculePos3).marker()).isEqualTo(5);
    }

    // ==================== GMR Instruction Tests ====================

    @Test
    @Tag("unit")
    void testGmr_GetsMarkerRegisterToRegister() {
        org.setMr(7);

        placeInstruction("GMR", 0); // GMR %DR0
        sim.tick();

        Molecule result = Molecule.fromInt((Integer) org.readOperand(0));
        assertThat(result.type()).isEqualTo(Config.TYPE_DATA);
        assertThat(result.value()).isEqualTo(7);
    }

    @Test
    @Tag("unit")
    void testGmrs_GetsMarkerRegisterToStack() {
        org.setMr(11);

        placeInstruction("GMRS");
        sim.tick();

        assertThat(org.getDataStack().isEmpty()).isFalse();
        Molecule result = Molecule.fromInt((Integer) org.getDataStack().pop());
        assertThat(result.type()).isEqualTo(Config.TYPE_DATA);
        assertThat(result.value()).isEqualTo(11);
    }

    @Test
    @Tag("unit")
    void testGmr_ReturnsZeroWhenMrNotSet() {
        // MR defaults to 0
        assertThat(org.getMr()).isEqualTo(0);

        placeInstruction("GMR", 0);
        sim.tick();

        Molecule result = Molecule.fromInt((Integer) org.readOperand(0));
        assertThat(result.value()).isEqualTo(0);
    }

    // ==================== CMR Instruction Tests ====================

    @Test
    @Tag("unit")
    void testCmri_OrphansMoleculesWithMatchingMarker() {
        // Setup: Place molecules with different markers
        int[] pos1 = new int[]{10, 10};
        int[] pos2 = new int[]{11, 11};
        int[] pos3 = new int[]{12, 12};

        environment.setMolecule(new Molecule(Config.TYPE_DATA, 42, 3), pos1); // marker=3
        environment.setMolecule(new Molecule(Config.TYPE_DATA, 43, 3), pos2); // marker=3
        environment.setMolecule(new Molecule(Config.TYPE_DATA, 44, 5), pos3); // marker=5

        // Set ownership
        environment.setOwnerId(org.getId(), pos1);
        environment.setOwnerId(org.getId(), pos2);
        environment.setOwnerId(org.getId(), pos3);

        // Execute CMRI DATA:3 to orphan all marker=3 molecules
        placeInstruction("CMRI", new Molecule(Config.TYPE_DATA, 3).toInt());
        sim.tick();

        // Molecules with marker=3 should now have marker=0 AND owner=0 (orphaned)
        assertThat(environment.getMolecule(pos1).marker()).isEqualTo(0);
        assertThat(environment.getMolecule(pos2).marker()).isEqualTo(0);
        assertThat(environment.getOwnerId(pos1)).isEqualTo(0); // orphaned
        assertThat(environment.getOwnerId(pos2)).isEqualTo(0); // orphaned

        // Molecule with marker=5 should be unchanged (both marker and ownership)
        assertThat(environment.getMolecule(pos3).marker()).isEqualTo(5);
        assertThat(environment.getOwnerId(pos3)).isEqualTo(org.getId());
    }

    @Test
    @Tag("unit")
    void testCmr_OrphansMoleculesFromRegisterValue() {
        int[] pos1 = new int[]{15, 15};
        environment.setMolecule(new Molecule(Config.TYPE_DATA, 99, 7), pos1); // marker=7
        environment.setOwnerId(org.getId(), pos1);

        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 7).toInt());

        placeInstruction("CMR", 0); // CMR %DR0
        sim.tick();

        assertThat(environment.getMolecule(pos1).marker()).isEqualTo(0);
        assertThat(environment.getOwnerId(pos1)).isEqualTo(0); // orphaned
    }

    @Test
    @Tag("unit")
    void testCmrs_OrphansMoleculesFromStackValue() {
        int[] pos1 = new int[]{20, 20};
        environment.setMolecule(new Molecule(Config.TYPE_DATA, 77, 9), pos1); // marker=9
        environment.setOwnerId(org.getId(), pos1);

        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 9).toInt());

        placeInstruction("CMRS");
        sim.tick();

        assertThat(environment.getMolecule(pos1).marker()).isEqualTo(0);
        assertThat(environment.getOwnerId(pos1)).isEqualTo(0); // orphaned
        assertThat(org.getDataStack().isEmpty()).isTrue();
    }

    @Test
    @Tag("unit")
    void testCmri_OnlyOrphansOwnMolecules() {
        // Create another organism
        Organism other = Organism.create(sim, new int[]{50, 50}, 500);
        sim.addOrganism(other);

        int[] ownPos = new int[]{10, 10};
        int[] otherPos = new int[]{11, 11};

        environment.setMolecule(new Molecule(Config.TYPE_DATA, 42, 3), ownPos);
        environment.setMolecule(new Molecule(Config.TYPE_DATA, 43, 3), otherPos);

        environment.setOwnerId(org.getId(), ownPos);
        environment.setOwnerId(other.getId(), otherPos);

        // Execute CMRI DATA:3
        placeInstruction("CMRI", new Molecule(Config.TYPE_DATA, 3).toInt());
        sim.tick();

        // Own molecule should be orphaned (marker=0, owner=0)
        assertThat(environment.getMolecule(ownPos).marker()).isEqualTo(0);
        assertThat(environment.getOwnerId(ownPos)).isEqualTo(0); // orphaned

        // Other organism's molecule should be completely unchanged
        assertThat(environment.getMolecule(otherPos).marker()).isEqualTo(3);
        assertThat(environment.getOwnerId(otherPos)).isEqualTo(other.getId());
    }

    @Test
    @Tag("unit")
    void testCmr_AcceptsStateOperand() {
        int[] pos1 = new int[]{16, 16};
        environment.setMolecule(new Molecule(Config.TYPE_DATA, 99, 7), pos1); // marker=7
        environment.setOwnerId(org.getId(), pos1);

        org.writeOperand(0, new Molecule(Config.TYPE_STATE, 7).toInt());

        placeInstruction("CMR", 0); // CMR %DR0
        sim.tick();

        assertThat(environment.getMolecule(pos1).marker()).isEqualTo(0);
        assertThat(environment.getOwnerId(pos1)).isEqualTo(0); // orphaned
    }

    @Test
    @Tag("unit")
    void testCmr_FailsWithNonDataType() {
        // Use register variant to test type check (similar to testSmr_FailsWithNonDataType)
        org.writeOperand(0, new Molecule(Config.TYPE_ENERGY, 3).toInt());

        placeInstruction("CMR", 0);
        sim.tick();

        assertThat(org.isInstructionFailed()).isTrue();
        assertThat(org.getFailureReason()).contains("DATA");

        org.resetTickState();
    }

    @org.junit.jupiter.api.AfterEach
    void assertNoInstructionFailure() {
        assertThat(org.isInstructionFailed()).as("Instruction failed: " + org.getFailureReason()).isFalse();
    }

    /**
     * Verifies that NRGS fails with a data stack overflow when the data stack is at its depth
     * limit, and that the stack keeps the depth it had.
     */
    @Test
    @Tag("unit")
    void testNrgsDataStackOverflow() {
        int filler = new Molecule(Config.TYPE_DATA, 1).toInt();
        for (int i = 0; i < Config.DS_MAX_DEPTH; i++) {
            org.getDataStack().push(filler);
        }

        placeInstruction("NRGS");
        sim.tick();

        assertThat(org.isInstructionFailed()).isTrue();
        assertThat(org.getFailureReason()).contains("Data stack overflow");
        assertThat(org.getDataStack()).hasSize(Config.DS_MAX_DEPTH);

        org.resetTickState();
    }
    /**
     * The register operand of an instruction that needs a vector holds a scalar - a mutation of
     * the argument cell or of the register makes that ordinary. The instruction fails with a
     * reason that names it; nothing throws, and the organism's direction stays.
     */
    @Test
    @Tag("unit")
    void aScalarWhereAVectorIsNeededFailsTheInstruction() {
        int[] dvBefore = org.getDv();
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 7).toInt());
        placeInstruction("TURN", 0);
        sim.tick();
        assertThat(org.isInstructionFailed()).isTrue();
        assertThat(org.getFailureReason()).isEqualTo("TURN requires a vector operand.");
        assertThat(org.getDv()).isEqualTo(dvBefore);
        org.resetTickState();
    }

    @Test
    @Tag("unit")
    void aScalarInTheVectorRegisterOfSeekFailsTheInstruction() {
        int[] dpBefore = org.getActiveDp();
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 7).toInt());
        placeInstruction("SEEK", 0);
        sim.tick();
        assertThat(org.getFailureReason()).isEqualTo("SEEK requires a vector operand.");
        assertThat(org.getActiveDp()).isEqualTo(dpBefore);
        org.resetTickState();
    }

    @Test
    @Tag("unit")
    void aScalarOnTheStackWhereSeksNeedsAVectorFailsTheInstruction() {
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 7).toInt());
        placeInstruction("SEKS");
        sim.tick();
        assertThat(org.getFailureReason()).isEqualTo("SEKS requires a vector operand.");
        org.resetTickState();
    }

    @Test
    @Tag("unit")
    void aScalarInTheVectorRegisterOfScanFailsTheInstruction() {
        org.writeOperand(1, new Molecule(Config.TYPE_DATA, 7).toInt());
        placeInstruction("SCAN", 0, 1);
        sim.tick();
        assertThat(org.getFailureReason()).isEqualTo("SCAN requires a vector operand.");
        org.resetTickState();
    }

    @Test
    @Tag("unit")
    void aScalarOnTheStackWhereScnsNeedsAVectorFailsTheInstruction() {
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 7).toInt());
        placeInstruction("SCNS");
        sim.tick();
        assertThat(org.getFailureReason()).isEqualTo("SCNS requires a vector operand.");
        org.resetTickState();
    }

    @Test
    @Tag("unit")
    void aVectorWhereRandNeedsAScalarFailsTheInstruction() {
        org.writeOperand(0, new int[]{1, 0});
        placeInstruction("RAND", 0);
        sim.tick();
        assertThat(org.getFailureReason()).isEqualTo("RAND requires a scalar operand.");
        assertThat(org.readOperand(0)).isEqualTo(new int[]{1, 0});
        org.resetTickState();
    }

    @Test
    @Tag("unit")
    void aForkWithOperandsOfTheWrongKindFailsWithoutAChild() {
        org.setMr(1);
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 7).toInt());
        org.writeOperand(1, new Molecule(Config.TYPE_DATA, 100).toInt());
        org.writeOperand(2, new int[]{1, 0});
        placeInstruction("FORK", 0, 1, 2);
        sim.tick();
        assertThat(org.getFailureReason()).isEqualTo("FORK requires a vector, a scalar and a vector operand.");
        assertThat(sim.getOrganisms()).containsExactly(org);
        org.resetTickState();
    }

    /**
     * An argument cell that names no register fails the instruction while it is planned, and the
     * value it would have carried is null. The handlers of this family never see that null: the
     * failure is what the organism keeps, with the reason planning gave.
     */
    @Test
    @Tag("unit")
    void anInvalidRegisterIdFailsInPlanningAndNoHandlerRuns() {
        int[] dvBefore = org.getDv();
        for (String instruction : new String[]{"TURN", "RAND", "SEEK"}) {
            placeInstruction(instruction, 100);
            sim.tick();
            assertThat(org.isInstructionFailed()).as(instruction).isTrue();
            assertThat(org.getFailureReason()).as(instruction).isEqualTo("Invalid register ID: 100");
            org.setIp(startPos.clone());
            org.resetTickState();
        }
        assertThat(org.getDv()).isEqualTo(dvBefore);
    }
}
