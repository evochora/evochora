package org.evochora.datapipeline.resources.topics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.evochora.util.ConfigReader;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link ArtemisTopicResource.Settings} reads every setting of a topic resource, takes none
 * for granted, rejects a value outside its range and rejects a setting it does not know.
 */
@Tag("unit")
class ArtemisTopicResourceSettingsTest {

    private static final Config COMPLETE = ConfigFactory.parseString("""
        broker-url = "vm://0"
        username = "tester"
        password = "secret"
        topic-name = "batches"
        claim-timeout = 300
        consumer-window-size = 0
        metrics-window-seconds = 30
        redelivery-delay-ms = 5000
        redelivery-multiplier = 2.0
        max-redelivery-delay-ms = 300000
        max-size-bytes = 20971520
        page-size-bytes = 10485760
        """);

    @Test
    void readsEverySetting() {
        ArtemisTopicResource.Settings settings = read(COMPLETE);

        assertThat(settings.brokerUrl).isEqualTo("vm://0");
        assertThat(settings.username).isEqualTo("tester");
        assertThat(settings.password).isEqualTo("secret");
        assertThat(settings.topicName).isEqualTo("batches");
        assertThat(settings.claimTimeoutSeconds).isEqualTo(300);
        assertThat(settings.consumerWindowSize).isZero();
        assertThat(settings.redeliveryDelayMs).isEqualTo(5000);
        assertThat(settings.redeliveryMultiplier).isEqualTo(2.0);
        assertThat(settings.maxRedeliveryDelayMs).isEqualTo(300000);
        assertThat(settings.maxSizeBytes).isEqualTo(20971520);
        assertThat(settings.pageSizeBytes).isEqualTo(10485760);
        assertThat(settings.base.metricsWindowSeconds).isEqualTo(30);
    }

    @ParameterizedTest
    @ValueSource(strings = {"broker-url", "username", "password", "topic-name", "claim-timeout",
        "consumer-window-size", "metrics-window-seconds", "redelivery-delay-ms", "redelivery-multiplier",
        "max-redelivery-delay-ms", "max-size-bytes", "page-size-bytes"})
    void aMissingSettingIsNamed(String setting) {
        assertThatThrownBy(() -> new ArtemisTopicResource<>("batch-topic", COMPLETE.withoutPath(setting)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Topic resource 'batch-topic': setting '" + setting + "' is missing");
    }

    @Test
    void anUnknownSettingIsNamed() {
        assertThatThrownBy(() -> new ArtemisTopicResource<>("batch-topic",
                ConfigFactory.parseString("claimTimeout = 1").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("Topic resource 'batch-topic': unknown setting 'claimTimeout' (")
            .hasMessageContaining("metrics-window-seconds");
    }

    /** A limit below 1 is rejected too, as Artemis takes -1 for an address without one, whose memory nothing bounds. */
    @ParameterizedTest
    @CsvSource({
        "redelivery-delay-ms, -1, at least 0, -1",
        "redelivery-multiplier, 0.5, at least 1, 0.5",
        "max-size-bytes, 0, at least 1, 0",
        "max-size-bytes, -1, at least 1, -1",
        "page-size-bytes, 0, at least 1, 0",
        "page-size-bytes, 1073741824, at most 1073741823, 1073741824"})
    void aValueOutOfItsRangeIsRejected(String setting, String value, String bound, String shown) {
        assertThatThrownBy(() -> new ArtemisTopicResource<>("batch-topic",
                ConfigFactory.parseString(setting + " = " + value).withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Topic resource 'batch-topic': setting '" + setting + "' must be " + bound + ", but was " + shown);
    }

    @Test
    void theValuesAtTheEdgeOfTheirRangeAreTaken() {
        ArtemisTopicResource.Settings settings = read(ConfigFactory.parseString("""
            redelivery-delay-ms = 0
            redelivery-multiplier = 1
            max-redelivery-delay-ms = 0
            max-size-bytes = 1073741823
            page-size-bytes = 1073741823
            """).withFallback(COMPLETE));

        assertThat(settings.redeliveryDelayMs).isZero();
        assertThat(settings.redeliveryMultiplier).isEqualTo(1.0);
        assertThat(settings.maxRedeliveryDelayMs).isZero();
        assertThat(settings.pageSizeBytes).isEqualTo(1073741823);
    }

    @Test
    void aPageGreaterThanTheMemoryLimitIsRejected() {
        assertThatThrownBy(() -> new ArtemisTopicResource<>("batch-topic",
                ConfigFactory.parseString("max-size-bytes = 1000, page-size-bytes = 1001").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Topic resource 'batch-topic': setting 'page-size-bytes' must not be greater than "
                + "'max-size-bytes', but was 1001 and 1000");
    }

    @Test
    void aLongestRedeliveryDelayBelowTheFirstIsRejected() {
        assertThatThrownBy(() -> new ArtemisTopicResource<>("batch-topic",
                ConfigFactory.parseString("redelivery-delay-ms = 100, max-redelivery-delay-ms = 99").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Topic resource 'batch-topic': setting 'max-redelivery-delay-ms' must not be smaller than "
                + "'redelivery-delay-ms', but was 99 and 100");
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void theMetricsWindowHasToBeAtLeastOneSecond(int seconds) {
        assertThatThrownBy(() -> new ArtemisTopicResource<>("batch-topic",
                ConfigFactory.parseString("metrics-window-seconds = " + seconds).withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Topic resource 'batch-topic': setting 'metrics-window-seconds' must be at least 1, but was "
                + seconds);
    }

    private static ArtemisTopicResource.Settings read(Config config) {
        return new ArtemisTopicResource.Settings(new ConfigReader("Topic resource 'batch-topic'", config));
    }
}
