package org.evochora.datapipeline.api.analytics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;

import org.evochora.datapipeline.api.contracts.SimulationMetadata;
import org.evochora.datapipeline.api.contracts.TickData;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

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
        TestPlugin plugin = new TestPlugin();
        plugin.configure("test", ConfigFactory.parseMap(Map.of("analysis-interval", 1)));

        assertThatThrownBy(() -> plugin.initialize(contextWithConfig("{ \"environment\": {} }")))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("samplingInterval");
    }

    @Test
    void initialize_failsOnInvalidRecordingInterval() {
        TestPlugin plugin = new TestPlugin();
        plugin.configure("test", ConfigFactory.parseMap(Map.of("analysis-interval", 1)));

        assertThatThrownBy(() -> plugin.initialize(contextWithConfig("{ \"samplingInterval\": 0 }")))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("not a valid recording interval");
    }

    @Test
    void tickInterval_failsWhenPluginWasInitializedWithoutContext() {
        TestPlugin plugin = new TestPlugin();
        plugin.configure("test", ConfigFactory.parseMap(Map.of("analysis-interval", 1)));
        plugin.initialize(null);

        assertThatThrownBy(() -> plugin.getTickInterval())
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("without an analytics context");
    }

    @Test
    void initialize_failsWhenContextCarriesNoRunConfiguration() {
        // A context whose metadata exists but states nothing would otherwise leave the intervals
        // unset, and the failure would surface inside the indexer's per-plugin bulkhead
        TestPlugin plugin = new TestPlugin();
        plugin.configure("test", ConfigFactory.parseMap(Map.of("analysis-interval", 1)));

        assertThatThrownBy(() -> plugin.initialize(contextWithConfig("")))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("carries no run configuration");
    }

    @Test
    void configure_rejectsAnIntervalBelowOne() {
        assertThatThrownBy(() -> new TestPlugin().configure("test", ConfigFactory.parseMap(
                Map.of("analysis-interval", 0))))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageContaining("'analysis-interval' must be at least 1");
    }

    @Test
    void initialize_failsWhenIntervalExceedsIntRange() {
        TestPlugin plugin = new TestPlugin();
        plugin.configure("test", ConfigFactory.parseMap(Map.of("analysis-interval", 1_000_000)));

        assertThatThrownBy(() -> plugin.initialize(contextWithConfig("{ \"samplingInterval\": 10000 }")))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("exceeds the supported range");
    }

    // ========================================================================
    // Test helpers
    // ========================================================================

    private TestPlugin initializedPlugin(Map<String, ?> configMap, int recordingInterval) {
        TestPlugin plugin = new TestPlugin();
        plugin.configure("test", ConfigFactory.parseMap(configMap));
        plugin.initialize(contextWithConfig("{ \"samplingInterval\": " + recordingInterval + " }"));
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
    void fixedSetting_isTakenWithoutBeingConfigured() {
        FixedIntervalPlugin plugin = new FixedIntervalPlugin();

        plugin.configure("test", ConfigFactory.empty());

        assertThat(plugin.getAnalysisInterval()).isEqualTo(1);
    }

    @Test
    void fixedSetting_refusesToBeConfigured() {
        assertThatThrownBy(() -> new FixedIntervalPlugin().configure("test", ConfigFactory.parseMap(
                Map.of("analysis-interval", 5))))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageContaining("analysis-interval")
            .hasMessageContaining("cannot be configured")
            .hasMessageContaining("every recording carries what happened since the previous one");
    }

    @Test
    void fixedSetting_refusesEvenAConfiguredValueThatAgrees() {
        // Two places holding the same number are two places that can drift apart, and the
        // configuration would then quietly win over the plugin that needs the value
        assertThatThrownBy(() -> new FixedIntervalPlugin().configure("test", ConfigFactory.parseMap(
                Map.of("analysis-interval", 1))))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageContaining("cannot be configured");
    }

    /** A plugin for which only one analysis interval is right. */
    private static class FixedIntervalPlugin extends TestPlugin {
        @Override
        protected Fixed fixedAnalysisInterval() {
            return new Fixed(1, "every recording carries what happened since the previous one");
        }
    }

    /** Minimal concrete plugin for testing AbstractAnalyticsPlugin. */
    private static class TestPlugin extends AbstractAnalyticsPlugin {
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
