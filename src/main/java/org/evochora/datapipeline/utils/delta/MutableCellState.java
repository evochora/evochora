package org.evochora.datapipeline.utils.delta;

import org.evochora.datapipeline.api.contracts.CellDataColumns;
import org.evochora.datapipeline.api.delta.ICellStateSource;

/**
 * Mutable container for incremental environment reconstruction from deltas.
 * <p>
 * This class maintains the current state of all cells and allows applying deltas
 * sequentially to reconstruct the environment at any tick within a chunk.
 * <p>
 * <strong>Implementation:</strong> Uses arrays (not Maps) for optimal performance
 * and memory efficiency at high occupancy. At 100M cells with 100% occupancy:
 * <ul>
 *   <li>Array: 800MB (8 bytes per cell)</li>
 *   <li>Map: 4GB (40 bytes per entry with HashMap overhead)</li>
 * </ul>
 * <p>
 * <strong>Multithreading Consideration:</strong> Array-based storage is preferred
 * for future multithreading support, where thread-local states can be efficiently
 * merged using BitSet-tracked changes.
 * <p>
 * <strong>Thread Safety:</strong> This class is NOT thread-safe. It is designed
 * for single-threaded sequential processing (e.g., video rendering, chunk decompression).
 * <p>
 * <strong>Usage:</strong>
 * <pre>{@code
 * // Initialize from snapshot
 * MutableCellState state = new MutableCellState(totalCells);
 * state.applySnapshot(snapshotCells);
 * 
 * // Apply deltas sequentially
 * for (TickDelta delta : deltas) {
 *     state.applyDelta(delta.getChangedCells());
 * }
 * 
 * // Read current state
 * int moleculeData = state.getMoleculeData(flatIndex);
 * }</pre>
 *
 * @see DeltaCodec
 */
public class MutableCellState implements ICellStateSource {
    
    private final int totalCells;
    private final int[] moleculeData;
    private final int[] ownerIds;
    
    /**
     * Creates a new mutable cell state for the given environment size.
     * <p>
     * All cells are initialized to empty (moleculeData = 0, ownerId = 0).
     *
     * @param totalCells total number of cells in the environment (product of all dimensions)
     * @throws IllegalArgumentException if totalCells is not positive
     */
    public MutableCellState(int totalCells) {
        if (totalCells <= 0) {
            throw new IllegalArgumentException("totalCells must be positive, got: " + totalCells);
        }
        this.totalCells = totalCells;
        this.moleculeData = new int[totalCells];
        this.ownerIds = new int[totalCells];
    }
    
    /**
     * Applies a snapshot (complete state) to this mutable state.
     * <p>
     * This clears any existing state and sets all cells from the snapshot.
     *
     * @param snapshot the complete cell data from a TickData snapshot
     */
    public void applySnapshot(CellDataColumns snapshot) {
        // Clear existing state
        java.util.Arrays.fill(moleculeData, 0);
        java.util.Arrays.fill(ownerIds, 0);
        
        // Apply all cells from snapshot
        int count = snapshot.getFlatIndicesCount();
        for (int i = 0; i < count; i++) {
            int flatIndex = snapshot.getFlatIndices(i);
            if (flatIndex >= 0 && flatIndex < totalCells) {
                moleculeData[flatIndex] = snapshot.getMoleculeData(i);
                ownerIds[flatIndex] = snapshot.getOwnerIds(i);
            }
        }
    }
    
    /**
     * Applies a delta (changes only) to this mutable state.
     * <p>
     * For each cell in the delta:
     * <ul>
     *   <li>If moleculeData is 0: cell is cleared (emptied)</li>
     *   <li>If moleculeData is non-zero: cell is set/updated</li>
     * </ul>
     *
     * @param delta the changed cells from a TickDelta
     */
    public void applyDelta(CellDataColumns delta) {
        int count = delta.getFlatIndicesCount();
        for (int i = 0; i < count; i++) {
            int flatIndex = delta.getFlatIndices(i);
            if (flatIndex >= 0 && flatIndex < totalCells) {
                // Always read both moleculeData and ownerId from the delta.
                // This ensures backward compatibility and correct handling of any data.
                moleculeData[flatIndex] = delta.getMoleculeData(i);
                ownerIds[flatIndex] = delta.getOwnerIds(i);
            }
        }
    }
    
