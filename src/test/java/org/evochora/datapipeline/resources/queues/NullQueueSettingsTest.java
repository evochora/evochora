package org.evochora.datapipeline.resources.queues;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link NullQueueSettings} reads every setting of a queue resource, takes none for
 * granted and rejects a setting it does not know.
 */
@Tag("unit")
class NullQueueSettingsTest {

    private static final Config COMPLETE = ConfigFactory.parseString("metrics-window-seconds = 30");

    @Test
    void readsEverySetting() {
        NullQueueSettings settings = NullQueueSettings.fromConfig("tick-queue-null", COMPLETE);

        assertThat(settings.metricsWindowSeconds()).isEqualTo(30);
    }

    @Test
    void aMissingSettingIsNamed() {
        assertThatThrownBy(() -> NullQueueSettings.fromConfig("tick-queue-null",
                COMPLETE.withoutPath("metrics-window-seconds")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Queue resource 'tick-queue-null': setting 'metrics-window-seconds' is missing");
    }

    @Test
    void anUnknownSettingIsNamed() {
        assertThatThrownBy(() -> NullQueueSettings.fromConfig("tick-queue-null",
                ConfigFactory.parseString("metricsWindowSeconds = 1").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("Queue resource 'tick-queue-null': unknown setting 'metricsWindowSeconds' (");
    }
}
