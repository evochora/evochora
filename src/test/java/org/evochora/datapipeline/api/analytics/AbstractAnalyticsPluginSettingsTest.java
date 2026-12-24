package org.evochora.datapipeline.api.analytics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.evochora.datapipeline.api.contracts.TickData;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * The settings a plugin is configured with are read strictly: the analysis interval is required
 * where the plugin does not fix it, a key neither common nor named by the plugin is refused, and
 * the name of another metric a plugin builds on is required and not empty.
 */
@Tag("unit")
class AbstractAnalyticsPluginSettingsTest {

    @Test
    void theAnalysisIntervalIsRequired() {
        assertThatThrownBy(() -> new TestPlugin().configure("test", ConfigFactory.empty()))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("metric 'test': setting 'analysis-interval' is missing");
    }

    @Test
    void aKeyThePluginDoesNotKnowIsRefusedNamingTheKnownOnes() {
        assertThatThrownBy(() -> new CompanionPlugin().configure("test", ConfigFactory.parseString("""
                analysis-interval = 1, births-metric-id = "births", samplingInterval = 1
                """)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("metric 'test': unknown setting 'samplingInterval'")
            .hasMessageEndingWith("Known settings: analysis-interval, births-metric-id, max-data-points");
    }

    @Test
    void aSettingOfAnotherPluginIsRefused() {
        assertThatThrownBy(() -> new TestPlugin().configure("test", ConfigFactory.parseString("""
                analysis-interval = 1, births-metric-id = "births"
                """)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("metric 'test': unknown setting 'births-metric-id'");
    }

    @Test
    void theNameOfAnotherMetricIsReadThroughTheBaseClass() {
        CompanionPlugin plugin = new CompanionPlugin();

        plugin.configure("test", ConfigFactory.parseString("analysis-interval = 1, births-metric-id = \"life_table\""));

        assertThat(plugin.birthsMetricId).isEqualTo("life_table");
    }

    @Test
    void aMissingNameOfAnotherMetricIsRefused() {
        assertThatThrownBy(() -> new CompanionPlugin().configure("test",
                ConfigFactory.parseString("analysis-interval = 1")))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("metric 'test': setting 'births-metric-id' is missing");
    }

    @Test
    void anEmptyNameOfAnotherMetricIsRefused() {
        assertThatThrownBy(() -> new CompanionPlugin().configure("test", ConfigFactory.parseString(
                "analysis-interval = 1, births-metric-id = \" \"")))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("metric 'test': setting 'births-metric-id' names the metric holding the births of a test and"
                + " cannot be empty");
    }

    @Test
    void theForbiddenIntervalIsRefusedWithThePluginsReason() {
        assertThatThrownBy(() -> new FixedIntervalPlugin().configure("test",
                ConfigFactory.parseString("analysis-interval = 1")))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("metric 'test': setting 'analysis-interval' is 1 for this metric and cannot be configured, because every"
                + " recording carries what happened since the previous one; remove it from the configuration");
    }

    @Test
    void aPluginThatNamesACommonSettingAsItsOwnIsAFaultOfThePlugin() {
        assertThatThrownBy(() -> new CommonSettingAsOwnPlugin().configure("test",
                ConfigFactory.parseString("analysis-interval = 1")))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("Key 'max-data-points' is entered twice");
    }

    /** A plugin that reads the name of the metric holding the births. */
    private static class CompanionPlugin extends TestPlugin {
        private static final String BIRTHS_METRIC_ID = "births-metric-id";

        private String birthsMetricId;

        @Override
        public void configure(String metricId, Config settings) {
            super.configure(metricId, settings);
            this.birthsMetricId = otherMetricId(BIRTHS_METRIC_ID, "the births of a test");
        }

        @Override
        protected List<String> additionalSettings() {
            return List.of(BIRTHS_METRIC_ID);
        }
    }

    /** A plugin for which only one analysis interval is right. */
    private static class FixedIntervalPlugin extends TestPlugin {
        @Override
        protected Fixed fixedAnalysisInterval() {
            return new Fixed(1, "every recording carries what happened since the previous one");
        }
    }

    /** A plugin that names a common setting among its own. */
    private static class CommonSettingAsOwnPlugin extends TestPlugin {
        @Override
        protected List<String> additionalSettings() {
            return List.of("max-data-points");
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
            return null;
        }
    }
}
