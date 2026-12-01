package org.evochora.datapipeline.api.analytics;

/**
 * How a column's values are carried into a row that stands for a tick range.
 * <p>
 * A reader can ask for a table at a tick interval; the store then answers one row for each tick
 * range of that length, made from the rows of the recorded ticks in it. What that row has to hold
 * depends on what the column measures, and this is where a plugin says which of the two it is.
 */
public enum Aggregation {

    /**
     * The value of the first row of the tick range, the other rows of the range left out.
     * <p>
     * Right for everything that is a state or a rate at a point in time - a population count, an
     * average energy, a percentile - where the value of one recording stands for its
     * neighbourhood, and adding the recordings of a range would produce a number nothing
     * measures.
     */
    SAMPLE,

    /**
     * The values of every row of the tick range added up.
     * <p>
     * Right for counts of events - births, mutations, deaths - which happen between two
     * recordings rather than at one. Sampling such a column keeps one recording's events and
     * drops the rest of the range, so the answer would show a fraction of what happened; summing
     * keeps every event at every tick interval.
     * <p>
     * A column declared this way must be {@link ColumnType#INTEGER} or {@link ColumnType#BIGINT},
     * and its type has to hold the sums of a whole tick range, not only one recording's count.
     */
    SUM
}
