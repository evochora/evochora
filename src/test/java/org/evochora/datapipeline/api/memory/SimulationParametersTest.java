package org.evochora.datapipeline.api.memory;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link SimulationParameters}.
 */
@Tag("unit")
class SimulationParametersTest {

    /** The generation time the factories assume, for the parameters built here component by component. */
    private static final long GENERATION_TICKS = SimulationParameters.DEFAULT_ESTIMATED_GENERATION_TICKS;


    // ========================================================================
    // Factory Methods
    // ========================================================================

    @Test
    void of_withShapeAndOrganisms_usesDefaults() {
        SimulationParameters params = SimulationParameters.of(new int[]{100, 100}, 1000);

        assertEquals(10000, params.totalCells());
        assertEquals(1000, params.maxOrganisms());
        assertEquals(SimulationParameters.DEFAULT_SAMPLING_INTERVAL, params.samplingInterval());
        assertEquals(SimulationParameters.DEFAULT_ACCUMULATED_DELTA_INTERVAL, params.accumulatedDeltaInterval());
        assertEquals(SimulationParameters.DEFAULT_SNAPSHOT_INTERVAL, params.snapshotInterval());
        assertEquals(SimulationParameters.DEFAULT_CHUNK_INTERVAL, params.chunkInterval());
        assertEquals(SimulationParameters.DEFAULT_ESTIMATED_DELTA_RATIO, params.estimatedDeltaRatio());
    }

    @Test
    void of_withAllParameters_usesProvided() {
        SimulationParameters params = SimulationParameters.of(
            new int[]{100, 100}, 1000,
            2, 10, 50, 2, 0.05
        );

        assertEquals(10000, params.totalCells());
        assertEquals(2, params.samplingInterval());
        assertEquals(10, params.accumulatedDeltaInterval());
        assertEquals(50, params.snapshotInterval());
        assertEquals(2, params.chunkInterval());
        assertEquals(0.05, params.estimatedDeltaRatio());
    }

    // ========================================================================
    // Chunk Size Calculations
    // ========================================================================

    @Test
    void samplesPerChunk_withDefaults() {
        SimulationParameters params = SimulationParameters.of(new int[]{100, 100}, 1000);

        int expected = SimulationParameters.DEFAULT_ACCUMULATED_DELTA_INTERVAL
                     * SimulationParameters.DEFAULT_SNAPSHOT_INTERVAL
                     * SimulationParameters.DEFAULT_CHUNK_INTERVAL;
        assertEquals(expected, params.samplesPerChunk());
    }

    @Test
    void samplesPerChunk_independentOfSamplingInterval() {
        SimulationParameters params = SimulationParameters.of(
            new int[]{100, 100}, 1000,
            10000, 5, 5, 1, 0.01
        );

        // 5 * 5 * 1 = 25 (samplingInterval does NOT affect sample count)
        assertEquals(25, params.samplesPerChunk());
    }

    @Test
    void simulationTicksPerChunk_withDefaults() {
        SimulationParameters params = SimulationParameters.of(new int[]{100, 100}, 1000);

        int expected = SimulationParameters.DEFAULT_SAMPLING_INTERVAL
                     * SimulationParameters.DEFAULT_ACCUMULATED_DELTA_INTERVAL
                     * SimulationParameters.DEFAULT_SNAPSHOT_INTERVAL
                     * SimulationParameters.DEFAULT_CHUNK_INTERVAL;
        assertEquals(expected, params.simulationTicksPerChunk());
    }

    @Test
    void simulationTicksPerChunk_withCustomValues_calculatesCorrectly() {
        SimulationParameters params = SimulationParameters.of(
            new int[]{100, 100}, 1000,
            2, 10, 50, 2, 0.01
        );

        // 2 * 10 * 50 * 2 = 2000
        assertEquals(2000, params.simulationTicksPerChunk());
    }

    @Test
    void simulationTicksPerChunk_equalsSamplingInterval_timesSamplesPerChunk() {
        SimulationParameters params = SimulationParameters.of(
            new int[]{100, 100}, 1000,
            10000, 5, 5, 1, 0.01
        );

        assertEquals(params.samplingInterval() * params.samplesPerChunk(),
            params.simulationTicksPerChunk());
        // 10000 * 25 = 250000
        assertEquals(250000, params.simulationTicksPerChunk());
    }

