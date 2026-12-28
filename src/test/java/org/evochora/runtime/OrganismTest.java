package org.evochora.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Deque;
import java.util.List;

import org.evochora.runtime.isa.Instruction;
import org.evochora.runtime.isa.RegisterBank;
import org.evochora.runtime.model.Environment;
import org.evochora.runtime.model.Molecule;
import org.evochora.runtime.model.MutationRecord;
import org.evochora.runtime.model.Organism;
import org.evochora.test.utils.EnvironmentTestUtils;
import org.evochora.test.utils.SimulationTestUtils;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.ConfigFactory;

/**
 * Contains unit tests for the core logic of the {@link Organism} class.
 * These tests verify fundamental aspects of an organism's state, lifecycle,
 * and interaction with its immediate environment within a simulation.
 * These are unit tests and do not require external resources.
 */
public class OrganismTest {

    private Environment environment;
    private Simulation sim;

    @BeforeAll
    static void init() {
        Instruction.init();
    }

    @BeforeEach
    void setUp() {
        environment = EnvironmentTestUtils.createEnvironment(new int[]{96, 96}, true);
        sim = SimulationTestUtils.createSimulation(environment);
    }

    /**
     * The start energy enters the register as every gain does, held at max-energy, so whoever
     * creates an organism cannot hand it more than it can hold.
     */
    @Test
    @Tag("unit")
    void startEnergyIsHeldAtTheEnergyLimit() {
        Organism org = Organism.create(sim, new int[]{0, 0}, 1_000_000);
        assertThat(org.getEr()).isEqualTo(org.getMaxEnergy());
        Organism within = Organism.create(sim, new int[]{1, 0}, 100);
        assertThat(within.getEr()).isEqualTo(100);
    }

    /**
     * Verifies that an organism encountering a non-code cell (e.g., DATA)
     * treats it as a NOP instruction (to be skipped). Non-CODE molecules
     * are auto-skipped by the IP, so they should not cause failures.
     * This is a unit test for runtime type handling.
     */
    @Test
    @Tag("unit")
    void testPlanTickStrictTypingOnNonCodeCell() {
        Organism org = Organism.create(sim, new int[]{0, 0}, 100);
        sim.addOrganism(org);
        // Place a DATA symbol at IP - should be treated as NOP (auto-skipped)
        environment.setMolecule(new Molecule(Config.TYPE_DATA, 1), org.getIp());

        Instruction planned = sim.getVirtualMachine().plan(org);
        assertThat(planned).isNotNull();
        // Non-CODE molecules are treated as NOP (will be skipped by skipNopCells)
        assertThat(planned.getName()).isEqualTo("NOP");
        assertThat(org.isInstructionFailed()).isFalse();
    }

    /**
     * Verifies that an organism attempting to execute an unknown opcode
     * correctly enters a failed state.
     * This is a unit test for runtime opcode validation.
     */
    @Test
    @Tag("unit")
    void testPlanTickUnknownOpcodeProducesNop() {
        Organism org = Organism.create(sim, new int[]{0, 0}, 100);
        sim.addOrganism(org);
        // Place a CODE opcode one past the highest id the opcode layout can express (five family
        // bits, eight index bits), so no instruction can ever be registered for it
        environment.setMolecule(new Molecule(Config.TYPE_CODE, 8192), org.getIp());

        Instruction planned = sim.getVirtualMachine().plan(org);
        assertThat(planned).isNotNull();
        // Planner yields a no-op placeholder with name "UNKNOWN" for unknown opcode
        assertThat(planned.getName()).isEqualTo("UNKNOWN");
        assertThat(org.isInstructionFailed()).isTrue();
        assertThat(org.getFailureReason()).contains("Unknown opcode");
    }

