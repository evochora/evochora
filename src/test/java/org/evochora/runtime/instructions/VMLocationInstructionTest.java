package org.evochora.runtime.instructions;

import org.evochora.runtime.Config;
import org.evochora.runtime.Simulation;
import org.evochora.test.utils.SimulationTestUtils;
import org.evochora.runtime.isa.Instruction;
import org.evochora.runtime.isa.RegisterBank;
import org.evochora.runtime.model.Environment;
import org.evochora.runtime.model.Molecule;
import org.evochora.runtime.model.LocationValue;
import org.evochora.runtime.model.Organism;
import org.evochora.junit.extensions.logging.ExpectLog;
import org.evochora.junit.extensions.logging.LogLevel;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.evochora.test.utils.EnvironmentTestUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.Deque;
import org.junit.jupiter.api.Tag;

/**
 * Unit tests for the VM execution of LocationInstruction operations.
 * Tests the runtime behavior of location-based instructions including
 * Data Pointers (DPs), Location Registers (LRs), and the Location Stack (LS).
 * These tests use an in-memory simulation and do not require external resources.
 */
@ExtendWith(LogWatchExtension.class)
public class VMLocationInstructionTest {

    private Simulation sim;
    private Organism org;

    @BeforeEach
    void setUp() {
        // A minimal environment is needed for organism creation
        Instruction.init();
        Environment environment = EnvironmentTestUtils.createEnvironment(new int[]{32, 32}, true);
        sim = SimulationTestUtils.createSimulation(environment);
        org = Organism.create(sim, new int[]{0, 0}, 1000);
        sim.addOrganism(org);
    }

    private void placeInstruction(Organism o, String name, Integer... args) {
        Environment environment = sim.getEnvironment();
        int opcode = Instruction.getInstructionIdByName(name);
        environment.setMolecule(new Molecule(Config.TYPE_CODE, opcode), o.getIp());
        int[] cur = o.getIp();
        for (int arg : args) {
            cur = o.getNextInstructionPosition(cur, o.getDv(), environment);
            environment.setMolecule(new Molecule(Config.TYPE_DATA, arg), cur);
        }
    }

    // --- Data Pointer (DP) Tests ---

    /**
     * Verifies that all Data Pointers (DPs) are correctly initialized to the organism's starting position.
     * This is a unit test for the Organism's initial state.
     */
    @Test
    @Tag("unit")
    void testMultipleDpInitialization() {
        assertThat(org.getDps()).hasSize(Config.NUM_DATA_POINTERS);
        // All DPs should be initialized to the organism's start position
        for (int i = 0; i < Config.NUM_DATA_POINTERS; i++) {
            assertThat(org.getDp(i)).isEqualTo(new int[]{0, 0});
        }
    }

    /**
     * Verifies that a specific Data Pointer can be set and retrieved without affecting others.
     * This is a unit test for the Organism's state management.
     */
    @Test
    @Tag("unit")
    void testSetAndGetSpecificDp() {
        int[] newPosition = {5, 5};
        org.setDp(1, newPosition);

        assertThat(org.getDp(1)).isEqualTo(newPosition);
        // Ensure other DPs are unaffected
        assertThat(org.getDp(0)).isEqualTo(new int[]{0, 0});
    }

    /**
     * Verifies that attempting to access a Data Pointer with an out-of-bounds index
     * correctly sets the organism's failure state.
     * This is a unit test for Organism error handling.
     */
    @Test
    @Tag("unit")
    void testAccessingInvalidDpReportsFailure() {
        // Test getting out of bounds
        assertThat(org.getDp(Config.NUM_DATA_POINTERS)).isNull();
        assertThat(org.isInstructionFailed()).isTrue();
        assertThat(org.getFailureReason()).contains("DP index out of bounds");

        // Reset failure flag and test setting out of bounds
        org.resetTickState();
        assertThat(org.isInstructionFailed()).isFalse();
        org.setDp(Config.NUM_DATA_POINTERS, new int[]{1, 1});
        assertThat(org.isInstructionFailed()).isTrue();
        assertThat(org.getFailureReason()).contains("DP index out of bounds");
    }

    // --- Location Register (LR) Tests ---

    /**
     * Verifies that every location register holds no position when an organism is born.
     * This is a unit test for the Organism's initial state.
     */
    @Test
    @Tag("unit")
    void testLocationRegisterInitialization() {
        // LRs hold no position until one is stored in them
        for (int i = 0; i < Config.NUM_LOCATION_REGISTERS; i++) {
            assertThat(LocationValue.isNone((int[]) org.readOperand(RegisterBank.LR.base + i))).isTrue();
        }
    }

    /**
     * Verifies that a specific Location Register can be set and retrieved correctly.
     * This is a unit test for the Organism's state management.
     */
    @Test
    @Tag("unit")
    void testSetAndGetSpecificLr() {
        int[] newLocation = {1, 2};
        org.writeLocationOperand(RegisterBank.LR.base, newLocation);
        assertThat((int[]) org.readOperand(RegisterBank.LR.base)).isEqualTo(newLocation);
    }

    // --- LRLR Instruction Tests ---

