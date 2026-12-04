package org.evochora.datapipeline.api.resources.analytics;

import java.io.IOException;
import java.util.List;
import java.util.Optional;

import org.evochora.datapipeline.api.resources.IResource;
import org.evochora.datapipeline.api.resources.database.dto.TickRange;

/**
 * The reading side of an analytics store.
 * <p>
 * A caller asks for runs, for what a run holds, and for the rows of a table. Rows leave the store
 * as Parquet, the form the analyzer and analysis tools read; how the store keeps them is its own
 * business.
 * <p>
 * <strong>Names.</strong> A run id and a table id follow the rule of names
 * {@link IAnalyticsDataWriter} states.
 * <p>
 * <strong>Thread Safety:</strong> Implementations are thread-safe, and reading does not wait for
 * the end of a run: rows are readable as soon as they are written.
 */
public interface IAnalyticsDataReader extends IResource {

    /**
     * Lists the runs the store holds at least one described table for.
     *
     * @return The run ids, in no particular order; a caller that needs one orders them itself
     * @throws IOException if the store cannot be read
     */
    List<String> listRunIds() throws IOException;

    /**
     * Returns the tables and cards of a run with their descriptions.
     *
     * @param runId The run
     * @return The catalog; empty for a run the store holds nothing for
     * @throws IllegalArgumentException if the run id breaks the rule of names
     * @throws IOException              if the store cannot be read
     */
    AnalyticsCatalog readCatalog(String runId) throws IOException;

    /**
     * Returns the first and the last tick the tables of a run hold rows for.
     *
     * @param runId The run
     * @return The smallest and the greatest tick over all tables of the run; empty while no table
     *         holds a row, and for a run the store holds nothing for
     * @throws IllegalArgumentException if the run id breaks the rule of names
     * @throws IOException              if the store cannot be read
     */
    Optional<TickRange> tickRange(String runId) throws IOException;

    /**
     * Returns rows of a table as one Parquet file, ordered by tick.
     * <p>
     * The file has the table's columns with their types and carries the descriptions of the table
     * and its columns as key-value metadata, under the keys
     * {@link org.evochora.datapipeline.api.analytics.TableDescription#asKeyValueMetadata()} names.
     * <p>
     * <strong>Without a tick interval</strong> the rows are returned as they were written, those
     * whose tick lies between {@code tickFrom} and {@code tickTo}.
     * <p>
     * <strong>With a tick interval</strong> {@code I} the ticks are cut into ranges counted from
     * {@code tickFrom}, or from tick 0 where no lower bound is given: with that first tick
     * {@code F}, the range {@code k} holds the ticks {@code F + k*I} to {@code F + (k+1)*I - 1}.
     * Every range of an answer therefore covers the same number of ticks, except the last one
     * where {@code tickTo} or the end of the table cuts it short. The answer holds for each range
     * with at least one row:
     * <ul>
     *   <li>for a table with one row per recorded tick, one row: every
     *       {@link org.evochora.datapipeline.api.analytics.Aggregation#SAMPLE} column with the
     *       value of the range's first row, null included, and every
     *       {@link org.evochora.datapipeline.api.analytics.Aggregation#SUM} column with the sum
     *       over the rows of the range, in the column's type;</li>
     *   <li>for a table with several rows per recorded tick, which has no summed column, all rows
     *       of the first recorded tick of the range.</li>
     * </ul>
     * The column {@code tick} of such a row is {@code F + k*I}, the first tick of its range.
     *
     * @param runId        The run
     * @param tableId      The id of the table
     * @param tickFrom     The smallest tick of a row to return, and the tick the ranges of a tick
     *                     interval are counted from; null for no lower bound and ranges counted
     *                     from tick 0
     * @param tickTo       The greatest tick of a row to return, or null for no upper bound
     * @param tickInterval The length of a tick range to return one row for, or null for the rows
     *                     as written
     * @return The Parquet file, which holds the table's columns and no row when no row matches;
     *         the caller closes it
     * @throws IllegalArgumentException   if the run id or the table id breaks the rule of names,
     *                                    if a tick bound is negative, if the tick interval is
     *                                    smaller than 1, or if one is given for a table of kind
     *                                    {@link org.evochora.datapipeline.api.analytics.TableKind#EVENTS}
     * @throws AnalyticsNotFoundException if the store holds no such table for the run
     * @throws IOException                if the store cannot be read, or a sum does not fit the
     *                                    type of its column
     */
    AnalyticsParquet readParquet(String runId, String tableId, Long tickFrom, Long tickTo, Long tickInterval)
        throws IOException;
}
