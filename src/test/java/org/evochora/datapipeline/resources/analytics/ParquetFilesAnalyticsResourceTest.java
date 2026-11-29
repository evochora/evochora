package org.evochora.datapipeline.resources.analytics;

import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Tag;

import com.typesafe.config.ConfigFactory;

/**
 * Runs the contract of the analytics store against {@link ParquetFilesAnalyticsResource}. The
 * contract's tests write and read Parquet files and run several writers at once, which makes this
 * an integration test.
 */
@Tag("integration")
class ParquetFilesAnalyticsResourceTest extends AnalyticsStoreContract {

    @Override
    Store openStore(Path directory) {
        ParquetFilesAnalyticsResource resource = new ParquetFilesAnalyticsResource("analytics-store",
            ConfigFactory.parseMap(Map.of(
                "rootDirectory", directory.resolve("storage").toString(),
                "tempDirectory", directory.resolve("tmp").toString())));
        return new Store(resource, resource, resource);
    }
}
