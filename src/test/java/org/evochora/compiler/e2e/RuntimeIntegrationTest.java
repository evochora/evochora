package org.evochora.compiler.e2e;

import org.evochora.compiler.Compiler;
import org.evochora.compiler.api.ProgramArtifact;
import org.evochora.runtime.Config;
import org.evochora.runtime.Simulation;
import org.evochora.runtime.model.Environment;
import org.evochora.runtime.model.Molecule;
import org.evochora.runtime.model.LocationValue;
import org.evochora.runtime.model.Organism;
import org.evochora.runtime.isa.Instruction;
import org.evochora.runtime.isa.RegisterBank;
import org.evochora.runtime.model.EnvironmentProperties;
import org.evochora.test.utils.EnvironmentTestUtils;
import org.evochora.test.utils.SimulationTestUtils;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Contains integration tests that verify the interaction between the compiler and the runtime simulation.
 * These tests compile source code, load the resulting artifact into a simulated environment,
 * execute the code, and then assert that the runtime behavior is correct.
 * These are tagged as "integration" tests because they span the compiler and runtime subsystems.
 */
public class RuntimeIntegrationTest {

	@BeforeAll
	static void setUp() {
		Instruction.init();
	}

	/**
	 * Compiles a procedure with parameters, loads it into a simulation, and runs it.
	 * This test verifies that the compiled code can be executed by an organism in the runtime environment.
	 * This is an integration test.
	 *
	 * @throws Exception if compilation or simulation fails.
	 */
	@Test
    @Tag("integration")
	void procedureWithParametersAddsValuesAtRuntime() throws Exception {
		String source = String.join("\n",
				"SETI %DR0 DATA:1",
				"SETI %DR1 DATA:2",
				"CALL ADD2 REF %DR0 %DR1",
				"WAIT",
				".ORG 0|5",
				"EXPORT .PROC ADD2 REF A B",
				"  ADDR A B",
				"  RET",
				".ENDPROC"
		);

		Compiler compiler = new Compiler();
		EnvironmentProperties envProps = new EnvironmentProperties(new int[]{64, 64}, true);
		ProgramArtifact artifact = compiler.compile(Arrays.asList(source.split("\\r?\\n")), "rt_proc_params.s", envProps);
		assertThat(artifact).isNotNull();

		// Create a small environment and simulation
		Environment env = EnvironmentTestUtils.createEnvironment(envProps);
		Simulation sim = SimulationTestUtils.createSimulation(env);

		// Place program at origin (0,0)
		for (Map.Entry<int[], Integer> e : artifact.machineCodeLayout().entrySet()) {
			int[] rel = e.getKey();
			int[] abs = new int[]{rel[0], rel[1]};
			env.setMolecule(Molecule.fromInt(e.getValue()), abs);
		}

		Organism org = Organism.create(sim, new int[]{0, 0}, 1000);
		org.setProgramId(artifact.programId());
		sim.addOrganism(org);

		// Track execution to debug instruction sequence
		// Full cycle: SETI(1)+SETI(2)+PUSH(3)+PUSH(4)+CALL(5)+POP(6)+POP(7)+ADDR(8)+PUSH(9)+PUSH(10)+RET(11)+POP(12)+POP(13)+WAIT(14)
		for (int i = 0; i < 14; i++) sim.tick();

		assertThat(org.isInstructionFailed()).as("Failure: " + org.getFailureReason()).isFalse();

		// ADDR adds scalar values: DATA:1 + DATA:2 = DATA:3.
		// REF writes back FDR0 to DR0. DR0 should contain Molecule(TYPE_DATA, 3).
		int dr0Raw = (int) org.readOperand(0);
		int dr1Raw = (int) org.readOperand(1);
		assertThat(Molecule.fromInt(dr0Raw).toScalarValue())
				.as("DR0 should be 3 after ADD2(1,2) with REF write-back (raw=%d)", dr0Raw).isEqualTo(3);
		assertThat(Molecule.fromInt(dr1Raw).toScalarValue())
				.as("DR1 should remain 2 (raw=%d)", dr1Raw).isEqualTo(2);
	}

