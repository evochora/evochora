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
 * Tests that {@link ArtemisTopicResource} takes no setting for granted, rejects a value outside its
 * range and rejects a setting it does not know.
 */
@Tag("unit")
class ArtemisTopicResourceSettingsTest {

    /** A server no test starts, so that a resource with complete settings finds no broker. */
    private static final int SERVER_ID = 948;

    private static final Config COMPLETE = ConfigFactory.parseString("""
        broker-url = "vm://948"
        username = "tester"
        password = "secret"
        topic-name = "batches"
        claim-timeout = 300
        consumer-window-size = 0
        metrics-window-seconds = 30
        redelivery-delay-ms = 5000
        redelivery-multiplier = 2.0
        max-redelivery-delay-ms = 300000
        max-size = 20971520
        page-size = 10485760
        """);

    @ParameterizedTest
    @ValueSource(strings = {"broker-url", "username", "password", "topic-name", "claim-timeout",
        "consumer-window-size", "metrics-window-seconds", "redelivery-delay-ms", "redelivery-multiplier",
        "max-redelivery-delay-ms", "max-size", "page-size"})
    void aMissingSettingIsNamed(String setting) {
        assertThatThrownBy(() -> new ArtemisTopicResource<>("batch-topic", COMPLETE.withoutPath(setting)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting '" + setting + "' is missing");
    }

    @Test
    void anUnknownSettingIsNamed() {
        assertThatThrownBy(() -> new ArtemisTopicResource<>("batch-topic",
                ConfigFactory.parseString("claimTimeout = 1").withFallback(COMPLETE)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("unknown setting 'claimTimeout'. Known settings: ")
            .hasMessageContaining("metrics-window-seconds");
    }

    /** A limit below 1 is rejected too, as Artemis takes -1 for an address without one, whose memory nothing bounds. */
    @ParameterizedTest
    @CsvSource({
        "redelivery-delay-ms, -1, at least 0, -1",
        "redelivery-multiplier, 0.5, at least 1, 0.5",
        "claim-timeout, -1, at least 0, -1",
        "consumer-window-size, -1, at least 0, -1",
        "consumer-window-size, 2GiB, at most 2147483647, 2GiB",
        "max-size, 0, at least 1, 0",
        "max-size, -1, at least 1, -1",
        "page-size, 0, at least 1, 0",
        "page-size, 1073741824, at most 1073741823, 1073741824"})
    void aValueOutOfItsRangeIsRejected(String setting, String value, String bound, String shown) {
        assertThatThrownBy(() -> new ArtemisTopicResource<>("batch-topic",
                ConfigFactory.parseString(setting + " = " + value).withFallback(COMPLETE)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting '" + setting + "' must be " + bound + ", but was " + shown);
    }

    @Test
    void theValuesAtTheEdgeOfTheirRangeAreTaken() {
        assertThatThrownBy(() -> new ArtemisTopicResource<>("batch-topic", ConfigFactory.parseString("""
                redelivery-delay-ms = 0
                redelivery-multiplier = 1
                max-redelivery-delay-ms = 0
                max-size = 1073741823
                page-size = 1073741823
                """).withFallback(COMPLETE)))
            .as("the settings are taken, and only the broker they name is missing")
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("no broker with server-id=" + SERVER_ID + " is running");
    }

    @Test
    void aPageGreaterThanTheMemoryLimitIsRejected() {
        assertThatThrownBy(() -> new ArtemisTopicResource<>("batch-topic",
                ConfigFactory.parseString("max-size = 20MiB, page-size = 30MiB").withFallback(COMPLETE)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'page-size' must not be greater than "
                + "'max-size', but was 30MiB and 20MiB");
    }

    @Test
    void aLongestRedeliveryDelayBelowTheFirstIsRejected() {
        assertThatThrownBy(() -> new ArtemisTopicResource<>("batch-topic",
                ConfigFactory.parseString("redelivery-delay-ms = 100, max-redelivery-delay-ms = 99").withFallback(COMPLETE)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'max-redelivery-delay-ms' must not be smaller than "
                + "'redelivery-delay-ms', but was 99 and 100");
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void theMetricsWindowHasToBeAtLeastOneSecond(int seconds) {
        assertThatThrownBy(() -> new ArtemisTopicResource<>("batch-topic",
                ConfigFactory.parseString("metrics-window-seconds = " + seconds).withFallback(COMPLETE)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'metrics-window-seconds' must be at least 1, but was "
                + seconds);
    }
}