    /**
     * An unknown opcode is an organism's failure like any other and is priced like any other: the
     * base cost of the NOP it is planned as, and the error penalty. Whether the id lies inside the
     * range the registered opcodes span or beyond it makes no difference - both can be written
     * into a CODE cell by a mutation or a POKE.
     */
    @Test
    @Tag("unit")
    void anUnknownOpcodePaysBaseCostAndPenaltyWhereverItsIdLies() {
        int highestRegistered = Instruction.getInstructionSetInfo().stream()
                .mapToInt(Instruction.InstructionInfo::opcodeId).max().orElseThrow();
        int unregisteredInside = java.util.stream.IntStream.range(0, highestRegistered)
                .filter(id -> Instruction.getSignatureById(id).isEmpty()).findFirst().orElseThrow();
        for (int opcode : new int[]{unregisteredInside, highestRegistered + 1, 8192, -5}) {
            Organism org = Organism.create(sim, new int[]{0, 0}, 100);
            sim.addOrganism(org);
            environment.setMolecule(new Molecule(Config.TYPE_CODE, opcode), org.getIp());

            sim.tick();

            assertThat(org.isInstructionFailed()).as("opcode %d", opcode).isTrue();
            assertThat(org.getFailureReason()).as("opcode %d", opcode).contains("Unknown opcode");
            assertThat(org.getEr()).as("energy after opcode %d: base cost 1 and penalty 10", opcode)
                    .isEqualTo(100 - 1 - 10);
            org.kill("done");
            sim.pruneDeadOrganisms();
        }
    }

    /**
     * Verifies the basic energy consumption logic, ensuring that an organism
     * with minimal energy dies after executing instructions.
     * This is a unit test for the organism's lifecycle.
     */
    @Test
    @Tag("unit")
    void testEnergyDecreasesAndDeath() {
        // Start with small energy; execute WAIT until dead
        // Use WAIT (not NOP) because NOP is instant-skip
        Organism org = Organism.create(sim, new int[]{0, 0}, 2);
        sim.addOrganism(org);
        int waitId = Instruction.getInstructionIdByName("WAIT");
        environment.setMolecule(new Molecule(Config.TYPE_CODE, waitId), new int[]{0, 0});
        environment.setMolecule(new Molecule(Config.TYPE_CODE, waitId), new int[]{1, 0});

        // Two ticks should drain energy to <= 0 and mark dead
        sim.tick();
        sim.tick();

        assertThat(org.isDead()).isTrue();
        assertThat(org.isInstructionFailed()).isTrue();
        assertThat(org.getFailureReason()).contains("Ran out of energy");
    }

    /**
     * Verifies that the organism's Instruction Pointer (IP) correctly advances
     * along its Direction Vector (DV) after each simulation tick.
     * This is a unit test for organism movement.
     */
    @Test
    @Tag("unit")
    void testIpAdvancesAlongDv() {
        Organism org = Organism.create(sim, new int[]{0, 0}, 10);
        sim.addOrganism(org);
        // Move along +X
        org.setDv(new int[]{1, 0});
        // Use WAIT (not NOP) because NOP is instant-skip and would advance IP multiple times per tick
        int waitId = Instruction.getInstructionIdByName("WAIT");
        // Place WAIT at [0,0], [1,0], and [2,0] to stop instant-skip loop
        environment.setMolecule(new Molecule(Config.TYPE_CODE, waitId), new int[]{0, 0});
        environment.setMolecule(new Molecule(Config.TYPE_CODE, waitId), new int[]{1, 0});
        environment.setMolecule(new Molecule(Config.TYPE_CODE, waitId), new int[]{2, 0});

        assertThat(org.getIp()).isEqualTo(new int[]{0, 0});
        sim.tick();
        assertThat(org.getIp()).isEqualTo(new int[]{1, 0});
        sim.tick();
        assertThat(org.getIp()).isEqualTo(new int[]{2, 0});
    }

    /**
     * Verifies that the helper method for calculating a target coordinate correctly
     * uses the Data Pointer (DP) as its base.
     * This is a unit test for organism coordinate calculations.
     */
    @Test
    @Tag("unit")
    void testGetTargetCoordinateFromDp() {
        Organism org = Organism.create(sim, new int[]{10, 10}, 100);
        sim.addOrganism(org);
        // Set DP to somewhere else to ensure DP is used
        org.setDp(0, new int[]{5, 5});        int[] target = org.getTargetCoordinate(org.getDp(0), new int[]{0, 1}, environment);        assertThat(target).isEqualTo(new int[]{5, 6});
    }

