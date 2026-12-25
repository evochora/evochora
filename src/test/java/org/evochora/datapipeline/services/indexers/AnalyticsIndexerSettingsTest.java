package org.evochora.datapipeline.services.indexers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;

import org.evochora.datapipeline.api.analytics.AnalyticsPluginDefinition;
import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link AnalyticsIndexer.Settings} reads every setting of the service, takes none for
 * granted but the run to index, rejects a value that breaks a rule and rejects a setting it does not know.
 */
@Tag("unit")
class AnalyticsIndexerSettingsTest {

    private static final Config COMPLETE = ConfigFactory.parseString("""
        run-id = "20260101-run"
        metadata-poll-interval-ms = 100
        metadata-max-poll-duration-ms = 5000
        insert-batch-size = 3
        flush-timeout-ms = 2000
        max-retries = 4
        poll-interval-ms = 1000
        max-poll-duration-ms = 300000
        shutdown-timeout = 5
        plugins {
          births { class-name = "a.Births", settings {}, card { full-width = false } }
          age_distribution { class-name = "a.Ages", settings {} }
        }
        """);

    @Test
    void readsEverySetting() {
        AnalyticsIndexer.Settings settings = read(COMPLETE);

        assertThat(settings.base.metadataPollIntervalMs).isEqualTo(100);
        assertThat(settings.base.metadataMaxPollDurationMs).isEqualTo(5000);
        assertThat(settings.base.insertBatchSize).isEqualTo(3);
        assertThat(settings.base.flushTimeoutMs).isEqualTo(2000);
        assertThat(settings.base.maxRetries).isEqualTo(4);
        assertThat(settings.base.base.runId).hasValue("20260101-run");
        assertThat(settings.base.base.pollIntervalMs).isEqualTo(1000);
        assertThat(settings.base.base.maxPollDurationMs).isEqualTo(300000);
        assertThat(settings.plugins).extracting(AnalyticsPluginDefinition::name).containsExactly("age_distribution", "births");
    }

    @Test
    void aFaultInTheEntryOfAPluginNamesThePluginAndTheSetting() {
        assertThatThrownBy(() -> read(COMPLETE.withoutPath("plugins.births.settings")))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("analytics plugin 'births': setting 'settings' is missing");
    }

    @Test
    void anIndexerMayRunNoPlugin() {
        assertThat(read(ConfigFactory.parseString("plugins {}").withFallback(COMPLETE.withoutPath("plugins"))).plugins).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"metadata-poll-interval-ms", "metadata-max-poll-duration-ms", "insert-batch-size",
        "flush-timeout-ms", "max-retries", "poll-interval-ms", "max-poll-duration-ms",
        "shutdown-timeout", "plugins"})
    void aMissingSettingIsNamed(String setting) {
        assertThatThrownBy(() -> new AnalyticsIndexer<>("test", COMPLETE.withoutPath(setting), Map.of()))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting '" + setting + "' is missing");
    }

    @Test
    void theRunToIndexMayBeLeftOut() {
        assertThat(read(COMPLETE.withoutPath("run-id")).base.base.runId).isEmpty();
    }

    @Test
    void anUnknownSettingIsNamed() {
        assertThatThrownBy(() -> new AnalyticsIndexer<>("test",
                ConfigFactory.parseString("insertBatchSize = 1").withFallback(COMPLETE), Map.of()))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("unknown setting 'insertBatchSize'. Known settings: ")
            .hasMessageContaining("shutdown-timeout");
    }

    @ParameterizedTest
    @CsvSource({"insert-batch-size, 0, 1", "flush-timeout-ms, 0, 1", "max-retries, -1, 0"})
    void aValueBelowItsBoundIsRejected(String setting, int value, int bound) {
        assertThatThrownBy(() -> new AnalyticsIndexer<>("test",
                ConfigFactory.parseString(setting + " = " + value).withFallback(COMPLETE), Map.of()))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting '" + setting + "' must be at least " + bound + ", but was " + value);
    }

    private static AnalyticsIndexer.Settings read(Config config) {
        return new AnalyticsIndexer.Settings(ConfigReader.ofEntryWithoutKeyCheck(config));
    }
}
