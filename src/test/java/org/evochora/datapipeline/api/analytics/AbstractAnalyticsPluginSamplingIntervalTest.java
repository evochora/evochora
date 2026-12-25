package org.evochora.datapipeline.api.analytics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;

import org.evochora.datapipeline.api.contracts.SimulationMetadata;
import org.evochora.datapipeline.api.contracts.TickData;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests how the configured analysis interval is turned into the tick interval of a table.
 * <p>
 * The configured value counts recorded ticks, so the interval a plugin is matched against is the
 * product of the run's recording interval and the configured value. These tests pin that product
 * and the failure modes that must not degrade into a guess.
 */
@Tag("unit")
@ExtendWith(LogWatchExtension.class)
class AbstractAnalyticsPluginSamplingIntervalTest {

    @Test
    void tickInterval_multipliesRecordingIntervalWithConfiguredValue() {
        // Run records every 100th tick, plugin takes every 10th recording -> every 1000th tick
        TestPlugin plugin = initializedPlugin(Map.of("analysis-interval", 10), 100);

        assertThat(plugin.getTickInterval()).isEqualTo(1_000);
    }

    @Test
    void tickInterval_everyRecordedTickWhenConfiguredValueIsOne() {
        // Run records every 10000th tick, plugin takes every recording
        TestPlugin plugin = initializedPlugin(Map.of("analysis-interval", 1), 10_000);

        assertThat(plugin.getTickInterval()).isEqualTo(10_000);
    }

    @Test
    void tickInterval_recordingEveryTickLeavesConfiguredValueUnchanged() {
        TestPlugin plugin = initializedPlugin(Map.of("analysis-interval", 100), 1);

        assertThat(plugin.getTickInterval()).isEqualTo(100);
    }

    @Test
    void initialize_failsWhenMetadataStatesNoRecordingInterval() {
        TestPlugin plugin = new TestPlugin("test", ConfigFactory.parseMap(Map.of("analysis-interval", 1)));

        assertThatThrownBy(() -> plugin.initialize(contextWithConfig("{ \"environment\": {} }")))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("sampling-interval");
    }

    @Test
    void initialize_failsOnInvalidRecordingInterval() {
        TestPlugin plugin = new TestPlugin("test", ConfigFactory.parseMap(Map.of("analysis-interval", 1)));

        assertThatThrownBy(() -> plugin.initialize(contextWithConfig("{ \"sampling-interval\": 0 }")))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("not a valid recording interval");
    }

    @Test
    void tickInterval_failsWhenPluginWasInitializedWithoutContext() {
        TestPlugin plugin = new TestPlugin("test", ConfigFactory.parseMap(Map.of("analysis-interval", 1)));
        plugin.initialize(null);

        assertThatThrownBy(() -> plugin.getTickInterval())
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("without an analytics context");
    }

    @Test
    void initialize_failsWhenContextCarriesNoRunConfiguration() {
        // A context whose metadata exists but states nothing would otherwise leave the intervals
        // unset, and the failure would surface inside the indexer's per-plugin bulkhead
        TestPlugin plugin = new TestPlugin("test", ConfigFactory.parseMap(Map.of("analysis-interval", 1)));

        assertThatThrownBy(() -> plugin.initialize(contextWithConfig("")))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("carries no run configuration");
    }

    @Test
    void anIntervalBelowOneIsRejected() {
        assertThatThrownBy(() -> new TestPlugin("test", ConfigFactory.parseMap(
                Map.of("analysis-interval", 0))))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageContaining("'analysis-interval' must be at least 1");
    }

    @Test
    void initialize_failsWhenIntervalExceedsIntRange() {
        TestPlugin plugin = new TestPlugin("test", ConfigFactory.parseMap(Map.of("analysis-interval", 1_000_000)));

        assertThatThrownBy(() -> plugin.initialize(contextWithConfig("{ \"sampling-interval\": 10000 }")))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("exceeds the supported range");
    }

    // ========================================================================
    // Test helpers
    // ========================================================================

    private TestPlugin initializedPlugin(Map<String, ?> configMap, int recordingInterval) {
        TestPlugin plugin = new TestPlugin("test", ConfigFactory.parseMap(configMap));
        plugin.initialize(contextWithConfig("{ \"sampling-interval\": " + recordingInterval + " }"));
        return plugin;
    }

    private IAnalyticsContext contextWithConfig(String resolvedConfigJson) {
        SimulationMetadata metadata = SimulationMetadata.newBuilder()
            .setSimulationRunId("test-run")
            .setResolvedConfigJson(resolvedConfigJson)
            .build();

        return new IAnalyticsContext() {
            @Override
            public SimulationMetadata getMetadata() {
                return metadata;
            }

            @Override
            public String getRunId() {
                return "test-run";
            }
        };
    }

    @Test
    void aPluginThatMustSeeEveryRecordedTickAnalyzesEveryOne() {
        FixedIntervalPlugin plugin = new FixedIntervalPlugin("test", ConfigFactory.empty());
        plugin.initialize(contextWithConfig("{ \"sampling-interval\": 100 }"));

        assertThat(plugin.getAnalysisInterval()).isEqualTo(1);
        assertThat(plugin.getTickInterval()).isEqualTo(100);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 5})
    void aPluginThatMustSeeEveryRecordedTickHasNoSettingForIt(int configured) {
        assertThatThrownBy(() -> new FixedIntervalPlugin("test", ConfigFactory.parseMap(
                Map.of("analysis-interval", configured))))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("unknown setting 'analysis-interval'")
            .hasMessageEndingWith("Known settings: max-data-points");
    }

    /** A plugin that analyzes every recorded tick and has no setting for it. */
    private static class FixedIntervalPlugin extends AbstractAnalyticsPlugin {
        FixedIntervalPlugin(String metricId, Config settings) {
            super(metricId, EVERY_RECORDED_TICK, new Settings(ConfigReader.ofEntry(settings, Settings.KEYS)));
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
            return null;
        }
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
}
