package org.evochora.datapipeline.services.indexers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link AbstractIndexer.Settings} reads every setting of the service, takes none for
 * granted but the run to index and rejects a setting it does not know.
 */
@Tag("unit")
class AbstractIndexerSettingsTest {

    private static final Config COMPLETE = ConfigFactory.parseString("""
        run-id = "20260101-run"
        poll-interval-ms = 1000
        max-poll-duration-ms = 300000
        shutdown-timeout = 5
        """);

    @Test
    void readsEverySetting() {
        AbstractIndexer.Settings settings = read(COMPLETE);

        assertThat(settings.runId).hasValue("20260101-run");
        assertThat(settings.pollIntervalMs).isEqualTo(1000);
        assertThat(settings.maxPollDurationMs).isEqualTo(300000);
    }

    @ParameterizedTest
    @ValueSource(strings = {"poll-interval-ms", "max-poll-duration-ms", "shutdown-timeout"})
    void aMissingSettingIsNamed(String setting) {
        assertThatThrownBy(() -> read(COMPLETE.withoutPath(setting)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting '" + setting + "' is missing");
    }

    @Test
    void theRunToIndexMayBeLeftOut() {
        assertThat(read(COMPLETE.withoutPath("run-id")).runId).isEmpty();
    }

    @Test
    void anUnknownSettingIsNamed() {
        assertThatThrownBy(() -> read(ConfigFactory.parseString("runId = 1").withFallback(COMPLETE)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("unknown setting 'runId'. Known settings: ")
            .hasMessageContaining("shutdown-timeout");
    }

    private static AbstractIndexer.Settings read(Config config) {
        return new AbstractIndexer.Settings(ConfigReader.ofEntry(config, AbstractIndexer.Settings.KEYS));
    }
}