    /**
     * Verifies that a CALL binds its parameters through the marshalling instructions alone.
     * Only the machine code is loaded into the environment; the program artifact is never
     * handed to the simulation. The caller's PUSH before the CALL and the prologue's POP into
     * the formal register are what carry the argument, so the addition must still yield 30.
     */
    @Test
    @Tag("integration")
    void procedureCall_bindsParametersFromMachineCodeAlone() throws Exception {
        String sourceCode = String.join("\n",
                "SETI %DR0 DATA:29",
                "CALL INC REF %DR0",
                "WAIT",  // Use WAIT instead of NOP - NOP is instant-skip
                ".ORG 0|1",
                "EXPORT .PROC INC REF A",
                "  ADDI A DATA:1",
                "  RET",
                ".ENDPROC"

        );

        Compiler compiler = new Compiler();
        EnvironmentProperties envProps = new EnvironmentProperties(new int[]{64, 64}, true);
        ProgramArtifact artifact = compiler.compile(Arrays.asList(sourceCode.split("\\r?\\n")), "main.s", envProps);
        assertThat(artifact).isNotNull();

        Environment env = EnvironmentTestUtils.createEnvironment(envProps);
        Simulation sim = SimulationTestUtils.createSimulation(env);

        for (Map.Entry<int[], Integer> e : artifact.machineCodeLayout().entrySet()) {
            env.setMolecule(Molecule.fromInt(e.getValue()), e.getKey());
        }

        Organism org = Organism.create(sim, new int[]{0, 0}, 1000);
        org.setProgramId(artifact.programId());
        sim.addOrganism(org);

        // Run exactly 9 ticks: SETI(1) + PUSH(2) + CALL(3) + POP(4) + ADDI(5) + PUSH(6) + RET(7) + POP(8) + WAIT(9)
        // Note: More ticks would cause instant-skip loop to wrap around grid and re-execute SETI!
        for (int i = 0; i < 9; i++) {
            sim.tick();
        }

        Molecule result = Molecule.fromInt((Integer) org.readOperand(0));
        assertThat(result.toScalarValue())
                .as("The addition must yield 30, carried by the marshalling instructions in the machine code.")
                .isEqualTo(30);
        assertThat(org.isInstructionFailed()).isFalse();
    }

    /**
     * Verifies that PLR (Proc-Local Location Registers) are correctly saved on CALL
     * and restored on RET. PROC_A stores the active DP in %PLR0 via DPLR, then calls
     * PROC_B which overwrites %PLR0 with a different position. After PROC_B returns,
     * PROC_A's %PLR0 must be restored to the original value.
     */
    @Test
    @Tag("integration")
    void plrIsSavedAndRestoredAcrossProcedureCalls() throws Exception {
        String source = String.join("\n",
                // Main: call PROC_A
                "CALL PROC_A",
                "WAIT",
                // PROC_A at a different location
                ".ORG 0|1",
                "EXPORT .PROC PROC_A",
                "  DPLR %PLR0",          // Save current DP to PLR0
                "  CALL PROC_B",         // PROC_B will overwrite PLR0
                "  SKLR %PLR0",          // After return, PLR0 should be restored — move DP back
                "  RET",
                ".ENDPROC",
                // PROC_B at another location
                ".ORG 0|3",
                "EXPORT .PROC PROC_B",
                "  .REG %TMP %PLR0",     // Alias for readability
                "  CRLR %TMP",           // Empty PLR0 — overwrites caller's value
                "  RET",
                ".ENDPROC"
        );

        Compiler compiler = new Compiler();
        EnvironmentProperties envProps = new EnvironmentProperties(new int[]{64, 64}, true);
        ProgramArtifact artifact = compiler.compile(Arrays.asList(source.split("\\r?\\n")), "plr_save_restore.s", envProps);
        assertThat(artifact).isNotNull();

        Environment env = EnvironmentTestUtils.createEnvironment(envProps);
        Simulation sim = SimulationTestUtils.createSimulation(env);

        for (Map.Entry<int[], Integer> e : artifact.machineCodeLayout().entrySet()) {
            env.setMolecule(Molecule.fromInt(e.getValue()), e.getKey());
        }

        Organism org = Organism.create(sim, new int[]{0, 0}, 1000);
        org.setProgramId(artifact.programId());
        sim.addOrganism(org);

        // Set DP to a distinctive non-zero position so DPLR %PLR0 captures [3,3]
        org.setDp(0, new int[]{3, 3});

        // Run enough ticks to execute: CALL PROC_A, DPLR, CALL PROC_B, CRLR, RET, SKLR, RET, WAIT
        for (int i = 0; i < 20; i++) {
            sim.tick();
        }

        assertThat(org.isInstructionFailed()).as("Failure: " + org.getFailureReason()).isFalse();

        // PROC_A executes SKLR %PLR0 after PROC_B returns. If PLR0 was correctly
        // restored to [3,3] (saved before CALL PROC_B), then the active DP moved to [3,3].
        // The DP is not affected by the outer RET, so we can check it after all returns.
        assertThat(org.getActiveDp())
                .as("Active DP should be [3,3] — SKLR used the restored PLR0, not the one PROC_B emptied")
                .isEqualTo(new int[]{3, 3});
    }

