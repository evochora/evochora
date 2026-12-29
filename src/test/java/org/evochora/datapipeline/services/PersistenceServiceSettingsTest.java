package org.evochora.datapipeline.services;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import java.util.Map;

import org.evochora.datapipeline.TestBindings;
import org.evochora.datapipeline.api.resources.IResource;
import org.evochora.datapipeline.api.resources.queues.IInputQueueResource;
import org.evochora.datapipeline.api.resources.storage.IBatchStorageWrite;
import org.evochora.datapipeline.api.resources.topics.ITopicWriter;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link PersistenceService} takes no setting for granted, rejects a value that breaks a
 * rule and rejects a setting it does not know.
 */
@Tag("unit")
class PersistenceServiceSettingsTest {

    private static final Config COMPLETE = ConfigFactory.parseString("""
        max-batch-size = 10
        batch-timeout = 30s
        retry-backoff = 100ms
        max-retry-backoff = 60000ms
        shutdown-timeout = 5s
        """);

    @ParameterizedTest
    @ValueSource(strings = {"max-batch-size", "batch-timeout", "retry-backoff", "max-retry-backoff",
        "shutdown-timeout"})
    void aMissingSettingIsNamed(String setting) {
        assertThatThrownBy(() -> new PersistenceService("test", COMPLETE.withoutPath(setting), TestBindings.of(Map.of())))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting '" + setting + "' is missing");
    }

    @Test
    void anUnknownSettingIsNamed() {
        assertThatThrownBy(() -> new PersistenceService("test",
                ConfigFactory.parseString("maxBatchSize = 1").withFallback(COMPLETE), TestBindings.of(Map.of())))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("unknown setting 'maxBatchSize'. Known settings: ")
            .hasMessageContaining("shutdown-timeout");
    }

    @ParameterizedTest
    @CsvSource({"max-batch-size, 0, 1", "batch-timeout, 0, 1ms", "retry-backoff, 0, 1ms", "max-retry-backoff, 0, 1ms"})
    void aValueBelowItsBoundIsRejected(String setting, String value, String bound) {
        assertThatThrownBy(() -> new PersistenceService("test",
                ConfigFactory.parseString(setting + " = " + value).withFallback(COMPLETE), TestBindings.of(Map.of())))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting '" + setting + "' must be at least " + bound + ", but was " + value);
    }

    @Test
    void aLongestWaitBelowTheFirstIsRejected() {
        assertThatThrownBy(() -> new PersistenceService("test",
                ConfigFactory.parseString("max-retry-backoff = 99ms").withFallback(COMPLETE), TestBindings.of(Map.of())))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'max-retry-backoff' must not be smaller than 'retry-backoff', but was 99ms and 100ms");
    }

    @Test
    void aLongestWaitEqualToTheFirstIsTaken() {
        Map<String, IResource> resources = Map.of("input", mock(IInputQueueResource.class),
            "storage", mock(IBatchStorageWrite.class), "topic", mock(ITopicWriter.class));

        assertThatCode(() -> new PersistenceService("test",
            ConfigFactory.parseString("max-retry-backoff = 100ms").withFallback(COMPLETE), TestBindings.of(resources))).doesNotThrowAnyException();
    }
}