    /**
     * Verifies the LIFO (Last-In, First-Out) behavior of the organism's data stack.
     * This is a unit test for the organism's internal data structures.
     */
    @Test
    @Tag("unit")
    void testDataStackPushPopOrder() {
        Organism org = Organism.create(sim, new int[]{0, 0}, 100);
        Deque<Object> ds = org.getDataStack();
        int a = new Molecule(Config.TYPE_DATA, 1).toInt();
        int b = new Molecule(Config.TYPE_DATA, 2).toInt();

        ds.push(a);
        ds.push(b);

        assertThat(ds.pop()).isEqualTo(b);
        assertThat(ds.pop()).isEqualTo(a);
        assertThat(ds.isEmpty()).isTrue();
    }

    /**
     * Verifies the basic set and get functionality for all main register types:
     * Data Registers (DR), Procedure-local Data Registers (PDR), and Formal Data Registers (FDR).
     * This is a unit test for the organism's register state management.
     */
    @Test
    @Tag("unit")
    void testRegisterAccessDrPdrFdr() {
        Organism org = Organism.create(sim, new int[]{0, 0}, 100);

        // DR
        int dataVal = new Molecule(Config.TYPE_DATA, 42).toInt();
        org.writeOperand(0, dataVal);
        assertThat(org.readOperand(0)).isEqualTo(dataVal);

        // PDR
        org.writeOperand(RegisterBank.PDR.base, dataVal);
        assertThat(org.readOperand(RegisterBank.PDR.base)).isEqualTo(dataVal);

        // FDR
        int[] vec = new int[]{3, 4};
        org.writeOperand(RegisterBank.FDR.base, vec);
        assertThat(org.readOperand(RegisterBank.FDR.base)).isEqualTo(vec);
    }

    // ==================== Cell Accessibility Tests ====================

    /**
     * Verifies that a cell is accessible only when owned by the organism itself.
     * Parent-owned cells are now treated as foreign (not accessible).
     */
    @Test
    @Tag("unit")
    void testIsCellAccessible_OwnedBySelf_ReturnsTrue() {
        Organism org = Organism.create(sim, new int[]{0, 0}, 100);
        sim.addOrganism(org);
        
        assertThat(org.isCellAccessible(org.getId())).isTrue();
    }

    /**
     * Verifies that parent-owned cells are NOT accessible to child organisms.
     * This is a behavioral change: children can no longer access parent molecules.
     */
    @Test
    @Tag("unit")
    void testIsCellAccessible_OwnedByParent_ReturnsFalse() {
        Organism parent = Organism.create(sim, new int[]{0, 0}, 100);
        sim.addOrganism(parent);
        
        Organism child = Organism.create(sim, new int[]{1, 0}, 100);
        child.setParentId(parent.getId());
        sim.addOrganism(child);
        
        // Parent-owned cells should NOT be accessible to child
        assertThat(child.isCellAccessible(parent.getId())).isFalse();
    }

    /**
     * Verifies that cells owned by other organisms are not accessible.
     */
    @Test
    @Tag("unit")
    void testIsCellAccessible_OwnedByOther_ReturnsFalse() {
        Organism org1 = Organism.create(sim, new int[]{0, 0}, 100);
        Organism org2 = Organism.create(sim, new int[]{1, 0}, 100);
        sim.addOrganism(org1);
        sim.addOrganism(org2);
        
        assertThat(org1.isCellAccessible(org2.getId())).isFalse();
    }

    /**
     * Verifies that unowned cells (ownerId=0) are not accessible.
     */
    @Test
    @Tag("unit")
    void testIsCellAccessible_Unowned_ReturnsFalse() {
        Organism org = Organism.create(sim, new int[]{0, 0}, 100);
        sim.addOrganism(org);
        
        assertThat(org.isCellAccessible(0)).isFalse();
    }

