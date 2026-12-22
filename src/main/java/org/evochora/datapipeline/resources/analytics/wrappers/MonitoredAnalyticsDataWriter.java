package org.evochora.datapipeline.resources.analytics.wrappers;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

import org.evochora.datapipeline.api.analytics.ManifestEntry;
import org.evochora.datapipeline.api.analytics.TableDescription;
import org.evochora.datapipeline.api.resources.IMonitorable;
import org.evochora.datapipeline.api.resources.IWrappedResource;
import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.api.resources.analytics.IAnalyticsDataWriter;
import org.evochora.datapipeline.api.resources.database.dto.TickRange;
import org.evochora.datapipeline.resources.AbstractResource;
import org.evochora.datapipeline.utils.monitoring.SlidingWindowCounter;
import org.evochora.datapipeline.utils.monitoring.SlidingWindowPercentiles;

import com.typesafe.config.Config;

/**
 * The writing side of an analytics store as one service binding sees it: every call goes to the
 * store, and the wrapper counts what this binding wrote.
 * <p>
 * Key features:
 * <ul>
 *   <li>Forwards {@link #describeTable} and {@link #replaceRows} unchanged to any
 *       {@link IAnalyticsDataWriter}; it opens, holds and closes nothing.</li>
 *   <li>Counts the rows written, the tick ranges replaced, the writes, the tables described and
 *       the calls that failed, and measures the rows per second and the latency of a write over a
 *       sliding window.</li>
 *   <li>Every recording is O(1): atomic counters and the sliding-window helpers of
 *       {@code utils.monitoring}.</li>
 * </ul>
 * <p>
 * A failed call is counted and its exception passed on as it came. The store under the wrapper
 * logs and records its own failures, so the wrapper adds no log line of its own.
 * <p>
 * The length of the sliding window comes from the binding's URI parameter
 * {@code metricsWindowSeconds}, else from the store's setting of that name, which every analytics
 * store requires.
 * <p>
 * <strong>Thread Safety:</strong> Thread-safe as far as the store underneath is; the counters are
 * atomic.
 */
public class MonitoredAnalyticsDataWriter extends AbstractResource implements IAnalyticsDataWriter, IWrappedResource {

    /** Name of the URI parameter and of the store setting that sets the length of the metric window. */
    private static final String METRICS_WINDOW_SECONDS = "metricsWindowSeconds";

    private final IAnalyticsDataWriter delegate;
    private final ResourceContext context;

    private final AtomicLong rowsWritten = new AtomicLong();
    private final AtomicLong tickRangesReplaced = new AtomicLong();
    private final AtomicLong writes = new AtomicLong();
    private final AtomicLong tablesDescribed = new AtomicLong();
    private final AtomicLong writeErrors = new AtomicLong();

    private final SlidingWindowCounter rowsCounter;
    private final SlidingWindowPercentiles writeLatency;

    /**
     * Wraps the writing side of an analytics store for one service binding.
     *
     * @param delegate      The store every call is forwarded to
     * @param storeSettings The settings of the store, consulted for {@code metricsWindowSeconds}
     *                      when the binding does not name it
     * @param context       The binding; its usage type is appended to the store's name to name the
     *                      wrapper
     * @throws NullPointerException     if an argument is null
     * @throws IllegalArgumentException if the window length is given by neither the binding nor the
     *                                  store, or is not a positive whole number
     */
    public MonitoredAnalyticsDataWriter(IAnalyticsDataWriter delegate, Config storeSettings, ResourceContext context) {
        super(Objects.requireNonNull(delegate, "delegate").getResourceName() + "-"
            + Objects.requireNonNull(context, "context").usageType());
        this.delegate = delegate;
        this.context = context;

        int windowSeconds = metricsWindowSeconds(Objects.requireNonNull(storeSettings, "storeSettings"), context);
        this.rowsCounter = new SlidingWindowCounter(windowSeconds);
        this.writeLatency = new SlidingWindowPercentiles(windowSeconds);
    }

    private static int metricsWindowSeconds(Config storeSettings, ResourceContext context) {
        String parameter = context.parameters() == null ? null : context.parameters().get(METRICS_WINDOW_SECONDS);
        int seconds;
        if (parameter != null) {
            try {
                seconds = Integer.parseInt(parameter.trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Binding parameter " + METRICS_WINDOW_SECONDS
                    + " of service '" + context.serviceName() + "' must be a whole number, got '" + parameter + "'", e);
            }
        } else if (storeSettings.hasPath(METRICS_WINDOW_SECONDS)) {
            seconds = storeSettings.getInt(METRICS_WINDOW_SECONDS);
        } else {
            throw new IllegalArgumentException("Neither the binding of service '" + context.serviceName()
                + "' nor the settings of its store give " + METRICS_WINDOW_SECONDS);
        }
        if (seconds < 1) {
            throw new IllegalArgumentException(METRICS_WINDOW_SECONDS + " for service '" + context.serviceName()
                + "' must be at least 1, got " + seconds);
        }
        return seconds;
    }

