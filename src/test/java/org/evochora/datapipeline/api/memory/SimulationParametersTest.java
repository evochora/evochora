package org.evochora.datapipeline.api.memory;

import org.evochora.datapipeline.api.contracts.CellDataColumns;
import org.evochora.datapipeline.api.contracts.OrganismState;
import org.evochora.datapipeline.api.contracts.PersistentRegisterStore;
import org.evochora.datapipeline.api.contracts.ProcFrame;
import org.evochora.datapipeline.api.contracts.ProcedureRegisterSnapshot;
import org.evochora.datapipeline.api.contracts.RegisterValue;
import org.evochora.datapipeline.api.contracts.Vector;
import org.evochora.runtime.isa.RegisterBank;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link SimulationParameters}: the values derived from the assumptions, the size
 * of a recorded organism and the deltas of a chunk.
 */
@Tag("unit")
class SimulationParametersTest {

    // ========================================================================
    // The world and its population
    // ========================================================================

    @Test
    void theWorldItsOccupiedCellsAndItsOrganismsDeriveFromTheAssumptions() {
        SimulationParameters params = new SimulationParameters(new int[] {100, 100}, 1, 5, 10, 1,
                new EstimateAssumptions(0.1, 0.25, 0.1, 2, 8, 2, 1, 10_000, 20_000), ObjectLayout.COMPRESSED_REFERENCES, 0);

        assertEquals(10_000, params.totalCells());
        assertEquals(2_500, params.occupiedCells());
        assertEquals(1_000, params.maxOrganisms());
        assertEquals(10_000, params.estimatedGenerationTicks());
        assertEquals(2_500L * SimulationParameters.BYTES_PER_CELL, params.estimateEnvironmentBytesPerTick());
    }

    @Test
    void aWorldTooSmallForOneOrganismStillHoldsOne() {
        SimulationParameters params = new SimulationParameters(new int[] {32, 32}, 1, 5, 10, 1,
                new EstimateAssumptions(0.0001, 0.5, 0.1, 2, 8, 2, 1, 10_000, 20_000), ObjectLayout.COMPRESSED_REFERENCES, 0);
        assertEquals(1, params.maxOrganisms());
    }

    @Test
    void theOrganismsBornInASpanAreOnePopulationForEveryGenerationItCovers() {
        SimulationParameters params = new SimulationParameters(new int[] {100, 100}, 1, 1, 1, 1,
                new EstimateAssumptions(0.1, 1.0, 0.1, 2, 8, 2, 1, 100, 20_000), ObjectLayout.COMPRESSED_REFERENCES, 0);

        assertEquals(1000, params.maxOrganismsBornIn(1), "a span shorter than a generation holds one population");
        assertEquals(1000, params.maxOrganismsBornIn(100));
        assertEquals(2000, params.maxOrganismsBornIn(101));
        assertEquals(3000, params.maxOrganismsBornIn(300));
    }

    // ========================================================================
    // One recorded organism
    // ========================================================================

    /**
     * The shipped ancestor, measured at about 13,500 bytes with compressed references and 16,400
     * without: 1.3 call frames, 5.8 persistent-state snapshots and 0.8 data stack entries on
     * average. The estimate lands at or somewhat above the measurement.
     */
    @Test
    void aRecordedOrganismOfTheShippedAncestorIsPricedAtOrSomewhatAboveItsMeasuredSize() {
        EstimateAssumptions ancestor = new EstimateAssumptions(0.0001, 0.5, 0.1, 1.3, 5.8, 0.8, 0, 10_000, 20_000);
        long compressed = new SimulationParameters(new int[] {64, 64}, 1, 1, 1, 1,
                ancestor, ObjectLayout.COMPRESSED_REFERENCES, 0).organismBytes();
        long uncompressed = new SimulationParameters(new int[] {64, 64}, 1, 1, 1, 1,
                ancestor, ObjectLayout.UNCOMPRESSED_REFERENCES, 0).organismBytes();

        assertEquals(16_050, compressed);
        assertEquals(18_711, uncompressed);
        assertTrue(compressed >= 13_500 && compressed <= 13_500 * 1.25, "compressed: " + compressed);
        assertTrue(uncompressed >= 16_400 && uncompressed <= 16_400 * 1.25, "uncompressed: " + uncompressed);
    }