    @Test
    void snapshotsPerChunk_equalsChunkInterval() {
        SimulationParameters params = SimulationParameters.of(
            new int[]{100, 100}, 1000,
            1, 5, 20, 3, 0.01
        );

        assertEquals(3, params.snapshotsPerChunk());
    }

    @Test
    void accumulatedDeltasPerChunk_calculatesCorrectly() {
        SimulationParameters params = SimulationParameters.of(new int[]{100, 100}, 1000);

        int expected = SimulationParameters.DEFAULT_CHUNK_INTERVAL
                     * (SimulationParameters.DEFAULT_SNAPSHOT_INTERVAL - 1);
        assertEquals(expected, params.accumulatedDeltasPerChunk());
    }

    @Test
    void incrementalDeltasPerChunk_calculatesCorrectly() {
        SimulationParameters params = SimulationParameters.of(new int[]{100, 100}, 1000);

        int expected = params.samplesPerChunk()
                     - params.snapshotsPerChunk()
                     - params.accumulatedDeltasPerChunk();
        assertEquals(expected, params.incrementalDeltasPerChunk());
    }

    @Test
    void incrementalDeltasPerChunk_withHighSamplingInterval_usesSamplesNotTicks() {
        SimulationParameters params = SimulationParameters.of(
            new int[]{100, 100}, 1000,
            10000, 5, 5, 1, 0.01
        );

        // Samples per chunk: 5 * 5 * 1 = 25
        // Snapshots: 1
        // Accumulated deltas: 1 * (5 - 1) = 4
        // Incremental: 25 - 1 - 4 = 20
        assertEquals(20, params.incrementalDeltasPerChunk());
    }

    @Test
    void deltaBreakdown_sumsToSamplesPerChunk() {
        SimulationParameters params = SimulationParameters.of(
            new int[]{100, 100}, 1000,
            1, 5, 20, 2, 0.01
        );

        int total = params.snapshotsPerChunk()
                  + params.accumulatedDeltasPerChunk()
                  + params.incrementalDeltasPerChunk();

        assertEquals(params.samplesPerChunk(), total);
    }

    @Test
    void deltaBreakdown_sumsToSamplesPerChunk_withHighSamplingInterval() {
        SimulationParameters params = SimulationParameters.of(
            new int[]{100, 100}, 1000,
            10000, 5, 5, 1, 0.01
        );

        int total = params.snapshotsPerChunk()
                  + params.accumulatedDeltasPerChunk()
                  + params.incrementalDeltasPerChunk();

        // Should sum to 25 (not 250000!)
        assertEquals(25, total);
        assertEquals(params.samplesPerChunk(), total);
    }

    // ========================================================================
    // Byte Estimation
    // ========================================================================

    @Test
    void estimateBytesPerDelta_smallerThanSnapshot() {
        SimulationParameters params = SimulationParameters.of(new int[]{1000, 1000}, 1000);

        long snapshotBytes = params.estimateBytesPerTick();
        long deltaBytes = params.estimateBytesPerDelta();

        // Delta should be much smaller than snapshot (1% change rate)
        assertTrue(deltaBytes < snapshotBytes);
        // At 1% change, delta environment is ~1% of snapshot environment
        // But organisms are same size, so delta is not 1% total
    }

    @Test
    void estimateBytesPerChunk_reasonableSize() {
        SimulationParameters params = SimulationParameters.of(new int[]{1000, 1000}, 1000);

        long chunkBytes = params.estimateBytesPerChunk();
        long singleSnapshotBytes = params.estimateBytesPerTick();

        // Chunk should be larger than 1 snapshot (has multiple samples)
        assertTrue(chunkBytes > singleSnapshotBytes);

        // But much smaller than N snapshots (due to compression)
        long uncompressedBytes = (long) params.samplesPerChunk() * singleSnapshotBytes;
        assertTrue(chunkBytes < uncompressedBytes);
    }

    @Test
    void estimateBytesPerChunk_withHighSamplingInterval_usesOnlySamples() {
        // samplingInterval=10000 should NOT inflate memory estimate
        SimulationParameters withHighSampling = SimulationParameters.of(
            new int[]{1000, 1000}, 1000,
            10000, 5, 5, 1, 0.01
        );
        SimulationParameters withDefaultSampling = SimulationParameters.of(
            new int[]{1000, 1000}, 1000,
            1, 5, 5, 1, 0.01
        );

        // Both have 25 samples per chunk, so memory estimate should be identical
        assertEquals(withDefaultSampling.estimateBytesPerChunk(),
            withHighSampling.estimateBytesPerChunk());
    }