    /**
     * Verifies that the LRLR instruction correctly copies one Location Register to another.
     * This is a unit test for the new LRLR instruction functionality.
     */
    @Test
    @Tag("unit")
    void testLrlrInstruction() {
        // Set up source LR with a test vector
        int[] sourceVector = {5, 7};
        org.writeLocationOperand(RegisterBank.LR.base + 1, sourceVector);
        
        // Verify source LR is set correctly
        assertThat((int[]) org.readOperand(RegisterBank.LR.base + 1)).isEqualTo(sourceVector);
        
        // Execute LRLR instruction: copy LR1 to LR2
        int lr1 = new Molecule(Config.TYPE_REGISTER, RegisterBank.LR.base + 1).toInt();
        int lr2 = new Molecule(Config.TYPE_REGISTER, RegisterBank.LR.base + 2).toInt();
        placeInstruction(org, "LRLR", lr2, lr1);
        sim.tick();

        // Verify that LR2 now contains the copied vector
        assertThat((int[]) org.readOperand(RegisterBank.LR.base + 2)).isEqualTo(sourceVector);
        
        // Verify that LR1 is unchanged
        assertThat((int[]) org.readOperand(RegisterBank.LR.base + 1)).isEqualTo(sourceVector);
        
        // Verify that the vectors are independent (not the same reference)
        assertThat((int[]) org.readOperand(RegisterBank.LR.base + 2)).isNotSameAs(sourceVector);
        assertThat((int[]) org.readOperand(RegisterBank.LR.base + 1)).isNotSameAs((int[]) org.readOperand(RegisterBank.LR.base + 2));
    }

    /**
     * Verifies that the LRLR instruction fails gracefully with invalid LR indices.
     * This is a unit test for the LRLR instruction error handling.
     */
    @Test
    @Tag("unit")
    void testLrlrInstructionInvalidIndices() {
        // Set up a valid source LR
        org.writeLocationOperand(RegisterBank.LR.base, new int[]{1, 2});
        
        // Test with invalid destination LR index (out of bounds)
        int invalidDest = new Molecule(Config.TYPE_REGISTER, RegisterBank.LR.base + Config.NUM_LOCATION_REGISTERS).toInt();
        int validSrc = new Molecule(Config.TYPE_REGISTER, RegisterBank.LR.base).toInt();
        placeInstruction(org, "LRLR", invalidDest, validSrc);
        sim.tick();
        
        // Verify instruction failed
        assertThat(org.isInstructionFailed()).isTrue();
        assertThat(org.getFailureReason()).contains("Invalid register ID");

        // Reset failure state
        org.resetTickState();

        // Test with invalid source LR index
        int validDest = new Molecule(Config.TYPE_REGISTER, RegisterBank.LR.base + 1).toInt();
        int invalidSrc = new Molecule(Config.TYPE_REGISTER, RegisterBank.LR.base + Config.NUM_LOCATION_REGISTERS).toInt();
        placeInstruction(org, "LRLR", validDest, invalidSrc);
        sim.tick();

        // Verify instruction failed
        assertThat(org.isInstructionFailed()).isTrue();
        assertThat(org.getFailureReason()).contains("Invalid register ID");
    }

    // --- Location Stack (LS) Tests ---

    /**
     * Verifies the basic push and pop functionality of the Location Stack (LS).
     * This is a unit test for the Organism's stack data structures.
     */
    @Test
    @Tag("unit")
    void testLocationStackPushAndPop() {
        Deque<int[]> ls = org.getLocationStack();
        int[] locationA = {3, 3};
        int[] locationB = {4, 4};

        ls.push(locationA);
        ls.push(locationB);

        assertThat(ls.size()).isEqualTo(2);
        assertThat(ls.pop()).isEqualTo(locationB);
        assertThat(ls.pop()).isEqualTo(locationA);
        assertThat(ls.isEmpty()).isTrue();
    }

    /**
     * Simulates the execution of a series of location-based instructions to test
     * their interaction with the Location Stack and Location Registers.
     * This is a unit test verifying the runtime behavior of these specific instructions.
     */
    @Test
    @Tag("unit")
    void testLocationInstructions_ls_lr_roundtrip() {
        org.setDp(0, org.getIp());
        // DPLS: push active DP to LS
        placeInstruction(org, "DPLS");
        sim.tick();
        // PUSL: copy LR0 to LS after DPLR
        int lr0 = new Molecule(Config.TYPE_REGISTER, RegisterBank.LR.base).toInt();
        placeInstruction(org, "DPLR", lr0);
        sim.tick();
        placeInstruction(org, "PUSL", lr0);
        sim.tick();
        // LRDR: copy LR0 into DR0
        placeInstruction(org, "LRDR", 0, lr0);
        sim.tick();
        assertThat(org.readOperand(0)).isNotNull();
        // LSDS: pop to DS
        placeInstruction(org, "LSDS");
        sim.tick();
        // SKLR: move active DP to LR0
        placeInstruction(org, "SKLR", lr0);
        sim.tick();
        assertThat(org.getActiveDp()).isEqualTo((int[]) org.readOperand(RegisterBank.LR.base));
    }

    /**
     * Verifies that DPLS fails with overflow when the location stack is at max depth.
     */
    @Test
    @Tag("unit")
    void testDplsOverflow() {
        Deque<int[]> ls = org.getLocationStack();
        for (int i = 0; i < Config.LOCATION_STACK_MAX_DEPTH; i++) {
            ls.push(new int[]{i, i});
        }

        placeInstruction(org, "DPLS");
        sim.tick();

        assertThat(org.isInstructionFailed()).isTrue();
        assertThat(org.getFailureReason()).contains("Location stack overflow");
        assertThat(ls.size()).isEqualTo(Config.LOCATION_STACK_MAX_DEPTH);
    }

    /**
     * Verifies that DUPL fails with overflow when the location stack is at max depth.
     */
    @Test
    @Tag("unit")
    void testDuplOverflow() {
        Deque<int[]> ls = org.getLocationStack();
        for (int i = 0; i < Config.LOCATION_STACK_MAX_DEPTH; i++) {
            ls.push(new int[]{i, i});
        }

        placeInstruction(org, "DUPL");
        sim.tick();

        assertThat(org.isInstructionFailed()).isTrue();
        assertThat(org.getFailureReason()).contains("Location stack overflow");
        assertThat(ls.size()).isEqualTo(Config.LOCATION_STACK_MAX_DEPTH);
    }

