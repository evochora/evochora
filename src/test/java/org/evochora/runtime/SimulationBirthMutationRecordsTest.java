package org.evochora.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.function.BiConsumer;

import org.evochora.datapipeline.api.contracts.OrganismState;
import org.evochora.datapipeline.resume.OrganismStateSerializer;
import org.evochora.runtime.isa.Instruction;
import org.evochora.runtime.model.Environment;
import org.evochora.runtime.model.Molecule;
import org.evochora.runtime.model.MutationRecord;
import org.evochora.runtime.model.Organism;
import org.evochora.runtime.spi.IBirthHandler;
import org.evochora.runtime.spi.MutationWriter;
import org.evochora.test.utils.EnvironmentTestUtils;
import org.evochora.test.utils.SimulationTestUtils;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Tests how the simulation records what its birth handlers change, and how it holds the birth records
 * of its newborns, mutations and label mask, until they have been written out.
 * <p>
 * The records are the only place a mutation is observable, so the point of the list is that a
 * newborn's records survive until the recording that carries them - including for an organism that
 * dies before it was ever recorded alive.
 */
@Tag("unit")
class SimulationBirthMutationRecordsTest {

    /** The cell the recording handler writes, by its coordinate and by its flat index. */
    private static final int[] CELL_COORD = {49, 7};
    private static final int CELL = 49 * 96 + 7;

    /** What it writes there. */
    private static final Molecule WRITTEN = new Molecule(Config.TYPE_DATA, 5);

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

    @Test
    void aNewbornWhoseBirthHandlerRecordedSomethingIsClearedWithTheNextRecording() {
        sim.addPlugin("recording", recordingHandler());
        Organism newborn = Organism.create(sim, new int[]{10, 10}, 100);
        sim.addNewOrganism(newborn);

        sim.tick();

        assertThat(newborn.getBirthMutations()).hasSize(1);

        sim.clearBirthRecords();

        assertThat(newborn.getBirthMutations()).isNull();
    }

    @Test
    void aNewbornThatCarriesOnlyALabelMaskIsClearedWithTheNextRecording() {
        sim.addPlugin("recording", birthHandler((child, writer) -> child.recordBirthLabelMask(0x80050)));
        Organism newborn = Organism.create(sim, new int[]{10, 10}, 100);
        sim.addNewOrganism(newborn);

        sim.tick();

        assertThat(newborn.getBirthMutations()).isNull();
        assertThat(newborn.getBirthLabelMask()).isEqualTo(0x80050);

        sim.clearBirthRecords();

        assertThat(newborn.getBirthLabelMask()).isZero();
    }

    @Test
    void clearingTouchesOnlyTheNewbornsThatWerePending() {
        // A record that never came from a birth handler is not in the simulation's list, and the
        // clear must not walk the population looking for one
        sim.addPlugin("recording", recordingHandler());
        Organism newborn = Organism.create(sim, new int[]{10, 10}, 100);
        sim.addNewOrganism(newborn);
        sim.tick();

        Organism other = Organism.create(sim, new int[]{20, 20}, 100);
        sim.addOrganism(other);
        other.recordBirthMutation(new MutationRecord("elsewhere", new int[]{99}, new int[]{1}, new int[]{2},
                new long[0], new int[]{1, 0}));

        sim.clearBirthRecords();

        assertThat(newborn.getBirthMutations()).isNull();
        assertThat(other.getBirthMutations()).hasSize(1);
    }

    @Test
    void aNewbornThatDiedBeforeItsFirstRecordingIsStillSerializedWithItsRecords() {
        sim.addPlugin("recording", recordingHandler());
        Organism newborn = Organism.create(sim, new int[]{10, 10}, 100);
        sim.addNewOrganism(newborn);
        sim.tick();

        // Born and dead between two recordings: the death removes it from the simulation only
        // after the recording that reports it dead, so that recording still carries its records
        newborn.kill("test");
        OrganismState state = new OrganismStateSerializer().serialize(newborn);
        sim.pruneDeadOrganisms();

        assertThat(sim.getOrganisms()).doesNotContain(newborn);
        assertThat(state.getIsDead()).isTrue();
        assertThat(state.getBirthMutationsList()).hasSize(1);
        assertThat(state.getBirthMutations(0).getPlugin()).isEqualTo("recording");
        assertThat(state.getBirthMutations(0).getCellsList()).containsExactly(CELL);
    }

