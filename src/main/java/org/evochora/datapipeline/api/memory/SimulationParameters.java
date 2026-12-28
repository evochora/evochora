package org.evochora.datapipeline.api.memory;

import org.evochora.runtime.isa.RegisterBank;

/**
 * Parameters needed for memory estimation across all pipeline components.
 * <p>
 * The world and the recording intervals are those of the run; how many organisms live, how many
 * cells are occupied and change, and how large an organism's stacks grow are the
 * {@link EstimateAssumptions} of the simulation engine's settings. Every size derives from them:
 * <ul>
 *   <li>a recorded cell is three int columns, on the heap in lists that grow by half when full,
 *       serialized as three varints of which the molecule may take the width of a negative int</li>
 *   <li>a recorded organism ({@code OrganismState}) is priced piece by piece: its fixed part, a
 *       register value for every register of every bank (with a vector where the bank holds
 *       vectors), and per assumed call frame, persistent-state snapshot and stack entry the size
 *       of that piece. On the heap the pieces are those of the running JVM's
 *       {@link ObjectLayout}; serialized they are the widest the protobuf wire format writes</li>
 *   <li>a chunk is one snapshot and the deltas the encoder writes after it: every
 *       {@code accumulatedDeltaInterval}-th sample an accumulated delta that carries the changes
 *       since the snapshot, every other sample an incremental delta that carries the changes since
 *       the sample before. The changes are those of the assumed organisms over the ticks a delta
 *       covers, never more than the occupied cells</li>
 * </ul>
 * <p>
 * <strong>Usage:</strong> Created by the simulation engine and passed to all
 * {@link IMemoryEstimatable} components for estimation.
 *
 * @param environmentShape The environment dimensions (e.g., [800, 600] for 2D, [100, 100, 50] for 3D).
 * @param samplingInterval Ticks between samples.
 * @param accumulatedDeltaInterval Samples between accumulated deltas.
 * @param snapshotInterval Accumulated deltas between snapshots.
 * @param chunkInterval Snapshots per chunk.
 * @param assumptions What the estimate assumes about organisms, occupancy and changes.
 * @param objectLayout The object layout the heap sizes of a recorded organism are taken from.
 * @param birthHandlers The birth handlers among the plugins of the simulation.
 */