    /**
     * Verifies that SDR (Static Data Registers) persist across procedure calls
     * and are isolated between different procedures. COUNTER increments %SDR0
     * on each call, copies it to %DR0, then returns. Calling it three times
     * should yield DR0 == 3. A second procedure COUNTER_B copies its own %SDR0
     * to %DR1 — it should be 0 (independent backing store).
     */
    @Test
    @Tag("integration")
    void sdrPersistsAcrossCallsAndIsIsolatedBetweenProcedures() throws Exception {
        String source = String.join("\n",
                // Main: call COUNTER three times, then COUNTER_B once
                "CALL COUNTER",
                "CALL COUNTER",
                "CALL COUNTER",
                "CALL COUNTER_B",
                "WAIT",
                // COUNTER: increment SDR0, copy to DR0
                ".ORG 0|1",
                "EXPORT .PROC COUNTER",
                "  ADDI %SDR0 DATA:1",
                "  SETR %DR0 %SDR0",
                "  RET",
                ".ENDPROC",
                // COUNTER_B: copy SDR0 to DR1 (should be 0 — separate backing store)
                ".ORG 0|3",
                "EXPORT .PROC COUNTER_B",
                "  SETR %DR1 %SDR0",
                "  RET",
                ".ENDPROC"
        );

        Compiler compiler = new Compiler();
        EnvironmentProperties envProps = new EnvironmentProperties(new int[]{64, 64}, true);
        ProgramArtifact artifact = compiler.compile(Arrays.asList(source.split("\\r?\\n")), "sdr_persistent.s", envProps);
        assertThat(artifact).isNotNull();

        Environment env = EnvironmentTestUtils.createEnvironment(envProps);
        Simulation sim = SimulationTestUtils.createSimulation(env);

        for (Map.Entry<int[], Integer> e : artifact.machineCodeLayout().entrySet()) {
            env.setMolecule(Molecule.fromInt(e.getValue()), e.getKey());
        }

        Organism org = Organism.create(sim, new int[]{0, 0}, 1000);
        org.setProgramId(artifact.programId());
        sim.addOrganism(org);

        // 16 ticks: 3× CALL COUNTER (4 ticks each) + 1× CALL COUNTER_B (3 ticks) + WAIT (1 tick)
        for (int i = 0; i < 16; i++) {
            sim.tick();
        }

        assertThat(org.isInstructionFailed()).as("Failure: " + org.getFailureReason()).isFalse();

        // COUNTER was called 3x, each time incrementing SDR0 and copying to DR0
        Molecule dr0 = Molecule.fromInt((Integer) org.readOperand(0));
        assertThat(dr0.toScalarValue())
                .as("DR0 should be 3 after three COUNTER calls")
                .isEqualTo(3);

        // COUNTER_B has its own SDR0 (never incremented), copied to DR1
        Molecule dr1 = Molecule.fromInt((Integer) org.readOperand(1));
        assertThat(dr1.toScalarValue())
                .as("DR1 should be 0 — COUNTER_B has an independent SDR backing store")
                .isEqualTo(0);
    }

