package org.evochora.runtime.model;

import java.util.Arrays;
import java.util.Objects;

/**
 * What one plugin changed in a newborn organism, as it stood at the moment of the write.
 * <p>
 * At the write it is known exactly which cell changes, what stood there before and what stands there
 * now. Nothing downstream can reconstruct that from the result: a body diff against the parent
 * produces heuristics, and it cannot tell a plugin's write from any other change of the body. The
 * record carries the facts instead.
 * <p>
 * <strong>Absolute flat indices.</strong> {@link #cells()} holds the row-major flat index of every
 * changed cell. Consumers that want a position relative to the organism convert the index themselves,
 * with the world shape they read from the run's metadata.
 * <p>
 * <strong>Write order.</strong> The cells are listed in the order the plugin wrote them, which for
 * the plugins that walk a scan line is their walk along {@link #dv()}. The order is therefore part
 * of the observation and is never sorted away.
 * <p>
 * <strong>The plugin by its name.</strong> {@link #plugin()} is the name the simulation knows the
 * plugin by, so that two plugins of one class are told apart.
 * <p>
 * <strong>Thread Safety:</strong> Instances are immutable and safe to share.
 */
public final class MutationRecord {

    private final String plugin;
    private final int[] cells;
    private final int[] oldValues;
    private final int[] newValues;
    private final long[] params;
    private final int[] dv;

    /**
     * Creates a record from the values collected while the plugin wrote. Every array is copied, so
     * the caller may keep writing into its buffers.
     *
     * @param plugin the name of the plugin, never null
     * @param cells absolute flat indices of the changed cells, in write order, never null
     * @param oldValues the packed molecule at each cell before the write, parallel to
     *                  {@code cells}, never null
     * @param newValues the packed molecule at each cell after the write, parallel to
     *                  {@code cells}, never null
     * @param params numbers whose meaning the plugin documents, never null
     * @param dv the newborn's direction vector while the plugin ran, never null
     * @throws NullPointerException if any argument is null
     * @throws IllegalArgumentException if the three per-cell arrays differ in length
     */
    public MutationRecord(String plugin, int[] cells, int[] oldValues, int[] newValues,
                          long[] params, int[] dv) {
        if (cells.length != oldValues.length || cells.length != newValues.length) {
            throw new IllegalArgumentException("cells, oldValues and newValues describe the same "
                + "cells and must have the same length, but have " + cells.length + ", "
                + oldValues.length + " and " + newValues.length);
        }
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.cells = cells.clone();
        this.oldValues = oldValues.clone();
        this.newValues = newValues.clone();
        this.params = params.clone();
        this.dv = dv.clone();
    }

    /**
     * The name of the plugin that made the changes, by which the simulation knows it.
     *
     * @return the name of the plugin
     */
    public String plugin() {
        return plugin;
    }

    /**
     * Absolute flat indices of the changed cells, in write order.
     *
     * @return a copy of the flat indices
     */
    public int[] cells() {
        return cells.clone();
    }

    /**
     * The packed molecule that stood at each cell before the write, parallel to {@link #cells()}.
     *
     * @return a copy of the molecules before the write
     */
    public int[] oldValues() {
        return oldValues.clone();
    }

    /**
     * The packed molecule that stands at each cell after the write, parallel to {@link #cells()}.
     * It equals the one before where only the owner of the cell changed.
     *
     * @return a copy of the molecules after the write
     */
    public int[] newValues() {
        return newValues.clone();
    }

    /**
     * Numbers whose meaning the plugin documents. They keep what the written cells do
     * not carry, such as where a copied block was read from.
     *
     * @return a copy of the parameters; empty when the plugin has nothing to add
     */
    public long[] params() {
        return params.clone();
    }

    /**
     * The newborn's direction vector while the plugin ran. The plugins that copy, delete or insert
     * a block choose their scan line and their walk direction by it, so it is what makes the order
     * of {@link #cells()} readable.
     *
     * @return a copy of the direction vector, one component per world dimension
     */
    public int[] dv() {
        return dv.clone();
    }

    /**
     * Number of cells the record names, without copying the arrays.
     *
     * @return the number of changed cells
     */
    public int cellCount() {
        return cells.length;
    }

    /** {@inheritDoc} */
    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof MutationRecord record)) {
            return false;
        }
        return plugin.equals(record.plugin)
            && Arrays.equals(cells, record.cells)
            && Arrays.equals(oldValues, record.oldValues)
            && Arrays.equals(newValues, record.newValues)
            && Arrays.equals(params, record.params)
            && Arrays.equals(dv, record.dv);
    }

    /** {@inheritDoc} */
    @Override
    public int hashCode() {
        int result = plugin.hashCode();
        result = 31 * result + Arrays.hashCode(cells);
        result = 31 * result + Arrays.hashCode(oldValues);
        result = 31 * result + Arrays.hashCode(newValues);
        result = 31 * result + Arrays.hashCode(params);
        result = 31 * result + Arrays.hashCode(dv);
        return result;
    }

    /** {@inheritDoc} */
    @Override
    public String toString() {
        return "MutationRecord[" + plugin + ", " + cells.length + " cells]";
    }
}