    @Test
    void aNewbornNoPluginTouchedIsNeverPending() {
        Organism newborn = Organism.create(sim, new int[]{10, 10}, 100);
        sim.addNewOrganism(newborn);
        sim.tick();

        assertThat(newborn.getBirthMutations()).isNull();

        sim.clearBirthRecords();

        assertThat(newborn.getBirthMutations()).isNull();
    }

    @Test
    void twoBirthHandlersOfOneClassRecordUnderTheirOwnNames() {
        sim.addPlugin("mild", recordingHandler());
        sim.addPlugin("harsh", birthHandler((child, writer) ->
            writer.setMoleculeAt(new int[]{50, 7}, new Molecule(Config.TYPE_DATA, 3), child.getId())));
        Organism newborn = bornInNextTick();

        assertThat(newborn.getBirthMutations()).containsExactly(
            new MutationRecord("mild", new int[]{CELL}, new int[]{0}, new int[]{WRITTEN.toInt()},
                new long[0], newborn.getDv()),
            new MutationRecord("harsh", new int[]{50 * 96 + 7}, new int[]{0},
                new int[]{new Molecule(Config.TYPE_DATA, 3).toInt()}, new long[0], newborn.getDv()));
    }

    @Test
    void aCallThatChangesNoCellLeavesNoRecordAndHandsNothingToTheNext() {
        environment.setMoleculeAt(CELL_COORD, WRITTEN, 77);
        sim.addPlugin("idle", birthHandler((child, writer) -> {
            writer.addParam(42);
            writer.setMoleculeAt(CELL_COORD, WRITTEN, 77);
        }));
        sim.addPlugin("busy", birthHandler((child, writer) ->
            writer.setMoleculeAt(new int[]{50, 7}, WRITTEN, child.getId())));
        Organism newborn = bornInNextTick();

        assertThat(newborn.getBirthMutations()).singleElement().satisfies(record -> {
            assertThat(record.plugin()).isEqualTo("busy");
            assertThat(record.cells()).containsExactly(50 * 96 + 7);
            assertThat(record.params()).isEmpty();
        });
    }

    @Test
    void aChangeOfTheOwnerAloneIsAChangeOfTheCell() {
        environment.setMoleculeAt(CELL_COORD, WRITTEN, 77);
        sim.addPlugin("taking", recordingHandler());
        Organism newborn = bornInNextTick();

        assertThat(environment.getOwnerIdAt(CELL_COORD)).isEqualTo(newborn.getId());
        assertThat(newborn.getBirthMutations()).singleElement().satisfies(record -> {
            assertThat(record.cells()).containsExactly(CELL);
            assertThat(record.oldValues()).containsExactly(WRITTEN.toInt());
            assertThat(record.newValues()).containsExactly(WRITTEN.toInt());
        });
    }

    @Test
    void theCellsStandInTheOrderTheyWereWrittenAndAHandlerReadsWhatItWrote() {
        // The walk runs backwards along the scan line, and that order is the observation
        sim.addPlugin("walking", birthHandler((child, writer) -> {
            writer.addParam(64);
            for (int y = 9; y >= 7; y--) {
                writer.setMoleculeAt(new int[]{49, y}, new Molecule(Config.TYPE_DATA, y), child.getId());
                assertThat(environment.getMoleculeIntAt(new int[]{49, y}))
                    .isEqualTo(new Molecule(Config.TYPE_DATA, y).toInt());
            }
        }));
        Organism newborn = bornInNextTick();

        assertThat(newborn.getBirthMutations()).singleElement().satisfies(record -> {
            assertThat(record.cells()).containsExactly(CELL + 2, CELL + 1, CELL);
            assertThat(record.params()).containsExactly(64L);
        });
    }

    /** Lets an organism be born and the birth handlers run on it. */
    private Organism bornInNextTick() {
        Organism newborn = Organism.create(sim, new int[]{10, 10}, 100);
        sim.addNewOrganism(newborn);
        sim.tick();
        return newborn;
    }

    /** A birth handler that writes {@link #WRITTEN} into the cell at {@link #CELL_COORD} for every newborn. */
    private static IBirthHandler recordingHandler() {
        return birthHandler((child, writer) -> writer.setMoleculeAt(CELL_COORD, WRITTEN, child.getId()));
    }

    /** A stateless birth handler that does the given to every newborn. */
    private static IBirthHandler birthHandler(BiConsumer<Organism, MutationWriter> onBirth) {
        return new IBirthHandler() {
            @Override
            public void onBirth(Organism child, Environment env, MutationWriter writer) {
                onBirth.accept(child, writer);
            }

            @Override
            public byte[] saveState() {
                return new byte[0];
            }

            @Override
            public void loadState(byte[] state) {
                // Stateless
            }
        };
    }
}
