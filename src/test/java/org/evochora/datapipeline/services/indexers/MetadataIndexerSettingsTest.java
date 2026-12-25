package org.evochora.datapipeline.services.indexers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;

import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link MetadataIndexer.Settings} reads every setting of the service, takes none for
 * granted but the run to index and rejects a setting it does not know.
 */
@Tag("unit")
class MetadataIndexerSettingsTest {

    private static final Config COMPLETE = ConfigFactory.parseString("""
        run-id = "20260101-run"
        topic-poll-timeout-ms = 30000
        poll-interval-ms = 1000
        max-poll-duration-ms = 300000
        shutdown-timeout = 5
        """);

    @Test
    void readsEverySetting() {
        MetadataIndexer.Settings settings = read(COMPLETE);

        assertThat(settings.topicPollTimeoutMs).isEqualTo(30000);
        assertThat(settings.base.runId).hasValue("20260101-run");
        assertThat(settings.base.pollIntervalMs).isEqualTo(1000);
        assertThat(settings.base.maxPollDurationMs).isEqualTo(300000);
    }

    @ParameterizedTest
    @ValueSource(strings = {"topic-poll-timeout-ms", "poll-interval-ms", "max-poll-duration-ms", "shutdown-timeout"})
    void aMissingSettingIsNamed(String setting) {
        assertThatThrownBy(() -> new MetadataIndexer<>("test", COMPLETE.withoutPath(setting), Map.of()))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting '" + setting + "' is missing");
    }

    @Test
    void theRunToIndexMayBeLeftOut() {
        assertThat(read(COMPLETE.withoutPath("run-id")).base.runId).isEmpty();
    }

    @Test
    void anUnknownSettingIsNamed() {
        assertThatThrownBy(() -> new MetadataIndexer<>("test",
                ConfigFactory.parseString("topicPollTimeoutMs = 1").withFallback(COMPLETE), Map.of()))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("unknown setting 'topicPollTimeoutMs'. Known settings: ")
            .hasMessageContaining("shutdown-timeout");
    }

    private static MetadataIndexer.Settings read(Config config) {
        return new MetadataIndexer.Settings(ConfigReader.ofEntryWithoutKeyCheck(config));
    }
}
