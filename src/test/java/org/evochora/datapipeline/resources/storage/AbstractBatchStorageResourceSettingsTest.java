package org.evochora.datapipeline.resources.storage;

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
 * Tests that {@link AbstractBatchStorageResource.Settings} reads the settings every batch storage has
 * from the reader of an implementation, takes none for granted and rejects a value outside its range.
 */
@Tag("unit")
class AbstractBatchStorageResourceSettingsTest {

    private static final Config COMPLETE = ConfigFactory.parseString("""
        folder-structure { levels = [1000000, 1000] }
        metrics-window-seconds = 15
        compression { enabled = true, codec = "zstd", level = 5 }
        name-entry-timeout-ms = 250
        create-if-missing = false
        """);

    @Test
    void readsEverySetting() {
        AbstractBatchStorageResource.Settings settings = read(COMPLETE);

        assertThat(settings.compression.getName()).isEqualTo("zstd");
        assertThat(settings.compression.getLevel()).isEqualTo(5);
        assertThat(settings.folderLevels.levels()).containsExactly(1_000_000L, 1000L);
        assertThat(settings.metricsWindowSeconds).isEqualTo(15);
        assertThat(settings.nameEntryTimeoutMs).isEqualTo(250);
        assertThat(settings.createIfMissing).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"folder-structure", "folder-structure.levels", "metrics-window-seconds", "compression",
        "name-entry-timeout-ms", "create-if-missing"})
    void aMissingSettingIsNamed(String setting) {
        assertThatThrownBy(() -> read(COMPLETE.withoutPath(setting)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Storage resource 'any': setting '" + setting + "' is missing");
    }

    @ParameterizedTest
    @CsvSource({"metrics-window-seconds, 0", "metrics-window-seconds, -1", "name-entry-timeout-ms, 0",
        "name-entry-timeout-ms, -1"})
    void aValueBelowOneIsRejected(String setting, int value) {
        assertThatThrownBy(() -> read(ConfigFactory.parseString(setting + " = " + value).withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Storage resource 'any': setting '" + setting + "' must be at least 1, but was " + value);
    }

    private static AbstractBatchStorageResource.Settings read(Config settings) {
        return new AbstractBatchStorageResource.Settings(new ConfigReader("Storage resource 'any'", settings,
            AbstractBatchStorageResource.Settings.KEYS));
    }
}