public record SimulationParameters(
    int[] environmentShape,
    int samplingInterval,
    int accumulatedDeltaInterval,
    int snapshotInterval,
    int chunkInterval,
    EstimateAssumptions assumptions,
    ObjectLayout objectLayout,
    int birthHandlers
) {

    /**
     * Rejects parameters an estimate cannot be built on: a world without cells or with more cells
     * than an environment can index, or intervals that would divide by zero or whose chunk does not
     * fit an int. Every estimate derives from these values, so a wrong one here would be wrong
     * everywhere without any later step noticing.
     */
    public SimulationParameters {
        if (environmentShape == null || environmentShape.length == 0) {
            throw new IllegalArgumentException("environmentShape must have at least one dimension");
        }
        if (assumptions == null) {
            throw new IllegalArgumentException("assumptions must not be null");
        }
        if (objectLayout == null) {
            throw new IllegalArgumentException("objectLayout must not be null");
        }
        if (birthHandlers < 0) {
            throw new IllegalArgumentException("birthHandlers must be >= 0, got " + birthHandlers);
        }
        long product = 1L;
        for (int i = 0; i < environmentShape.length; i++) {
            if (environmentShape[i] < 1) {
                throw new IllegalArgumentException("environmentShape[" + i + "] must be >= 1, got " + environmentShape[i]);
            }
            try {
                product = Math.multiplyExact(product, environmentShape[i]);
            } catch (ArithmeticException overflow) {
                throw new IllegalArgumentException("environmentShape " + java.util.Arrays.toString(environmentShape)
                        + " holds more cells than a long can count", overflow);
            }
        }
        if (product > Integer.MAX_VALUE) {
            // The environment indexes its cells with an int; the per-tick estimates, a cell count
            // times a few hundred bytes, therefore fit a long, and the per-chunk estimates
            // (estimateBytesPerChunk, estimateSerializedBytesPerChunk) check their own arithmetic
            throw new IllegalArgumentException("the world must not have more than " + Integer.MAX_VALUE
                    + " cells, the most an environment can index, got " + product);
        }
        requireAtLeastOne("samplingInterval", samplingInterval);
        requireAtLeastOne("accumulatedDeltaInterval", accumulatedDeltaInterval);
        requireAtLeastOne("snapshotInterval", snapshotInterval);
        requireAtLeastOne("chunkInterval", chunkInterval);
        try {
            // The ticks a chunk spans are the largest product the intervals form; it must fit an int
            Math.multiplyExact(Math.multiplyExact(Math.multiplyExact(samplingInterval, accumulatedDeltaInterval),
                    snapshotInterval), chunkInterval);
        } catch (ArithmeticException overflow) {
            throw new IllegalArgumentException("samplingInterval x accumulatedDeltaInterval x snapshotInterval"
                    + " x chunkInterval must not exceed " + Integer.MAX_VALUE + " ticks per chunk, got "
                    + samplingInterval + " x " + accumulatedDeltaInterval + " x " + snapshotInterval + " x " + chunkInterval,
                    overflow);
        }
    }

    private static void requireAtLeastOne(String name, int value) {
        if (value < 1) {
            throw new IllegalArgumentException(name + " must be >= 1, got " + value);
        }
    }

    // ========================================================================
    // Sizes of the pieces of a recording
    // ========================================================================

    /**
     * Heap bytes of one recorded cell: three int columns whose lists grow by half when full.
     */
    public static final int BYTES_PER_CELL = 18;

    /**
     * Serialized bytes of one recorded cell: the flat index and the owner as varints of a
     * non-negative int, the molecule as the varint of an int that is negative when its highest
     * marker bit is set.
     */
    public static final int SERIALIZED_BYTES_PER_CELL = 20;

    /**
     * Overhead bytes for TickData wrapper (excluding cells and organisms).
     * <p>
     * Includes: simulation_run_id (String), tick_number, capture_time_ms,
     * rng_state (bytes), strategy_states (list), total_organisms_created.
     */
    public static final int TICKDATA_WRAPPER_OVERHEAD = 500;

    /**
     * Serialized TickData wrapper overhead in protobuf wire format, dominated by the state of the
     * random number generator and the plugin states.
     */
    public static final int SERIALIZED_TICKDATA_WRAPPER_OVERHEAD = 3000;

    /**
     * Serialized bytes of a register value holding a scalar: field tag and length, the tag of the
     * scalar and the scalar as the varint of a possibly negative int.
     */
    public static final int SERIALIZED_SCALAR_REGISTER_VALUE = 13;

    /**
     * Serialized bytes of a vector of two components as a field or a list entry: field tag and
     * length, the tag and length of the packed components, and two components as varints of
     * possibly negative ints.
     */
    public static final int SERIALIZED_VECTOR = 24;

    /** Serialized bytes of a register value holding a vector: field tag and length and the vector. */
    public static final int SERIALIZED_VECTOR_REGISTER_VALUE = 2 + SERIALIZED_VECTOR;

    /**
     * Serialized bytes of a call frame without the registers it saved: field tag and length, the
     * label hash and the return and call addresses.
     */
    public static final int SERIALIZED_CALL_FRAME = 3 + 11 + 2 * SERIALIZED_VECTOR;

    /**
     * Serialized bytes of the persistent-state snapshot of one procedure without its registers:
     * field tag and length and the label hash.
     */
    public static final int SERIALIZED_PERSISTENT_SNAPSHOT = 3 + 11;

    /**
     * Serialized bytes of a recorded organism without its registers, stacks and persistent-state
     * snapshots: its scalar fields at their widest, its single vectors, its data pointers, the
     * program ID and a failure reason, the arguments and register values of the instruction it
     * executed and of the next one, and its own field tag and length in the list of organisms.
     */
    public static final int SERIALIZED_ORGANISM_STATE = 1_000;

    // ========================================================================
    // Default Values for Delta Compression
    // ========================================================================

    /** Default sampling interval (every tick). */
    public static final int DEFAULT_SAMPLING_INTERVAL = 1;

    /** Default accumulated delta interval (every 5 samples). */
    public static final int DEFAULT_ACCUMULATED_DELTA_INTERVAL = 5;

    /** Default snapshot interval (every 10 accumulated deltas). */
    public static final int DEFAULT_SNAPSHOT_INTERVAL = 10;

    /** Default chunk interval (1 snapshot per chunk = 50 ticks/chunk). */
    public static final int DEFAULT_CHUNK_INTERVAL = 1;

    // ========================================================================
    // The world and its population
    // ========================================================================

    /**
     * Returns the cells of the world, the product of its shape, independent of occupancy.
     *
     * @return the cells of the world
     */
    public long totalCells() {
        long cells = 1L;
        for (int dimension : environmentShape) {
            cells *= dimension;
        }
        return cells;
    }

    /**
     * Returns the cells expected to hold a molecule or an owner: the world's cells times the
     * assumed occupancy, rounded up.
     *
     * @return the occupied cells, at most {@link #totalCells()}
     */
    public long occupiedCells() {
        return Math.min(totalCells(), (long) Math.ceil(totalCells() * assumptions.cellOccupancy()));
    }

    /**
     * Returns the most organisms assumed to live at once: the world's cells times the organism
     * density factor, at least one.
     *
     * @return the assumed number of organisms
     */
    public int maxOrganisms() {
        return Math.max(1, (int) (totalCells() * assumptions.organismDensityFactor()));
    }

    /**
     * Returns the fewest ticks in which a population is assumed to replace itself.
     *
     * @return the assumed generation time in ticks
     */
    public long estimatedGenerationTicks() {
        return assumptions.generationTicks();
    }

    /**
     * Returns the worst-case organisms per tick, the assumed number of organisms.
     *
     * @return {@link #maxOrganisms()}
     */
    public int worstCaseOrganismsPerTick() {
        return maxOrganisms();
    }

    /**
     * Returns the most organisms that come into being in a span of ticks.
     * <p>
     * A population of {@link #maxOrganisms()} is assumed to replace itself at most once in
     * {@link #estimatedGenerationTicks()}, so the span holds one population for every replacement
     * it allows, and at least one.
     *
     * @param ticks Consecutive simulation ticks
     * @return {@code maxOrganisms × max(1, ceil(ticks / estimatedGenerationTicks))}
     * @throws ArithmeticException if the product exceeds a long
     */
    public long maxOrganismsBornIn(long ticks) {
        long replacements = Math.max(1, Math.ceilDiv(ticks, estimatedGenerationTicks()));
        return Math.multiplyExact((long) maxOrganisms(), replacements);
    }

    // ========================================================================
    // One recorded organism
    // ========================================================================

    /**
     * Returns the heap bytes of one recorded organism under {@link #objectLayout()} and the
     * assumed averages of its call frames, persistent-state snapshots and stacks.
     *
     * @return the heap bytes of an {@code OrganismState}, rounded up
     */
    public long organismBytes() {
        ObjectLayout layout = objectLayout;
        return organismBytes(layout.organismStateBytes(), layout.scalarRegisterValueBytes(),
                layout.vectorRegisterValueBytes(), layout.callFrameBytes(), layout.persistentSnapshotBytes(),
                layout.vectorBytes());
    }

    /**
     * Returns the serialized bytes of one recorded organism, the same pieces as
     * {@link #organismBytes()} at their widest in the protobuf wire format.
     *
     * @return the serialized bytes of an {@code OrganismState}, rounded up
     */
    public long serializedOrganismBytes() {
        return organismBytes(SERIALIZED_ORGANISM_STATE, SERIALIZED_SCALAR_REGISTER_VALUE,
                SERIALIZED_VECTOR_REGISTER_VALUE, SERIALIZED_CALL_FRAME, SERIALIZED_PERSISTENT_SNAPSHOT,
                SERIALIZED_VECTOR);
    }

    private long organismBytes(int fixedBytes, int scalarValueBytes, int vectorValueBytes,
                               int callFrameBytes, int persistentSnapshotBytes, int vectorBytes) {
        double bytes = fixedBytes
            + registerBytes(null, scalarValueBytes, vectorValueBytes)
            + assumptions.avgCallStackDepth()
                * (callFrameBytes + registerBytes(RegisterBank.CallBehavior.STACK_SAVED, scalarValueBytes, vectorValueBytes))
            + assumptions.avgPersistentStateProcedures()
                * (persistentSnapshotBytes + registerBytes(RegisterBank.CallBehavior.PERSISTENT, scalarValueBytes, vectorValueBytes))
            // A data stack entry may hold a vector
            + assumptions.avgDataStackDepth() * vectorValueBytes
            + assumptions.avgLocationStackDepth() * vectorBytes;
        return (long) Math.ceil(bytes);
    }

    /**
     * Returns the bytes of one register value for every register of the banks with the given call
     * behavior, or of every bank when it is null; a register of a bank that holds vectors is
     * counted with its vector.
     */
    private static long registerBytes(RegisterBank.CallBehavior behavior, int scalarValueBytes, int vectorValueBytes) {
        long bytes = 0;
        for (RegisterBank bank : RegisterBank.values()) {
            if (behavior == null || bank.callBehavior == behavior) {
                bytes += (long) bank.count * (bank.isLocation ? vectorValueBytes : scalarValueBytes);
            }
        }
        return bytes;
    }

    // ========================================================================
    // One recorded tick
    // ========================================================================

    /**
     * Calculates total bytes per TickData in Java heap: the occupied cells, the assumed organisms
     * and the wrapper.
     *
     * @return Estimated bytes per TickData.
     */
    public long estimateBytesPerTick() {
        return estimateEnvironmentBytesPerTick() + estimateOrganismBytesPerTick() + TICKDATA_WRAPPER_OVERHEAD;
    }

    /**
     * Calculates the heap bytes of the cells of a snapshot, every occupied cell.
     *
     * @return Estimated bytes for all occupied cells.
     */
    public long estimateEnvironmentBytesPerTick() {
        return occupiedCells() * BYTES_PER_CELL;
    }

    /**
     * Calculates the heap bytes of the organisms of one recorded tick.
     *
     * @return the assumed organisms times {@link #organismBytes()}
     */
    public long estimateOrganismBytesPerTick() {
        return maxOrganisms() * organismBytes();
    }

    /**
     * Estimates serialized bytes per TickData in protobuf wire format (snapshot).
     * <p>
     * This estimates the on-wire size of a single serialized TickData message,
     * as opposed to {@link #estimateBytesPerTick()} which estimates Java heap
     * after deserialization. Used for estimating message broker memory overhead.
     *
     * @return Estimated serialized bytes per TickData for the occupied cells.
     */
    public long estimateSerializedBytesPerTick() {
        return occupiedCells() * SERIALIZED_BYTES_PER_CELL
             + maxOrganisms() * serializedOrganismBytes()
             + SERIALIZED_TICKDATA_WRAPPER_OVERHEAD;
    }

    // ========================================================================
    // Delta Compression Calculations
    // ========================================================================

    /**
     * Calculates the number of simulation ticks covered by one chunk.
     *
     * @return {@code samplingInterval × samplesPerChunk}
     */
    public int simulationTicksPerChunk() {
        return samplingInterval * samplesPerChunk();
    }

    /**
     * Calculates the number of recorded samples per chunk: one snapshot and the deltas after it.
     * Independent of samplingInterval, which only sets how many ticks lie between two samples.
     *
     * @return {@code accumulatedDeltaInterval × snapshotInterval × chunkInterval}
     */
    public int samplesPerChunk() {
        return accumulatedDeltaInterval * snapshotInterval * chunkInterval;
    }

    /**
     * Returns the cells an incremental delta carries: the changes of the assumed organisms over
     * the ticks between two samples, at most the occupied cells.
     *
     * @return the changed cells of one incremental delta
     */
    public long changedCellsPerIncrementalDelta() {
        return changedCells(samplingInterval);
    }

    /**
     * Returns the cells an accumulated delta carries: the changes of the assumed organisms since
     * the snapshot, at most the occupied cells.
     *
     * @param samplesSinceSnapshot The samples between the chunk's snapshot and the delta
     * @return the changed cells of the accumulated delta
     */
    public long changedCellsPerAccumulatedDelta(int samplesSinceSnapshot) {
        return changedCells((long) samplesSinceSnapshot * samplingInterval);
    }

    private long changedCells(long ticks) {
        double changes = Math.ceil(maxOrganisms() * (double) ticks * assumptions.cellChangesPerOrganismTick());
        return (long) Math.min(occupiedCells(), changes);
    }

    /**
     * Returns the changed cells all deltas of a chunk carry together, as the encoder writes them.
     * The accumulated deltas grow with their distance from the snapshot until they hold every
     * occupied cell, so their sum is taken in closed form instead of delta by delta.
     *
     * @return the changed cells of all deltas of one chunk
     * @throws ArithmeticException if the cells exceed a long
     */
    public long changedCellsPerChunk() {
        int deltas = samplesPerChunk() - 1;
        long accumulated = deltas / accumulatedDeltaInterval;
        long incremental = deltas - accumulated;
        double occupied = occupiedCells();
        // The changes the j-th accumulated delta carries are j times those of one interval
        double perStep = maxOrganisms() * (double) accumulatedDeltaInterval * samplingInterval
                * assumptions.cellChangesPerOrganismTick();
        long belowCap = perStep > 0 ? (long) Math.min(accumulated, Math.floor(occupied / perStep)) : accumulated;
        double cells = incremental * (double) changedCellsPerIncrementalDelta()
            + perStep * belowCap * (belowCap + 1) / 2.0
            + (accumulated - belowCap) * occupied;
        double rounded = Math.ceil(cells);
        if (!(rounded < Long.MAX_VALUE)) {
            throw new ArithmeticException("the changed cells of a chunk exceed a long");
        }
        return (long) rounded;
    }

    /**
     * Estimates total bytes per chunk in Java heap: one snapshot and the deltas after it, each
     * delta with its changed cells, every organism and the wrapper.
     *
     * @return Estimated bytes per chunk.
     * @throws ArithmeticException if the chunk is so long that its bytes exceed a long; an
     *                             estimate that wrapped would understate the need silently
     */
    public long estimateBytesPerChunk() {
        long deltas = samplesPerChunk() - 1L;
        long perDelta = Math.addExact(estimateOrganismBytesPerTick(), TICKDATA_WRAPPER_OVERHEAD);
        return Math.addExact(estimateBytesPerTick(),
                Math.addExact(Math.multiplyExact(changedCellsPerChunk(), (long) BYTES_PER_CELL),
                              Math.multiplyExact(deltas, perDelta)));
    }

    /**
     * Estimates serialized bytes per TickDataChunk in protobuf wire format.
     * <p>
     * Mirrors {@link #estimateBytesPerChunk()} with the serialized sizes. Used by services that
     * hold serialized messages on heap (e.g., PersistenceService with Artemis).
     *
     * @return Estimated serialized bytes per chunk.
     * @throws ArithmeticException if the chunk is so long that its bytes exceed a long
     */
    public long estimateSerializedBytesPerChunk() {
        long deltas = samplesPerChunk() - 1L;
        long perDelta = Math.addExact(Math.multiplyExact((long) maxOrganisms(), serializedOrganismBytes()),
                SERIALIZED_TICKDATA_WRAPPER_OVERHEAD);
        return Math.addExact(estimateSerializedBytesPerTick(),
                Math.addExact(Math.multiplyExact(changedCellsPerChunk(), (long) SERIALIZED_BYTES_PER_CELL),
                              Math.multiplyExact(deltas, perDelta)));
    }

    // ========================================================================
    // String Representation
    // ========================================================================

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder();
        sb.append("SimulationParameters[shape=[");
        for (int i = 0; i < environmentShape.length; i++) {
            if (i > 0) sb.append("x");
            sb.append(environmentShape[i]);
        }
        sb.append("], totalCells=").append(totalCells());
        sb.append(", occupiedCells=").append(occupiedCells());
        sb.append(", maxOrganisms=").append(maxOrganisms());
        sb.append(", layout=").append(objectLayout);
        sb.append(", env=").append(formatBytes(estimateEnvironmentBytesPerTick()));
        sb.append(", org=").append(formatBytes(estimateOrganismBytesPerTick()));
        sb.append(", total=").append(formatBytes(estimateBytesPerTick())).append("/tick]");
        return sb.toString();
    }

    /**
     * Formats bytes as human-readable string (KB, MB, GB).
     *
     * @param bytes The byte count.
     * @return Formatted string.
     */
    public static String formatBytes(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        } else if (bytes < 1024 * 1024) {
            return String.format("%.1f KB", bytes / 1024.0);
        } else if (bytes < 1024 * 1024 * 1024) {
            return String.format("%.1f MB", bytes / (1024.0 * 1024));
        } else {
            return String.format("%.2f GB", bytes / (1024.0 * 1024 * 1024));
        }
    }
}