    // ==================== MR Register Tests ====================

    /**
     * Verifies that the MR register is correctly masked to 4 bits.
     */
    @Test
    @Tag("unit")
    void testMrRegister_MaskedTo4Bits() {
        Organism org = Organism.create(sim, new int[]{0, 0}, 100);
        
        org.setMr(15); // Max 4-bit value
        assertThat(org.getMr()).isEqualTo(15);
        
        org.setMr(20); // Exceeds 4 bits: 20 & 0xF = 4
        assertThat(org.getMr()).isEqualTo(4);
        
        org.setMr(0);
        assertThat(org.getMr()).isEqualTo(0);
    }

    /**
     * Verifies that the MR register starts at 0.
     */
    @Test
    @Tag("unit")
    void testMrRegister_DefaultsToZero() {
        Organism org = Organism.create(sim, new int[]{0, 0}, 100);
        assertThat(org.getMr()).isEqualTo(0);
    }

    // ==================== Death Cleanup Tests ====================

    /**
     * Verifies that when an organism dies, all its owned cells have their
     * ownership and marker cleared to 0.
     */
    @Test
    @Tag("unit")
    void testDeathClearsOwnershipAndMarker() {
        Organism org = Organism.create(sim, new int[]{10, 10}, 100);
        sim.addOrganism(org);
        
        // Place some molecules owned by this organism with marker=5
        org.setMr(5);
        int[] cell1 = new int[]{20, 20};
        int[] cell2 = new int[]{21, 21};
        Molecule mol = new Molecule(Config.TYPE_DATA, 42, org.getMr());
        environment.setMolecule(mol, org.getId(), cell1);
        environment.setMolecule(mol, org.getId(), cell2);
        
        // Verify ownership and marker before death
        assertThat(environment.getOwnerId(cell1)).isEqualTo(org.getId());
        assertThat(environment.getOwnerId(cell2)).isEqualTo(org.getId());
        assertThat(environment.getMolecule(cell1).marker()).isEqualTo(5);
        assertThat(environment.getMolecule(cell2).marker()).isEqualTo(5);
        
        // Clear ownership (simulates what happens when organism dies in tick)
        environment.clearOwnershipFor(org.getId());
        
        // Verify ownership and marker are cleared
        assertThat(environment.getOwnerId(cell1)).isEqualTo(0);
        assertThat(environment.getOwnerId(cell2)).isEqualTo(0);
        assertThat(environment.getMolecule(cell1).marker()).isEqualTo(0);
        assertThat(environment.getMolecule(cell2).marker()).isEqualTo(0);
        
        // Molecule value and type should remain unchanged
        assertThat(environment.getMolecule(cell1).value()).isEqualTo(42);
        assertThat(environment.getMolecule(cell1).type()).isEqualTo(Config.TYPE_DATA);
    }

    // ==================== Stall Recovery Tests ====================

    /**
     * Verifies that when skipNopCells exceeds max-skips with an empty call stack,
     * the IP recovers to the organism's initial position (birth position).
     */
    @Test
    @Tag("unit")
    void testMaxSkipRecoveryToInitialPosition() {
        int[] initialPos = new int[]{50, 50};
        Organism org = Organism.create(sim, initialPos, 100);
        sim.addOrganism(org);

        // Move IP away from initial position into empty space
        org.setIp(new int[]{80, 50});

        org.skipNopCells(environment);

        assertThat(org.getIp()).isEqualTo(initialPos);
        assertThat(org.isInstructionFailed()).isTrue();
        assertThat(org.getFailureReason()).contains("Max skips exceeded");
    }