    /**
     * Verifies that PUSL fails with overflow when the location stack is at max depth.
     */
    @Test
    @Tag("unit")
    void testPuslOverflow() {
        Deque<int[]> ls = org.getLocationStack();
        for (int i = 0; i < Config.LOCATION_STACK_MAX_DEPTH; i++) {
            ls.push(new int[]{i, i});
        }
        org.writeLocationOperand(RegisterBank.LR.base, new int[]{99, 99});
        int lrIndex = new Molecule(Config.TYPE_REGISTER, RegisterBank.LR.base).toInt();

        placeInstruction(org, "PUSL", lrIndex);
        sim.tick();

        assertThat(org.isInstructionFailed()).isTrue();
        assertThat(org.getFailureReason()).contains("Location stack overflow");
        assertThat(ls.size()).isEqualTo(Config.LOCATION_STACK_MAX_DEPTH);
    }

    /**
     * Verifies that push instructions succeed when the location stack is one below max depth.
     */
    @Test
    @Tag("unit")
    void testLocationStackPushAtOneBelowMax() {
        Deque<int[]> ls = org.getLocationStack();
        for (int i = 0; i < Config.LOCATION_STACK_MAX_DEPTH - 1; i++) {
            ls.push(new int[]{i, i});
        }

        placeInstruction(org, "DPLS");
        sim.tick();

        assertThat(org.isInstructionFailed()).isFalse();
        assertThat(ls.size()).isEqualTo(Config.LOCATION_STACK_MAX_DEPTH);
    }

    // --- Location Stack Operations Tests ---

    /**
     * Tests the DUPL instruction (duplicate top of location stack).
     */
    @Test
    @Tag("unit")
    void testDuplInstruction() {
        Deque<int[]> ls = org.getLocationStack();
        int[] location = {3, 4};
        ls.push(location);
        
        placeInstruction(org, "DUPL");
        sim.tick();
        
        assertThat(ls.size()).isEqualTo(2);
        assertThat(ls.pop()).isEqualTo(location);
        assertThat(ls.pop()).isEqualTo(location);
    }

    /**
     * Tests the SWPL instruction (swap top two elements of location stack).
     */
    @Test
    @Tag("unit")
    void testSwplInstruction() {
        Deque<int[]> ls = org.getLocationStack();
        int[] locationA = {1, 2};
        int[] locationB = {3, 4};
        ls.push(locationA);
        ls.push(locationB);
        
        placeInstruction(org, "SWPL");
        sim.tick();
        
        assertThat(ls.size()).isEqualTo(2);
        assertThat(ls.pop()).isEqualTo(locationA); // B and A are swapped
        assertThat(ls.pop()).isEqualTo(locationB);
    }

    /**
     * Tests the DRPL instruction (drop top element from location stack).
     */
    @Test
    @Tag("unit")
    void testDrplInstruction() {
        Deque<int[]> ls = org.getLocationStack();
        int[] locationA = {1, 2};
        int[] locationB = {3, 4};
        ls.push(locationA);
        ls.push(locationB);
        
        placeInstruction(org, "DRPL");
        sim.tick();
        
        assertThat(ls.size()).isEqualTo(1);
        assertThat(ls.pop()).isEqualTo(locationA);
    }

    /**
     * Tests the ROTL instruction (rotate top three elements of location stack).
     */
    @Test
    @Tag("unit")
    void testRotlInstruction() {
        Deque<int[]> ls = org.getLocationStack();
        int[] locationA = {1, 1};
        int[] locationB = {2, 2};
        int[] locationC = {3, 3};
        ls.push(locationA);
        ls.push(locationB);
        ls.push(locationC);
        
        placeInstruction(org, "ROTL");
        sim.tick();
        
        assertThat(ls.size()).isEqualTo(3);
        // After ROTL: [C, A, B] = [{3,3}, {1,1}, {2,2}]
        assertThat(ls.pop()).isEqualTo(locationC); // Should be {3,3}
        assertThat(ls.pop()).isEqualTo(locationA); // Should be {1,1}
        assertThat(ls.pop()).isEqualTo(locationB); // Should be {2,2}
    }

    /**
     * Tests the DPLS instruction (push active DP to location stack).
     */
    @Test
    @Tag("unit")
    void testDplsInstruction() {
        int[] dpPosition = {5, 6};
        org.setActiveDp(dpPosition);
        Deque<int[]> ls = org.getLocationStack();
        
        placeInstruction(org, "DPLS");
        sim.tick();
        
        assertThat(ls.size()).isEqualTo(1);
        assertThat(ls.pop()).isEqualTo(dpPosition);
    }

    /**
     * Tests the SKLS instruction (pop from location stack and set as active DP).
     */
    @Test
    @Tag("unit")
    void testSklsInstruction() {
        Deque<int[]> ls = org.getLocationStack();
        int[] location = {7, 8};
        ls.push(location);
        
        placeInstruction(org, "SKLS");
        sim.tick();
        
        assertThat(ls.isEmpty()).isTrue();
        assertThat(org.getActiveDp()).isEqualTo(location);
    }

    /**
     * Tests the LSDS instruction (pop from location stack and push to data stack).
     */
    @Test
    @Tag("unit")
    void testLsdsInstruction() {
        Deque<int[]> ls = org.getLocationStack();
        int[] location = {9, 10};
        ls.push(location);
        
        placeInstruction(org, "LSDS");
        sim.tick();
        
        assertThat(ls.isEmpty()).isTrue();
        assertThat(org.getDataStack().pop()).isEqualTo(location);
    }

