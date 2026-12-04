package org.evochora.datapipeline.utils.paths;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;

import org.evochora.junit.extensions.logging.LogWatchExtension;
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

    @Test
    void aTickLiesInTheFoldersOfItsQuotients() {
        FolderLevels levels = new FolderLevels(List.of(100_000_000L, 100_000L));

        assertThat(levels.folderPath(123_456_789L)).isEqualTo("001/234");
        assertThat(levels.folderPath(0)).isEqualTo("000/000");
    }

    @Test
    void withoutAConfiguredLevelTheDefaultHolds() {
        assertThat(FolderLevels.fromOptions(ConfigFactory.empty()).levels()).isEqualTo(FolderLevels.DEFAULT_LEVELS);
        assertThat(FolderLevels.fromOptions(ConfigFactory.parseMap(Map.of("folderStructure",
            Map.of("levels", List.of(1000, 10))))).levels()).containsExactly(1000L, 10L);
    }

    @Test
    void levelsThatCannotOrderTheirFoldersAreRefused() {
        assertThatThrownBy(() -> new FolderLevels(List.of()))
            .hasMessage("folderStructure.levels cannot be empty");
        assertThatThrownBy(() -> new FolderLevels(List.of(100L, 0L)))
            .hasMessage("All folder levels must be positive");
        assertThatThrownBy(() -> new FolderLevels(List.of(1000L, 300L)))
            .hasMessage("folderStructure.levels [1000, 300]: level 300 must divide level 1000 into at most 1000 "
                + "folders, because a folder name holds 3 digits");
        assertThatThrownBy(() -> new FolderLevels(List.of(10_000L, 1L)))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aTickBeyondTheOutermostLevelHasNoFolder() {
        FolderLevels levels = new FolderLevels(List.of(10L));

        assertThatThrownBy(() -> levels.folderPath(10_000L))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("configure a further level above 10");
    }
}
