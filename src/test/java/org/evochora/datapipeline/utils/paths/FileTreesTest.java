package org.evochora.datapipeline.utils.paths;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.AccessDeniedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;

import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests of {@link FileTrees} on a directory tree in files.
 */
@Tag("integration")
@ExtendWith(LogWatchExtension.class)
class FileTreesTest {

    @TempDir
    Path dir;

    @Test
    void theRegularFilesAtAnyDepthAreListed() throws Exception {
        Path top = Files.writeString(dir.resolve("a.txt"), "a");
        Path deep = Files.writeString(Files.createDirectories(dir.resolve("x").resolve("y")).resolve("b.txt"), "b");

        assertThat(FileTrees.regularFilesUnder(dir)).containsExactlyInAnyOrder(top, deep);
    }

    @Test
    void theRegularFilesDirectlyInADirectoryAreListedWithoutThoseBelowIt() throws Exception {
        Path top = Files.writeString(dir.resolve("a.txt"), "a");
        Files.writeString(Files.createDirectories(dir.resolve("x").resolve("y")).resolve("b.txt"), "b");

        assertThat(FileTrees.regularFilesIn(dir)).containsExactly(top);
    }

    @Test
    void aDirectoryThatIsGoneHoldsNoFileDirectly() throws Exception {
        assertThat(FileTrees.regularFilesIn(dir.resolve("gone"))).isEmpty();
    }

    @Test
    void anEntryThatIsGoneWhenTheWalkLooksAtItIsPassedOverAndAnyOtherFailureEndsTheWalk() {
        FileTrees.RegularFiles visitor = new FileTrees.RegularFiles();
        Path entry = dir.resolve("renamed");

        assertThatCode(() -> assertThat(visitor.visitFileFailed(entry, new NoSuchFileException(entry.toString())))
            .isEqualTo(FileVisitResult.CONTINUE)).doesNotThrowAnyException();
        AccessDeniedException denied = new AccessDeniedException(entry.toString());
        assertThatThrownBy(() -> visitor.visitFileFailed(entry, denied)).isSameAs(denied);
    }

    @Test
    void aDirectoryThatIsGoneHoldsNoFile() throws Exception {
        assertThat(FileTrees.regularFilesUnder(dir.resolve("gone"))).isEmpty();
    }

    @Test
    void aTreeIsDeletedWithEverythingInItAndNothingBesideIt() throws Exception {
        Path tree = dir.resolve("tree");
        Files.writeString(Files.createDirectories(tree.resolve("x").resolve("y")).resolve("b.txt"), "b");
        Files.writeString(tree.resolve("a.txt"), "a");
        Files.createDirectories(tree.resolve("empty"));
        Path beside = Files.writeString(dir.resolve("beside.txt"), "c");

        FileTrees.deleteTree(tree);

        assertThat(dir).isDirectoryContaining(beside::equals);
        assertThat(tree).doesNotExist();
    }

    @Test
    void deletingATreeThatDoesNotExistFails() {
        assertThatThrownBy(() -> FileTrees.deleteTree(dir.resolve("gone"))).isInstanceOf(NoSuchFileException.class);
    }

    @Test
    void aDirectoryIsHeldOnlyUnderItsExactName() throws Exception {
        Files.createDirectories(dir.resolve("abc").resolve("deep"));
        Files.writeString(dir.resolve("file"), "a");

        assertThat(FileTrees.holdsDirectoryNamed(dir, "abc")).isTrue();
        assertThat(FileTrees.holdsDirectoryNamed(dir, "ABC")).as("spelled otherwise, on every file system").isFalse();
        assertThat(FileTrees.holdsDirectoryNamed(dir, "deep")).as("not directly in the directory").isFalse();
        assertThat(FileTrees.holdsDirectoryNamed(dir, "file")).as("no directory").isFalse();
        assertThat(FileTrees.holdsDirectoryNamed(dir.resolve("gone"), "abc")).as("nothing to look in").isFalse();
    }
}
