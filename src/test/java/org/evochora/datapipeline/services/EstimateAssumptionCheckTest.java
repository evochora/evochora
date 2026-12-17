package org.evochora.datapipeline.services;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.util.ArrayList;
import java.util.List;

import org.evochora.datapipeline.api.contracts.OrganismState;
import org.evochora.datapipeline.api.contracts.PersistentRegisterStore;
import org.evochora.datapipeline.api.contracts.ProcFrame;
import org.evochora.datapipeline.api.contracts.ProcedureRegisterSnapshot;
import org.evochora.datapipeline.api.contracts.RegisterValue;
import org.evochora.datapipeline.api.contracts.Vector;
import org.evochora.datapipeline.api.memory.EstimateAssumptions;
import org.evochora.datapipeline.api.memory.ObjectLayout;
import org.evochora.datapipeline.api.memory.SimulationParameters;
import org.evochora.datapipeline.utils.delta.DeltaCodec;
import org.evochora.runtime.model.Environment;
import org.evochora.runtime.model.Molecule;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;

import com.google.protobuf.ByteString;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;

/**
 * Tests of {@link EstimateAssumptionCheck}: a run that exceeds an assumption of the memory estimate
 * is reported once per assumption, at the first recorded tick that exceeds it, in the unit of the
 * setting.
 */
@Tag("unit")
class EstimateAssumptionCheckTest {

    private static final String LINE = "Memory estimate too low: {} is {}, the run reached {} at tick {}";

    private final Environment environment = new Environment(new int[] {32, 32}, false);
    private final DeltaCodec.Encoder encoder = new DeltaCodec.Encoder("run", 1, 2, 2, 1);
    private final Logger log = mock(Logger.class);

    /**
     * A world of 1024 cells with room for one organism, eleven occupied cells, half a changed cell
     * per organism and tick, and one entry of each kind per organism.
     */
    private final EstimateAssumptionCheck check = new EstimateAssumptionCheck(
            new SimulationParameters(new int[] {32, 32}, 1, 2, 2, 1,
                    new EstimateAssumptions(0.001, 0.01, 0.5, 1, 1, 1, 1, 10_000, 20_000),
                    ObjectLayout.COMPRESSED_REFERENCES),
            log);

    @Test
    void everyExceededAssumptionIsReportedOnceAtTheFirstTickThatExceedsIt() {
        // A snapshot of twelve occupied cells and two organisms whose call stacks hold three frames
        for (int x = 0; x < 12; x++) {
            environment.setMolecule(Molecule.fromInt(1), new int[] {x, 0});
        }
        record(0, List.of(organism(2, 0, 1, 1), organism(1, 0, 1, 1)));

        verify(log).info(LINE, EstimateAssumptions.ORGANISM_DENSITY_FACTOR, "0.001", "0.002", 0L);
        verify(log).info(LINE, EstimateAssumptions.CELL_OCCUPANCY, "0.01", "0.012", 0L);
        verify(log).info(LINE, EstimateAssumptions.AVG_CALL_STACK_DEPTH, "1", "1.5", 0L);

        // An incremental delta of three changed cells for two organisms over one tick
        for (int x = 0; x < 3; x++) {
            environment.setMolecule(Molecule.fromInt(2), new int[] {x, 1});
        }
        record(1, List.of(organism(0, 0, 1, 1), organism(0, 0, 1, 1)));

        verify(log).info(LINE, EstimateAssumptions.CELL_CHANGES_PER_ORGANISM_TICK, "0.5", "1.5", 1L);

        // Everything exceeded again, the persistent-state averages for the first time
        for (int x = 0; x < 30; x++) {
            environment.setMolecule(Molecule.fromInt(3), new int[] {x, 2});
        }
        record(2, List.of(organism(5, 3, 1, 1), organism(5, 3, 1, 1), organism(5, 3, 1, 1)));

        verify(log).info(LINE, EstimateAssumptions.AVG_PERSISTENT_STATE_PROCEDURES, "1", "3", 2L);
        verify(log, times(5)).info(anyString(), any(), any(), any(), any());
    }

    @Test
    void theDataStackAndTheLocationStackAreEachReportedUnderTheirOwnSetting() {
        environment.setMolecule(Molecule.fromInt(1), new int[] {0, 0});
        // Only the data stacks exceed their average at the first tick, only the location stacks at the second
        record(0, List.of(organism(1, 1, 2, 1)));
        verify(log).info(LINE, EstimateAssumptions.AVG_DATA_STACK_DEPTH, "1", "2", 0L);
        verify(log, never()).info(eq(LINE), eq(EstimateAssumptions.AVG_LOCATION_STACK_DEPTH), any(), any(), any());

        record(1, List.of(organism(1, 1, 1, 3)));
        verify(log).info(LINE, EstimateAssumptions.AVG_LOCATION_STACK_DEPTH, "1", "3", 1L);
    }

    @Test
    void averagesAreTakenOverAllOrganismsNeverOverASingleOne() {
        environment.setMolecule(Molecule.fromInt(1), new int[] {0, 0});
        // One organism far above the averages, nine with empty stacks: the averages stay at or below one
        List<OrganismState> organisms = new ArrayList<>();
        organisms.add(organism(10, 10, 10, 10));
        for (int i = 0; i < 9; i++) {
            organisms.add(organism(0, 0, 0, 0));
        }
        record(0, organisms);

        verify(log, never()).info(eq(LINE), eq(EstimateAssumptions.AVG_CALL_STACK_DEPTH), any(), any(), any());
        verify(log, never()).info(eq(LINE), eq(EstimateAssumptions.AVG_PERSISTENT_STATE_PROCEDURES), any(), any(), any());
        verify(log, never()).info(eq(LINE), eq(EstimateAssumptions.AVG_DATA_STACK_DEPTH), any(), any(), any());
        verify(log, never()).info(eq(LINE), eq(EstimateAssumptions.AVG_LOCATION_STACK_DEPTH), any(), any(), any());
    }

    @Test
    void aRunWithinItsAssumptionsReportsNothing() {
        environment.setMolecule(Molecule.fromInt(1), new int[] {0, 0});
        record(0, List.of(organism(1, 1, 1, 1)));
        record(1, List.of(organism(1, 1, 1, 1)));

        verify(log, never()).info(anyString(), any(), any(), any(), any());
    }

    private void record(long tick, List<OrganismState> organisms) {
        encoder.captureTick(tick, environment, organisms, organisms.size(), 0L, new LongOpenHashSet(),
                ByteString.EMPTY, List.of());
        check.check(tick, organisms, encoder);
    }

    private static OrganismState organism(int callFrames, int persistentProcedures, int dataEntries, int locationEntries) {
        OrganismState.Builder organism = OrganismState.newBuilder();
        for (int i = 0; i < callFrames; i++) {
            organism.addCallStack(ProcFrame.getDefaultInstance());
        }
        PersistentRegisterStore.Builder store = PersistentRegisterStore.newBuilder();
        for (int i = 0; i < persistentProcedures; i++) {
            store.addProcedureSnapshots(ProcedureRegisterSnapshot.getDefaultInstance());
        }
        organism.setPersistentRegisterStore(store);
        for (int i = 0; i < dataEntries; i++) {
            organism.addDataStack(RegisterValue.getDefaultInstance());
        }
        for (int i = 0; i < locationEntries; i++) {
            organism.addLocationStack(Vector.getDefaultInstance());
        }
        return organism.build();
    }
}
