package org.evochora.datapipeline.resources.storage;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.evochora.datapipeline.api.contracts.TickDataChunk;
import org.evochora.datapipeline.utils.compression.ICompressionCodec;
import org.evochora.datapipeline.utils.paths.FileTrees;
import org.evochora.util.ConfigReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.typesafe.config.Config;

/**
 * Batch storage backed by a directory tree on a local filesystem.
 * <p>
 * Files live below one absolute root directory, in the hierarchical layout that
 * {@link AbstractBatchStorageResource} derives from tick numbers. Every write goes to a temporary
 * file that is moved into place atomically once it is complete, so a reader never sees a
 * half-written file under a final name: a write that fails or is abandoned leaves only a
 * {@code .tmp} file, which the listings skip.
 * <p>
 * The root directory and the folders directly in it are created only when the storage is opened. A
 * write creates each missing folder on its own, below the top folder of its key, so that it fails in
 * the same step where that folder is missing, and leaves an empty root directory empty.
 * <p>
 * An entry that is written only where it does not exist, such as the run id of a name, is created
 * exclusively under its final name and forced to disk before it is closed. An entry found without
 * content is being written by another caller, or was abandoned by one that failed; it counts as
 * abandoned once {@code name-entry-timeout} has passed without content appearing, and is then
 * replaced.
 */
public class FileSystemStorageResource extends AbstractBatchStorageResource {

    /**
     * The settings of a {@link FileSystemStorageResource}, read from its {@code settings} block. Every
     * setting is required; the shipped values stand in {@code reference.conf}.
     */
    private static final class Settings {

        private static final ConfigReader.Keys KEYS =
            new ConfigReader.Keys(AbstractBatchStorageResource.Settings.KEYS);
        private static final String ROOT_DIRECTORY = KEYS.add("root-directory");

        /** The absolute directory below which the storage keeps its files. */
        private final File rootDirectory;

        /** The settings every batch storage resource has. */
        private final AbstractBatchStorageResource.Settings base;

        /**
         * Reads the settings from the block of the resource.
         *
         * @param reader the reader of the block
         * @throws org.evochora.util.InvalidConfigurationException if a setting is missing or of the wrong type, the root
         *                                       directory is not absolute, or a setting every batch
         *                                       storage has is refused as {@link
         *                                       AbstractBatchStorageResource.Settings} describes; the
         *                                       message names the setting
         */
        private Settings(ConfigReader reader) {
            rootDirectory = readRootDirectory(reader);
            base = new AbstractBatchStorageResource.Settings(reader);
        }

        private static File readRootDirectory(ConfigReader reader) {
            String path = reader.requiredString(ROOT_DIRECTORY);
            File rootDirectory = new File(path);
            if (!rootDirectory.isAbsolute()) {
                throw reader.invalid(ROOT_DIRECTORY, "must be an absolute path, but was \"" + path + "\"");
            }
            return rootDirectory;
        }
    }

    private static final Logger log = LoggerFactory.getLogger(FileSystemStorageResource.class);
    private final File rootDirectory;

    /**
     * Opens the storage under the configured root directory. The directory is neither created
     * nor required to exist: a storage that is only read leaves the filesystem as it found it,
     * and the directory is set up when the storage is opened for writing.
     *
     * @param name     resource name from the configuration
     * @param settings resource configuration, as {@link Settings} reads it
     * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, unknown or out of its range
     * @throws IllegalStateException    if the compression codec cannot run in this environment
     */
    public FileSystemStorageResource(String name, Config settings) {
        this(name, new Settings(ConfigReader.ofEntry(settings, Settings.KEYS)));
    }

    private FileSystemStorageResource(String name, Settings settings) {
        super(name, settings.base);
        this.rootDirectory = settings.rootDirectory;
    }

    /**
     * {@inheritDoc}
     * <p>
     * The root directory, as configured.
     */
    @Override
    public String getLocation() {
        return rootDirectory.toString();
    }

    /**
     * {@inheritDoc}
     * <p>
     * Creates the root directory, with the directories above it.
     */
    @Override
    protected void createLocation() {
        if (!rootDirectory.exists() && !rootDirectory.mkdirs()) {
            throw new IllegalArgumentException("Cannot create root-directory: " + rootDirectory);
        }
    }

