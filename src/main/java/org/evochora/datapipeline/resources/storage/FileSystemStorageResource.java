package org.evochora.datapipeline.resources.storage;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import org.evochora.datapipeline.api.contracts.TickDataChunk;
import org.evochora.datapipeline.utils.compression.ICompressionCodec;
import org.evochora.datapipeline.utils.paths.FileTrees;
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
 */
public class FileSystemStorageResource extends AbstractBatchStorageResource {

    private static final Logger log = LoggerFactory.getLogger(FileSystemStorageResource.class);
    private final File rootDirectory;

    /**
     * Opens the storage under the configured root directory. The directory is neither created
     * nor required to exist: a storage that is only read leaves the filesystem as it found it,
     * and {@link #prepareForWriting()} sets the directory up for a storage that is written.
     *
     * @param name    resource name from the configuration
     * @param options resource configuration; requires {@code rootDirectory} as an absolute path,
     *                on top of the options read by the base class
     * @throws IllegalArgumentException if {@code rootDirectory} is missing or is not absolute
     */
    public FileSystemStorageResource(String name, Config options) {
        super(name, options);
        if (!options.hasPath("rootDirectory")) {
            throw new IllegalArgumentException("rootDirectory is required for FileSystemStorageResource");
        }
        String rootPath = options.getString("rootDirectory");
        this.rootDirectory = new File(rootPath);
        if (!this.rootDirectory.isAbsolute()) {
            throw new IllegalArgumentException("rootDirectory must be an absolute path: " + rootPath);
        }
    }

    /**
     * Creates the root directory if it is missing and makes sure it can be written, so that an
     * unmounted or read-only location fails the service that asks for a writer instead of its
     * first write.
     *
     * @throws IllegalArgumentException if the root directory cannot be created or is not writable
     */
    @Override
    protected void prepareForWriting() {
        if (!rootDirectory.exists() && !rootDirectory.mkdirs()) {
            throw new IllegalArgumentException("Cannot create rootDirectory: " + rootDirectory);
        }
        if (!rootDirectory.canWrite()) {
            throw new IllegalArgumentException("rootDirectory is not writable: " + rootDirectory);
        }
    }

    @Override
    protected void putRaw(String physicalPath, byte[] data) throws IOException {
        validateKey(physicalPath);
        File file = new File(rootDirectory, physicalPath);
        
        // Atomic write: temp file → atomic move
        File parentDir = file.getParentFile();
        if (parentDir != null) {
            parentDir.mkdirs();
            if (!parentDir.isDirectory()) {
                throw new IOException("Failed to create parent directories for: " + file.getAbsolutePath());
            }
        }
        
        // Use suffix .UUID.tmp instead of prefix to ensure temp files are filtered correctly
        File tempFile = new File(parentDir, file.getName() + "." + java.util.UUID.randomUUID() + ".tmp");
        Files.write(tempFile.toPath(), data);
        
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
            throw e;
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
        parentDir.mkdirs();
        if (!parentDir.isDirectory()) {
            throw new IOException("Failed to create directory: " + parentDir.getAbsolutePath());
        }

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
     * @throws IOException if directory creation or the atomic move fails
     */
    @Override
    protected void finalizeStreamingWrite(String tempHandle, String finalPhysicalPath) throws IOException {
        File finalFile = new File(rootDirectory, finalPhysicalPath);
        File parentDir = finalFile.getParentFile();
        if (parentDir != null && !parentDir.mkdirs() && !parentDir.isDirectory()) {
            throw new IOException("Failed to create parent directories for: " + finalFile.getAbsolutePath());
        }
        Files.move(Path.of(tempHandle), finalFile.toPath(),
            StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    @Override
    protected InputStream openRawStream(String physicalPath) throws IOException {
        validateKey(physicalPath);
        File file = new File(rootDirectory, physicalPath);
        if (!file.exists()) {
            throw new NoSuchFileException(physicalPath, null, "File does not exist");
        }
        return new BufferedInputStream(new FileInputStream(file));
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