    /**
     * Verifies that when skipNopCells exceeds max-skips with a non-empty call stack,
     * the top frame is popped and the IP is set to the frame's return address.
     */
    @Test
    @Tag("unit")
    void testMaxSkipRecoveryUnwindsCallStack() {
        int[] initialPos = new int[]{50, 50};
        Organism org = Organism.create(sim, initialPos, 100);
        sim.addOrganism(org);

        int[] returnAddr = new int[]{60, 50};
        Object[] savedRegisters = org.snapshotStackSavedRegisters();
        org.getCallStack().push(new Organism.ProcFrame(
                0, returnAddr, new int[]{55, 50}, savedRegisters));

        // Move IP into empty space
        org.setIp(new int[]{80, 50});

        org.skipNopCells(environment);

        assertThat(org.getIp()).isEqualTo(returnAddr);
        assertThat(org.getCallStack()).isEmpty();
        assertThat(org.isInstructionFailed()).isTrue();
    }

    /**
     * Verifies that PDRs are restored from the popped call frame during stall recovery,
     * matching the RET instruction's semantics.
     */
    @Test
    @Tag("unit")
    void testMaxSkipRecoveryRestoresPdrs() {
        int[] initialPos = new int[]{50, 50};
        Organism org = Organism.create(sim, initialPos, 100);
        sim.addOrganism(org);

        // Set known PDR values and capture snapshot (caller's state)
        org.writeOperand(RegisterBank.PDR.base, 42);
        org.writeOperand(RegisterBank.PDR.base + 1, 99);
        Object[] callerRegisters = org.snapshotStackSavedRegisters();

        // Simulate what a CALL does: push frame with caller's registers, then change PDRs
        org.getCallStack().push(new Organism.ProcFrame(
                0, new int[]{60, 50}, new int[]{55, 50}, callerRegisters));
        org.writeOperand(RegisterBank.PDR.base, 777);
        org.writeOperand(RegisterBank.PDR.base + 1, 888);

        // Move IP into empty space and trigger recovery
        org.setIp(new int[]{80, 50});
        org.skipNopCells(environment);

        // PDRs should be restored to caller's saved values
        assertThat(org.readOperand(RegisterBank.PDR.base)).isEqualTo(42);
        assertThat(org.readOperand(RegisterBank.PDR.base + 1)).isEqualTo(99);
    }

    /**
     * Verifies that FDR values are correctly restored when a nested CALL/RET occurs.
     * Caller sets FDR0, calls sub-procedure which modifies FDR0, sub-procedure returns.
     * After return, caller's FDR0 must be restored.
     */
    @Test
    @Tag("unit")
    void testNestedCallRestoresFdrs() {
        int[] initialPos = new int[]{50, 50};
        Organism org = Organism.create(sim, initialPos, 100);
        sim.addOrganism(org);

        org.writeOperand(RegisterBank.FDR.base, 111);
        org.writeOperand(RegisterBank.FDR.base + 1, 222);
        Object[] callerRegisters = org.snapshotStackSavedRegisters();

        org.getCallStack().push(new Organism.ProcFrame(
                0, new int[]{60, 50}, new int[]{55, 50}, callerRegisters));
        org.writeOperand(RegisterBank.FDR.base, 999);
        org.writeOperand(RegisterBank.FDR.base + 1, 888);

        // Simulate RET: restore from frame
        Organism.ProcFrame frame = org.getCallStack().pop();
        org.restoreStackSavedRegisters(frame.savedRegisters());

        assertThat(org.readOperand(RegisterBank.FDR.base)).isEqualTo(111);
        assertThat(org.readOperand(RegisterBank.FDR.base + 1)).isEqualTo(222);
    }