    /**
     * {@inheritDoc}
     * <p>
     * A root directory that is missing cannot be written either.
     */
    @Override
    protected void requireWritable() {
        if (!rootDirectory.canWrite()) {
            throw new IllegalArgumentException("root-directory is not writable: " + rootDirectory);
        }
    }

    /**
     * {@inheritDoc}
     * <p>
     * Creates a directory in the root directory, and never the root directory itself.
     */
    @Override
    protected void createTopFolder(String folder) {
        Path directory = rootDirectory.toPath().resolve(folder);
        try {
            createDirectoryIfMissing(directory);
        } catch (IOException e) {
            throw new IllegalArgumentException("Failed to create directory: " + directory, e);
        }
    }

    /**
     * Creates the directories of a key that are missing, except its top folder: where that one is
     * missing, creating the directory below it fails by itself, and nothing is created.
     *
     * @param folder  the folder path relative to the root directory, without a slash at its end
     * @param failure the message where a directory cannot be created for another reason than a
     *                missing top folder
     * @throws IOException if a directory cannot be created
     */
    private void createFoldersBelowTop(String folder, String failure) throws IOException {
        int slash = folder.indexOf('/');
        try {
            while (slash >= 0) {
                slash = folder.indexOf('/', slash + 1);
                createDirectoryIfMissing(rootDirectory.toPath().resolve(slash < 0 ? folder : folder.substring(0, slash)));
            }
        } catch (IOException e) {
            throw topFolderIsMissing(folder, e) ? new IOException(notFoundMessage(), e) : new IOException(failure, e);
        }
    }

    /** Creates one directory, whose parent has to exist; one that another caller creates meanwhile is no error. */
    private static void createDirectoryIfMissing(Path directory) throws IOException {
        if (Files.isDirectory(directory)) {
            return;
        }
        try {
            Files.createDirectory(directory);
        } catch (FileAlreadyExistsException e) {
            if (!Files.isDirectory(directory)) {
                throw e;
            }
        }
    }

    /**
     * Returns the failure a write reports: that the storage was not found where the write failed
     * because the top folder of the key is missing, and the failure itself otherwise.
     */
    private IOException writeFailure(String key, IOException failure) {
        return topFolderIsMissing(key, failure) ? new IOException(notFoundMessage(), failure) : failure;
    }

    /** Tells whether a write failed because the top folder of its key is missing. */
    private boolean topFolderIsMissing(String key, IOException failure) {
        int slash = key.indexOf('/');
        return failure instanceof NoSuchFileException && slash >= 0
            && Files.notExists(rootDirectory.toPath().resolve(key.substring(0, slash)));
    }