    // --- Location Register Operations Tests ---

    /**
     * Tests the DPLR instruction (copy active DP to LR register).
     */
    @Test
    @Tag("unit")
    void testDplrInstruction() {
        int[] dpPosition = {11, 12};
        org.setActiveDp(dpPosition);
        int lrIndex = new Molecule(Config.TYPE_REGISTER, RegisterBank.LR.base + 1).toInt();

        placeInstruction(org, "DPLR", lrIndex);
        sim.tick();

        assertThat((int[]) org.readOperand(RegisterBank.LR.base + 1)).isEqualTo(dpPosition);
    }

    /**
     * Tests the SKLR instruction (set active DP from LR register).
     */
    @Test
    @Tag("unit")
    void testSklrInstruction() {
        int[] lrPosition = {13, 14};
        org.writeLocationOperand(RegisterBank.LR.base + 2, lrPosition);
        int lrIndex = new Molecule(Config.TYPE_REGISTER, RegisterBank.LR.base + 2).toInt();

        placeInstruction(org, "SKLR", lrIndex);
        sim.tick();
        
        assertThat(org.getActiveDp()).isEqualTo(lrPosition);
    }

    /**
     * Tests the PUSL instruction (push LR register to location stack).
     */
    @Test
    @Tag("unit")
    void testPuslInstruction() {
        int[] lrPosition = {15, 16};
        org.writeLocationOperand(RegisterBank.LR.base + 3, lrPosition);
        Deque<int[]> ls = org.getLocationStack();
        int lrIndex = new Molecule(Config.TYPE_REGISTER, RegisterBank.LR.base + 3).toInt();
        
        placeInstruction(org, "PUSL", lrIndex);
        sim.tick();
        
        assertThat(ls.size()).isEqualTo(1);
        assertThat(ls.pop()).isEqualTo(lrPosition);
    }

    /**
     * Tests the POPL instruction (pop from location stack to LR register).
     */
    @Test
    @Tag("unit")
    void testPoplInstruction() {
        Deque<int[]> ls = org.getLocationStack();
        int[] location = {17, 18};
        ls.push(location);
        int lrIndex = new Molecule(Config.TYPE_REGISTER, RegisterBank.LR.base).toInt();

        placeInstruction(org, "POPL", lrIndex);
        sim.tick();
        
        assertThat(ls.isEmpty()).isTrue();
        assertThat((int[]) org.readOperand(RegisterBank.LR.base)).isEqualTo(location);
    }

    /**
     * Tests the LRDS instruction (push LR register to data stack).
     */
    @Test
    @Tag("unit")
    void testLrdsInstruction() {
        int[] lrPosition = {19, 20};
        org.writeLocationOperand(RegisterBank.LR.base + 1, lrPosition);
        int lrIndex = new Molecule(Config.TYPE_REGISTER, RegisterBank.LR.base + 1).toInt();

        placeInstruction(org, "LRDS", lrIndex);
        sim.tick();
        
        assertThat(org.getDataStack().pop()).isEqualTo(lrPosition);
    }

    // --- Location Register Pair Operations Tests ---

    /**
     * Tests the LRDR instruction (copy LR register to DR register).
     */
    @Test
    @Tag("unit")
    void testLrdrInstruction() {
        int[] lrPosition = {21, 22};
        org.writeLocationOperand(RegisterBank.LR.base + 2, lrPosition);
        int lrIndex = new Molecule(Config.TYPE_REGISTER, RegisterBank.LR.base + 2).toInt();

        placeInstruction(org, "LRDR", 3, lrIndex); // Copy LR2 to DR3
        sim.tick();
        
        assertThat(org.readOperand(3)).isEqualTo(lrPosition);
    }

    /**
     * Tests the LSDR instruction (copy top of location stack to DR register without popping).
     */
    @Test
    @Tag("unit")
    void testLsdrInstruction() {
        Deque<int[]> ls = org.getLocationStack();
        int[] location = {23, 24};
        ls.push(location);
        
        placeInstruction(org, "LSDR", 4); // Copy to DR4
        sim.tick();
        
        assertThat(ls.size()).isEqualTo(1); // Still there (no pop)
        assertThat(org.readOperand(4)).isEqualTo(location);
    }

    /**
     * Tests the CRLR instruction (set the location register to no position).
     */
    @Test
    @Tag("unit")
    void testCrlrInstruction() {
        // Set LR1 to some position
        int[] originalValue = {5, 7};
        org.writeLocationOperand(RegisterBank.LR.base + 1, originalValue);
        assertThat((int[]) org.readOperand(RegisterBank.LR.base + 1)).isEqualTo(originalValue);
        
        // Execute CRLR instruction
        int lr1 = new Molecule(Config.TYPE_REGISTER, RegisterBank.LR.base + 1).toInt();
        placeInstruction(org, "CRLR", lr1);
        sim.tick();

        // Verify LR1 holds no position
        assertThat(LocationValue.isNone((int[]) org.readOperand(RegisterBank.LR.base + 1))).isTrue();
        assertThat(org.isInstructionFailed()).isFalse();
    }

    /**
     * Verifies that a location register holds no position from birth, which is what CRLR restores.
     */
    @Test
    @Tag("unit")
    void testLocationRegisterHoldsNoPositionFromBirth() {
        assertThat(LocationValue.isNone((int[]) org.readOperand(RegisterBank.LR.base))).isTrue();
    }

