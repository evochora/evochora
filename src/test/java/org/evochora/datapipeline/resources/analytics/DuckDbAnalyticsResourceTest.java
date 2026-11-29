package org.evochora.datapipeline.resources.analytics;

import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Tag;

import com.typesafe.config.ConfigFactory;

/**
 * Runs the contract of the analytics store against {@link DuckDbAnalyticsResource}, on a database
 * in memory. The contract's tests write and read Parquet files and run several writers at once,
 * which makes this an integration test.
 */
@Tag("integration")
class DuckDbAnalyticsResourceTest extends AnalyticsStoreContract {

    @Override
    Store openStore(Path directory) {
        DuckDbAnalyticsResource resource = new DuckDbAnalyticsResource("analytics-store", ConfigFactory.parseMap(Map.of(
            "database", ":memory:",
            "tempDirectory", directory.resolve("tmp").toString())));
        return new Store(resource, resource, resource);
    }
}
