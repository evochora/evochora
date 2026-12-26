package org.evochora.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import org.evochora.runtime.isa.Instruction;
import org.evochora.runtime.model.Environment;
import org.evochora.runtime.model.Molecule;
import org.evochora.runtime.model.Organism;
import org.evochora.test.utils.EnvironmentTestUtils;
import org.evochora.test.utils.SimulationTestUtils;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Tests the energy consumption and harvesting logic for various instructions.
 * These tests use an in-memory {@link Simulation} and {@link Environment} to verify
 * that instructions like PEEK and POKE affect an organism's energy as expected.
 * These are unit tests and do not require external resources.
 */
public class EnergyCostTest {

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

    private void placeInstruction(Organism org, String name, Integer... args) {
        int opcode = Instruction.getInstructionIdByName(name);
        environment.setMolecule(new Molecule(Config.TYPE_CODE, opcode), org.getIp());
        int[] currentPos = org.getIp();
        for (int arg : args) {
            currentPos = org.getNextInstructionPosition(currentPos, org.getDv(), environment);
            environment.setMolecule(new Molecule(Config.TYPE_DATA, arg), currentPos);
        }
    }

    /**
     * Verifies that a successful POKE instruction consumes the correct amount of energy.
     * This is a unit test using an in-memory simulation.
     */
    @Test
    @Tag("unit")
    void testPokeConsumesEnergyOnSuccess() {
        Organism org = Organism.create(sim, new int[]{10, 10}, 1000);
        sim.addOrganism(org);
        org.setDp(0, org.getIp());

        int[] vec = new int[]{0, 1};
        int[] target = org.getTargetCoordinate(org.getDp(0), vec, environment);

        // ensure target is empty
        environment.setMolecule(new Molecule(Config.TYPE_CODE, 0), target);

        // A non-zero marker register keeps the written molecule DATA, so the DATA write rule prices it.
        int marker = 1;
        org.setMr(marker);
        int payload = new Molecule(Config.TYPE_DATA, 50).toInt();
        org.writeOperand(0, payload);      // value register
        org.writeOperand(1, vec);          // vector register

        int initialEr = org.getEr();

        placeInstruction(org, "POKE", 0, 1);
        sim.tick();

        assertThat(org.isInstructionFailed()).as("POKE should succeed on empty cell").isFalse();
        assertThat(environment.getMolecule(target).toInt())
                .isEqualTo(new Molecule(Config.TYPE_DATA, 50, marker).toInt());
        // POKE(DATA) costs 6 (from test config, replicating old behavior of 1 base + 5 DATA)
        assertThat(org.getEr()).isEqualTo(initialEr - 6);
    }

    /**
     * Verifies that a failed POKE instruction (due to an occupied target cell)
     * still consumes the base energy cost for the instruction attempt.
     * This is a unit test using an in-memory simulation.
     */
    @Test
    @Tag("unit")
    void testPokeConsumesEnergyEvenOnOccupiedTarget() {
        Organism org = Organism.create(sim, new int[]{20, 20}, 1000);
        sim.addOrganism(org);
        org.setDp(0, org.getIp());

        int[] vec = new int[]{0, 1};
        int[] target = org.getTargetCoordinate(org.getDp(0), vec, environment);

        // Make target occupied
        environment.setMolecule(new Molecule(Config.TYPE_DATA, 1), target);

        int payload = new Molecule(Config.TYPE_DATA, 60).toInt();
        org.writeOperand(0, payload);
        org.writeOperand(1, vec);

        int initialEr = org.getEr();

        placeInstruction(org, "POKE", 0, 1);
        sim.tick();

        assertThat(org.isInstructionFailed()).as("POKE should fail on occupied cell").isTrue();
        // With new model: Occupied cell -> no execution -> no instruction cost, but error penalty still applies
        assertThat(org.getEr()).isEqualTo(initialEr - 10); // Error penalty cost = 10
        // Target content should remain unchanged due to failure
        assertThat(environment.getMolecule(target).toInt()).isEqualTo(new Molecule(Config.TYPE_DATA, 1).toInt());
    }