    /**
     * Verifies that the world origin is an ordinary position: it can be stored in a location
     * register and jumped to, and is not confused with the state that means no position.
     */
    @Test
    @Tag("unit")
    void testZeroVectorIsAnOrdinaryPosition() {
        org.writeLocationOperand(RegisterBank.LR.base, new int[]{0, 0});
        assertThat(LocationValue.isNone((int[]) org.readOperand(RegisterBank.LR.base))).isFalse();

        int lr0 = new Molecule(Config.TYPE_REGISTER, RegisterBank.LR.base).toInt();
        placeInstruction(org, "SKLR", lr0);
        sim.tick();

        assertThat(org.isInstructionFailed()).isFalse();
        assertThat(org.getActiveDp()).isEqualTo(new int[]{0, 0});
    }

    /**
     * Verifies that SKLR fails on a register that holds no position and leaves the DP where it is.
     */
    @Test
    @Tag("unit")
    void testSklrFailsWhenRegisterHoldsNoPosition() {
        int[] dpBefore = org.getActiveDp();
        int lr0 = new Molecule(Config.TYPE_REGISTER, RegisterBank.LR.base).toInt();
        placeInstruction(org, "SKLR", lr0);
        sim.tick();

        assertThat(org.isInstructionFailed()).isTrue();
        assertThat(org.getActiveDp()).isEqualTo(dpBefore);
    }

    /**
     * Verifies that SKLS fails on a top entry that holds no position, and that the entry stays on
     * the stack: a failed instruction changes nothing.
     */
    @Test
    @Tag("unit")
    void testSklsFailsAndLeavesTheStackWhenTopHoldsNoPosition() {
        int[] dpBefore = org.getActiveDp();
        Deque<int[]> ls = org.getLocationStack();
        ls.push(LocationValue.NONE);

        placeInstruction(org, "SKLS");
        sim.tick();

        assertThat(org.isInstructionFailed()).isTrue();
        assertThat(ls).hasSize(1);
        assertThat(org.getActiveDp()).isEqualTo(dpBefore);
    }

    /**
     * Verifies that LRDR refuses to hand the state out as a vector.
     */
    @Test
    @Tag("unit")
    void testLrdrFailsWhenRegisterHoldsNoPosition() {
        int lr0 = new Molecule(Config.TYPE_REGISTER, RegisterBank.LR.base).toInt();
        placeInstruction(org, "LRDR", 3, lr0);
        sim.tick();

        assertThat(org.isInstructionFailed()).isTrue();
    }

    /**
     * Verifies that LRDS refuses to hand the state out onto the data stack.
     */
    @Test
    @Tag("unit")
    void testLrdsFailsWhenRegisterHoldsNoPosition() {
        int lr0 = new Molecule(Config.TYPE_REGISTER, RegisterBank.LR.base).toInt();
        placeInstruction(org, "LRDS", lr0);
        sim.tick();

        assertThat(org.isInstructionFailed()).isTrue();
        assertThat(org.getDataStack()).isEmpty();
    }

    /**
     * Verifies that LSDR refuses a top entry that holds no position.
     */
    @Test
    @Tag("unit")
    void testLsdrFailsWhenTopHoldsNoPosition() {
        org.getLocationStack().push(LocationValue.NONE);
        placeInstruction(org, "LSDR", 4);
        sim.tick();

        assertThat(org.isInstructionFailed()).isTrue();
    }

    /**
     * Verifies that LSDS refuses a top entry that holds no position and leaves the stack as it was.
     */
    @Test
    @Tag("unit")
    void testLsdsFailsAndLeavesTheStackWhenTopHoldsNoPosition() {
        Deque<int[]> ls = org.getLocationStack();
        ls.push(LocationValue.NONE);

        placeInstruction(org, "LSDS");
        sim.tick();

        assertThat(org.isInstructionFailed()).isTrue();
        assertThat(ls).hasSize(1);
        assertThat(org.getDataStack()).isEmpty();
    }

    /**
     * Verifies that the state travels through the location stack, which is how a procedure's
     * location parameters are passed.
     */
    @Test
    @Tag("unit")
    void testPuslAndPoplCarryTheStateThroughTheStack() {
        int lr0 = new Molecule(Config.TYPE_REGISTER, RegisterBank.LR.base).toInt();
        int lr1 = new Molecule(Config.TYPE_REGISTER, RegisterBank.LR.base + 1).toInt();
        org.writeLocationOperand(RegisterBank.LR.base + 1, new int[]{4, 9});

        placeInstruction(org, "PUSL", lr0);
        sim.tick();
        assertThat(org.isInstructionFailed()).isFalse();
        assertThat(org.getLocationStack()).hasSize(1);

        placeInstruction(org, "POPL", lr1);
        sim.tick();

        assertThat(org.isInstructionFailed()).isFalse();
        assertThat(LocationValue.isNone((int[]) org.readOperand(RegisterBank.LR.base + 1))).isTrue();
    }

    /**
     * Verifies that a register-to-register copy copies the state as well.
     */
    @Test
    @Tag("unit")
    void testLrlrCarriesTheState() {
        org.writeLocationOperand(RegisterBank.LR.base + 1, new int[]{4, 9});
        int lr0 = new Molecule(Config.TYPE_REGISTER, RegisterBank.LR.base).toInt();
        int lr1 = new Molecule(Config.TYPE_REGISTER, RegisterBank.LR.base + 1).toInt();

        placeInstruction(org, "LRLR", lr1, lr0);
        sim.tick();

        assertThat(org.isInstructionFailed()).isFalse();
        assertThat(LocationValue.isNone((int[]) org.readOperand(RegisterBank.LR.base + 1))).isTrue();
    }

