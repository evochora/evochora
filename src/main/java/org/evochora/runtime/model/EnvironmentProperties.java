package org.evochora.runtime.model;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Represents the properties of a simulation environment without the full grid data.
 * This class provides coordinate calculations and world properties that can be shared
 * between the Runtime and DebugIndexer without duplicating the coordinate logic.
 */
public class EnvironmentProperties {
    private final int[] worldShape;
    private final boolean isToroidal;
    private final int[] strides;
    private final long totalCells;
    
    /**
     * Creates new environment properties.
     * 
     * @param worldShape The dimensions of the world (e.g., [100, 100] for 2D)
     * @param isToroidal Whether the world wraps around at edges
     */
    @JsonCreator
    public EnvironmentProperties(@JsonProperty("worldShape") int[] worldShape, @JsonProperty("isToroidal") boolean isToroidal) {
        this.worldShape = worldShape.clone();
        this.isToroidal = isToroidal;
        this.strides = calculateStrides();
        
        // Calculate total cells (product of all dimensions)
        // Uses long to support worlds larger than 46k x 46k (> 2.1 billion cells)
        long cells = 1L;
        for (int dim : worldShape) {
            cells *= dim;
        }
        this.totalCells = cells;
    }
    
    /**
     * Gets the world shape/dimensions.
     * 
     * @return A copy of the world shape array
     */
    @JsonProperty("worldShape")
    public int[] getWorldShape() {
        return worldShape.clone();
    }
    
    /**
     * Checks if the world is toroidal (wraps around at edges).
     * 
     * @return true if toroidal, false otherwise
     */
    @JsonProperty("isToroidal")
    public boolean isToroidal() {
        return isToroidal;
    }
    
    /**
     * Steps one coordinate one cell along its axis, around the world edge, without allocating.
     * <p>
     * Meant for a walk that moves one coordinate of a reusable position array at a time. The step
     * wraps at the world edge in a toroidal and in a bounded world alike, so that the result always
     * names a cell of the world, unlike {@link #getNextPosition} and {@link #getTargetCoordinate},
     * which wrap only in a toroidal world; a walk that must end at the edge of a bounded world
     * checks for it itself.
     *
     * @param pos The coordinate along the axis, within the world.
     * @param axis The dimension the step runs along.
     * @param delta The step, {@code +1} or {@code -1}.
     * @return The next coordinate along that axis.
     */
    public int stepAlongAxis(int pos, int axis, int delta) {
        int next = pos + delta;
        if (next >= worldShape[axis]) {
            return next - worldShape[axis];
        }
        if (next < 0) {
            return next + worldShape[axis];
        }
        return next;
    }

    /**
     * Calculates the next position based on current position and direction vector.
     * This is the core coordinate calculation logic used by both Runtime and DebugIndexer.
     * 
     * @param currentPos The current coordinate position
     * @param directionVector The direction vector to apply
     * @return The next coordinate position
     */
    public int[] getNextPosition(int[] currentPos, int[] directionVector) {
        int[] nextPos = new int[currentPos.length];
        for (int i = 0; i < currentPos.length; i++) {
            nextPos[i] = currentPos[i] + directionVector[i];
        }
        
        if (isToroidal) {
            wrapIntoWorld(nextPos);
        }
        return nextPos;
    }
    
    /**
     * Wraps a position into a toroidal world, component by component, in the array it is given.
     * <p>
     * The callers hand in the array they have just created for their result, so the wrapped
     * position needs no array of its own and no argument of theirs is written into.
     * 
     * @param pos The position to wrap; holds the wrapped position afterwards
     */
    private void wrapIntoWorld(int[] pos) {
        for (int i = 0; i < pos.length; i++) {
            int wrapped = pos[i] % worldShape[i];
            if (wrapped < 0) {
                wrapped += worldShape[i];
            }
            pos[i] = wrapped;
        }
    }
    
    /**
     * Calculates a target coordinate by adding a vector to a starting position.
     * 
     * @param startPos The starting coordinate
     * @param vector The vector to add
     * @return The target coordinate
     */
    public int[] getTargetCoordinate(int[] startPos, int[] vector) {
        int[] targetPos = new int[startPos.length];
        for (int i = 0; i < startPos.length; i++) {
            targetPos[i] = startPos[i] + vector[i];
        }
        
        if (isToroidal) {
            wrapIntoWorld(targetPos);
        }
        return targetPos;
    }