    @Test
    void theSerializedSizeOfARecordedOrganismBoundsItsWidestWireFormat() {
        EstimateAssumptions assumptions = new EstimateAssumptions(0.0001, 0.5, 0.1, 3, 4, 5, 6, 10_000, 20_000);
        SimulationParameters params = new SimulationParameters(new int[] {64, 64}, 1, 1, 1, 1,
                assumptions, ObjectLayout.COMPRESSED_REFERENCES, 0);

        OrganismState fixedPart = widestFixedPart().build();
        assertTrue(fixedPart.getSerializedSize() + 4 <= SimulationParameters.SERIALIZED_ORGANISM_STATE,
                "fixed part with its tag and length: " + (fixedPart.getSerializedSize() + 4));

        OrganismState.Builder organism = widestFixedPart();
        addRegisters(organism, null);
        PersistentRegisterStore.Builder store = PersistentRegisterStore.newBuilder();
        for (int i = 0; i < 3; i++) {
            ProcFrame.Builder frame = ProcFrame.newBuilder()
                    .setLabelHash(Integer.MIN_VALUE)
                    .setAbsoluteReturnIp(widestVector())
                    .setAbsoluteCallIp(widestVector());
            for (RegisterBank bank : RegisterBank.values()) {
                if (bank.callBehavior == RegisterBank.CallBehavior.STACK_SAVED) {
                    for (int r = 0; r < bank.count; r++) {
                        frame.addSavedRegisters(widestValue(bank.isLocation));
                    }
                }
            }
            organism.addCallStack(frame);
        }
        for (int i = 0; i < 4; i++) {
            ProcedureRegisterSnapshot.Builder snapshot = ProcedureRegisterSnapshot.newBuilder().setLabelHash(Integer.MIN_VALUE);
            for (RegisterBank bank : RegisterBank.values()) {
                if (bank.callBehavior == RegisterBank.CallBehavior.PERSISTENT) {
                    for (int r = 0; r < bank.count; r++) {
                        snapshot.addRegisters(widestValue(bank.isLocation));
                    }
                }
            }
            store.addProcedureSnapshots(snapshot);
        }
        organism.setPersistentRegisterStore(store);
        for (int i = 0; i < 5; i++) {
            organism.addDataStack(widestValue(true));
        }
        for (int i = 0; i < 6; i++) {
            organism.addLocationStack(widestVector());
        }

        long serialized = organism.build().getSerializedSize() + 4L;
        assertTrue(serialized <= params.serializedOrganismBytes(),
                serialized + " serialized, " + params.serializedOrganismBytes() + " estimated");
    }

    /** Every field outside the lists at its widest, with a failure reason and instruction details. */
    private static OrganismState.Builder widestFixedPart() {
        OrganismState.Builder builder = OrganismState.newBuilder()
                .setOrganismId(Integer.MAX_VALUE)
                .setParentId(Integer.MAX_VALUE)
                .setBirthTick(Long.MAX_VALUE)
                .setProgramId("p".repeat(64))
                .setEnergy(Integer.MIN_VALUE)
                .setIp(widestVector())
                .setInitialPosition(widestVector())
                .setDv(widestVector())
                .addDataPointers(widestVector())
                .addDataPointers(widestVector())
                .setActiveDpIndex(Integer.MAX_VALUE)
                .setIsDead(true)
                .setInstructionFailed(true)
                .setFailureReason("f".repeat(128))
                .setInstructionOpcodeId(Integer.MIN_VALUE)
                .setInstructionEnergyCost(Integer.MIN_VALUE)
                .setInstructionEntropyDelta(Integer.MIN_VALUE)
                .setIpBeforeFetch(widestVector())
                .setDvBeforeFetch(widestVector())
                .setEntropyRegister(Integer.MIN_VALUE)
                .setMoleculeMarkerRegister(Integer.MIN_VALUE)
                .setGenomeHash(Long.MIN_VALUE)
                .setDeathTick(Long.MAX_VALUE)
                .setNextInstructionOpcodeId(Integer.MIN_VALUE)
                .setCurrentProcLabelHash(Integer.MIN_VALUE)
                .setStackSavedDirty(true)
                .setPersistentDirty(true)
                .setGeneration(Integer.MAX_VALUE)
                .setParentGenomeHash(Long.MIN_VALUE);
        for (int i = 0; i < 8; i++) {
            builder.addInstructionRawArguments(Integer.MIN_VALUE);
            builder.addNextInstructionRawArguments(Integer.MIN_VALUE);
        }
        for (int i = 0; i < 3; i++) {
            builder.putInstructionRegisterValuesBefore(Integer.MIN_VALUE + i, widestValue(true));
            builder.putNextInstructionRegisterValuesBefore(Integer.MIN_VALUE + i, widestValue(true));
        }
        return builder;
    }

    private static void addRegisters(OrganismState.Builder organism, RegisterBank.CallBehavior behavior) {
        for (RegisterBank bank : RegisterBank.values()) {
            if (behavior == null || bank.callBehavior == behavior) {
                for (int r = 0; r < bank.count; r++) {
                    organism.addRegisters(widestValue(bank.isLocation));
                }
            }
        }
    }

    private static Vector widestVector() {
        return Vector.newBuilder().addComponents(Integer.MIN_VALUE).addComponents(Integer.MIN_VALUE).build();
    }

