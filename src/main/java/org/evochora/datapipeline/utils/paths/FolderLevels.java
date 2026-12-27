package org.evochora.datapipeline.utils.paths;

import java.util.List;
import java.util.Optional;

import org.evochora.util.ConfigReader;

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
 * {@link #read(ConfigReader, String)} reads the levels from the block of a configuration that sets them:
 * <pre>
 * folder-structure {
 *   levels = [100000000, 100000]
 * }
 * </pre>
 * <p>
 * <strong>Thread Safety:</strong> Immutable.
 */
public final class FolderLevels {

    /**
     * The settings of the folder levels, read from the block that sets them.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    private static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
        private static final String LEVELS = KEYS.add("levels");

        /** The ticks per folder on each level, outermost first; unmodifiable. */
        private final List<Long> levels;

        /**
         * Reads the settings.
         *
         * @param reader the reader of the block
         * @throws org.evochora.util.InvalidConfigurationException if {@code levels} is missing or no list of integers, or
         *                                       if it is empty, a level is not positive, or a level does
         *                                       not divide the level above it into at most
         *                                       {@value FolderLevels#FOLDERS_PER_LEVEL} folders; the
         *                                       message names the setting
         */
        private Settings(ConfigReader reader) {
            levels = List.copyOf(reader.requiredLongList(LEVELS));
            faultOf(levels).ifPresent(fault -> {
                throw reader.invalid(LEVELS, fault);
            });
        }
    }

    /** Digits of a folder name. */
    public static final int FOLDER_NAME_DIGITS = 3;

    /** Folders a level can hold and still order them by name: ten to the power of the name width. */
    public static final int FOLDERS_PER_LEVEL = 1000;

    /** Format of a folder name, derived from {@link #FOLDER_NAME_DIGITS}. */
    private static final String FOLDER_NAME_FORMAT = "%0" + FOLDER_NAME_DIGITS + "d";

    private final List<Long> levels;

    /**
     * Creates the hierarchy from its levels, for a component that does not read its settings through a
     * {@link ConfigReader}.
     *
     * @param setting The setting the levels were read from, as the caller's configuration names it;
     *               the messages name it
     * @param levels The ticks per folder on each level, outermost first
     * @throws IllegalArgumentException if the levels are empty, one is not positive, or one does
     *                                  not divide the level above it into at most
     *                                  {@value #FOLDERS_PER_LEVEL} folders
     */
    public FolderLevels(String setting, List<Long> levels) {
        faultOf(levels).ifPresent(fault -> {
            throw new IllegalArgumentException(setting + " " + fault);
        });
        this.levels = List.copyOf(levels);
    }

    private FolderLevels(Settings settings) {
        this.levels = settings.levels;
    }

    /**
     * Reads the block that sets the folder levels of a component, and builds them.
     *
     * @param reader the reader of the settings that hold the block
     * @param key the key of the block in those settings
     * @return the folder levels the block sets
     * @throws org.evochora.util.InvalidConfigurationException if the block is missing, no block or holds a key it does
     *                                       not know, or if its {@code levels} are refused as {@link
     *                                       Settings} describes; the message names the setting
     */
    public static FolderLevels read(ConfigReader reader, String key) {
        return new FolderLevels(new Settings(reader.block(key, Settings.KEYS)));
    }

    /**
     * Says which rule of the levels is broken: there is at least one, each is positive, and each divides
     * the one above it into at most {@value #FOLDERS_PER_LEVEL} folders.
     *
     * @param levels the levels, outermost first
     * @return the first fault, as the end of a sentence that begins with the setting, or an empty value
     *         if a hierarchy can be built from the levels
     */
    private static Optional<String> faultOf(List<Long> levels) {
        if (levels.isEmpty()) {
            return Optional.of("must hold at least one level, but was []");
        }
        if (levels.stream().anyMatch(level -> level < 1)) {
            return Optional.of("must hold only levels of at least 1, but was " + levels);
        }
        for (int i = 1; i < levels.size(); i++) {
            long outer = levels.get(i - 1);
            long inner = levels.get(i);
            if (outer % inner != 0 || outer / inner > FOLDERS_PER_LEVEL) {
                return Optional.of(String.format(
                    "must hold levels that each divide the one above into at most %d folders, but was %s",
                    FOLDERS_PER_LEVEL, levels));
            }
        }
        return Optional.empty();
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
