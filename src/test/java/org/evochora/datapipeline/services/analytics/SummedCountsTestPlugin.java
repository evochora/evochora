package org.evochora.datapipeline.services.analytics;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.evochora.datapipeline.api.analytics.AbstractAnalyticsPlugin;
import org.evochora.datapipeline.api.analytics.Aggregation;
import org.evochora.datapipeline.api.analytics.ColumnType;
import org.evochora.datapipeline.api.analytics.ManifestEntry;
import org.evochora.datapipeline.api.analytics.TableSchema;
import org.evochora.datapipeline.api.contracts.TickData;
import org.evochora.util.ConfigReader;

import com.typesafe.config.Config;

/**
 * An analytics plugin whose rows are known from the tick alone, for the indexer tests.
 * <p>
 * A recording at tick {@code t} produces the row {@code (t, t, t * 100)}: {@code events} is a
 * summed column, so a row that stands for a tick range has to carry the sum of the range, and
 * {@code alive} is a sampled one, so it has to carry the value of the range's first row. Both are
 * derived from the tick, which makes every expected number in a test a sum or a value the test can
 * name.
 * <p>
 * Two settings bend the plugin into the shapes the indexer has to cope with:
 * <ul>
 *   <li>{@code skipMultiplesOf} - recordings whose tick is a multiple of this produce no row at
 *       all, the way a metric of events reports nothing for a window in which none happened</li>
 *   <li>{@code rowsPerRecording} - how many rows one recording produces, which is a configuration
 *       error above one for a plugin with summed columns</li>
 * </ul>
 */
public class SummedCountsTestPlugin extends AbstractAnalyticsPlugin {

    private static final TableSchema SCHEMA = TableSchema.builder("Events and living organisms of a test.")
        .column("tick", ColumnType.BIGINT, "The recorded tick the row describes.")
        .column("events", ColumnType.INTEGER, Aggregation.SUM, "Events since the previous row.")
        .column("alive", ColumnType.INTEGER, "Organisms alive at the tick.")
        .build();

    private static final ConfigReader.Keys KEYS = new ConfigReader.Keys(Settings.KEYS);
    private static final String ANALYSIS_INTERVAL = KEYS.add("analysis-interval");
    private static final String SKIP_MULTIPLES_OF = KEYS.add("skipMultiplesOf");
    private static final String ROWS_PER_RECORDING = KEYS.add("rowsPerRecording");

    private final int skipMultiplesOf;
    private final int rowsPerRecording;

    public SummedCountsTestPlugin(String metricId, Config settings) {
        this(metricId, ConfigReader.ofEntry(settings, KEYS));
    }

    private SummedCountsTestPlugin(String metricId, ConfigReader reader) {
        super(metricId, reader.requiredInt(ANALYSIS_INTERVAL, 1), new Settings(reader));
        this.skipMultiplesOf = reader.optional(SKIP_MULTIPLES_OF, reader::requiredInt).orElse(0);
        this.rowsPerRecording = reader.optional(ROWS_PER_RECORDING, reader::requiredInt).orElse(1);
    }

    @Override
    public TableSchema getSchema() {
        return SCHEMA;
    }

    @Override
    public List<Object[]> extractRows(TickData tick) {
        long tickNumber = tick.getTickNumber();
        if (skipMultiplesOf > 0 && tickNumber % skipMultiplesOf == 0) {
            return Collections.emptyList();
        }
        List<Object[]> rows = new ArrayList<>(rowsPerRecording);
        for (int i = 0; i < rowsPerRecording; i++) {
            rows.add(new Object[] { tickNumber, (int) tickNumber, (int) tickNumber * 100 });
        }
        return rows;
    }

    @Override
    public ManifestEntry getManifestEntry() {
        ManifestEntry entry = new ManifestEntry();
        entry.id = metricId;
        entry.name = "Counted Events";
        entry.description = "Events per time window, for the indexer tests.";
        return entry;
    }
}