    /**
     * Verifies LREF location parameter passing: a procedure receives a location register
     * by reference, empties it, and the emptied register is written back to the caller's
     * source register after RET.
     */
    @Test
    @Tag("integration")
    void lrefLocationParameterPassingAndWriteBack() throws Exception {
        String source = String.join("\n",
                // Main: save DP to LR0, call CLEAR_POS LREF %LR0, check LR0 holds no position
                "DPLR %LR0",                    // LR0 = current DP (non-zero position)
                "CALL CLEAR_POS LREF %LR0",     // Pass LR0 by location reference
                "WAIT",
                // CLEAR_POS empties the passed location
                ".ORG 0|1",
                "EXPORT .PROC CLEAR_POS LREF lPos",
                "  CRLR lPos",                  // Empty FLR0
                "  RET",
                ".ENDPROC"
        );

        Compiler compiler = new Compiler();
        EnvironmentProperties envProps = new EnvironmentProperties(new int[]{64, 64}, true);
        ProgramArtifact artifact = compiler.compile(Arrays.asList(source.split("\\r?\\n")), "lref_test.s", envProps);
        assertThat(artifact).isNotNull();

        Environment env = EnvironmentTestUtils.createEnvironment(envProps);
        Simulation sim = SimulationTestUtils.createSimulation(env);

        for (Map.Entry<int[], Integer> e : artifact.machineCodeLayout().entrySet()) {
            env.setMolecule(Molecule.fromInt(e.getValue()), e.getKey());
        }

        Organism org = Organism.create(sim, new int[]{0, 0}, 1000);
        org.setProgramId(artifact.programId());
        sim.addOrganism(org);

        // Set DP to non-zero so DPLR %LR0 captures a distinctive value
        org.setDp(0, new int[]{5, 7});

        // Run exactly: DPLR(1) + PUSL(2) + CALL(3) + POPL(4) + CRLR(5) + PUSL(6) + RET(7) + POPL(8) + WAIT(9)
        // Do not run more ticks — the program loops and DPLR would overwrite LR0 again
        for (int i = 0; i < 9; i++) {
            sim.tick();
        }

        assertThat(org.isInstructionFailed()).as("Failure: " + org.getFailureReason()).isFalse();

        // LR0 was [5,7] before CALL (from DPLR). CLEAR_POS sets FLR0 to no position.
        // LREF write-back copies FLR0 back to LR0, so LR0 holds no position rather than [5,7].
        int[] lr0Value = (int[]) org.readOperand(RegisterBank.LR.base);
        assertThat(LocationValue.isNone(lr0Value))
                .as("LR0 should hold no position after LREF write-back from CLEAR_POS (was [5,7] before CALL)")
                .isTrue();
    }

    /**
     * Verifies that a call mixing a data parameter and a location parameter carries both
     * through marshalling alone: the argument reaches FDR0 over the data stack and FLR0 over
     * the location stack, and both write-backs reach the caller's registers after RET.
     */
    @Test
    @Tag("integration")
    void mixedRefAndLrefParametersArriveThroughMarshalling() throws Exception {
        String source = String.join("\n",
                "DPLR %LR0",                          // LR0 = current DP (non-zero position)
                "SETI %DR1 DATA:41",
                "CALL MIX REF %DR1 LREF %LR0",
                "WAIT",
                ".ORG 0|1",
                "EXPORT .PROC MIX REF a LREF lPos",
                "  ADDI a DATA:1",                    // FDR0 = 42
                "  CRLR lPos",                        // FLR0 holds no position
                "  RET",
                ".ENDPROC"
        );

        Compiler compiler = new Compiler();
        EnvironmentProperties envProps = new EnvironmentProperties(new int[]{64, 64}, true);
        ProgramArtifact artifact = compiler.compile(Arrays.asList(source.split("\\r?\\n")), "mixed_params.s", envProps);
        assertThat(artifact).isNotNull();

        Environment env = EnvironmentTestUtils.createEnvironment(envProps);
        Simulation sim = SimulationTestUtils.createSimulation(env);

        for (Map.Entry<int[], Integer> e : artifact.machineCodeLayout().entrySet()) {
            env.setMolecule(Molecule.fromInt(e.getValue()), e.getKey());
        }

        Organism org = Organism.create(sim, new int[]{0, 0}, 1000);
        org.setProgramId(artifact.programId());
        sim.addOrganism(org);

        org.setDp(0, new int[]{5, 7});

        // DPLR(1) SETI(2) PUSH(3) PUSL(4) CALL(5) POP(6) POPL(7) ADDI(8) CRLR(9)
        // PUSL(10) PUSH(11) RET(12) POPL(13) POP(14) WAIT(15)
        for (int i = 0; i < 15; i++) {
            sim.tick();
        }

        assertThat(org.isInstructionFailed()).as("Failure: " + org.getFailureReason()).isFalse();

        int dr1Raw = (Integer) org.readOperand(1);
        assertThat(Molecule.fromInt(dr1Raw).toScalarValue())
                .as("DR1 must be 42 after the REF write-back (raw=%d)", dr1Raw).isEqualTo(42);

        int[] lr0Value = (int[]) org.readOperand(RegisterBank.LR.base);
        assertThat(LocationValue.isNone(lr0Value))
                .as("LR0 must hold no position after the LREF write-back (was [5,7] before the CALL)")
                .isTrue();
    }