    @Override
    protected void putRaw(String physicalPath, byte[] data) throws IOException {
        validateKey(physicalPath);
        File file = new File(rootDirectory, physicalPath);

        // Atomic write: temp file → atomic move
        int lastSlash = physicalPath.lastIndexOf('/');
        if (lastSlash >= 0) {
            createFoldersBelowTop(physicalPath.substring(0, lastSlash),
                "Failed to create parent directories for: " + file.getAbsolutePath());
        }

        // Use suffix .UUID.tmp instead of prefix to ensure temp files are filtered correctly
        File tempFile = new File(file.getParentFile(), file.getName() + "." + java.util.UUID.randomUUID() + ".tmp");
        try {
            Files.write(tempFile.toPath(), data);
        } catch (IOException e) {
            throw writeFailure(physicalPath, e);
        }

        try {
            Files.move(tempFile.toPath(), file.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            // Clean up temp file on failure
            try {
                if (tempFile.exists()) {
                    Files.delete(tempFile.toPath());
                }
            } catch (IOException cleanupEx) {
                log.warn("Failed to clean up temp file after move failure: {}", tempFile, cleanupEx);
            }
            throw writeFailure(physicalPath, e);
        }
    }

    /**
     * {@inheritDoc}
     * <p>
     * Creates the folder under {@code rootDirectory}, writes chunks to a UUID-named temp file
     * with compression, and returns the temp file path. The temp file is deleted on failure.
     *
     * @param folderPath folder path relative to root directory
     * @param chunks     the chunks to write (iterated once)
     * @param codec      compression codec to apply
     * @return result containing temp file absolute path and compressed bytes written
     * @throws IOException if directory creation or write fails
     */
    @Override
    protected TempWriteResult writeChunksToTempFile(String folderPath, Iterable<TickDataChunk> chunks,
                                                     ICompressionCodec codec) throws IOException {
        File parentDir = new File(rootDirectory, folderPath);
        createFoldersBelowTop(folderPath, "Failed to create directory: " + parentDir.getAbsolutePath());

        File tempFile = new File(parentDir, UUID.randomUUID() + ".tmp");

        long bytesWritten;
        try (OutputStream fileOut = new BufferedOutputStream(
                 Files.newOutputStream(tempFile.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE));
             CountingOutputStream counting = new CountingOutputStream(fileOut);
             OutputStream compressed = codec.wrapOutputStream(counting)) {

            for (TickDataChunk chunk : chunks) {
                chunk.writeDelimitedTo(compressed);
            }
            compressed.flush();
            bytesWritten = counting.getBytesWritten();
        } catch (IOException | RuntimeException e) {
            try { Files.deleteIfExists(tempFile.toPath()); } catch (IOException ignored) {}
            if (e instanceof IOException failure) {
                throw writeFailure(folderPath, failure);
            }
            throw e;
        }

        return new TempWriteResult(tempFile.getAbsolutePath(), bytesWritten);
    }

    /**
     * {@inheritDoc}
     * <p>
     * Atomically moves the temp file to its final location under {@code rootDirectory}.
     *
     * @param tempHandle        absolute path to the temporary file
     * @param finalPhysicalPath final path relative to root directory
     * @throws IOException if the atomic move fails
     */
    @Override
    protected void finalizeStreamingWrite(String tempHandle, String finalPhysicalPath) throws IOException {
        try {
            Files.move(Path.of(tempHandle), rootDirectory.toPath().resolve(finalPhysicalPath),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw writeFailure(finalPhysicalPath, e);
        }
    }

    /**
     * {@inheritDoc}
     * <p>
     * Creates the file exclusively, writes the bytes, forces them to disk and closes it; then this
     * call wrote. Where the file exists, it is read: with content, this call did not write. Without
     * content, it is read again at the interval {@link #waitForEntry} waits, until it has content or
     * {@code name-entry-timeout} is over; then it is removed, with one
     * warning, and created anew. Whether the file has content is decided by reading it, never by
     * the size its attributes state.
     * <p>
     * The first of these reads is where this call first looks at the entry: content found there is
     * {@link PutOutcome#HELD}, content found at any later read is {@link PutOutcome#APPEARED}.
     *
     * @throws java.io.InterruptedIOException if the thread is interrupted while it waits for content; the
     *                                interrupt flag is set again
     */
    @Override
    protected PutOutcome putRawIfAbsent(String key, byte[] data) throws IOException {
        validateKey(key);
        Path file = rootDirectory.toPath().resolve(key);
        boolean lookedBefore = false;
        while (true) {
            try {
                if (createWith(file, data)) {
                    return PutOutcome.WROTE;
                }
            } catch (IOException e) {
                throw writeFailure(key, e);
            }
            EntryState state = awaitContent(key, file);
            if (state == EntryState.PRESENT && !lookedBefore) {
                return PutOutcome.HELD;
            }
            if (state == EntryState.PRESENT || state == EntryState.FILLED) {
                return PutOutcome.APPEARED;
            }
            lookedBefore = true;
            if (state == EntryState.ABSENT) {
                // Two callers that both find the wait over can each remove the entry, the second
                // one the complete entry the first has created anew since, so that both believe
                // they entered their content. It takes two callers at the same instant on an entry
                // that was abandoned; what would close it is a marker created exclusively, so that
                // only one caller removes.
                Files.deleteIfExists(file);
                log.warn("Storage '{}' removed the entry '{}', which was left without content",
                    getResourceName(), key);
                recordError("ENTRY_WITHOUT_CONTENT_REMOVED", "An entry left without content was removed",
                    "Storage: " + getResourceName() + ", key: " + key);
            }
            // The entry is gone: it is created anew
        }
    }

    /** What the wait for the content of an entry found. */
    private enum EntryState { PRESENT, FILLED, ABSENT, GONE }

    /**
     * Creates a file exclusively and writes the bytes into it, forced to disk. A file this call
     * created and could not write is removed again.
     *
     * @return whether the file was created; false where it exists
     */
    private static boolean createWith(Path file, byte[] data) throws IOException {
        FileChannel channel;
        try {
            channel = FileChannel.open(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        } catch (FileAlreadyExistsException e) {
            return false;
        }
        try (channel) {
            ByteBuffer buffer = ByteBuffer.wrap(data);
            while (buffer.hasRemaining()) {
                channel.write(buffer);
            }
            channel.force(true);
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(file);
            throw e;
        }
        return true;
    }

    /**
     * Reads a file until it has content or {@code name-entry-timeout} is over.
     *
     * @return {@link EntryState#PRESENT} if it has content at the first read,
     *         {@link EntryState#FILLED} if it has content only at a later one,
     *         {@link EntryState#GONE} if it was removed meanwhile, {@link EntryState#ABSENT} if the
     *         wait is over without content
     * @throws java.io.InterruptedIOException if the thread is interrupted while it waits
     */
    private EntryState awaitContent(String key, Path file) throws IOException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(nameEntryTimeoutMs);
        boolean firstRead = true;
        while (true) {
            try {
                if (Files.readAllBytes(file).length > 0) {
                    return firstRead ? EntryState.PRESENT : EntryState.FILLED;
                }
            } catch (NoSuchFileException e) {
                return EntryState.GONE;
            }
            firstRead = false;
            if (System.nanoTime() - deadline >= 0) {
                return EntryState.ABSENT;
            }
            waitForEntry(key);
        }
    }

    /**
     * {@inheritDoc}
     * <p>
     * Deletes the file of the key.
     */
    @Override
    protected void deleteRaw(String key) throws IOException {
        validateKey(key);
        Files.deleteIfExists(rootDirectory.toPath().resolve(key));
    }

    /**
     * {@inheritDoc}
     * <p>
     * Deletes the directory of the prefix with everything in it. A directory whose name differs from
     * that of the prefix, if only in case, is another folder, whatever the file system does with
     * case.
     */
    @Override
    protected void deleteRawFolder(String prefix) throws IOException {
        validateKey(prefix);
        Path directory = rootDirectory.toPath().resolve(prefix);
        if (!FileTrees.holdsDirectoryNamed(directory.getParent(), directory.getFileName().toString())) {
            return;
        }
        FileTrees.deleteTree(directory);
    }

    @Override
    protected InputStream openRawStream(String physicalPath) throws IOException {
        validateKey(physicalPath);
        return new BufferedInputStream(Files.newInputStream(rootDirectory.toPath().resolve(physicalPath)));
    }

    @Override
    protected List<String> listRaw(String prefix, boolean listDirectories, String continuationToken, int maxResults,
                                    Long startTick, Long endTick) throws IOException {
        final String finalPrefix = (prefix == null) ? "" : prefix;
        Path rootPath = rootDirectory.toPath();

        if (listDirectories) {
            // List immediate subdirectories only (non-recursive)
            // startTick/endTick are ignored for directory listings
            File searchDir = new File(rootDirectory, finalPrefix);
            if (!searchDir.exists() || !searchDir.isDirectory()) {
                return Collections.emptyList();
            }
            
            File[] dirs = searchDir.listFiles(File::isDirectory);
            if (dirs == null) {
                return Collections.emptyList();
            }
            
            // The continuation token is the last entry of the preceding page, as in the file
            // branch: a caller that pages through a level relies on the listing continuing behind
            // it rather than starting over
            return java.util.Arrays.stream(dirs)
                .map(d -> rootPath.relativize(d.toPath()).toString())
                .map(s -> s.replace(File.separatorChar, '/'))
                .map(s -> s.endsWith("/") ? s : s + "/")  // Ensure trailing slash
                .sorted()
                .filter(s -> continuationToken == null || s.compareTo(continuationToken) > 0)
                .limit(maxResults)
                .collect(java.util.stream.Collectors.toList());
        }

        // List files: under a folder at every depth, beside a file only in that file's folder
        File prefixFile = new File(rootDirectory, finalPrefix);
        File searchDir;
        String filePattern;
        
        if (finalPrefix.isEmpty() || finalPrefix.endsWith("/")) {
            searchDir = prefixFile;
            filePattern = null;
        } else {
            searchDir = prefixFile.getParentFile();
            filePattern = prefixFile.getName();
        }
        
        if (searchDir == null || !searchDir.exists()) {
            return Collections.emptyList();
        }

        List<String> results = new ArrayList<>();

        try {
            // A name that matches the file pattern lies directly in the search folder, so the
            // folders below it are not read
            List<Path> candidates = filePattern == null
                ? FileTrees.regularFilesUnder(searchDir.toPath())
                : FileTrees.regularFilesIn(searchDir.toPath());
            // Skip .tmp files and the superseded folder
            List<Path> validPaths = candidates.stream()
                    .filter(path -> !path.getFileName().toString().endsWith(".tmp"))
                    .filter(path -> !path.toString().replace(File.separatorChar, '/').contains("/superseded/"))
                    .toList();

            List<String> allFiles = validPaths.stream()
                    .map(p -> rootPath.relativize(p))
                    .map(Path::toString)
                    .map(s -> s.replace(File.separatorChar, '/'))
                    .filter(path -> path.startsWith(finalPrefix))
                    .filter(path -> {
                        if (filePattern != null) {
                            String filename = path.substring(path.lastIndexOf('/') + 1);
                            return filename.equals(filePattern) || filename.startsWith(filePattern + ".");
                        }
                        return true;
                    })
                    .filter(path -> {
                        // Apply tick filtering if specified
                        if (startTick == null && endTick == null) {
                            return true;  // No filtering
                        }
                        
                        // Check if this is a batch file
                        String filename = path.substring(path.lastIndexOf('/') + 1);
                        if (!filename.startsWith("batch_")) {
                            return true;  // Not a batch file, include it
                        }
                        
                        // Parse the start tick from the batch filename
                        long batchStartTick = parseBatchStartTick(filename);
                        if (batchStartTick < 0) {
                            return true;  // Failed to parse, include it anyway
                        }
                        
                        // Apply tick filters
                        if (startTick != null && batchStartTick < startTick) {
                            return false;  // Below start tick threshold
                        }
                        if (endTick != null && batchStartTick > endTick) {
                            return false;  // Above end tick threshold
                        }
                        
                        return true;
                    })
                    .sorted()
                    .toList();

            // Apply continuation token
            boolean foundToken = (continuationToken == null);
            for (String file : allFiles) {
                if (!foundToken) {
                    if (file.compareTo(continuationToken) > 0) {
                        foundToken = true;
                    } else {
                        continue;
                    }
                }

                results.add(file);
                if (results.size() >= maxResults) {
                    break;
                }
            }

            return results;
        } catch (IOException e) {
            throw new IOException("Failed to list with prefix: " + prefix, e);
        }
    }


    @Override
    protected void addCustomMetrics(java.util.Map<String, Number> metrics) {
        super.addCustomMetrics(metrics);  // Include parent metrics from AbstractBatchStorageResource
        
        // Add filesystem-specific capacity metrics
        long totalSpace = rootDirectory.getTotalSpace();
        long usableSpace = rootDirectory.getUsableSpace();
        long usedSpace = totalSpace - usableSpace;

        metrics.put("disk_total_bytes", totalSpace);
        metrics.put("disk_available_bytes", usableSpace);
        metrics.put("disk_used_bytes", usedSpace);

        // Calculate percentage used (avoid division by zero)
        if (totalSpace > 0) {
            double usedPercent = (double) usedSpace / totalSpace * 100.0;
            metrics.put("disk_used_percent", usedPercent);
        } else {
            metrics.put("disk_used_percent", 0.0);
        }
    }

    // ========================================================================
    // Internal Helpers
    // ========================================================================

    private void validateKey(String key) {
        if (key == null || key.isEmpty()) {
            throw new IllegalArgumentException("Key cannot be null or empty");
        }

        // Prevent path traversal attacks
        if (key.contains("..")) {
            throw new IllegalArgumentException("Key cannot contain '..' (path traversal attempt): " + key);
        }

        // Prevent absolute paths
        if (key.startsWith("/") || key.startsWith("\\")) {
            throw new IllegalArgumentException("Key cannot be an absolute path: " + key);
        }

        // Check for Windows drive letter (C:, D:, etc.)
        if (key.length() >= 2 && key.charAt(1) == ':') {
            throw new IllegalArgumentException("Key cannot contain Windows drive letter: " + key);
        }

        // Prevent Windows-invalid characters
        String invalidChars = "<>\"?*|";
        for (char c : invalidChars.toCharArray()) {
            if (key.indexOf(c) >= 0) {
                throw new IllegalArgumentException("Key contains invalid character '" + c + "': " + key);
            }
        }

        // Prevent control characters (0x00-0x1F)
        for (char c : key.toCharArray()) {
            if (c < 0x20) {
                throw new IllegalArgumentException("Key contains control character (0x" +
                        Integer.toHexString(c) + "): " + key);
            }
        }
    }
}