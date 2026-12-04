package org.evochora.datapipeline.utils.paths;

import java.util.List;

import com.typesafe.config.Config;

/**
 * The folder hierarchy that files named by ticks are spread over: the ticks per folder on each
 * level, outermost first, and the folder a tick falls into.
 * <p>
 * The folder of a tick is found by dividing it by each level in turn; the quotient names the
 * folder of that level in {@value #FOLDER_NAME_DIGITS} digits, and the remainder goes on to the
 * next level. With the levels {@code [100000000, 100000]} the tick 123,456,789 lies in
 * {@code 001/234}.
 * <p>
 * The width of a folder name is fixed: it keeps every directory listing below the page size an
 * object store answers with, and it makes the lexicographic order of the names their tick order -
 * which holds only as long as no level exceeds {@value #FOLDERS_PER_LEVEL} folders. A run that
 * needs more ticks than the levels cover gets a further level above them, never wider names.
 * <p>
 * <strong>Thread Safety:</strong> Immutable.
 */
public final class FolderLevels {

    /** Digits of a folder name. */
    public static final int FOLDER_NAME_DIGITS = 3;

    /** Folders a level can hold and still order them by name: ten to the power of the name width. */
    public static final int FOLDERS_PER_LEVEL = 1000;

    /** The option that configures the levels. */
    public static final String OPTION = "folderStructure.levels";

    /** The levels where {@value #OPTION} is not configured. */
    public static final List<Long> DEFAULT_LEVELS = List.of(100_000_000L, 100_000L);

    /** Format of a folder name, derived from {@link #FOLDER_NAME_DIGITS}. */
    private static final String FOLDER_NAME_FORMAT = "%0" + FOLDER_NAME_DIGITS + "d";

    private final List<Long> levels;

    /**
     * Creates the hierarchy from its levels.
     *
     * @param levels The ticks per folder on each level, outermost first
     * @throws IllegalArgumentException if the levels are empty, one is not positive, or one does
     *                                  not divide the level above it into at most
     *                                  {@value #FOLDERS_PER_LEVEL} folders
     */
    public FolderLevels(List<Long> levels) {
        if (levels.isEmpty()) {
            throw new IllegalArgumentException(OPTION + " cannot be empty");
        }
        for (Long level : levels) {
            if (level <= 0) {
                throw new IllegalArgumentException("All folder levels must be positive");
            }
        }
        for (int i = 1; i < levels.size(); i++) {
            long outer = levels.get(i - 1);
            long inner = levels.get(i);
            if (outer % inner != 0 || outer / inner > FOLDERS_PER_LEVEL) {
                throw new IllegalArgumentException(String.format(
                    OPTION + " %s: level %d must divide level %d into at most %d folders, "
                        + "because a folder name holds %d digits",
                    levels, inner, outer, FOLDERS_PER_LEVEL, FOLDER_NAME_DIGITS));
            }
        }
        this.levels = List.copyOf(levels);
    }

    /**
     * Reads the hierarchy from a resource's options.
     *
     * @param options The options of the resource
     * @return The levels of {@value #OPTION}, or {@link #DEFAULT_LEVELS} where it is not configured
     * @throws IllegalArgumentException if the configured levels break a rule of
     *                                  {@link #FolderLevels(List)}
     */
    public static FolderLevels fromOptions(Config options) {
        return new FolderLevels(options.hasPath(OPTION) ? options.getLongList(OPTION) : DEFAULT_LEVELS);
    }

    /**
     * Returns the levels.
     *
     * @return The ticks per folder on each level, outermost first
     */
    public List<Long> levels() {
        return levels;
    }

    /**
     * Calculates the folder path of a tick.
     * <p>
     * The levels below the outermost one are bounded by the check of the constructor; the
     * outermost one is bounded by the tick, which is why this is checked here.
     *
     * @param tick The tick the folder holds
     * @return The folder names, outermost first, separated by a slash
     * @throws IllegalStateException If the tick lies beyond the ticks the levels cover
     */
    public String folderPath(long tick) {
        StringBuilder path = new StringBuilder();
        long remaining = tick;

        for (int i = 0; i < levels.size(); i++) {
            long divisor = levels.get(i);
            long bucket = remaining / divisor;

            if (bucket >= FOLDERS_PER_LEVEL) {
                throw new IllegalStateException(String.format(
                    "Tick %d needs folder %d on the level dividing by %d, and a folder name holds "
                        + "%d digits: configure a further level above %d to reach these ticks",
                    tick, bucket, divisor, FOLDER_NAME_DIGITS, levels.get(0)));
            }

            path.append(String.format(FOLDER_NAME_FORMAT, bucket));

            if (i < levels.size() - 1) {
                path.append("/");
            }

            remaining %= divisor;
        }

        return path.toString();
    }

    /**
     * Compares the levels.
     *
     * @param other Another object
     * @return {@code true} for a hierarchy with the same levels
     */
    @Override
    public boolean equals(Object other) {
        return other instanceof FolderLevels that && levels.equals(that.levels);
    }

    /**
     * Returns the hash of the levels.
     *
     * @return The hash
     */
    @Override
    public int hashCode() {
        return levels.hashCode();
    }

    /**
     * Writes the levels as a list.
     *
     * @return The levels, such as {@code [100000000, 100000]}
     */
    @Override
    public String toString() {
        return levels.toString();
    }
}