    private static RegisterValue widestValue(boolean vector) {
        return vector
                ? RegisterValue.newBuilder().setVector(widestVector()).build()
                : RegisterValue.newBuilder().setScalar(Integer.MIN_VALUE).build();
    }

    /**
     * A cell at its widest adds to the packed columns of a recording exactly what the estimate
     * counts per serialized cell: the cell's share of the columns is the difference between two
     * cells and one, so the tags and lengths of the columns drop out.
     */
    @Test
    void aSerializedCellCostsWhatTheWidestCellAddsToTheColumns() {
        CellDataColumns oneCell = widestCells(1);
        CellDataColumns twoCells = widestCells(2);
        assertEquals(SimulationParameters.SERIALIZED_BYTES_PER_CELL,
                twoCells.getSerializedSize() - oneCell.getSerializedSize());
    }

    /** Cells whose flat index and owner are the largest int and whose molecule has its highest marker bit set. */
    private static CellDataColumns widestCells(int count) {
        CellDataColumns.Builder columns = CellDataColumns.newBuilder();
        for (int i = 0; i < count; i++) {
            columns.addFlatIndices(Integer.MAX_VALUE).addMoleculeData(Integer.MIN_VALUE).addOwnerIds(Integer.MAX_VALUE);
        }
        return columns.build();
    }

    @Test
    void anOrganismWithoutCompressedReferencesIsLarger() {
        EstimateAssumptions assumptions = new EstimateAssumptions(0.0001, 0.5, 0.1, 2, 8, 2, 1, 10_000, 20_000);
        assertTrue(new SimulationParameters(new int[] {64, 64}, 1, 1, 1, 1, assumptions, ObjectLayout.UNCOMPRESSED_REFERENCES, 0).organismBytes()
                > new SimulationParameters(new int[] {64, 64}, 1, 1, 1, 1, assumptions, ObjectLayout.COMPRESSED_REFERENCES, 0).organismBytes());
    }

    // ========================================================================
    // Deltas and chunks
    // ========================================================================

    @Test
    void anIncrementalDeltaCarriesTheChangesOfTheOrganismsBetweenTwoSamplesAtMostTheOccupiedCells() {
        // 1000 organisms, 0.1 changes per organism and tick, 10 ticks between samples
        SimulationParameters params = new SimulationParameters(new int[] {100, 100}, 10, 5, 10, 1,
                new EstimateAssumptions(0.1, 0.5, 0.1, 2, 8, 2, 1, 10_000, 20_000), ObjectLayout.COMPRESSED_REFERENCES, 0);
        assertEquals(1_000, params.changedCellsPerIncrementalDelta());
        assertEquals(3_000, params.changedCellsPerAccumulatedDelta(3));
        assertEquals(5_000, params.changedCellsPerAccumulatedDelta(6), "capped at the occupied cells");
    }

    /**
     * The encoder writes one snapshot per chunk; of the samples after it, every
     * accumulatedDeltaInterval-th is an accumulated delta that carries the changes since the
     * snapshot, every other an incremental delta. The chunk estimate counts its deltas so.
     */
    @Test
    void aChunkIsOneSnapshotAndTheDeltasAsTheEncoderWritesThem() {
        for (int[] intervals : new int[][] {{1, 5, 10, 1}, {3, 4, 5, 3}, {100, 1, 2, 1}, {7, 3, 50, 2}}) {
            SimulationParameters params = new SimulationParameters(new int[] {128, 64}, intervals[0], intervals[1],
                    intervals[2], intervals[3],
                    new EstimateAssumptions(0.01, 0.3, 0.7, 2, 8, 2, 1, 10_000, 20_000), ObjectLayout.COMPRESSED_REFERENCES, 0);

            long cells = 0;
            for (int sample = 1; sample < params.samplesPerChunk(); sample++) {
                cells += sample % params.accumulatedDeltaInterval() == 0
                        ? params.changedCellsPerAccumulatedDelta(sample)
                        : params.changedCellsPerIncrementalDelta();
            }
            long deltas = params.samplesPerChunk() - 1L;
            long expected = params.estimateBytesPerTick()
                    + cells * SimulationParameters.BYTES_PER_CELL
                    + deltas * (params.estimateOrganismBytesPerTick() + SimulationParameters.TICKDATA_WRAPPER_OVERHEAD);
            // The chunk sums the accumulated deltas in closed form, rounding the sum and not every delta
            assertEquals(expected, params.estimateBytesPerChunk(), (double) deltas * SimulationParameters.BYTES_PER_CELL,
                    java.util.Arrays.toString(intervals));
        }
    }