    /**
     * Calculates the vector leading from one coordinate to another.
     * <p>
     * This is the inverse of {@link #getTargetCoordinate(int[], int[])}: applying the returned
     * vector to {@code from} yields {@code to}.
     * <p>
     * On a toroidal world two positions are connected by infinitely many vectors, one per number
     * of wraps. This method returns the shortest of them, component by component through
     * {@link #relativeOffset(int, int, int, boolean)}. Without that normalization a position a few
     * cells before the origin would be reported as nearly a full world away.
     * <p>
     * That is the rule the genome hash places its molecules by, and it is shared so that a body
     * this method describes and a hash computed over the same cells agree on where those cells
     * sit; for a body spanning exactly half an even world the two halves are equidistant, and both
     * resolve it to the positive one.
     *
     * @param from The starting coordinate, one component per dimension and inside the world's
     *             bounds
     * @param to The coordinate to reach, one component per dimension and inside the world's bounds
     * @return The vector from {@code from} to {@code to}, shortest across the wrap on a torus
     * @throws IllegalArgumentException if a coordinate does not have one component per dimension
     */
    public int[] getRelativeVector(int[] from, int[] to) {
        if (from.length != worldShape.length || to.length != worldShape.length) {
            throw new IllegalArgumentException("A position in a " + worldShape.length
                + "-dimensional environment has " + worldShape.length + " coordinates, but got "
                + from.length + " and " + to.length);
        }

        int[] relative = new int[from.length];
        for (int i = 0; i < from.length; i++) {
            relative[i] = relativeOffset(to[i], from[i], worldShape[i], isToroidal);
        }
        return relative;
    }

    /**
     * Offset of one coordinate component from an origin along the shortest path around the world.
     * <p>
     * This is the rule {@link GenomeHasher#computeGenomeHash} places its molecules by: on a torus
     * the difference is pulled into {@code [-size/2, +size/2]}, and for an even size the two
     * equidistant halves {@code -size/2} and {@code +size/2} are canonicalized to the positive
     * one, so the offset does not depend on which way around the world the body happens to wrap.
     * On a world that does not wrap the difference is returned as it is.
     * <p>
     * The rule is stated once here because an offset computed by it is comparable with the
     * positions the genome hash was built from; a rule with the opposite tie-break would place a
     * body spanning exactly half the world on the other side of its origin. Everything that
     * reports a position relative to an organism goes through it, {@link #getRelativeVector}
     * included.
     * <p>
     * Both components are expected inside the world's bounds, as every coordinate the environment
     * hands out is; the wrap is corrected by one world size, which is what a difference of two
     * such components can be off by.
     *
     * @param absolute the coordinate component to place, inside {@code [0, size)}
     * @param origin the coordinate component to place it against, inside {@code [0, size)}
     * @param size the size of that dimension, at least 1
     * @param isToroidal whether the world wraps in that dimension
     * @return the offset from {@code origin} to {@code absolute}
     */
    public static int relativeOffset(int absolute, int origin, int size, boolean isToroidal) {
        int diff = absolute - origin;
        if (!isToroidal) {
            return diff;
        }
        if (diff > size / 2) {
            diff -= size;
        } else if (diff < -(size / 2)) {
            diff += size;
        }
        if (size % 2 == 0 && diff == -(size / 2)) {
            diff = size / 2;
        }
        return diff;
    }

    /**
     * Calculates strides for flat index conversion.
     * <p>
     * Row-major order: stride[i] = product of all dimensions to the right of i.
     * Example: [100, 200, 50] → strides = [10000, 50, 1]
     * <p>
     * Called once during construction for eager initialization.
     *
     * @return Strides array
     */
    private int[] calculateStrides() {
        int[] s = new int[worldShape.length];
        int stride = 1;
        for (int i = worldShape.length - 1; i >= 0; i--) {
            s[i] = stride;
            stride *= worldShape[i];
        }
        return s;
    }
    
