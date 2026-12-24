package org.evochora.datapipeline.utils.paths;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import com.typesafe.config.ConfigFactory;

/**
 * Unit tests for {@link FolderLevels}: which levels are accepted and which folder a tick falls into.
 */
@Tag("unit")
@ExtendWith(LogWatchExtension.class)
class FolderLevelsTest {

    private static final String SETTING = "folder-structure.levels";

    @Test
    void aTickLiesInTheFoldersOfItsQuotients() {
        FolderLevels levels = new FolderLevels(SETTING, List.of(100_000_000L, 100_000L));

        assertThat(levels.folderPath(123_456_789L)).isEqualTo("001/234");
        assertThat(levels.folderPath(0)).isEqualTo("000/000");
    }

    @Test
    void levelsThatCannotOrderTheirFoldersAreRefused() {
        assertArgumentRefused(List.of(), "must hold at least one level, but was []");
        assertArgumentRefused(List.of(100L, 0L), "must hold only levels of at least 1, but was [100, 0]");
        assertArgumentRefused(List.of(1000L, 300L), "must hold levels that each divide the one above into at most 1000 folders, "
            + "but was [1000, 300]");
        assertArgumentRefused(List.of(10_000L, 1L), "must hold levels that each divide the one above into at most 1000 folders, "
            + "but was [10000, 1]");
    }

    private static void assertArgumentRefused(List<Long> levels, String fault) {
        assertThatThrownBy(() -> new FolderLevels(SETTING, levels))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage(SETTING + " " + fault);
    }

    @Test
    void theLevelsOfABlockAreRead() {
        FolderLevels levels = read("folder-structure { levels = [100000000, 100000] }");

        assertThat(levels.levels()).containsExactly(100_000_000L, 100_000L);
        assertThat(levels.folderPath(123_456_789L)).isEqualTo("001/234");
    }

    @Test
    void levelsOfABlockThatCannotOrderTheirFoldersAreRefusedAsAFaultOfTheSetting() {
        assertRefused("folder-structure { levels = [] }",
            "setting 'folder-structure.levels' must hold at least one level, but was []");
        assertRefused("folder-structure { levels = [100, 0] }",
            "setting 'folder-structure.levels' must hold only levels of at least 1, but was [100, 0]");
        assertRefused("folder-structure { levels = [1000, 300] }",
            "setting 'folder-structure.levels' must hold levels that each divide the one above into at most 1000 folders, "
                + "but was [1000, 300]");
        assertRefused("folder-structure { levels = [10000, 1] }",
            "setting 'folder-structure.levels' must hold levels that each divide the one above into at most 1000 folders, "
                + "but was [10000, 1]");
    }

    @Test
    void aBlockWithoutLevelsOrWithAnUnknownKeyIsRefused() {
        assertRefused("folder-structure {}", "setting 'folder-structure.levels' is missing");
        assertRefused("folder-structure { levels = [10], depth = 2 }",
            "unknown setting 'folder-structure.depth'. Known settings: levels");
    }

    private static FolderLevels read(String settings) {
        return FolderLevels.read(ConfigReader.ofEntryWithoutKeyCheck(ConfigFactory.parseString(settings)), "folder-structure");
    }

    private static void assertRefused(String settings, String message) {
        assertThatThrownBy(() -> read(settings))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage(message);
    }

    @Test
    void aTickBeyondTheOutermostLevelHasNoFolder() {
        FolderLevels levels = new FolderLevels(SETTING, List.of(10L));

        assertThatThrownBy(() -> levels.folderPath(10_000L))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("configure a further level above 10");
    }
}
