package org.evochora.datapipeline.resources.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.File;

import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import com.typesafe.config.ConfigValueFactory;

/**
 * Tests that {@link FileSystemStorageResource.Settings} reads every setting of a storage resource, takes
 * none for granted, rejects a value outside its range and rejects a setting it does not know.
 */
@Tag("unit")
class FileSystemStorageResourceSettingsTest {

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
        FileSystemStorageResource.Settings settings = read(COMPLETE);

        assertThat(settings.rootDirectory).isEqualTo(new File(ROOT));
        assertThat(settings.base.folderLevels.levels()).containsExactly(1_000_000L, 1000L);
        assertThat(settings.base.metricsWindowSeconds).isEqualTo(15);
        assertThat(settings.base.compression.getName()).isEqualTo("zstd");
        assertThat(settings.base.compression.getLevel()).isEqualTo(5);
        assertThat(settings.base.nameEntryTimeoutMs).isEqualTo(250);
        assertThat(settings.base.createIfMissing).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"root-directory", "folder-structure", "folder-structure.levels",
        "metrics-window-seconds", "compression", "compression.enabled", "compression.codec", "compression.level",
        "name-entry-timeout-ms", "create-if-missing"})
    void aMissingSettingIsNamed(String setting) {
        assertThatThrownBy(() -> new FileSystemStorageResource("tick-storage", COMPLETE.withoutPath(setting)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting '" + setting + "' is missing");
    }

    @Test
    void aStorageWithoutCompressionNeedsNeitherCodecNorLevel() {
        FileSystemStorageResource.Settings settings = read(
            ConfigFactory.parseString("compression { enabled = false }").withFallback(COMPLETE.withoutPath("compression")));

        assertThat(settings.base.compression.getName()).isEqualTo("none");
    }

    @Test
    void anUnknownCodecIsRejected() {
        assertThatThrownBy(() -> new FileSystemStorageResource("tick-storage",
                ConfigFactory.parseString("compression.codec = lzma").withFallback(COMPLETE)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageContaining("lzma");
    }

    @Test
    void aLevelOutsideTheRangeOfTheCodecIsRejected() {
        assertThatThrownBy(() -> new FileSystemStorageResource("tick-storage",
                ConfigFactory.parseString("compression.level = 99").withFallback(COMPLETE)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageContaining("99");
    }

    @Test
    void aRelativeRootDirectoryIsRejected() {
        assertThatThrownBy(() -> new FileSystemStorageResource("tick-storage",
                ConfigFactory.parseString("root-directory = \"relative/data\"").withFallback(COMPLETE)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'root-directory' must be an absolute path, but was \"relative/data\"");
    }

    @Test
    void emptyFolderLevelsAreRejected() {
        assertThatThrownBy(() -> new FileSystemStorageResource("tick-storage",
                ConfigFactory.parseString("folder-structure.levels = []").withFallback(COMPLETE)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'folder-structure.levels' must hold at least one level, but was []");
    }

    @Test
    void aFolderLevelThatIsNotPositiveIsRejected() {
        assertThatThrownBy(() -> new FileSystemStorageResource("tick-storage",
                ConfigFactory.parseString("folder-structure.levels = [1000, 0]").withFallback(COMPLETE)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'folder-structure.levels' must hold only levels of at least 1, but was [1000, 0]");
    }

    @Test
    void aFolderLevelThatHoldsTooManyFoldersIsRejected() {
        assertThatThrownBy(() -> new FileSystemStorageResource("tick-storage",
                ConfigFactory.parseString("folder-structure.levels = [1000, 300]").withFallback(COMPLETE)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'folder-structure.levels' must hold levels that each divide the one above into at most 1000 folders, but was [1000, 300]");
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void aMetricsWindowHasToBePositive(int seconds) {
        assertThatThrownBy(() -> new FileSystemStorageResource("tick-storage",
                ConfigFactory.parseString("metrics-window-seconds = " + seconds).withFallback(COMPLETE)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'metrics-window-seconds' must be at least 1, but was "
                + seconds);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void theWaitForAnEntryHasToBePositive(int milliseconds) {
        assertThatThrownBy(() -> new FileSystemStorageResource("tick-storage",
                ConfigFactory.parseString("name-entry-timeout-ms = " + milliseconds).withFallback(COMPLETE)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'name-entry-timeout-ms' must be at least 1, but was "
                + milliseconds);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', value = {
        "root-directory = [a]           | 'root-directory' must be a string, but was a list",
        "folder-structure = 1           | 'folder-structure' must be a block, but was 1",
        "folder-structure.levels = [a]  | 'folder-structure.levels' must be a list of integers, but was a list with \"a\"",
        "metrics-window-seconds = many  | 'metrics-window-seconds' must be an integer, but was \"many\"",
        "compression = true             | 'compression' must be a block, but was true",
        "compression.enabled = maybe    | 'compression.enabled' must be a boolean, but was \"maybe\"",
        "compression.codec = [zstd]     | 'compression.codec' must be a string, but was a list",
        "compression.level = high       | 'compression.level' must be an integer, but was \"high\"",
        "name-entry-timeout-ms = soon   | 'name-entry-timeout-ms' must be an integer, but was \"soon\"",
        "create-if-missing = perhaps    | 'create-if-missing' must be a boolean, but was \"perhaps\""})
    void aSettingOfTheWrongTypeIsRejected(String setting, String fault) {
        assertThatThrownBy(() -> new FileSystemStorageResource("tick-storage",
                ConfigFactory.parseString(setting).withFallback(COMPLETE)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting " + fault);
    }

    @Test
    void anUnknownSettingIsNamed() {
        assertThatThrownBy(() -> new FileSystemStorageResource("tick-storage",
                ConfigFactory.parseString("rootDirectory = \"/data\"").withFallback(COMPLETE)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("unknown setting 'rootDirectory'. Known settings: ")
            .hasMessageContaining("name-entry-timeout-ms");
    }

    @Test
    void anUnknownSettingOfTheFolderStructureIsNamedByItsPath() {
        assertThatThrownBy(() -> new FileSystemStorageResource("tick-storage",
                ConfigFactory.parseString("folder-structure.depth = 2").withFallback(COMPLETE)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("unknown setting 'folder-structure.depth'. Known settings: ");
    }

    @Test
    void anUnknownSettingOfTheCompressionIsNamedByItsPath() {
        assertThatThrownBy(() -> new FileSystemStorageResource("tick-storage",
                ConfigFactory.parseString("compression.algorithm = zstd").withFallback(COMPLETE)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("unknown setting 'compression.algorithm'. Known settings: ");
    }

    private static FileSystemStorageResource.Settings read(Config config) {
        return new FileSystemStorageResource.Settings(ConfigReader.ofEntryWithoutKeyCheck(config));
    }
}