    /**
     * Converts a flat index to coordinates.
     * <p>
     * This is the inverse operation of the linearization used by Environment:
     * flatIndex = coord[0]*strides[0] + coord[1]*strides[1] + ...
     * <p>
     * Uses row-major order with strides calculated as: stride[i] = product of dimensions[i+1..n]
     * <p>
     * <strong>Performance:</strong> Strides are eagerly initialized in constructor for O(1) conversion.
     * <p>
     * <strong>Thread Safety:</strong> This method is thread-safe because strides is final and immutable.
     *
     * @param flatIndex The flat index to convert (must be non-negative)
     * @return Coordinate array with same length as worldShape
     * @throws IllegalArgumentException if flatIndex is negative
     */
    public int[] flatIndexToCoordinates(int flatIndex) {
        if (flatIndex < 0) {
            throw new IllegalArgumentException("Flat index must be non-negative: " + flatIndex);
        }
        
        int[] coord = new int[worldShape.length];
        int remaining = flatIndex;
        
        for (int i = 0; i < worldShape.length; i++) {
            coord[i] = remaining / strides[i];
            remaining %= strides[i];
        }
        
        return coord;
    }
    
    /**
     * Converts a flat index to N-dimensional coordinates, reusing an existing array.
     * <p>
     * This method is optimized for hot paths where allocations must be minimized.
     * Instead of allocating a new array, it writes coordinates into the provided array.
     * <p>
     * <strong>Use Case:</strong> Filtering large datasets where the same coordinate array
     * can be reused for millions of conversions (e.g., HTTP API viewport filtering).
     * <p>
     * <strong>Thread Safety:</strong> This method is thread-safe for reading, but the
     * caller must ensure exclusive access to the {@code outCoord} array during the call.
     *
     * @param flatIndex The flat index to convert (must be non-negative)
     * @param outCoord Output array to write coordinates into (must have length == worldShape.length)
     * @throws IllegalArgumentException if flatIndex is negative or outCoord has wrong length
     */
    public void flatIndexToCoordinates(int flatIndex, int[] outCoord) {
        if (flatIndex < 0) {
            throw new IllegalArgumentException("Flat index must be non-negative: " + flatIndex);
        }
        if (outCoord.length != worldShape.length) {
            throw new IllegalArgumentException(
                "Output coordinate array length (" + outCoord.length + 
                ") must match the dimensions of the shape (" + worldShape.length + ")");
        }
        
        int remaining = flatIndex;
        
        for (int i = 0; i < worldShape.length; i++) {
            outCoord[i] = remaining / strides[i];
            remaining %= strides[i];
        }
    }
    
    /**
     * Converts N-dimensional coordinates to a flat index.
     * <p>
     * Computes: coord[0]*strides[0] + coord[1]*strides[1] + ...
     *
     * @param coord The coordinate array (must have length == worldShape.length)
     * @return The flat index
     */
    public int toFlatIndex(int[] coord) {
        int flatIndex = 0;
        for (int i = 0; i < coord.length; i++) {
            flatIndex += coord[i] * strides[i];
        }
        return flatIndex;
    }

    /**
     * Gets the number of dimensions.
     *
     * @return Number of dimensions
     */
    public int getDimensions() {
        return worldShape.length;
    }

    /**
     * Gets the flat-index stride for a specific dimension.
     * <p>
     * The stride is the change in flat index when advancing by 1 in this dimension.
     * For a 3D world with shape [W, H, D], strides are [H*D, D, 1].
     *
     * @param dimension The dimension index (0-based)
     * @return The stride for the given dimension
     */
    public int getStride(int dimension) {
        return strides[dimension];
    }

    /**
     * Gets the size of a specific dimension.
     *
     * @param dimension The dimension index (0-based)
     * @return The size of the given dimension
     */
    public int getDimensionSize(int dimension) {
        return worldShape[dimension];
    }
    
    /**
     * Gets the total number of cells in the environment.
     * <p>
     * This is the product of all dimensions in the world shape.
     * For example, a 100x100 environment has 10,000 total cells.
     * <p>
     * <strong>Use Case:</strong> Pre-allocating buffers for serialization
     * (e.g., FlatBuffers builder initial size estimation).
     *
     * @return Total number of cells (long to support large worlds > 2.1 billion cells)
     */
    public long getTotalCells() {
        return totalCells;
    }
}
