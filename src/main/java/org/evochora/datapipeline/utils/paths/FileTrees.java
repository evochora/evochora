package org.evochora.datapipeline.utils.paths;

import java.io.IOException;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;

/**
 * Walks of directory trees that other writers change while they are walked.
 * <p>
 * A writer stores a file under a temporary name and renames it once complete, or deletes a file
 * it no longer needs, so an entry seen in a directory can be gone by the time the walk reads its
 * attributes. {@link Files#walk} throws then; the walks here skip such an entry.
 * <p>
 * <strong>Thread Safety:</strong> Stateless; all methods are static.
 */
public final class FileTrees {

    private FileTrees() {
        // Utility class
    }

    /**
     * The regular files under a directory, at any depth.
     * <p>
     * The walk follows symbolic links, as reading a file does, so that every file a read can open
     * is listed; a link that leads back into the walk fails it, and a link to nothing is skipped,
     * as a read of it fails too.
     * <p>
     * A file seen in a directory that is gone by the time the walk reads its attributes is
     * skipped, and so is a directory that does not exist; any other failure is thrown.
     *
     * @param dir the directory to walk
     * @return the regular files under it, in no particular order
     * @throws IOException if the walk fails for another reason than a file disappearing
     */
    public static List<Path> regularFilesUnder(Path dir) throws IOException {
        RegularFiles visitor = new RegularFiles();
        Files.walkFileTree(dir, EnumSet.of(FileVisitOption.FOLLOW_LINKS), Integer.MAX_VALUE, visitor);
        return visitor.files;
    }

    /**
     * The regular files directly in a directory, without those in the directories below it.
     * <p>
     * Symbolic links are followed as {@link #regularFilesUnder} follows them, and an entry that is
     * gone by the time its attributes are read is skipped, as is a directory that does not exist;
     * any other failure is thrown.
     *
     * @param dir the directory to read
     * @return the regular files in it, in no particular order
     * @throws IOException if the directory cannot be read for another reason than a file disappearing
     */
    public static List<Path> regularFilesIn(Path dir) throws IOException {
        RegularFiles visitor = new RegularFiles();
        Files.walkFileTree(dir, EnumSet.of(FileVisitOption.FOLLOW_LINKS), 1, visitor);
        return visitor.files;
    }

    /**
     * Collects the regular files of a walk, passing over an entry that is gone when the walk looks
     * at it.
     */
    static final class RegularFiles extends SimpleFileVisitor<Path> {

        /** The regular files seen so far. */
        final List<Path> files = new ArrayList<>();

        @Override
        public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
            if (attributes.isRegularFile()) {
                files.add(file);
            }
            return FileVisitResult.CONTINUE;
        }

        /**
         * Decides about an entry whose attributes could not be read: one that is gone is passed
         * over, any other failure ends the walk.
         *
         * @param file The entry
         * @param e    Why its attributes could not be read
         * @return {@link FileVisitResult#CONTINUE} for an entry that is gone
         * @throws IOException the failure, for any other cause
         */
        @Override
        public FileVisitResult visitFileFailed(Path file, IOException e) throws IOException {
            if (e instanceof NoSuchFileException) {
                return FileVisitResult.CONTINUE;
            }
            throw e;
        }
    }
}