    /**
     * Verifies that PLR values are correctly saved on CALL and restored on RET.
     * Caller sets PLR0 to a known vector, snapshots, pushes frame, overwrites PLR0,
     * then restores. The restored PLR0 must match the original value.
     */
    @Test
    @Tag("unit")
    void testNestedCallRestoresPlrs() {
        int[] initialPos = new int[]{50, 50};
        Organism org = Organism.create(sim, initialPos, 100);
        sim.addOrganism(org);

        int[] originalVec = new int[]{10, 20};
        org.writeLocationOperand(RegisterBank.PLR.base, originalVec);
        Object[] callerRegisters = org.snapshotStackSavedRegisters();

        org.getCallStack().push(new Organism.ProcFrame(
                0, new int[]{60, 50}, new int[]{55, 50}, callerRegisters));
        org.writeLocationOperand(RegisterBank.PLR.base, new int[]{0, 0});

        // Simulate RET: restore from frame
        Organism.ProcFrame frame = org.getCallStack().pop();
        org.restoreStackSavedRegisters(frame.savedRegisters());

        assertThat((int[]) org.readOperand(RegisterBank.PLR.base)).isEqualTo(originalVec);
    }

    /**
     * Verifies that the error penalty is applied when max-skip is exceeded.
     * Uses sim.tick() to exercise the full execution path through Simulation.java
     * where the post-skip penalty check lives.
     */
    @Test
    @Tag("unit")
    void testMaxSkipAppliesErrorPenalty() {
        int startEnergy = 100;
        Organism org = Organism.create(sim, new int[]{50, 50}, startEnergy);
        sim.addOrganism(org);
        // Environment is empty (all CODE:0 = NOP), so after NOP execution
        // the IP advances and skipNopCells will hit max-skip.

        sim.tick();

        // Energy should decrease by: base-energy (1) + error penalty (10)
        assertThat(org.getEr()).isEqualTo(startEnergy - 1 - 10);
        // instructionFailed is still set from max-skip (cleared by resetTickState at next tick)
        assertThat(org.isInstructionFailed()).isTrue();
        assertThat(org.getFailureReason()).contains("Max skips exceeded");
    }

    /**
     * An organism passes over as many cells without an instruction as {@code max-skips} says, and not one
     * more; with 0 it passes over none and runs the instruction it stands on.
     */
    @ParameterizedTest
    @ValueSource(ints = {0, 1, 3})
    @Tag("unit")
    void skipsAsManyCellsAsConfiguredAndNoMore(int maxSkips) {
        Simulation limited = new Simulation(environment, sim.getPolicyManager(),
                ConfigFactory.parseString("max-skips = " + maxSkips).withFallback(SimulationTestUtils.organismConfig()), 1);
        Organism org = Organism.create(limited, new int[]{0, 0}, 100);
        int[] instruction = {30, 50};
        environment.setMolecule(new Molecule(Config.TYPE_CODE, Instruction.getInstructionIdByName("SETI")), instruction);

        org.setIp(new int[]{30 - maxSkips, 50});
        assertThat(org.skipNopCells(environment)).isTrue();
        assertThat(org.getIp()).isEqualTo(instruction);

        org.setIp(new int[]{30 - maxSkips - 1, 50});
        assertThat(org.skipNopCells(environment)).isFalse();
        assertThat(org.getIp()).isEqualTo(new int[]{0, 0});
        assertThat(org.getFailureReason()).isEqualTo("Max skips exceeded (" + maxSkips + ")");
    }

    /** A negative amount is a gain and stops at the maximum; a positive one may take the energy below zero. */
    @Test
    @Tag("unit")
    void takingEnergyNeverRaisesItAboveTheMaximum() {
        Organism org = Organism.create(sim, new int[]{0, 0}, 100);

        org.takeEr(-50);
        assertThat(org.getEr()).isEqualTo(150);
        org.takeEr(-org.getMaxEnergy());
        assertThat(org.getEr()).isEqualTo(org.getMaxEnergy());
        org.takeEr(org.getMaxEnergy() + 1);
        assertThat(org.getEr()).isEqualTo(-1);
    }