    @Test
    void estimateCompressionRatio_withDefaults_achievesGoodCompression() {
        SimulationParameters params = SimulationParameters.of(new int[]{1000, 1000}, 100);

        double ratio = params.estimateCompressionRatio();

        // With 1% change rate and multiple samples/chunk, expect significant compression
        // Exact ratio depends on organism overhead, but should be > 5x
        assertTrue(ratio > 5.0, "Expected compression ratio > 5.0, got " + ratio);
    }

    @Test
    void estimateCompressionRatio_withNoCompression_returnsNear1() {
        // When snapshotInterval=1, every tick is a snapshot = no compression
        SimulationParameters params = SimulationParameters.of(
            new int[]{100, 100}, 100,
            1, 1, 1, 1, 0.01  // Every tick is a snapshot
        );

        double ratio = params.estimateCompressionRatio();

        // Should be close to 1 (no compression)
        assertEquals(1.0, ratio, 0.1);
    }

    // ========================================================================
    // Edge Cases
    // ========================================================================

    @Test
    void withLargeEnvironment_calculatesCorrectly() {
        // 10000 x 10000 = 100M cells
        SimulationParameters params = SimulationParameters.of(new int[]{10000, 10000}, 10000);

        assertEquals(100_000_000, params.totalCells());

        int expectedSamples = SimulationParameters.DEFAULT_ACCUMULATED_DELTA_INTERVAL
                            * SimulationParameters.DEFAULT_SNAPSHOT_INTERVAL
                            * SimulationParameters.DEFAULT_CHUNK_INTERVAL;
        assertEquals(expectedSamples, params.samplesPerChunk());
        assertEquals(expectedSamples * SimulationParameters.DEFAULT_SAMPLING_INTERVAL,
                     params.simulationTicksPerChunk());

        // Should not overflow
        long bytesPerTick = params.estimateBytesPerTick();
        assertTrue(bytesPerTick > 0);

        long bytesPerChunk = params.estimateBytesPerChunk();
        assertTrue(bytesPerChunk > 0);
    }

    @Test
    void with3dEnvironment_calculatesCorrectly() {
        SimulationParameters params = SimulationParameters.of(new int[]{100, 100, 100}, 1000);

        assertEquals(1_000_000, params.totalCells());
    }

    // ========================================================================
    // Existing Functionality (Regression)
    // ========================================================================

    @Test
    void worstCaseCellsPerTick_returnsTotalCells() {
        SimulationParameters params = SimulationParameters.of(new int[]{100, 100}, 1000);
        assertEquals(10000, params.worstCaseCellsPerTick());
    }

    @Test
    void worstCaseOrganismsPerTick_returnsMaxOrganisms() {
        SimulationParameters params = SimulationParameters.of(new int[]{100, 100}, 1000);
        assertEquals(1000, params.worstCaseOrganismsPerTick());
    }

    @Test
    void estimateBytesPerTick_includesAllComponents() {
        SimulationParameters params = SimulationParameters.of(new int[]{100, 100}, 1000);

        long expected = params.estimateEnvironmentBytesPerTick()
                      + params.estimateOrganismBytesPerTick()
                      + SimulationParameters.TICKDATA_WRAPPER_OVERHEAD;

        assertEquals(expected, params.estimateBytesPerTick());
    }

    // ========================================================================
    // Serialized Wire Format Estimation
    // ========================================================================

    @Test
    void estimateSerializedBytesPerTick_smallerThanDeserialized() {
        SimulationParameters params = SimulationParameters.of(new int[]{1000, 1000}, 1000);

        long serialized = params.estimateSerializedBytesPerTick();
        long deserialized = params.estimateBytesPerTick();

        assertTrue(serialized < deserialized,
            "Serialized (" + serialized + ") should be smaller than deserialized (" + deserialized + ")");
        assertTrue(serialized > 0, "Serialized estimate must be positive");
    }

    @Test
    void estimateSerializedBytesPerChunk_smallerThanDeserialized() {
        SimulationParameters params = SimulationParameters.of(new int[]{1000, 1000}, 1000);

        long serialized = params.estimateSerializedBytesPerChunk();
        long deserialized = params.estimateBytesPerChunk();

        assertTrue(serialized < deserialized,
            "Serialized chunk (" + serialized + ") should be smaller than deserialized chunk (" + deserialized + ")");
    }