    /**
     * Verifies that `SWPL` refuses a stack that is above its limit instead of popping entries it
     * cannot push back. A restored stack may be above the limit, because a state is restored as it
     * was stored.
     */
    @Test
    @Tag("unit")
    void testSwplRefusesAnOverfullStackWithoutConsumingIt() {
        Deque<int[]> ls = org.getLocationStack();
        for (int i = 0; i <= Config.LOCATION_STACK_MAX_DEPTH; i++) {
            ls.push(new int[]{i, 0});
        }
        int sizeBefore = ls.size();
        int[] topBefore = ls.peek();

        placeInstruction(org, "SWPL");
        sim.tick();

        assertThat(org.isInstructionFailed()).isTrue();
        assertThat(ls).hasSize(sizeBefore);
        assertThat(ls.peek()).isEqualTo(topBefore);
    }

    /**
     * The same for `ROTL`, which takes three entries instead of two.
     */
    @Test
    @Tag("unit")
    void testRotlRefusesAnOverfullStackWithoutConsumingIt() {
        Deque<int[]> ls = org.getLocationStack();
        for (int i = 0; i <= Config.LOCATION_STACK_MAX_DEPTH; i++) {
            ls.push(new int[]{i, 0});
        }
        int sizeBefore = ls.size();
        int[] topBefore = ls.peek();

        placeInstruction(org, "ROTL");
        sim.tick();

        assertThat(org.isInstructionFailed()).isTrue();
        assertThat(ls).hasSize(sizeBefore);
        assertThat(ls.peek()).isEqualTo(topBefore);
    }

    /**
     * Verifies that an operand naming a data register where a location register belongs — which a
     * mutated argument cell produces — fails the instruction while it is still being planned, so
     * the location stack is not touched and no reader has to cope with a scalar.
     */
    @Test
    @Tag("unit")
    void testALocationOperandNamingADataRegisterFails() {
        Deque<int[]> ls = org.getLocationStack();
        int[] position = {3, 4};
        ls.push(position);

        int dataRegister = new Molecule(Config.TYPE_REGISTER, 0).toInt();
        placeInstruction(org, "POPL", dataRegister);
        sim.tick();

        assertThat(org.isInstructionFailed()).isTrue();
        assertThat(ls).hasSize(1);
        assertThat(ls.peek()).isEqualTo(position);
    }

    /**
     * Verifies that DUPL, SWPL, DRPL and ROTL carry an entry that holds no position exactly as they
     * carry a position: the stack copies what it moves without reading it.
     */
    @Test
    @Tag("unit")
    void testStackOperationsCarryTheStateLikeAnyOtherEntry() {
        Deque<int[]> ls = org.getLocationStack();
        int[] position = {4, 9};
        ls.push(position);
        ls.push(LocationValue.NONE);

        placeInstruction(org, "DUPL");
        sim.tick();
        assertThat(org.isInstructionFailed()).isFalse();
        assertThat(ls).hasSize(3);
        assertThat(LocationValue.isNone(ls.peek())).isTrue();

        placeInstruction(org, "SWPL");
        sim.tick();
        assertThat(org.isInstructionFailed()).isFalse();
        assertThat(LocationValue.isNone(ls.peek())).isTrue();

        placeInstruction(org, "DRPL");
        sim.tick();
        assertThat(org.isInstructionFailed()).isFalse();
        assertThat(ls).hasSize(2);

        placeInstruction(org, "ROTL");
        sim.tick();
        assertThat(org.isInstructionFailed())
                .as("ROTL needs three entries and two are left")
                .isTrue();
    }

    /**
     * Verifies that a value that is neither a position nor the state is refused where it would
     * enter the organism.
     */
    @Test
    @Tag("unit")
    @ExpectLog(level = LogLevel.ERROR, messagePattern = ".*holds a vector of 3 components.*")
    void testTheRegisterGateRejectsAWrongLength() {
        assertThat(org.writeLocationOperand(RegisterBank.LR.base, new int[]{1, 2, 3})).isFalse();
        assertThat(org.isInstructionFailed()).isTrue();
        assertThat(LocationValue.isNone((int[]) org.readOperand(RegisterBank.LR.base))).isTrue();
    }

    @Test
    @Tag("unit")
    @ExpectLog(level = LogLevel.ERROR, messagePattern = ".*holds a vector of 1 components.*")
    void testTheStackGateRejectsAWrongLength() {
        assertThat(org.pushLocation(new int[]{1})).isFalse();
        assertThat(org.isInstructionFailed())
                .as("the gate books the failure rather than returning quietly")
                .isTrue();
        assertThat(org.getLocationStack()).isEmpty();
    }

    /**
     * Tests the CRLR instruction with invalid LR index.
     */
    @Test
    @Tag("unit")
    void testCrlrInstructionInvalidIndex() {
        // Try to use invalid LR index
        int invalidLrIndex = new Molecule(Config.TYPE_REGISTER, RegisterBank.LR.base + Config.NUM_LOCATION_REGISTERS).toInt();
        placeInstruction(org, "CRLR", invalidLrIndex);
        sim.tick();

        // Should fail
        assertThat(org.isInstructionFailed()).isTrue();
        assertThat(org.getFailureReason()).contains("Invalid register ID");
    }

