package org.evochora.runtime.instructions;

import org.evochora.runtime.Config;
import org.evochora.runtime.Simulation;
import org.evochora.test.utils.SimulationTestUtils;
import org.evochora.runtime.isa.Instruction;
import org.evochora.runtime.model.Environment;
import org.evochora.runtime.model.Molecule;
import org.evochora.runtime.model.Organism;
import org.evochora.test.utils.EnvironmentTestUtils;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Tag;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Contains low-level unit tests for advanced state and environment-scanning instructions
 * executed by the virtual machine. Each test verifies a specific instruction's logic,
 * particularly those that return bitmasks representing the state of neighboring cells.
 * These tests operate on an in-memory simulation and do not require external resources.
 */
public class VMStateInstructionAdvancedTest {

    private Environment environment;
    private Simulation sim;
    private Organism org;

    @BeforeAll
    static void init() {
        Instruction.init();
    }

    @BeforeEach
    void setUp() {
        environment = EnvironmentTestUtils.createEnvironment(new int[]{64, 64}, true);
        sim = SimulationTestUtils.createSimulation(environment);
        org = Organism.create(sim, new int[]{10, 10}, 1000);
        sim.addOrganism(org);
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

    /**
     * Tests that RBIR (Random Bit Register) selects a single, valid bit from the source mask.
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testRbirSelectsSingleBitSubsetOfSource() {
        int sourceMask = new Molecule(Config.TYPE_DATA, (1 << 0) | (1 << 2) | (1 << 3)).toInt();
        org.writeOperand(1, sourceMask);
        placeInstruction("RBIR", 0, 1); // %DR0, %DR1
        sim.tick();
        int resultPacked = (Integer) org.readOperand(0);
        Molecule result = Molecule.fromInt(resultPacked);
        int val = result.toScalarValue();
        // Must be power of two and subset of source
        assertThat(Integer.bitCount(val)).isEqualTo(val == 0 ? 0 : 1);
        assertThat((((1 << 0) | (1 << 2) | (1 << 3)) & val)).isEqualTo(val);
    }

    /**
     * Tests that SPNR (Scan Passable Neighbors Register) correctly returns a zero mask when all neighbors are blocked.
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testSpnrAllBlockedReturnsZero() {
        // Place non-empty, foreign-owned molecules around DP to block
        int[] dp = org.getActiveDp();
        // +X
        environment.setMolecule(new Molecule(Config.TYPE_DATA, 1), new int[]{dp[0] + 1, dp[1]});
        environment.setOwnerId(9999, dp[0] + 1, dp[1]);
        // -X
        environment.setMolecule(new Molecule(Config.TYPE_DATA, 1), new int[]{dp[0] - 1, dp[1]});
        environment.setOwnerId(9999, dp[0] - 1, dp[1]);
        // +Y
        environment.setMolecule(new Molecule(Config.TYPE_DATA, 1), new int[]{dp[0], dp[1] + 1});
        environment.setOwnerId(9999, dp[0], dp[1] + 1);
        // -Y
        environment.setMolecule(new Molecule(Config.TYPE_DATA, 1), new int[]{dp[0], dp[1] - 1});
        environment.setOwnerId(9999, dp[0], dp[1] - 1);

        placeInstruction("SPNR", 0);
        sim.tick();
        int resultPacked = (Integer) org.readOperand(0);
        assertThat(Molecule.fromInt(resultPacked).toScalarValue()).isEqualTo(0);
    }

    /**
     * Tests that SPNS (Scan Passable Neighbors Stack) correctly identifies empty neighbor cells.
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testSpnsDetectsEmptyNeighbors() {
        // Ensure +X and -Y are empty, others blocked
        int[] dp = org.getActiveDp();
        // Block -X and +Y with foreign owners
        environment.setMolecule(new Molecule(Config.TYPE_DATA, 1), new int[]{dp[0] - 1, dp[1]});
        environment.setOwnerId(9999, dp[0] - 1, dp[1]);
        environment.setMolecule(new Molecule(Config.TYPE_DATA, 1), new int[]{dp[0], dp[1] + 1});
        environment.setOwnerId(9999, dp[0], dp[1] + 1);
        // +X empty (no set), -Y empty

        placeInstruction("SPNS");
        sim.tick();
        Object top = org.getDataStack().pop();
        int mask = Molecule.fromInt((Integer) top).toScalarValue();
        // Expect bits: +X => bit0, -Y => bit3
        int expected = (1 << 0) | (1 << 3);
        assertThat(mask & expected).isEqualTo(expected);
    }

    /**
     * Tests that SNTR (Scan Neighbors by Type Register) correctly identifies neighbors of a specific type.
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testSntrDetectsStructureNeighborsIntoDest() {
        int[] dp = org.getActiveDp();
        // Place STRUCTURE at +X and -Y
        environment.setMolecule(new Molecule(Config.TYPE_STRUCTURE, 1), new int[]{dp[0] + 1, dp[1]});
        environment.setMolecule(new Molecule(Config.TYPE_STRUCTURE, 2), new int[]{dp[0], dp[1] - 1});
        // Other neighbors are left as CODE:0 (not STRUCTURE)

        // Put type in %DR1
        org.writeOperand(1, new Molecule(Config.TYPE_STRUCTURE, 123).toInt());
        // Ensure arguments are placed along +Y to avoid overwriting +X neighbor
        org.setDv(new int[]{0, 1});
        placeInstruction("SNTR", 0, 1); // %DR0 (dest), %DR1 (type)
        sim.tick();
        int resultPacked = (Integer) org.readOperand(0);
        int mask = Molecule.fromInt(resultPacked).toScalarValue();
        int expected = (1 << 0) | (1 << 3); // +X (bit0) and -Y (bit3)
        assertThat(mask & expected).isEqualTo(expected);
    }

    /**
     * Tests that SNTI (Scan Neighbors by Type Immediate) correctly identifies neighbors of a specific type.
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testSntiDetectsEnergyNeighborImmediate() {
        int[] dp = org.getActiveDp();
        // Place ENERGY at -X only
        environment.setMolecule(new Molecule(Config.TYPE_ENERGY, 7), new int[]{dp[0] - 1, dp[1]});

        int typeImm = new Molecule(Config.TYPE_ENERGY, 0).toInt();
        placeInstruction("SNTI", 0, typeImm); // %DR0 (dest), placeholder immediate
        // Overwrite the immediate argument cell with a correctly typed literal (ENERGY:0)
        int[] arg1 = org.getNextInstructionPosition(org.getIp(), org.getDv(), environment); // %DEST_REG cell
        int[] arg2 = org.getNextInstructionPosition(arg1, org.getDv(), environment); // immediate cell
        environment.setMolecule(new Molecule(Config.TYPE_ENERGY, 0), arg2);
        sim.tick();
        int resultPacked = (Integer) org.readOperand(0);
        int mask = Molecule.fromInt(resultPacked).toScalarValue();
        int expected = (1 << 1); // -X (bit1)
        assertThat(mask & expected).isEqualTo(expected);
    }

    /**
     * Type scans match types exactly. STATE is a type of its own, so a scan for DATA does not
     * report a STATE neighbour, even though the two are value-compatible in computations.
     */
    @Test
    @Tag("unit")
    void testSntiForDataDoesNotReportAStateNeighbour() {
        int[] dp = org.getActiveDp();
        // The instruction's own argument cells are laid out along +X, so -X carries the test cell.
        environment.setMolecule(new Molecule(Config.TYPE_STATE, 7), new int[]{dp[0] - 1, dp[1]});

        placeInstruction("SNTI", 0, 0); // %DR0 (dest), DATA:0 as the scanned type
        sim.tick();

        int mask = Molecule.fromInt((Integer) org.readOperand(0)).toScalarValue();
        assertThat(mask & (1 << 1)).isZero(); // -X (bit1)
    }

    /**
     * A scan with a STATE literal is how the STATE cells of the neighbourhood are found.
     */
    @Test
    @Tag("unit")
    void testSntiWithAStateLiteralReportsAStateNeighbour() {
        int[] dp = org.getActiveDp();
        environment.setMolecule(new Molecule(Config.TYPE_STATE, 7), new int[]{dp[0] - 1, dp[1]});

        placeInstruction("SNTI", 0, 0); // %DR0 (dest), placeholder immediate
        // Overwrite the immediate argument cell with a correctly typed literal (STATE:0)
        int[] arg1 = org.getNextInstructionPosition(org.getIp(), org.getDv(), environment);
        int[] arg2 = org.getNextInstructionPosition(arg1, org.getDv(), environment);
        environment.setMolecule(new Molecule(Config.TYPE_STATE, 0), arg2);
        sim.tick();

        int mask = Molecule.fromInt((Integer) org.readOperand(0)).toScalarValue();
        assertThat(mask & (1 << 1)).isEqualTo(1 << 1); // -X (bit1)
    }

    /**
     * Tests that SNTS (Scan Neighbors by Type Stack) correctly identifies neighbors of a specific type.
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testSntsStackVariantConsumesTypeAndPushesMask() {
        int[] dp = org.getActiveDp();
        // Make +X non-CODE to exclude it; others remain CODE:0
        environment.setMolecule(new Molecule(Config.TYPE_DATA, 1), new int[]{dp[0] + 1, dp[1]});

        // Push type CODE onto stack
        org.getDataStack().push(new Molecule(Config.TYPE_CODE, 0).toInt());
        placeInstruction("SNTS");
        sim.tick();
        Object top = org.getDataStack().pop();
        int mask = Molecule.fromInt((Integer) top).toScalarValue();
        // Expect -X, +Y, -Y (bits 1,2,3) set; +X (bit0) not set
        int expected = (1 << 1) | (1 << 2) | (1 << 3);
        assertThat(mask & expected).isEqualTo(expected);
    }

    /**
     * Tests that RBII (Random Bit Immediate) with a zero mask correctly produces a zero result.
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testRbiiZeroMaskProducesZero() {
        int zero = new Molecule(Config.TYPE_DATA, 0).toInt();
        placeInstruction("RBII", 0, zero); // %DR0, DATA:0
        sim.tick();
        int resultPacked = (Integer) org.readOperand(0);
        Molecule result = Molecule.fromInt(resultPacked);
        assertThat(result.toScalarValue()).isEqualTo(0);
    }

    /**
     * Tests the RBIS (Random Bit Stack) instruction.
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testRbisStackVariant() {
        int maskVal = new Molecule(Config.TYPE_DATA, (1 << 1) | (1 << 4)).toInt();
        org.getDataStack().push(maskVal);
        placeInstruction("RBIS");
        sim.tick();
        Object top = org.getDataStack().pop();
        Molecule m = Molecule.fromInt((Integer) top);
        int v = m.toScalarValue();
        assertThat(Integer.bitCount(v)).isIn(0, 1);
        assertThat((((1 << 1) | (1 << 4)) & v)).isEqualTo(v);
    }

    @org.junit.jupiter.api.AfterEach
    void assertNoInstructionFailure() {
        assertThat(org.isInstructionFailed()).as("Instruction failed: " + org.getFailureReason()).isFalse();
    }
}
