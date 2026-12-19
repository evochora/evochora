package org.evochora.datapipeline.resources.topics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link ArtemisTopicOptions} reads every option of a topic resource, takes none
 * for granted, rejects a metrics window below one second and rejects an option it does not know.
 */
@Tag("unit")
class ArtemisTopicOptionsTest {

    private static final Config COMPLETE = ConfigFactory.parseString("""
        broker-url = "vm://0"
        username = "tester"
        password = "secret"
        topic-name = "batches"
        claim-timeout = 300
        consumer-window-size = 0
        metrics-window-seconds = 30
        """);

    @Test
    void readsEveryOption() {
        assertThat(ArtemisTopicOptions.fromConfig("batch-topic", COMPLETE)).isEqualTo(
            new ArtemisTopicOptions("vm://0", "tester", "secret", "batches", 300, 0, 30));
    }

    @ParameterizedTest
    @ValueSource(strings = {"broker-url", "username", "password", "topic-name", "claim-timeout",
        "consumer-window-size", "metrics-window-seconds"})
    void aMissingOptionIsNamed(String option) {
        assertThatThrownBy(() -> ArtemisTopicOptions.fromConfig("batch-topic", COMPLETE.withoutPath(option)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Topic resource 'batch-topic': setting '" + option + "' is missing");
    }

    @Test
    void anUnknownOptionIsNamed() {
        assertThatThrownBy(() -> ArtemisTopicOptions.fromConfig("batch-topic",
                ConfigFactory.parseString("claimTimeout = 1").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("Topic resource 'batch-topic': unknown setting 'claimTimeout' (");
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void theMetricsWindowHasToBeAtLeastOneSecond(int seconds) {
        assertThatThrownBy(() -> ArtemisTopicOptions.fromConfig("batch-topic",
                ConfigFactory.parseString("metrics-window-seconds = " + seconds).withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Topic resource 'batch-topic': setting 'metrics-window-seconds' must be at least 1, but was "
                + seconds);
    }
}