    /**
     * Verifies that a POKE which fails on an occupied ENERGY cell gains nothing from it.
     * The instruction never reads that cell, so its content must not enter the price - otherwise
     * an organism could harvest a cell indefinitely by writing at it and failing.
     * This is a unit test using an in-memory simulation.
     */
    @Test
    @Tag("unit")
    void testFailedPokeOnEnergyCellGainsNothing() {
        Organism org = Organism.create(sim, new int[]{20, 40}, 1000);
        sim.addOrganism(org);
        org.setDp(0, org.getIp());

        int[] vec = new int[]{0, 1};
        int[] target = org.getTargetCoordinate(org.getDp(0), vec, environment);
        environment.setMolecule(new Molecule(Config.TYPE_ENERGY, 500), target);

        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 60).toInt());
        org.writeOperand(1, vec);
        int initialEr = org.getEr();

        placeInstruction(org, "POKE", 0, 1);
        sim.tick();

        assertThat(org.isInstructionFailed()).as("POKE should fail on occupied cell").isTrue();
        assertThat(org.getEr()).as("only the error penalty").isEqualTo(initialEr - 10);
        assertThat(environment.getMolecule(target).toInt())
                .as("the energy cell is untouched")
                .isEqualTo(new Molecule(Config.TYPE_ENERGY, 500).toInt());
    }

    /**
     * Verifies that PPK stores what stood in the cell, not what the organism could still absorb.
     * At the energy cap nothing is absorbed, and the register still reports the cell's content.
     * This is a unit test using an in-memory simulation.
     */
    @Test
    @Tag("unit")
    void testPpkStoresTheCellContentEvenAtTheEnergyCap() {
        Organism org = Organism.create(sim, new int[]{70, 70}, 1000);
        sim.addOrganism(org);
        org.setDp(0, org.getIp());
        org.addEr(org.getMaxEnergy());

        int[] vec = new int[]{0, 1};
        int[] target = org.getTargetCoordinate(org.getDp(0), vec, environment);
        environment.setMolecule(new Molecule(Config.TYPE_ENERGY, 500), target);

        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 50).toInt());
        org.writeOperand(1, vec);

        placeInstruction(org, "PPKR", 0, 1);
        sim.tick();

        assertThat(org.isInstructionFailed()).isFalse();
        assertThat(org.getEr()).as("the register was already full").isEqualTo(org.getMaxEnergy());
        assertThat((int) org.readOperand(0))
                .as("the peeked molecule is what stood in the cell")
                .isEqualTo(new Molecule(Config.TYPE_ENERGY, 500).toInt());
    }

    /**
     * Verifies that peeking a data molecule from a foreign cell consumes energy.
     * This is a unit test using an in-memory simulation.
     */
    @Test
    @Tag("unit")
    void testPeekDataConsumesEnergy() {
        Organism org = Organism.create(sim, new int[]{30, 30}, 1000);
        sim.addOrganism(org);
        org.setDp(0, org.getIp());

        int[] vec = new int[]{0, 1};
        int[] target = org.getTargetCoordinate(org.getDp(0), vec, environment);

        int dataVal = new Molecule(Config.TYPE_DATA, 33).toInt();
        environment.setMolecule(Molecule.fromInt(dataVal), 999, target); // Foreign owner ID 999

        org.writeOperand(1, vec); // vector register
        int initialEr = org.getEr();

        placeInstruction(org, "PEEK", 0, 1); // store into DR0
        sim.tick();

        assertThat(org.isInstructionFailed()).isFalse();
        assertThat((int) org.readOperand(0)).isEqualTo(dataVal);
        // PEEK(DATA) foreign costs +5
        assertThat(org.getEr()).isLessThanOrEqualTo(initialEr - 5);
    }

    /**
     * Verifies that peeking a structure molecule owned by the organism itself does not cost energy.
     * This is a unit test using an in-memory simulation.
     */
    @Test
    @Tag("unit")
    void testPeekStructureOwnedBySelf_NoEnergyCost() {
        Organism org = Organism.create(sim, new int[]{40, 40}, 1000);
        sim.addOrganism(org);
        org.setDp(0, org.getIp());

        int[] vec = new int[]{0, 1};
        int[] target = org.getTargetCoordinate(org.getDp(0), vec, environment);

        int structVal = new Molecule(Config.TYPE_STRUCTURE, 10).toInt();
        environment.setMolecule(Molecule.fromInt(structVal), target);
        environment.setOwnerId(org.getId(), target[0], target[1]);

        org.writeOperand(1, vec);
        int initialEr = org.getEr();

        placeInstruction(org, "PEEK", 0, 1);
        sim.tick();

        assertThat(org.isInstructionFailed()).isFalse();
        assertThat((int) org.readOperand(0)).isEqualTo(structVal);
        // No cost on self-owned structure (no base cost anymore)
        assertThat(org.getEr()).isEqualTo(initialEr);
    }

    /**
     * Verifies that peeking a structure molecule owned by a different organism costs energy.
     * This is a unit test using an in-memory simulation.
     */
    @Test
    @Tag("unit")
    void testPeekStructureForeignConsumesEnergy() {
        Organism org = Organism.create(sim, new int[]{50, 50}, 1000);
        sim.addOrganism(org);
        org.setDp(0, org.getIp());

        int[] vec = new int[]{0, 1};
        int[] target = org.getTargetCoordinate(org.getDp(0), vec, environment);

        int structVal = new Molecule(Config.TYPE_STRUCTURE, 12).toInt();
        environment.setMolecule(Molecule.fromInt(structVal), target);
        environment.setOwnerId(org.getId() + 999, target[0], target[1]); // foreign owner

        org.writeOperand(1, vec);
        int initialEr = org.getEr();

        placeInstruction(org, "PEEK", 0, 1);
        sim.tick();

        assertThat(org.isInstructionFailed()).isFalse();
        assertThat((int) org.readOperand(0)).isEqualTo(structVal);
        // Must charge |12| energy (allow per-tick overhead)
        assertThat(org.getEr()).isLessThanOrEqualTo(initialEr - 12);
    }

    /**
     * Verifies that peeking an energy molecule correctly harvests energy and that the
     * organism's total energy is clamped to its maximum capacity.
     * This is a unit test using an in-memory simulation.
     */
    @Test
    @Tag("unit")
    void testPeekEnergyHarvestsAndClampsToMax() {
        Organism org = Organism.create(sim, new int[]{60, 60}, 100);
        sim.addOrganism(org);
        org.setDp(0, org.getIp());

        int[] vec = new int[]{0, 1};
        int[] target = org.getTargetCoordinate(org.getDp(0), vec, environment);

        int energyAvailable = 80;
        environment.setMolecule(new Molecule(Config.TYPE_ENERGY, energyAvailable), target);

        org.writeOperand(1, vec);
        int initialEr = org.getEr();
        int expectedHarvest = Math.min(energyAvailable, org.getMaxEnergy() - initialEr);

        placeInstruction(org, "PEEK", 0, 1);
        sim.tick();

        assertThat(org.isInstructionFailed()).isFalse();
        // Final ER should be initial + harvest (no base cost anymore for ENERGY)
        assertThat(org.getEr()).isEqualTo(initialEr + expectedHarvest);
    }
}