    @Test
    void estimateSerializedBytesPerDelta_smallerThanSnapshot() {
        SimulationParameters params = SimulationParameters.of(new int[]{1000, 1000}, 1000);

        long snapshot = params.estimateSerializedBytesPerTick();
        long delta = params.estimateSerializedBytesPerDelta();

        assertTrue(delta < snapshot,
            "Serialized delta (" + delta + ") should be smaller than serialized snapshot (" + snapshot + ")");
    }

    @Test
    void estimateSerializedBytesPerTick_includesAllComponents() {
        SimulationParameters params = SimulationParameters.of(new int[]{100, 100}, 1000);

        long expected = params.totalCells() * SimulationParameters.SERIALIZED_BYTES_PER_CELL
                      + (long) params.maxOrganisms() * SimulationParameters.SERIALIZED_BYTES_PER_ORGANISM
                      + SimulationParameters.SERIALIZED_TICKDATA_WRAPPER_OVERHEAD;

        assertEquals(expected, params.estimateSerializedBytesPerTick());
    }

    @Test
    void formatBytes_formatsCorrectly() {
        assertEquals("500 B", SimulationParameters.formatBytes(500));
        assertEquals("1.0 KB", SimulationParameters.formatBytes(1024));
        assertEquals("1.5 MB", SimulationParameters.formatBytes(1024 * 1024 + 512 * 1024));
        assertEquals("2.00 GB", SimulationParameters.formatBytes(2L * 1024 * 1024 * 1024));
    }

    @Test
    void expectedOccupancyScalesOccupiedCellsButNotTheWorld() {
        SimulationParameters params = SimulationParameters.of(new int[]{100, 100}, 10);
        SimulationParameters expected = params.withCellOccupancy(0.25);

        assertEquals(10_000, expected.totalCells(), "the world keeps its size");
        assertEquals(2_500, expected.occupiedCells(), "a quarter of the cells is expected occupied");
        assertEquals(10_000, params.occupiedCells(), "without a fraction every cell counts as occupied");
        assertEquals(2_500L * SimulationParameters.BYTES_PER_CELL, expected.estimateEnvironmentBytesPerTick(),
                "persisted cells follow the occupied count");
        assertEquals(params.estimateEnvironmentBytesPerTick() / 4, expected.estimateEnvironmentBytesPerTick());
    }

    // ========================================================================
    // Validation
    // ========================================================================