    /**
     * Tests LVAL with a label argument via procedure call.
     * PSLI resolves the label via fuzzy matching at CALL time,
     * the procedure receives the resolved position in FLR0 via POPL.
     * The procedure copies the FLR value into LR0 for verification after RET.
     */
    @Test
    @Tag("integration")
    void lvalWithLabelPassesResolvedPositionToProcedure() throws Exception {
        String source = String.join("\n",
                ".ORG 0|10",
                "TARGET:",
                "NOP",
                ".ORG 0|0",
                "CALL SAVE_POS LVAL TARGET",
                "WAIT",
                ".ORG 0|3",
                "EXPORT .PROC SAVE_POS LVAL lDest",
                "  LRLR %LR0 lDest",        // Copy FLR0 (resolved label position) into LR0
                "  RET",
                ".ENDPROC"
        );

        Compiler compiler = new Compiler();
        EnvironmentProperties envProps = new EnvironmentProperties(new int[]{64, 64}, true);
        ProgramArtifact artifact = compiler.compile(Arrays.asList(source.split("\\r?\\n")), "lval_label_test.s", envProps);
        assertThat(artifact).isNotNull();

        Environment env = EnvironmentTestUtils.createEnvironment(envProps);
        Simulation sim = SimulationTestUtils.createSimulation(env);

        for (Map.Entry<int[], Integer> e : artifact.machineCodeLayout().entrySet()) {
            env.setMolecule(Molecule.fromInt(e.getValue()), e.getKey());
        }

        Organism org = Organism.create(sim, new int[]{0, 0}, 1000);
        org.setProgramId(artifact.programId());
        sim.addOrganism(org);

        for (int i = 0; i < 20; i++) {
            sim.tick();
        }

        assertThat(org.isInstructionFailed()).as("Failure: " + org.getFailureReason()).isFalse();

        // LR0 should contain TARGET's resolved position [0,10]
        int[] lr0Value = (int[]) org.readOperand(RegisterBank.LR.base);
        assertThat(lr0Value).as("LR0 should contain TARGET's position [0,10] passed via LVAL").isEqualTo(new int[]{0, 10});
    }

    /**
     * Tests LVAL with a label argument whose label no longer exists in the world.
     * PSLI pushes no position in its place, so the procedure receives no position in FLR0
     * and its POPL takes exactly the entry the caller pushed: the entry the caller had on
     * the location stack before the CALL is still there after the RET.
     */
    @Test
    @Tag("integration")
    void lvalWithMissingLabelPassesNoPositionAndKeepsLocationStackDepth() throws Exception {
        String source = String.join("\n",
                ".ORG 0|10",
                "TARGET:",
                "NOP",
                ".ORG 0|0",
                "CALL SAVE_POS LVAL TARGET",
                "WAIT",
                ".ORG 0|3",
                "EXPORT .PROC SAVE_POS LVAL lDest",
                "  LRLR %LR0 lDest",        // Copy FLR0 into LR0
                "  RET",
                ".ENDPROC"
        );

        Compiler compiler = new Compiler();
        EnvironmentProperties envProps = new EnvironmentProperties(new int[]{64, 64}, true);
        ProgramArtifact artifact = compiler.compile(Arrays.asList(source.split("\\r?\\n")), "lval_missing_label_test.s", envProps);
        assertThat(artifact).isNotNull();

        Environment env = EnvironmentTestUtils.createEnvironment(envProps);
        Simulation sim = SimulationTestUtils.createSimulation(env);

        for (Map.Entry<int[], Integer> e : artifact.machineCodeLayout().entrySet()) {
            env.setMolecule(Molecule.fromInt(e.getValue()), e.getKey());
        }
        env.setMolecule(new Molecule(Config.TYPE_CODE, 0), new int[]{0, 10});

        Organism org = Organism.create(sim, new int[]{0, 0}, 1000);
        org.setProgramId(artifact.programId());
        org.writeLocationOperand(RegisterBank.LR.base, new int[]{5, 5});
        int[] callerEntry = new int[]{7, 7};
        org.getLocationStack().push(callerEntry);
        sim.addOrganism(org);

        // Run exactly 6 ticks: PSLI(1) + CALL(2) + POPL(3) + LRLR(4) + RET(5) + WAIT(6)
        // Note: More ticks would wrap around the grid and start the CALL sequence again.
        for (int i = 0; i < 6; i++) {
            sim.tick();
        }

        assertThat(org.isInstructionFailed()).as("Failure: " + org.getFailureReason()).isFalse();
        assertThat(LocationValue.isNone((int[]) org.readOperand(RegisterBank.LR.base)))
                .as("LR0 must hold the no-position value the procedure received via LVAL")
                .isTrue();
        assertThat(org.getLocationStack())
                .as("The caller's own entry must be the only one left on the location stack")
                .containsExactly(callerEntry);
    }

