package org.evochora.datapipeline.resources.topics;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link H2TopicResource} takes no setting but the size of the page cache for granted, rejects a value
 * outside its range and rejects a setting it does not know. No test opens a database.
 */
@Tag("unit")
class H2TopicResourceSettingsTest {

    private static final Config COMPLETE = ConfigFactory.parseString("jdbc-url = \"jdbc:h2:mem:not-opened\"")
        .withFallback(H2TopicConfigs.settings());

    @ParameterizedTest
    @ValueSource(strings = {"jdbc-url", "username", "password", "max-pool-size", "min-idle", "metrics-window",
        "claim-timeout", "poll-interval"})
    void aMissingSettingIsNamed(String setting) {
        assertThatThrownBy(() -> new H2TopicResource<>("batch-topic", COMPLETE.withoutPath(setting)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting '" + setting + "' is missing");
    }

    @Test
    void anUnknownSettingIsNamed() {
        assertThatThrownBy(() -> new H2TopicResource<>("batch-topic", with("claimConflictWindowSeconds = 1")))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("unknown setting 'claimConflictWindowSeconds'. Known settings: cache-size, ");
    }

    @ParameterizedTest
    @CsvSource({
        "max-pool-size, 0, at least 1",
        "min-idle, -1, at least 0",
        "metrics-window, 0, at least 1s",
        "claim-timeout, -1s, at least 0s",
        "claim-timeout, 1500ms, a whole number of seconds",
        "claim-timeout, 24856d, at most 2147483647s",
        "poll-interval, 0, at least 1ms",
        "cache-size, 0, at least 1MiB",
        "cache-size, 64MB, a multiple of 1MiB",
        "cache-size, 4TiB, at most 2097151MiB"})
    void aValueOutOfItsRangeIsRejected(String setting, String value, String bound) {
        assertThatThrownBy(() -> new H2TopicResource<>("batch-topic", with(setting + " = " + value)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting '" + setting + "' must be " + bound + ", but was " + value);
    }

    @Test
    void morePermanentlyIdleConnectionsThanThePoolOpensAreRejected() {
        assertThatThrownBy(() -> new H2TopicResource<>("batch-topic", with("max-pool-size = 2, min-idle = 3")))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'min-idle' must not be greater than 'max-pool-size', but was 3 and 2");
    }

    private static Config with(String settings) {
        return ConfigFactory.parseString(settings).withFallback(COMPLETE);
    }
}
