package org.evochora.datapipeline.services.analytics;

import java.util.List;

import org.evochora.datapipeline.api.analytics.AbstractAnalyticsPlugin;
import org.evochora.datapipeline.api.analytics.ColumnType;
import org.evochora.datapipeline.api.analytics.ManifestEntry;
import org.evochora.datapipeline.api.analytics.TableSchema;
import org.evochora.datapipeline.api.contracts.TickData;
import org.evochora.util.ConfigReader;

import com.typesafe.config.Config;

/**
 * An analytics plugin that returns its row with the tick of the next recorded tick, for the
 * indexer test that holds every row to the recorded tick it was returned for.
 * <p>
 * The next recorded tick lies one {@code step} further, a setting of the plugin.
 */
public class WrongTickTestPlugin extends AbstractAnalyticsPlugin {

    private static final TableSchema SCHEMA = TableSchema.builder("Rows of a faulty test plugin.")
        .column("tick", ColumnType.BIGINT, "The tick the plugin wrongly names.")
        .column("organisms", ColumnType.INTEGER, "Organisms of the recorded tick.")
        .build();

    private static final ConfigReader.Keys KEYS = new ConfigReader.Keys(Settings.KEYS);
    private static final String ANALYSIS_INTERVAL = KEYS.add("analysis-interval");
    private static final String STEP = KEYS.add("step");

    private final long step;

    public WrongTickTestPlugin(String metricId, Config settings) {
        this(metricId, ConfigReader.ofEntry(settings, KEYS));
    }

    private WrongTickTestPlugin(String metricId, ConfigReader reader) {
        super(metricId, reader.requiredInt(ANALYSIS_INTERVAL, 1), new Settings(reader));
        this.step = reader.requiredLong(STEP);
    }

    @Override
    public TableSchema getSchema() {
        return SCHEMA;
    }

    @Override
    public List<Object[]> extractRows(TickData tick) {
        return List.<Object[]>of(new Object[] {tick.getTickNumber() + step, tick.getOrganismsCount()});
    }

    @Override
    public ManifestEntry getManifestEntry() {
        return null;
    }
}
