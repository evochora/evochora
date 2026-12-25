package org.evochora.datapipeline.api.analytics;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.evochora.datapipeline.api.contracts.SimulationMetadata;
import org.evochora.datapipeline.api.contracts.TickData;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.evochora.util.ConfigReader;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that max-data-points is read from config and applied to manifest entries.
 */
@Tag("unit")
@ExtendWith(LogWatchExtension.class)
class AbstractAnalyticsPluginMaxDataPointsTest {

    @Test
    void maxDataPointsAreReadFromTheSettings() {
        TestPlugin plugin = createPlugin(Map.of("analysis-interval", 1, "max-data-points", 200));
        assertThat(plugin.maxDataPoints).hasValue(200);
    }

    @Test
    void withoutTheSettingThereAreNoMaxDataPoints() {
        TestPlugin plugin = createPlugin(Map.of("analysis-interval", 1));
        assertThat(plugin.maxDataPoints).isEmpty();
    }

    @Test
    void getManifestEntries_appliesMaxDataPoints() {
        TestPlugin plugin = createPlugin(Map.of("analysis-interval", 1, "max-data-points", 100));

        List<ManifestEntry> entries = plugin.getManifestEntries();

        assertThat(entries).hasSize(1);
        assertThat(entries.get(0).maxDataPoints).isEqualTo(100);
    }

    @Test
    void getManifestEntries_leavesNullWhenNotConfigured() {
        TestPlugin plugin = createPlugin(Map.of("analysis-interval", 1));

        List<ManifestEntry> entries = plugin.getManifestEntries();

        assertThat(entries).hasSize(1);
        assertThat(entries.get(0).maxDataPoints).isNull();
    }

    @Test
    void getManifestEntries_returnsEmptyForNullEntry() {
        NullEntryPlugin plugin = new NullEntryPlugin("test", ConfigFactory.parseMap(Map.of("analysis-interval", 1)));

        List<ManifestEntry> entries = plugin.getManifestEntries();

        assertThat(entries).isEmpty();
    }

    // ========================================================================
    // Test helpers
    // ========================================================================

    /**
     * A plugin with the given settings, initialized, as the indexer hands a plugin the recording interval of
     * the run before it asks for its manifest entry.
     */
    private TestPlugin createPlugin(Map<String, ?> configMap) {
        Config config = ConfigFactory.parseMap(configMap);
        TestPlugin plugin = new TestPlugin("test", config);
        plugin.initialize(runRecordingEvery(100));
        return plugin;
    }

    /** A context for a run that records every {@code interval} ticks. */
    private IAnalyticsContext runRecordingEvery(int interval) {
        SimulationMetadata metadata = SimulationMetadata.newBuilder()
            .setSimulationRunId("test-run")
            .setResolvedConfigJson("{ \"sampling-interval\": " + interval + " }")
            .build();
        return new IAnalyticsContext() {
            @Override public SimulationMetadata getMetadata() { return metadata; }
            @Override public String getRunId() { return "test-run"; }
        };
    }

    /** Minimal concrete plugin for testing AbstractAnalyticsPlugin. */
    private static class TestPlugin extends AbstractAnalyticsPlugin {
        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys(Settings.KEYS);
        private static final String ANALYSIS_INTERVAL = KEYS.add("analysis-interval");

        TestPlugin(String metricId, Config settings) {
            this(metricId, ConfigReader.ofEntry(settings, KEYS));
        }

        private TestPlugin(String metricId, ConfigReader reader) {
            super(metricId, reader.requiredInt(ANALYSIS_INTERVAL, 1), new Settings(reader));
        }

        @Override
        public TableSchema getSchema() {
            return TableSchema.builder("A table of a test.")
                .column("tick", ColumnType.BIGINT, "The recorded tick the row describes.").build();
        }

        @Override
        public List<Object[]> extractRows(TickData tick) {
            return List.of();
        }

        @Override
        public ManifestEntry getManifestEntry() {
            ManifestEntry entry = new ManifestEntry();
            entry.id = metricId;
            entry.name = "Test Metric";
            return entry;
        }
    }

    /** Plugin that returns null from getManifestEntry. */
    private static class NullEntryPlugin extends TestPlugin {
        NullEntryPlugin(String metricId, Config settings) {
            super(metricId, settings);
        }

        @Override
        public ManifestEntry getManifestEntry() {
            return null;
        }
    }
}