    @Test
    void theSamplingIntervalSetsTheTicksOfAChunkNotItsSamples() {
        SimulationParameters params = new SimulationParameters(new int[] {100, 100}, 10000, 5, 5, 1,
                new EstimateAssumptions(0.1, 0.5, 0.1, 2, 8, 2, 1, 10_000, 20_000), ObjectLayout.COMPRESSED_REFERENCES, 0);
        assertEquals(25, params.samplesPerChunk());
        assertEquals(250_000, params.simulationTicksPerChunk());
    }

    @Test
    void aSerializedChunkIsSmallerThanTheChunkOnTheHeap() {
        SimulationParameters params = new SimulationParameters(new int[] {1024, 1024}, 1, 5, 10, 1,
                new EstimateAssumptions(0.001, 0.5, 0.1, 2, 8, 2, 1, 10_000, 20_000), ObjectLayout.COMPRESSED_REFERENCES, 0);
        assertTrue(params.estimateSerializedBytesPerChunk() < params.estimateBytesPerChunk());
        assertTrue(params.estimateSerializedBytesPerTick() < params.estimateBytesPerTick());
    }

    @Test
    void chunkEstimates_failInsteadOfWrappingWhenAChunkIsAbsurdlyLong() {
        // A world of two billion cells and a chunk of two billion samples: the bytes of one chunk
        // exceed a long, and every chunk estimate must say so rather than return a wrapped number
        SimulationParameters params = new SimulationParameters(new int[] {32768, 65504}, 1, 1, 1, Integer.MAX_VALUE,
                new EstimateAssumptions(0.001, 1.0, 0.1, 2, 8, 2, 1, 10_000, 20_000), ObjectLayout.COMPRESSED_REFERENCES, 0);
        assertThrows(ArithmeticException.class, params::estimateBytesPerChunk);
        assertThrows(ArithmeticException.class, params::estimateSerializedBytesPerChunk);
    }

    // ========================================================================
    // Validation and formatting
    // ========================================================================

    @Test
    void constructor_rejectsEveryInvalidComponent() {
        int[] shape = {100, 100};
        EstimateAssumptions assumptions = new EstimateAssumptions(0.0001, 0.5, 0.1, 2, 8, 2, 1, 10_000, 20_000);
        ObjectLayout layout = ObjectLayout.COMPRESSED_REFERENCES;
        assertThrows(IllegalArgumentException.class, () ->
                new SimulationParameters(new int[0], 1, 1, 1, 1, assumptions, layout, 0), "empty shape");
        assertThrows(IllegalArgumentException.class, () ->
                new SimulationParameters(new int[] {100, 0}, 1, 1, 1, 1, assumptions, layout, 0), "zero dimension");
        assertThrows(IllegalArgumentException.class, () ->
                new SimulationParameters(new int[] {65536, 65536, 65536, 65536}, 1, 1, 1, 1, assumptions, layout, 0),
                "a cell product that overflows long is rejected instead of wrapping to zero");
        assertThrows(IllegalArgumentException.class, () ->
                new SimulationParameters(new int[] {65536, 65536}, 1, 1, 1, 1, assumptions, layout, 0),
                "more cells than an environment can index are rejected, so no estimate can overflow");
        assertThrows(IllegalArgumentException.class, () ->
                new SimulationParameters(shape, 0, 1, 1, 1, assumptions, layout, 0), "samplingInterval 0");
        assertThrows(IllegalArgumentException.class, () ->
                new SimulationParameters(shape, 1, 0, 1, 1, assumptions, layout, 0), "accumulatedDeltaInterval 0");
        assertThrows(IllegalArgumentException.class, () ->
                new SimulationParameters(shape, 1, 1, 0, 1, assumptions, layout, 0), "snapshotInterval 0");
        assertThrows(IllegalArgumentException.class, () ->
                new SimulationParameters(shape, 1, 1, 1, 0, assumptions, layout, 0), "chunkInterval 0");
        assertThrows(IllegalArgumentException.class, () ->
                new SimulationParameters(shape, 1, Integer.MAX_VALUE, 2, 1, assumptions, layout, 0),
                "intervals whose product overflows the ticks per chunk");
        assertThrows(IllegalArgumentException.class, () ->
                new SimulationParameters(shape, 1, 1, 1, 1, null, layout, 0), "no assumptions");
        assertThrows(IllegalArgumentException.class, () ->
                new SimulationParameters(shape, 1, 1, 1, 1, assumptions, null, 0), "no layout");
        assertDoesNotThrow(() -> new SimulationParameters(shape, 1, 1, 1, 1, assumptions, layout, 0));
    }

    @Test
    void formatBytes_formatsCorrectly() {
        assertEquals("500 B", SimulationParameters.formatBytes(500));
        assertEquals("1.0 KB", SimulationParameters.formatBytes(1024));
        assertEquals("1.5 MB", SimulationParameters.formatBytes(1024 * 1024 + 512 * 1024));
        assertEquals("2.00 GB", SimulationParameters.formatBytes(2L * 1024 * 1024 * 1024));
    }
}