    /**
     * Tests the PSLI instruction directly: resolves a label via fuzzy matching
     * and pushes the resolved position onto the location stack.
     */
    @Test
    @Tag("integration")
    void psliPushesResolvedLabelPositionOntoLocationStack() throws Exception {
        String source = String.join("\n",
                ".ORG 0|10",
                "TARGET:",
                "NOP",
                ".ORG 0|0",
                "PSLI TARGET",
                "POPL %LR0",
                "WAIT"
        );

        Compiler compiler = new Compiler();
        EnvironmentProperties envProps = new EnvironmentProperties(new int[]{64, 64}, true);
        ProgramArtifact artifact = compiler.compile(Arrays.asList(source.split("\\r?\\n")), "psli_test.s", envProps);
        assertThat(artifact).isNotNull();

        Environment env = EnvironmentTestUtils.createEnvironment(envProps);
        Simulation sim = SimulationTestUtils.createSimulation(env);

        for (Map.Entry<int[], Integer> e : artifact.machineCodeLayout().entrySet()) {
            env.setMolecule(Molecule.fromInt(e.getValue()), e.getKey());
        }

        Organism org = Organism.create(sim, new int[]{0, 0}, 1000);
        org.setProgramId(artifact.programId());
        sim.addOrganism(org);

        for (int i = 0; i < 10; i++) {
            sim.tick();
        }

        assertThat(org.isInstructionFailed()).as("Failure: " + org.getFailureReason()).isFalse();

        int[] lr0Value = (int[]) org.readOperand(RegisterBank.LR.base);
        assertThat(lr0Value).as("LR0 should contain TARGET's position [0,10]").isEqualTo(new int[]{0, 10});
    }

    /**
     * Tests the LRLI instruction directly: resolves a label via fuzzy matching
     * and writes the resolved position into a location register.
     */
    @Test
    @Tag("integration")
    void lrliWritesResolvedLabelPositionToLocationRegister() throws Exception {
        String source = String.join("\n",
                ".ORG 0|10",
                "TARGET:",
                "NOP",
                ".ORG 0|0",
                "LRLI %LR0 TARGET",
                "WAIT"
        );

        Compiler compiler = new Compiler();
        EnvironmentProperties envProps = new EnvironmentProperties(new int[]{64, 64}, true);
        ProgramArtifact artifact = compiler.compile(Arrays.asList(source.split("\\r?\\n")), "lrli_test.s", envProps);
        assertThat(artifact).isNotNull();

        Environment env = EnvironmentTestUtils.createEnvironment(envProps);
        Simulation sim = SimulationTestUtils.createSimulation(env);

        for (Map.Entry<int[], Integer> e : artifact.machineCodeLayout().entrySet()) {
            env.setMolecule(Molecule.fromInt(e.getValue()), e.getKey());
        }

        Organism org = Organism.create(sim, new int[]{0, 0}, 1000);
        org.setProgramId(artifact.programId());
        sim.addOrganism(org);

        for (int i = 0; i < 10; i++) {
            sim.tick();
        }

        assertThat(org.isInstructionFailed()).as("Failure: " + org.getFailureReason()).isFalse();

        int[] lr0Value = (int[]) org.readOperand(RegisterBank.LR.base);
        assertThat(lr0Value).as("LR0 should contain TARGET's position [0,10]").isEqualTo(new int[]{0, 10});
    }

}
