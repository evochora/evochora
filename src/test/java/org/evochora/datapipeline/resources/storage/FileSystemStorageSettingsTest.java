package org.evochora.datapipeline.resources.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.File;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigException;
import com.typesafe.config.ConfigFactory;
import com.typesafe.config.ConfigValueFactory;

/**
 * Tests that {@link FileSystemStorageSettings} reads every setting of a storage resource, takes
 * none for granted, rejects a value outside its range and rejects a setting it does not know.
 */
@Tag("unit")
class FileSystemStorageSettingsTest {

    private static final String ROOT = new File(System.getProperty("java.io.tmpdir"), "storage").getAbsolutePath();

    private static final Config COMPLETE = ConfigFactory.parseString("""
        folder-structure { levels = [1000000, 1000] }
        metrics-window-seconds = 15
        compression {
            enabled = true
            codec = "zstd"
            level = 5
        }
        name-entry-timeout-ms = 250
        create-if-missing = false
        """).withValue("root-directory", ConfigValueFactory.fromAnyRef(ROOT));

    @Test
    void readsEverySetting() {
        FileSystemStorageSettings settings = FileSystemStorageSettings.fromConfig("tick-storage", COMPLETE);

        assertThat(settings.rootDirectory()).isEqualTo(new File(ROOT));
        assertThat(settings.folderLevels().levels()).containsExactly(1_000_000L, 1000L);
        assertThat(settings.metricsWindowSeconds()).isEqualTo(15);
        assertThat(settings.compression().getName()).isEqualTo("zstd");
        assertThat(settings.compression().getLevel()).isEqualTo(5);
        assertThat(settings.nameEntryTimeoutMs()).isEqualTo(250);
        assertThat(settings.createIfMissing()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"root-directory", "folder-structure", "folder-structure.levels",
        "metrics-window-seconds", "compression", "compression.enabled", "compression.codec", "compression.level",
        "name-entry-timeout-ms", "create-if-missing"})
    void aMissingSettingIsNamed(String setting) {
        assertThatThrownBy(() -> FileSystemStorageSettings.fromConfig("tick-storage", COMPLETE.withoutPath(setting)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Storage resource 'tick-storage': setting '" + setting + "' is missing");
    }

    @Test
    void aStorageWithoutCompressionNeedsNeitherCodecNorLevel() {
        FileSystemStorageSettings settings = FileSystemStorageSettings.fromConfig("tick-storage",
            ConfigFactory.parseString("compression { enabled = false }").withFallback(COMPLETE.withoutPath("compression")));

        assertThat(settings.compression().getName()).isEqualTo("none");
    }

    @Test
    void anUnknownCodecIsRejected() {
        assertThatThrownBy(() -> FileSystemStorageSettings.fromConfig("tick-storage",
                ConfigFactory.parseString("compression.codec = lzma").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("lzma");
    }

    @Test
    void aLevelOutsideTheRangeOfTheCodecIsRejected() {
        assertThatThrownBy(() -> FileSystemStorageSettings.fromConfig("tick-storage",
                ConfigFactory.parseString("compression.level = 99").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("99");
    }

    @Test
    void aRelativeRootDirectoryIsRejected() {
        assertThatThrownBy(() -> FileSystemStorageSettings.fromConfig("tick-storage",
                ConfigFactory.parseString("root-directory = \"relative/data\"").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("root-directory must be an absolute path for resource 'tick-storage': relative/data");
    }

    @Test
    void emptyFolderLevelsAreRejected() {
        assertThatThrownBy(() -> FileSystemStorageSettings.fromConfig("tick-storage",
                ConfigFactory.parseString("folder-structure.levels = []").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("folder-structure.levels cannot be empty");
    }

    @Test
    void aFolderLevelThatIsNotPositiveIsRejected() {
        assertThatThrownBy(() -> FileSystemStorageSettings.fromConfig("tick-storage",
                ConfigFactory.parseString("folder-structure.levels = [1000, 0]").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("folder-structure.levels [1000, 0]: all folder levels must be positive");
    }

    @Test
    void aFolderLevelThatHoldsTooManyFoldersIsRejected() {
        assertThatThrownBy(() -> FileSystemStorageSettings.fromConfig("tick-storage",
                ConfigFactory.parseString("folder-structure.levels = [1000, 300]").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("folder-structure.levels [1000, 300]: level 300 must divide level 1000");
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void aMetricsWindowHasToBePositive(int seconds) {
        assertThatThrownBy(() -> FileSystemStorageSettings.fromConfig("tick-storage",
                ConfigFactory.parseString("metrics-window-seconds = " + seconds).withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Storage resource 'tick-storage': setting 'metrics-window-seconds' must be at least 1, but was "
                + seconds);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void theWaitForAnEntryHasToBePositive(int milliseconds) {
        assertThatThrownBy(() -> FileSystemStorageSettings.fromConfig("tick-storage",
                ConfigFactory.parseString("name-entry-timeout-ms = " + milliseconds).withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Storage resource 'tick-storage': setting 'name-entry-timeout-ms' must be at least 1, but was "
                + milliseconds);
    }

    @ParameterizedTest
    @ValueSource(strings = {"root-directory = [a]", "folder-structure = 1", "folder-structure.levels = [a]",
        "metrics-window-seconds = many", "compression = true", "compression.enabled = maybe",
        "compression.codec = [zstd]", "compression.level = high", "name-entry-timeout-ms = soon",
        "create-if-missing = perhaps"})
    void aSettingOfTheWrongTypeIsRejected(String setting) {
        assertThatThrownBy(() -> FileSystemStorageSettings.fromConfig("tick-storage",
                ConfigFactory.parseString(setting).withFallback(COMPLETE)))
            .isInstanceOf(ConfigException.WrongType.class);
    }

    @Test
    void anUnknownSettingIsNamed() {
        assertThatThrownBy(() -> FileSystemStorageSettings.fromConfig("tick-storage",
                ConfigFactory.parseString("rootDirectory = \"/data\"").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("Storage resource 'tick-storage': unknown setting 'rootDirectory' (");
    }

    @Test
    void anUnknownSettingOfTheFolderStructureIsNamedByItsPath() {
        assertThatThrownBy(() -> FileSystemStorageSettings.fromConfig("tick-storage",
                ConfigFactory.parseString("folder-structure.depth = 2").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("Storage resource 'tick-storage': unknown setting 'folder-structure.depth' (");
    }

    @Test
    void anUnknownSettingOfTheCompressionIsNamedByItsPath() {
        assertThatThrownBy(() -> FileSystemStorageSettings.fromConfig("tick-storage",
                ConfigFactory.parseString("compression.algorithm = zstd").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("Storage resource 'tick-storage': unknown setting 'compression.algorithm' (");
    }
}
