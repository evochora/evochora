package org.evochora.datapipeline.api.resources.analytics;

import java.io.IOException;
import java.util.List;

import org.evochora.datapipeline.api.analytics.ManifestEntry;
import org.evochora.datapipeline.api.analytics.TableDescription;
import org.evochora.datapipeline.api.resources.IResource;
import org.evochora.datapipeline.api.resources.database.dto.TickRange;

/**
 * The writing side of an analytics store: the tables computed from the recording of a run.
 * <p>
 * A caller says what a table is and which rows belong to which ticks. Where and in which form the
 * store keeps them is its own business; nothing here names a file, a path or a statement.
 * <p>
 * <strong>Repeating a write.</strong> Rows are written together with the tick ranges they were
 * computed from, and a write replaces whatever the table holds for those ranges. Writing the same
 * ticks again, alone or together with others, therefore leaves every row in the table once. This
 * is what lets the batches of a run reach an indexer more than once, also two indexers at the
 * same time.
 * <p>
 * <strong>Names.</strong> A run id and a table id consist of the ASCII letters {@code a-z} and
 * {@code A-Z}, the digits, {@code -} and {@code _}, at least one character, and are none of the
 * names Windows reserves for devices ({@code CON}, {@code PRN}, {@code AUX}, {@code NUL},
 * {@code COM1} to {@code COM9}, {@code LPT1} to {@code LPT9}) in any case. A name becomes a
 * directory or a schema, and a plugin whose table is accepted on one operating system or by one
 * implementation must be accepted on every one. The rule holds for every method of this interface
 * and of {@link IAnalyticsDataReader}; the names of columns are not bound by it.
 * <p>
 * <strong>Thread Safety:</strong> Implementations are thread-safe. Several writers may write to one
 * run at the same time, also to the same table and from different processes where the store is
 * reached by more than one.
 */
public interface IAnalyticsDataWriter extends IResource {

    /**
     * Says what a table of a run is and which cards draw it, replacing what was said before.
     * <p>
     * A table is described before its first rows are written. What a store holds a table to is its
     * structure: the names of its columns, their types and their order. Describing a table again
     * with the same structure replaces how it is read - its texts, its kind, which columns are
     * summed - and its cards. Describing it with another structure is accepted only while the
     * table holds no row: rows written under one set of columns are not read under another. A
     * plugin that changes what the values of a column mean therefore gives the column a new name.
     * <p>
     * The first column of every table is {@code tick}, a {@code BIGINT}: the recorded tick a row
     * was computed from. Ids and column names that differ only in upper and lower case count as
     * the same name.
     *
     * @param runId The run the table belongs to
     * @param table The table: its id, its kind, its tick interval, its columns and their
     *              descriptions
     * @param cards The cards that draw the table; empty for a table without a card
     * @throws IllegalArgumentException if the run id or the table id breaks the rule of names; if
     *                                  the description is not sound in itself: the first column
     *                                  is not {@code tick} of type {@code BIGINT}; the kind, a
     *                                  text or a column's type is missing or no type of
     *                                  {@link org.evochora.datapipeline.api.analytics.ColumnType};
     *                                  the tick interval is below 1; two columns share a name; a summed column is not of a
     *                                  whole-number type or stands in a table of kind
     *                                  {@link org.evochora.datapipeline.api.analytics.TableKind#EVENTS};
     *                                  or the id differs only in case from that of another table
     *                                  of the run
     * @throws IllegalStateException    if the table holds rows and its columns differ from the given
     *                                  ones; the message names the table and the difference
     * @throws IOException              if the store cannot be written
     */
    void describeTable(String runId, TableDescription table, List<ManifestEntry> cards) throws IOException;

    /**
     * Replaces the rows a table holds for some tick ranges.
     * <p>
     * For each range, every row of the table whose tick lies in it is removed and the given rows
     * of that range are added, in one step that cannot be split: a reader sees a range either as
     * it was or as it is after the call, never with rows of both. A call with several ranges may
     * be seen with some of them replaced already, and a call that fails may leave some of them
     * replaced; repeating it leaves every row in the table once.
     * <p>
     * The ranges are those of the chunks the rows were computed from, each from the first tick of
     * its chunk to the tick before the next chunk begins, and a chunk is given with the same range
     * every time. A range without a row among the given ones is emptied.
     * <p>
     * A table with a summed column holds one row per tick: an answer at a tick interval sums such
     * a table per tick range and takes its other columns from the first row of the range, which
     * two rows of one tick would make depend on the order they were written in.
     * <p>
     * Calls for ranges that do not overlap may run at the same time. Calls for the same range,
     * also from different processes, leave the table as if one had run after the other.
     *
     * @param runId      The run the table belongs to
     * @param tableId    The id of a table that has been described for the run
     * @param tickRanges The tick ranges the rows were computed from; at least one
     * @param rows       The rows, each with the values of the table's columns in their order; a
     *                   value is null or of the class
     *                   {@link org.evochora.datapipeline.api.analytics.ColumnType#getJavaType()}
     *                   names for the type of its column, and the tick of a row is never null
     * @throws IllegalArgumentException   if the run id or the table id breaks the rule of names; if
     *                                    no tick range is given; if a range begins at the first
     *                                    tick of a range the table holds rows of and ends at
     *                                    another tick, which a store may also refuse for a range
     *                                    it has emptied; if a row has another number of
     *                                    values than the table has columns, a value of another
     *                                    class than its column takes, or a tick that lies in none
     *                                    of the ranges; if two rows of a table with a summed
     *                                    column have the same tick. Nothing is written then
     * @throws AnalyticsNotFoundException if the table has not been described for the run
     * @throws IOException                if the store cannot be written
     */
    void replaceRows(String runId, String tableId, List<TickRange> tickRanges, List<Object[]> rows)
        throws IOException;
}
