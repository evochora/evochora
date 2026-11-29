package org.evochora.datapipeline.api.analytics;

/**
 * What the rows of an analytics table are, which decides how the table can be read.
 * <p>
 * A plugin states the kind in its {@link ParquetSchema}. Whoever stores the table acts on that
 * statement and never on the plugin's type.
 */
public enum TableKind {

    /**
     * The rows describe the recorded tick they stand on: a state at that tick, or what was counted
     * since the recorded tick before it.
     * <p>
     * Such a table can be read at a coarser resolution, one row for a range of ticks, because every
     * column says through its {@link Aggregation} how its values of a range become one.
     */
    TIME_SERIES,

    /**
     * Every row is one occurrence, such as a birth or a mutation, reported by the recorded tick it
     * stands on.
     * <p>
     * Such a table is read with all its rows. A selection of occurrences is not a coarser picture
     * of them but a different set, so no column of it may be {@link Aggregation#SUM}, and it cannot
     * be asked for at a tick interval.
     */
    EVENTS
}