    /**
     * Verifies progressive recovery: with a deep call stack, consecutive max-skip
     * events unwind one frame per tick, eventually falling back to initial position.
     */
    @Test
    @Tag("unit")
    void testMaxSkipProgressiveRecovery() {
        int[] initialPos = new int[]{50, 50};
        Organism org = Organism.create(sim, initialPos, 100);
        sim.addOrganism(org);

        // Push two frames (frame 2 on top, frame 1 below)
        int[] returnAddr1 = new int[]{60, 50};
        int[] returnAddr2 = new int[]{70, 50};
        Object[] savedRegs = org.snapshotStackSavedRegisters();

        org.getCallStack().push(new Organism.ProcFrame(
                1, returnAddr1, new int[]{55, 50}, savedRegs));
        org.getCallStack().push(new Organism.ProcFrame(
                2, returnAddr2, new int[]{65, 50}, savedRegs));

        // First max-skip: pops PROC2, IP → returnAddr2
        org.setIp(new int[]{80, 50});
        org.skipNopCells(environment);
        assertThat(org.getIp()).isEqualTo(returnAddr2);
        assertThat(org.getCallStack()).hasSize(1);

        // Second max-skip: pops PROC1, IP → returnAddr1
        org.resetTickState();
        org.skipNopCells(environment);
        assertThat(org.getIp()).isEqualTo(returnAddr1);
        assertThat(org.getCallStack()).isEmpty();

        // Third max-skip: empty stack, IP → initial position
        org.resetTickState();
        org.skipNopCells(environment);
        assertThat(org.getIp()).isEqualTo(initialPos);
    }

    /**
     * An organism no mutation plugin touched carries no list at all, so a consumer can tell
     * "nothing happened" from "an empty list of things happened" without looking further.
     */
    @Test
    @Tag("unit")
    void birthMutationsAreAbsentUntilAPluginReportsOne() {
        Organism org = Organism.create(sim, new int[]{10, 10}, 100);

        assertThat(org.getBirthMutations()).isNull();
    }

    /**
     * Records are read back in the order the plugins reported them, and clearing returns the
     * organism to the state of one no plugin touched.
     */
    @Test
    @Tag("unit")
    void birthMutationsAreRecordedReadAndCleared() {
        Organism org = Organism.create(sim, new int[]{10, 10}, 100);
        MutationRecord first = new MutationRecord("org.example.First", "substitution",
                new int[]{7}, new int[]{1}, new int[]{2}, new long[0], new int[]{1, 0});
        MutationRecord second = new MutationRecord("org.example.Second", "duplication",
                new int[]{8, 9}, new int[]{0, 0}, new int[]{3, 4}, new long[]{5L}, new int[]{1, 0});

        org.recordBirthMutation(first);
        org.recordBirthMutation(second);

        assertThat(org.getBirthMutations()).containsExactly(first, second);

        org.clearBirthRecords();

        assertThat(org.getBirthMutations()).isNull();
    }

    /** The label mask of the birth is held beside the mutation records and cleared with them. */
    @Test
    @Tag("unit")
    void theBirthLabelMaskIsRecordedReadAndCleared() {
        Organism org = Organism.create(sim, new int[]{10, 10}, 100);
        assertThat(org.getBirthLabelMask()).isZero();
        assertThat(org.hasBirthRecords()).isFalse();

        org.recordBirthLabelMask(0x80050);

        assertThat(org.getBirthLabelMask()).isEqualTo(0x80050);
        assertThat(org.hasBirthRecords()).isTrue();

        org.clearBirthRecords();

        assertThat(org.getBirthLabelMask()).isZero();
        assertThat(org.hasBirthRecords()).isFalse();
    }

    /**
     * The list is handed out for reading only: a consumer that could add to it would put records
     * on an organism no plugin touched.
     */
    @Test
    @Tag("unit")
    void theRecordsHandedOutCannotBeAddedTo() {
        Organism org = Organism.create(sim, new int[]{10, 10}, 100);
        MutationRecord record = new MutationRecord("org.example.First", "substitution",
                new int[]{7}, new int[]{1}, new int[]{2}, new long[0], new int[]{1, 0});
        org.recordBirthMutation(record);

        List<MutationRecord> handedOut = org.getBirthMutations();

        assertThatThrownBy(() -> handedOut.add(record))
                .isInstanceOf(UnsupportedOperationException.class);
    }
}