    /**
     * Forwards the description to the store and counts it.
     *
     * @param runId The run the table belongs to
     * @param table The table
     * @param cards The cards that draw the table
     * @throws IllegalArgumentException if the store refuses the description
     * @throws IllegalStateException    if the table holds rows under other columns
     * @throws IOException              if the store cannot be written
     */
    @Override
    public void describeTable(String runId, TableDescription table, List<ManifestEntry> cards) throws IOException {
        try {
            delegate.describeTable(runId, table, cards);
        } catch (IOException | RuntimeException e) {
            writeErrors.incrementAndGet();
            throw e;
        }
        tablesDescribed.incrementAndGet();
    }

    /**
     * Forwards the rows to the store and counts them, their tick ranges and the time the write took.
     *
     * @param runId      The run the table belongs to
     * @param tableId    The id of the table
     * @param tickRanges The tick ranges the rows were computed from
     * @param rows       The rows
     * @throws IllegalArgumentException if the store refuses the rows
     * @throws IOException              if the table is not described or the store cannot be written
     */
    @Override
    public void replaceRows(String runId, String tableId, List<TickRange> tickRanges, List<Object[]> rows)
            throws IOException {
        long start = System.nanoTime();
        try {
            delegate.replaceRows(runId, tableId, tickRanges, rows);
        } catch (IOException | RuntimeException e) {
            writeErrors.incrementAndGet();
            throw e;
        }
        long latency = System.nanoTime() - start;
        writes.incrementAndGet();
        rowsWritten.addAndGet(rows.size());
        tickRangesReplaced.addAndGet(tickRanges.size());
        rowsCounter.recordSum(rows.size());
        writeLatency.record(latency);
    }

    /**
     * Returns the binding this wrapper counts for.
     *
     * @return The binding context
     */
    public ResourceContext getContext() {
        return context;
    }

    /**
     * Returns the state of the store for the usage type, as the store reports it.
     *
     * @param usageType The usage type
     * @return The state the store reports
     */
    @Override
    public UsageState getUsageState(String usageType) {
        return delegate.getUsageState(usageType);
    }

    /**
     * Tells whether the wrapper and the store underneath are healthy.
     *
     * @return {@code false} if the wrapper recorded an error or the store, where it reports its
     *         health, is unhealthy
     */
    @Override
    public boolean isHealthy() {
        if (!super.isHealthy()) {
            return false;
        }
        return !(delegate instanceof IMonitorable monitorable) || monitorable.isHealthy();
    }

    /**
     * Adds the counts of this binding.
     * <p>
     * Metrics:
     * <ul>
     *   <li>{@code rows_written}: rows handed to the store by successful writes</li>
     *   <li>{@code tick_ranges_replaced}: tick ranges of the successful writes</li>
     *   <li>{@code writes}: successful calls of {@link #replaceRows}</li>
     *   <li>{@code tables_described}: successful calls of {@link #describeTable}</li>
     *   <li>{@code write_errors}: calls of either that failed</li>
     *   <li>{@code rows_per_sec}: rows written per second over the sliding window</li>
     *   <li>{@code write_latency_p50_ms}, {@code write_latency_p99_ms}: latency of a write over
     *       the sliding window, in milliseconds</li>
     * </ul>
     *
     * @param metrics The map to add to
     */
    @Override
    protected void addCustomMetrics(Map<String, Number> metrics) {
        super.addCustomMetrics(metrics);
        metrics.put("rows_written", rowsWritten.get());
        metrics.put("tick_ranges_replaced", tickRangesReplaced.get());
        metrics.put("writes", writes.get());
        metrics.put("tables_described", tablesDescribed.get());
        metrics.put("write_errors", writeErrors.get());
        metrics.put("rows_per_sec", rowsCounter.getRate());
        metrics.put("write_latency_p50_ms", writeLatency.getPercentile(50) / 1_000_000.0);
        metrics.put("write_latency_p99_ms", writeLatency.getPercentile(99) / 1_000_000.0);
    }
}