    /**
     * Tests the CRLR instruction with multiple LR registers.
     */
    @Test
    @Tag("unit")
    void testCrlrInstructionMultipleRegisters() {
        // Set multiple LR registers to non-zero values
        org.writeLocationOperand(RegisterBank.LR.base, new int[]{1, 2});
        org.writeLocationOperand(RegisterBank.LR.base + 1, new int[]{3, 4});
        org.writeLocationOperand(RegisterBank.LR.base + 2, new int[]{5, 6});
        
        // Clear LR1 and LR2
        int lr1 = new Molecule(Config.TYPE_REGISTER, RegisterBank.LR.base + 1).toInt();
        int lr2 = new Molecule(Config.TYPE_REGISTER, RegisterBank.LR.base + 2).toInt();

        placeInstruction(org, "CRLR", lr1);
        sim.tick();
        assertThat(LocationValue.isNone((int[]) org.readOperand(RegisterBank.LR.base + 1))).isTrue();
        assertThat((int[]) org.readOperand(RegisterBank.LR.base)).isEqualTo(new int[]{1, 2}); // Should remain unchanged
        assertThat((int[]) org.readOperand(RegisterBank.LR.base + 2)).isEqualTo(new int[]{5, 6}); // Should remain unchanged
        
        placeInstruction(org, "CRLR", lr2);
        sim.tick();
        assertThat(LocationValue.isNone((int[]) org.readOperand(RegisterBank.LR.base + 2))).isTrue();
        assertThat((int[]) org.readOperand(RegisterBank.LR.base)).isEqualTo(new int[]{1, 2}); // Should remain unchanged
        assertThat(LocationValue.isNone((int[]) org.readOperand(RegisterBank.LR.base + 1))).isTrue(); // Should remain cleared
    }

    // --- SKJ* (Seek Jump) Tests ---

    /**
     * Tests that SKJI sets the active DP to the label position.
     */
    @Test
    @Tag("unit")
    void testSkjiSetsActiveDp() {
        Environment env = sim.getEnvironment();
        int labelHash = 12345 & Config.VALUE_MASK;
        int[] labelPos = new int[]{5, 5};

        // Place a label at target position
        env.setMolecule(new Molecule(Config.TYPE_LABEL, labelHash), labelPos);

        // Place SKJI instruction
        placeInstruction(org, "SKJI", labelHash);
        sim.tick();

        assertThat(org.getActiveDp()).isEqualTo(labelPos);
        assertThat(org.isInstructionFailed()).isFalse();
    }

    /**
     * Tests that SKJI fails when no matching label exists.
     */
    @Test
    @Tag("unit")
    void testSkjiFailsWhenNoLabel() {
        int nonExistentHash = 99999 & Config.VALUE_MASK;
        int[] originalDp = org.getActiveDp().clone();

        placeInstruction(org, "SKJI", nonExistentHash);
        sim.tick();

        assertThat(org.isInstructionFailed()).isTrue();
        assertThat(org.getFailureReason()).contains("No matching label found");
        assertThat(org.getActiveDp()).isEqualTo(originalDp);
    }

