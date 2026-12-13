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
 * Tests that {@link ArtemisTopicOptions} reads every option of a topic resource and takes none
 * for granted.
 */
@Tag("unit")
class ArtemisTopicOptionsTest {

    private static final Config COMPLETE = ConfigFactory.parseString("""
        brokerUrl = "vm://0"
        username = "tester"
        password = "secret"
        topicName = "batches"
        claimTimeout = 300
        consumerWindowSize = 0
        maxPoolConnections = 1
        maxSizeBytesForEstimation = 20971520
        """);

    @Test
    void readsEveryOption() {
        assertThat(ArtemisTopicOptions.fromConfig("batch-topic", COMPLETE)).isEqualTo(
            new ArtemisTopicOptions("vm://0", "tester", "secret", "batches", 300, 0, 1, 20971520));
    }

    @ParameterizedTest
    @ValueSource(strings = {"brokerUrl", "username", "password", "topicName", "claimTimeout",
        "consumerWindowSize", "maxPoolConnections", "maxSizeBytesForEstimation"})
    void aMissingOptionIsNamed(String option) {
        assertThatThrownBy(() -> ArtemisTopicOptions.fromConfig("batch-topic", COMPLETE.withoutPath(option)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Topic resource 'batch-topic': setting '" + option + "' is missing");
    }
}