    /**
     * Gets the molecule data at the given flat index.
     *
     * @param flatIndex the flat index of the cell
     * @return the packed molecule data (0 if empty)
     * @throws IndexOutOfBoundsException if flatIndex is out of range
     */
    public int getMoleculeData(int flatIndex) {
        return moleculeData[flatIndex];
    }
    
    /**
     * Gets the owner ID at the given flat index.
     *
     * @param flatIndex the flat index of the cell
     * @return the owner ID (0 if unowned or empty)
     * @throws IndexOutOfBoundsException if flatIndex is out of range
     */
    public int getOwnerId(int flatIndex) {
        return ownerIds[flatIndex];
    }
    
    /**
     * Checks whether a cell is occupied, that is, whether it holds molecule data, an owner, or both.
     * <p>
     * The two are meant to agree: CODE:0 is the empty cell and carries no owner, and every place
     * that writes the environment keeps it that way. Nothing enforces that centrally, so both
     * fields are tested — a cell that ends up with an owner but no molecule is then reported as
     * occupied rather than passing for empty.
     *
     * @param flatIndex the flat index of the cell
     * @return true if the cell holds molecule data or an owner
     * @throws IndexOutOfBoundsException if flatIndex is out of range
     */
    public boolean isOccupied(int flatIndex) {
        return moleculeData[flatIndex] != 0 || ownerIds[flatIndex] != 0;
    }
    
    /**
     * Returns the total number of cells in this state.
     *
     * @return the total cell count
     */
    @Override
    public int getTotalCells() {
        return totalCells;
    }
    
    /**
     * Resets all cells to empty state.
     * <p>
     * This allows reusing the same MutableCellState instance for multiple
     * decompression operations, avoiding GC pressure from repeated allocations.
     * <p>
     * After calling reset(), the state is equivalent to a freshly constructed instance.
     */
    public void reset() {
        java.util.Arrays.fill(moleculeData, 0);
        java.util.Arrays.fill(ownerIds, 0);
    }
    
    /**
     * Counts the number of occupied cells.
     * <p>
     * Occupancy is decided as in {@link #isOccupied(int)}: molecule data, an owner, or both.
     * <p>
     * Note: This is O(totalCells) - use sparingly.
     *
     * @return the number of occupied cells
     */
    public int countOccupied() {
        int count = 0;
        for (int i = 0; i < totalCells; i++) {
            if (moleculeData[i] != 0 || ownerIds[i] != 0) {
                count++;
            }
        }
        return count;
    }
    
    /**
     * {@inheritDoc}
     * <p>
     * Walks the whole grid once and reports the cells that are occupied. Callers that only read
     * the cells should prefer this over {@link #toCellDataColumns()}, which walks the same grid
     * but also builds a protobuf message out of it.
     */
    @Override
    public void forEachOccupiedCell(CellVisitor visitor) {
        for (int i = 0; i < totalCells; i++) {
            int molecule = moleculeData[i];
            int owner = ownerIds[i];
            if (molecule != 0 || owner != 0) {
                visitor.visit(i, molecule, owner);
            }
        }
    }

    /**
     * Packs the occupied cells into a {@link CellDataColumns} message.
     * <p>
     * A cell counts as occupied if it holds molecule data, an owner, or both; empty cells are left
     * out, so the message grows with the occupancy and not with the size of the grid. The three
     * lists of the message are parallel and ordered by ascending flat index.
     * <p>
     * The whole grid is walked on every call and a fresh message is built from it, while the state
     * itself is left unchanged. The walk yields the CPU every 100,000 cells so that a large
     * environment does not monopolise its thread. Callers that only read the cells should use
     * {@link #forEachOccupiedCell(ICellStateSource.CellVisitor)}, which walks the same grid without
     * building the message.
     *
     * @return the occupied cells as columns; empty if no cell is occupied
     */
    public CellDataColumns toCellDataColumns() {
        CellDataColumns.Builder builder = CellDataColumns.newBuilder();
        for (int i = 0; i < totalCells; i++) {
            // Occupancy is decided as in isOccupied: molecule data, an owner, or both. A cell
            // with an owner but no molecule is not expected, and is written out rather than
            // dropped, so that it does not disappear from the data unnoticed.
            if (moleculeData[i] != 0 || ownerIds[i] != 0) {
                builder.addFlatIndices(i);
                builder.addMoleculeData(moleculeData[i]);
                builder.addOwnerIds(ownerIds[i]);
            }
            // Yield periodically to prevent system freezing during large environment scans
            if (i % 100_000 == 0 && i > 0) {
                Thread.yield();
            }
        }
        return builder.build();
    }
}