    /**
     * Tests SKJR (register variant) and SKJS (stack variant).
     */
    @Test
    @Tag("unit")
    void testSkjrAndSkjsVariants() {
        Environment env = sim.getEnvironment();
        int labelHash = 54321 & Config.VALUE_MASK;
        int[] labelPos = new int[]{7, 7};

        env.setMolecule(new Molecule(Config.TYPE_LABEL, labelHash), labelPos);

        // Test SKJR: hash from register
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, labelHash).toInt());
        placeInstruction(org, "SKJR", 0);
        sim.tick();
        assertThat(org.getActiveDp()).isEqualTo(labelPos);

        // Reset DP and test SKJS: hash from stack
        org.setActiveDp(new int[]{0, 0});
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, labelHash).toInt());
        placeInstruction(org, "SKJS");
        sim.tick();
        assertThat(org.getActiveDp()).isEqualTo(labelPos);
    }

    // --- PSLI (Push Location from Label) Tests ---

    /**
     * Tests that PSLI resolves a label via fuzzy matching and pushes
     * the resolved position onto the location stack.
     */
    @Test
    @Tag("unit")
    void testPsliPushesResolvedLabelPosition() {
        Environment env = sim.getEnvironment();
        int labelHash = 33333 & Config.VALUE_MASK;
        int[] labelPos = new int[]{6, 8};

        env.setMolecule(new Molecule(Config.TYPE_LABEL, labelHash), labelPos);

        placeInstruction(org, "PSLI", labelHash);
        sim.tick();

        assertThat(org.isInstructionFailed()).isFalse();
        Deque<int[]> ls = org.getLocationStack();
        assertThat(ls.size()).isEqualTo(1);
        assertThat(ls.pop()).isEqualTo(labelPos);
    }

    /**
     * Tests that PSLI pushes no position when no matching label exists, so that the location
     * stack still grows by the one entry the program expects.
     */
    @Test
    @Tag("unit")
    void testPsliPushesNoneWhenNoLabel() {
        int nonExistentHash = 88888 & Config.VALUE_MASK;

        placeInstruction(org, "PSLI", nonExistentHash);
        sim.tick();

        assertThat(org.isInstructionFailed()).isFalse();
        Deque<int[]> ls = org.getLocationStack();
        assertThat(ls.size()).isEqualTo(1);
        assertThat(LocationValue.isNone(ls.pop())).isTrue();
    }

    /**
     * Tests that PSLI fails with overflow when the location stack is at max depth.
     */
    @Test
    @Tag("unit")
    void testPsliOverflow() {
        Environment env = sim.getEnvironment();
        int labelHash = 44444 & Config.VALUE_MASK;
        env.setMolecule(new Molecule(Config.TYPE_LABEL, labelHash), new int[]{3, 3});

        Deque<int[]> ls = org.getLocationStack();
        for (int i = 0; i < Config.LOCATION_STACK_MAX_DEPTH; i++) {
            ls.push(new int[]{i, i});
        }

        placeInstruction(org, "PSLI", labelHash);
        sim.tick();

        assertThat(org.isInstructionFailed()).isTrue();
        assertThat(org.getFailureReason()).contains("Location stack overflow");
        assertThat(ls.size()).isEqualTo(Config.LOCATION_STACK_MAX_DEPTH);
    }

    // --- LRLI (Location Register from Label Immediate) Tests ---

    /**
     * Tests that LRLI resolves a label via fuzzy matching and writes
     * the resolved position into the destination location register.
     */
    @Test
    @Tag("unit")
    void testLrliWritesResolvedLabelToLocationRegister() {
        Environment env = sim.getEnvironment();
        int labelHash = 55555 & Config.VALUE_MASK;
        int[] labelPos = new int[]{4, 9};

        env.setMolecule(new Molecule(Config.TYPE_LABEL, labelHash), labelPos);

        int lr1 = new Molecule(Config.TYPE_REGISTER, RegisterBank.LR.base + 1).toInt();
        placeInstruction(org, "LRLI", lr1, labelHash);
        sim.tick();

        assertThat(org.isInstructionFailed()).isFalse();
        assertThat((int[]) org.readOperand(RegisterBank.LR.base + 1)).isEqualTo(labelPos);
    }

    /**
     * Tests that LRLI writes no position when no matching label exists, replacing the position
     * the register held before.
     */
    @Test
    @Tag("unit")
    void testLrliWritesNoneWhenNoLabel() {
        int nonExistentHash = 77777 & Config.VALUE_MASK;
        org.writeLocationOperand(RegisterBank.LR.base, new int[]{2, 3});
        int lr0 = new Molecule(Config.TYPE_REGISTER, RegisterBank.LR.base).toInt();

        placeInstruction(org, "LRLI", lr0, nonExistentHash);
        sim.tick();

        assertThat(org.isInstructionFailed()).isFalse();
        assertThat(LocationValue.isNone((int[]) org.readOperand(RegisterBank.LR.base))).isTrue();
    }

    /**
     * Tests that PSLI pushes no position when the label's target cell is owned by another
     * organism, so that the position of a foreign cell never reaches the location stack.
     */
    @Test
    @Tag("unit")
    void testPsliPushesNoneWhenTargetOwnedByOther() {
        Environment env = sim.getEnvironment();
        int labelHash = 11111 & Config.VALUE_MASK;
        int[] labelPos = new int[]{8, 8};

        env.setMolecule(new Molecule(Config.TYPE_LABEL, labelHash), labelPos);

        // Create a second organism that owns the target cell
        Organism other = Organism.create(sim, new int[]{8, 7}, 100);
        sim.addOrganism(other);
        env.setOwnerId(other.getId(), labelPos);

        placeInstruction(org, "PSLI", labelHash);
        sim.tick();

        assertThat(org.isInstructionFailed()).isFalse();
        Deque<int[]> ls = org.getLocationStack();
        assertThat(ls.size()).isEqualTo(1);
        assertThat(LocationValue.isNone(ls.pop())).isTrue();
    }

    /**
     * Tests that LRLI writes no position when the label's target cell is owned by another
     * organism, replacing the position the register held before.
     */
    @Test
    @Tag("unit")
    void testLrliWritesNoneWhenTargetOwnedByOther() {
        Environment env = sim.getEnvironment();
        int labelHash = 22222 & Config.VALUE_MASK;
        int[] labelPos = new int[]{9, 9};

        env.setMolecule(new Molecule(Config.TYPE_LABEL, labelHash), labelPos);

        // Create a second organism that owns the target cell
        Organism other = Organism.create(sim, new int[]{9, 8}, 100);
        sim.addOrganism(other);
        env.setOwnerId(other.getId(), labelPos);

        org.writeLocationOperand(RegisterBank.LR.base, new int[]{2, 3});
        int lr0 = new Molecule(Config.TYPE_REGISTER, RegisterBank.LR.base).toInt();
        placeInstruction(org, "LRLI", lr0, labelHash);
        sim.tick();

        assertThat(org.isInstructionFailed()).isFalse();
        assertThat(LocationValue.isNone((int[]) org.readOperand(RegisterBank.LR.base))).isTrue();
    }

    /**
     * Tests that LRLI fails when writing to an invalid location register.
     */
    @Test
    @Tag("unit")
    void testLrliFailsWithInvalidRegister() {
        Environment env = sim.getEnvironment();
        int labelHash = 66666 & Config.VALUE_MASK;
        env.setMolecule(new Molecule(Config.TYPE_LABEL, labelHash), new int[]{2, 2});

        int invalidLr = new Molecule(Config.TYPE_REGISTER, RegisterBank.LR.base + Config.NUM_LOCATION_REGISTERS).toInt();
        placeInstruction(org, "LRLI", invalidLr, labelHash);
        sim.tick();

        assertThat(org.isInstructionFailed()).isTrue();
        assertThat(org.getFailureReason()).contains("Invalid register ID");
    }

    /**
     * Verifies that LSDS fails with a data stack overflow when the data stack is at its depth
     * limit, and that the location stack still holds the vector it would have moved.
     */
    @Test
    @Tag("unit")
    void testLsdsDataStackOverflow() {
        Deque<int[]> ls = org.getLocationStack();
        int[] vec = new int[]{3, 4};
        ls.push(vec);
        int filler = new Molecule(Config.TYPE_DATA, 1).toInt();
        for (int i = 0; i < Config.DS_MAX_DEPTH; i++) {
            org.getDataStack().push(filler);
        }

        placeInstruction(org, "LSDS");
        sim.tick();

        assertThat(org.isInstructionFailed()).isTrue();
        assertThat(org.getFailureReason()).contains("Data stack overflow");
        assertThat(org.getDataStack()).hasSize(Config.DS_MAX_DEPTH);
        assertThat(ls).containsExactly(vec);
    }
}