    @Test
    void constructor_rejectsMoreOccupiedCellsThanTheWorldHas() {
        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class, () ->
                new SimulationParameters(new int[]{100, 100}, 10_000L, 10_001L, 10, 1, 1, 1, 1, 0.1, GENERATION_TICKS));
        assertEquals("occupiedCells must lie between 0 and totalCells (10000), got 10001", exception.getMessage());
    }

    @Test
    void constructor_rejectsANegativeOccupiedCellCount() {
        assertThrows(IllegalArgumentException.class, () ->
                new SimulationParameters(new int[]{100, 100}, 10_000L, -1L, 10, 1, 1, 1, 1, 0.1, GENERATION_TICKS));
    }

    @Test
    void constructor_rejectsEveryInvalidComponent() {
        int[] shape = {100, 100};
        assertThrows(IllegalArgumentException.class, () ->
                new SimulationParameters(new int[0], 1L, 1L, 10, 1, 1, 1, 1, 0.1, GENERATION_TICKS), "empty shape");
        assertThrows(IllegalArgumentException.class, () ->
                new SimulationParameters(new int[]{100, 0}, 0L, 0L, 10, 1, 1, 1, 1, 0.1, GENERATION_TICKS), "zero dimension");
        assertThrows(IllegalArgumentException.class, () ->
                new SimulationParameters(shape, 9_999L, 1L, 10, 1, 1, 1, 1, 0.1, GENERATION_TICKS), "totalCells off the shape");
        assertThrows(IllegalArgumentException.class, () ->
                new SimulationParameters(new int[]{65536, 65536, 65536, 65536}, 0L, 0L, 10, 1, 1, 1, 1, 0.1, GENERATION_TICKS),
                "a cell product that overflows long is rejected instead of wrapping to zero");
        assertThrows(IllegalArgumentException.class, () ->
                new SimulationParameters(new int[]{65536, 65536}, 4_294_967_296L, 1L, 10, 1, 1, 1, 1, 0.1, GENERATION_TICKS),
                "more cells than an environment can index are rejected, so no estimate can overflow");
        assertThrows(IllegalArgumentException.class, () ->
                new SimulationParameters(shape, 10_000L, 1L, -1, 1, 1, 1, 1, 0.1, GENERATION_TICKS), "negative maxOrganisms");
        assertThrows(IllegalArgumentException.class, () ->
                new SimulationParameters(shape, 10_000L, 1L, 10, 0, 1, 1, 1, 0.1, GENERATION_TICKS), "samplingInterval 0");
        assertThrows(IllegalArgumentException.class, () ->
                new SimulationParameters(shape, 10_000L, 1L, 10, 1, 0, 1, 1, 0.1, GENERATION_TICKS), "accumulatedDeltaInterval 0");
        assertThrows(IllegalArgumentException.class, () ->
                new SimulationParameters(shape, 10_000L, 1L, 10, 1, 1, 0, 1, 0.1, GENERATION_TICKS), "snapshotInterval 0");
        assertThrows(IllegalArgumentException.class, () ->
                new SimulationParameters(shape, 10_000L, 1L, 10, 1, 1, 1, 0, 0.1, GENERATION_TICKS), "chunkInterval 0");
        assertThrows(IllegalArgumentException.class, () ->
                new SimulationParameters(shape, 10_000L, 1L, 10, 1, Integer.MAX_VALUE, 2, 1, 0.1, GENERATION_TICKS),
                "intervals whose product overflows the ticks per chunk");
        assertThrows(IllegalArgumentException.class, () ->
                new SimulationParameters(shape, 10_000L, 1L, 10, 1, 1, 1, 1, 1.5, GENERATION_TICKS), "ratio above 1");
        assertThrows(IllegalArgumentException.class, () ->
                new SimulationParameters(shape, 10_000L, 1L, 10, 1, 1, 1, 1, Double.NaN, GENERATION_TICKS), "ratio NaN");
        assertThrows(IllegalArgumentException.class, () ->
                new SimulationParameters(shape, 10_000L, 1L, 10, 1, 1, 1, 1, 0.1, 0), "estimatedGenerationTicks 0");
        assertDoesNotThrow(() ->
                new SimulationParameters(shape, 10_000L, 0L, 0, 1, 1, 1, 1, 0.0, 1), "the lower bounds are valid");
    }

    @Test
    void theOrganismsBornInASpanAreOnePopulationForEveryGenerationItCovers() {
        SimulationParameters params = new SimulationParameters(
                new int[]{100, 100}, 10_000L, 10_000L, 1000, 1, 1, 1, 1, 0.1, 100);

        assertEquals(1000, params.maxOrganismsBornIn(1), "a span shorter than a generation holds one population");
        assertEquals(1000, params.maxOrganismsBornIn(100));
        assertEquals(2000, params.maxOrganismsBornIn(101));
        assertEquals(3000, params.maxOrganismsBornIn(300));
    }

    @Test
    void chunkEstimates_failInsteadOfWrappingWhenAChunkIsAbsurdlyLong() {
        // A world of two billion cells and a chunk of two billion samples: the bytes of one chunk
        // exceed a long, and every chunk estimate must say so rather than return a wrapped number
        SimulationParameters params = new SimulationParameters(
                new int[]{32768, 65504}, 32768L * 65504L, 32768L * 65504L, 10, 1, 1, 1, Integer.MAX_VALUE, 0.1, GENERATION_TICKS);
        assertThrows(ArithmeticException.class, params::estimateBytesPerChunk);
        assertThrows(ArithmeticException.class, params::estimateSerializedBytesPerChunk);
        assertThrows(ArithmeticException.class, params::estimateCompressionRatio);
    }

    @Test
    void withCellOccupancy_rejectsAnOccupancyOutsideTheUnitInterval() {
        SimulationParameters params = SimulationParameters.of(new int[]{100, 100}, 10);
        assertThrows(IllegalArgumentException.class, () -> params.withCellOccupancy(-0.1));
        assertThrows(IllegalArgumentException.class, () -> params.withCellOccupancy(1.1));
        assertThrows(IllegalArgumentException.class, () -> params.withCellOccupancy(Double.NaN));
    }

    @Test
    void withCellOccupancy_staysWithinTheWorld() {
        SimulationParameters params = SimulationParameters.of(new int[]{100, 100}, 10);
        assertEquals(10_000L, params.withCellOccupancy(1.0).occupiedCells());
        assertEquals(1L, params.withCellOccupancy(0.0).occupiedCells(), "at least one cell is always estimated");
        assertTrue(params.toString().contains("occupiedCells=10000"));
    }
}
