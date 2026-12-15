package org.evochora.datapipeline.resources.queues;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link NullQueueOptions} reads every option of a queue resource and takes none for
 * granted.
 */
@Tag("unit")
class NullQueueOptionsTest {

    private static final Config COMPLETE = ConfigFactory.parseString("metricsWindowSeconds = 30");

    @Test
    void readsEveryOption() {
        NullQueueOptions options = NullQueueOptions.fromConfig("tick-queue-null", COMPLETE);

        assertThat(options.metricsWindowSeconds()).isEqualTo(30);
    }

    @Test
    void aMissingOptionIsNamed() {
        assertThatThrownBy(() -> NullQueueOptions.fromConfig("tick-queue-null",
                COMPLETE.withoutPath("metricsWindowSeconds")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Queue resource 'tick-queue-null': setting 'metricsWindowSeconds' is missing");
    }
}
