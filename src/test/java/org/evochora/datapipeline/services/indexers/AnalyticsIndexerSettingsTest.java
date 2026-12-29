package org.evochora.datapipeline.services.indexers;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import java.util.Map;

import org.evochora.datapipeline.TestBindings;
import org.evochora.datapipeline.api.resources.IResource;
import org.evochora.datapipeline.api.resources.analytics.IAnalyticsDataWriter;
import org.evochora.datapipeline.api.resources.database.IResourceSchemaAwareMetadataReader;
import org.evochora.datapipeline.api.resources.storage.IResourceBatchStorageRead;
import org.evochora.datapipeline.api.resources.topics.IResourceTopicReader;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link AnalyticsIndexer} takes no setting for granted but the run to index, rejects a
 * value that breaks a rule and rejects a setting it does not know.
 */
@Tag("unit")
class AnalyticsIndexerSettingsTest {

    private static final Config COMPLETE = ConfigFactory.parseString("""
        run-id = "20260101-run"
        metadata-poll-interval = 100ms
        metadata-max-poll-duration = 5000ms
        insert-batch-size = 3
        flush-timeout = 2000ms
        poll-interval = 1000ms
        max-poll-duration = 300000ms
        shutdown-timeout = 5s
        plugins {
          births { class-name = "a.Births", settings {}, card { full-width = false } }
          age_distribution { class-name = "a.Ages", settings {} }
        }
        """);

    @Test
    void aFaultInTheEntryOfAPluginNamesThePluginAndTheSetting() {
        assertThatThrownBy(() -> new AnalyticsIndexer<>("test", COMPLETE.withoutPath("plugins.births.class-name"), TestBindings.of(Map.of())))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("analytics plugin 'births': setting 'class-name' is missing");
    }

    @Test
    void anIndexerMayRunNoPlugin() {
        Map<String, IResource> resources = Map.of("storage", mock(IResourceBatchStorageRead.class),
            "topic", mock(IResourceTopicReader.class),
            "metadata", mock(IResourceSchemaAwareMetadataReader.class),
            "analytics-output", mock(IAnalyticsDataWriter.class));

        assertThatCode(() -> new AnalyticsIndexer<>("test",
            ConfigFactory.parseString("plugins {}").withFallback(COMPLETE.withoutPath("plugins")), TestBindings.of(resources)))
            .doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {"metadata-poll-interval", "metadata-max-poll-duration", "insert-batch-size",
        "flush-timeout", "poll-interval", "max-poll-duration",
        "shutdown-timeout", "plugins"})
    void aMissingSettingIsNamed(String setting) {
        assertThatThrownBy(() -> new AnalyticsIndexer<>("test", COMPLETE.withoutPath(setting), TestBindings.of(Map.of())))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting '" + setting + "' is missing");
    }

    @Test
    void anUnknownSettingIsNamed() {
        assertThatThrownBy(() -> new AnalyticsIndexer<>("test",
                ConfigFactory.parseString("insertBatchSize = 1").withFallback(COMPLETE), TestBindings.of(Map.of())))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("unknown setting 'insertBatchSize'. Known settings: ")
            .hasMessageContaining("shutdown-timeout");
    }

    @ParameterizedTest
    @CsvSource({"insert-batch-size, 0, 1", "flush-timeout, 0, 1ms", "poll-interval, 0, 1ms",
        "metadata-poll-interval, 0, 1ms", "max-retries, -1, 0"})
    void aValueBelowItsBoundIsRejected(String setting, String value, String bound) {
        assertThatThrownBy(() -> new AnalyticsIndexer<>("test",
                ConfigFactory.parseString(setting + " = " + value).withFallback(COMPLETE), TestBindings.of(Map.of())))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting '" + setting + "' must be at least " + bound + ", but was " + value);
    }
}
