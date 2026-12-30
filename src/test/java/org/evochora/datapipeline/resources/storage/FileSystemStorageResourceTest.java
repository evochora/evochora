package org.evochora.datapipeline.resources.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystemLoopException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.evochora.datapipeline.api.contracts.CellDataColumns;
import org.evochora.datapipeline.api.contracts.DeltaType;
import org.evochora.datapipeline.api.contracts.SimulationMetadata;
import org.evochora.datapipeline.api.contracts.TickData;
import org.evochora.datapipeline.api.contracts.TickDataChunk;
import org.evochora.datapipeline.api.contracts.TickDelta;
import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.api.resources.storage.BatchFileListResult;
import org.evochora.datapipeline.api.resources.storage.ChunkFieldFilter;
import org.evochora.datapipeline.api.resources.storage.IBatchStorageRead;
import org.evochora.datapipeline.api.resources.storage.IBatchStorageWrite;
import org.evochora.datapipeline.api.resources.storage.StoragePath;
import org.evochora.junit.extensions.logging.ExpectLog;
import org.evochora.junit.extensions.logging.LogLevel;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

@Tag("integration")
@ExtendWith(LogWatchExtension.class)
class FileSystemStorageResourceTest {

    @TempDir
    Path tempDir;

    private FileSystemStorageResource storage;
    private Config config;
    private final List<Path> createdDirectories = new ArrayList<>();

    @BeforeEach
    void setUp() {
        config = FileSystemStorageConfigs.settings(tempDir.toAbsolutePath());
        storage = new FileSystemStorageResource("test-storage", config);
    }
    
    @AfterEach
    void tearDown() throws IOException {
        // Clean up directories created by variable expansion tests
        for (Path dir : createdDirectories) {
            if (Files.exists(dir)) {
                Files.walk(dir)
                    .sorted(Comparator.reverseOrder())
                    .map(Path::toFile)
                    .forEach(File::delete);
            }
        }
        createdDirectories.clear();
    }

    private static SimulationMetadata createMetadata(String runId) {
        return SimulationMetadata.newBuilder()
                .setSimulationRunId(runId)
                .setStartTimeMs(System.currentTimeMillis())
                .setInitialSeed(42)
                .build();
    }

    @Test
    void testWriteMetadata_ReadMessage_RoundTrip() throws IOException {
        SimulationMetadata original = createMetadata("test-sim");

        // Write using writeMetadata (interface method) - returns physical path
        StoragePath path = storage.writeMetadata(original);

        // Read using physical path returned from write
        SimulationMetadata read = storage.readMessage(path, SimulationMetadata.parser());
        assertEquals(original, read);
    }

    @Test
    void testReadMessage_NotFound() {
        StoragePath nonExistentPath = StoragePath.of("not_found.pb");
        assertThrows(NoSuchFileException.class, () -> storage.readMessage(nonExistentPath, TickData.parser()));
    }

    @Test
    void testReadMessage_NotFound_IsTheFailureOfOpeningTheFile() {
        NoSuchFileException thrown = assertThrows(NoSuchFileException.class,
            () -> storage.readMessage(StoragePath.of("not_found.pb"), TickData.parser()));

        assertEquals(tempDir.toAbsolutePath().resolve("not_found.pb").toString(), thrown.getFile());
    }

    @Test
    void testListBatchFiles_Success() throws IOException {
        // Write 3 batch files for test-sim using chunks
        storage.writeChunkBatchStreaming(List.of(createChunk(1, 2, 2)).iterator());
        storage.writeChunkBatchStreaming(List.of(createChunk(10, 20, 11)).iterator());
        storage.writeChunkBatchStreaming(List.of(createChunk(100, 200, 101)).iterator());

        // List all batches for test-sim
        BatchFileListResult result = storage.listBatchFiles("test-sim", null, 10);

        assertEquals(3, result.getFilenames().size(), "Should find 3 batch files");
        assertTrue(result.getFilenames().stream().allMatch(f -> f.asString().startsWith("runs/test-sim/")));
        assertTrue(result.getFilenames().stream().allMatch(f -> f.asString().contains("batch_")));
        assertFalse(result.isTruncated());
    }

    @Test
    void testConcurrentRead() throws Exception {
        // Write a batch of chunks
        List<TickDataChunk> batch = new ArrayList<>();
        for(int i=0; i<10; i++) {
            batch.add(createChunk(i * 10, i * 10 + 9, 10));
        }
        StoragePath batchPath = storage.writeChunkBatchStreaming(batch.iterator()).path();

        // Read the batch concurrently from 10 threads
        int numThreads = 10;
        ExecutorService executor = Executors.newFixedThreadPool(numThreads);
        CountDownLatch latch = new CountDownLatch(numThreads);
        Queue<Throwable> failures = new ConcurrentLinkedQueue<>();

        for (int i = 0; i < numThreads; i++) {
            executor.submit(() -> {
                try {
                    List<TickDataChunk> readBatch = new ArrayList<>();
                    storage.forEachChunk(batchPath, readBatch::add);
                    assertEquals(batch.size(), readBatch.size());
                    assertEquals(batch, readBatch);
                } catch (Throwable e) {
                    failures.add(e);
                } finally {
                    latch.countDown();
                }
            });
        }

        assertTrue(latch.await(10, TimeUnit.SECONDS), "every read ends");
        executor.shutdown();
        assertThat(failures).as("failures of the concurrent reads").isEmpty();
    }

    @Test
    void testHierarchicalKeys() throws IOException {
        SimulationMetadata metadata = createMetadata("nested-run");

        // writeMetadata should create nested directories automatically
        StoragePath path = storage.writeMetadata(metadata);

        // Verify the file was created and is readable
        SimulationMetadata read = storage.readMessage(path, SimulationMetadata.parser());
        assertEquals(metadata, read, "Read metadata should match written metadata");

        // Verify all parent directories were created
        File parentDir = new File(tempDir.toFile(), "runs/nested-run");
        assertTrue(parentDir.exists(), "Parent directory runs/nested-run should exist");
        assertTrue(parentDir.isDirectory(), "runs/nested-run should be a directory");
    }

    // Variable expansion tests

    @Test
    void testVariableExpansion_SystemProperty() {
        String javaTmpDir = System.getProperty("java.io.tmpdir");
        assertNotNull(javaTmpDir, "java.io.tmpdir system property should be defined");

        Path testDir = Path.of(javaTmpDir, "evochora-test-sysprop");
        createdDirectories.add(testDir);
        
        // Use ConfigFactory.parseMap for variable definitions to avoid systemProperties() caching issues
        Config varsConfig = ConfigFactory.parseMap(Map.of("java.io.tmpdir", javaTmpDir));
        Config config = ConfigFactory.parseString("root-directory = ${java.io.tmpdir}/evochora-test-sysprop")
            .resolveWith(varsConfig)
            .withFallback(FileSystemStorageConfigs.settingsWithoutRootDirectory());

        requestWriter(new FileSystemStorageResource("test-storage", config));

        assertTrue(Files.isDirectory(testDir),
            "The system property should be expanded and the directory created under it: " + testDir);
    }

    @Test
    void testVariableExpansion_EnvironmentVariable() {
        // Set a custom environment-like variable via system properties for testing
        String testDirPath = System.getProperty("java.io.tmpdir") + File.separator + "evochora-test-env";
        
        Path testDir = Path.of(testDirPath);
        createdDirectories.add(testDir);

        // Use ConfigFactory.parseMap for the variable definition to avoid caching issues
        Config varsConfig = ConfigFactory.parseMap(Map.of("TEST_EVOCHORA_DIR", testDirPath));
        Config config = ConfigFactory.parseString("root-directory = ${TEST_EVOCHORA_DIR}")
            .resolveWith(varsConfig)
            .withFallback(FileSystemStorageConfigs.settingsWithoutRootDirectory());

        requestWriter(new FileSystemStorageResource("test-storage", config));

        assertTrue(Files.isDirectory(testDir),
            "The variable should be expanded and the directory created under it: " + testDir);
    }

    @Test
    void testVariableExpansion_MultipleVariables() {
        String javaTmpDir = System.getProperty("java.io.tmpdir");
        
        Path testDir = Path.of(javaTmpDir, "evochora-multi-var-test");
        createdDirectories.add(testDir);

        // Use ConfigFactory.parseMap for variable definitions to avoid systemProperties() caching issues
        Config varsConfig = ConfigFactory.parseMap(Map.of(
            "java.io.tmpdir", javaTmpDir,
            "test.project", "evochora-multi-var-test"
        ));
        Config config = ConfigFactory.parseString("root-directory = ${java.io.tmpdir}/${test.project}/data")
            .resolveWith(varsConfig)
            .withFallback(FileSystemStorageConfigs.settingsWithoutRootDirectory());

        requestWriter(new FileSystemStorageResource("test-storage", config));

        Path expanded = testDir.resolve("data");
        assertTrue(Files.isDirectory(expanded),
            "Both variables should be expanded and the directory created under the result: " + expanded);
    }

    @Test
    void testVariableExpansion_UndefinedVariable() {
        // HOCON throws ConfigException.UnresolvedSubstitution when resolve() is called on undefined variables
        // Note: Variables must be OUTSIDE quotes for HOCON to recognize them as substitutions
        com.typesafe.config.ConfigException.UnresolvedSubstitution exception = 
            assertThrows(com.typesafe.config.ConfigException.UnresolvedSubstitution.class, () -> {
                ConfigFactory.parseString("root-directory = ${THIS_VARIABLE_DOES_NOT_EXIST}/data").resolve();
            });
        assertTrue(exception.getMessage().contains("THIS_VARIABLE_DOES_NOT_EXIST"));
    }

    @Test
    void testVariableExpansion_UnclosedVariable() {
        // HOCON throws a parse exception for unclosed substitutions
        com.typesafe.config.ConfigException.Parse exception = assertThrows(
            com.typesafe.config.ConfigException.Parse.class, () -> {
                ConfigFactory.parseString("root-directory = ${user.home/data").resolve();
            });
        // The error message should indicate a parsing problem
        assertNotNull(exception.getMessage());
    }

    @Test
    void testVariableExpansion_MustBeAbsoluteAfterExpansion() {
        // Use ConfigFactory.parseMap for the variable definition to avoid caching issues
        Config varsConfig = ConfigFactory.parseMap(Map.of("test.relative", "relative/path"));
        Config config = ConfigFactory.parseString("root-directory = ${test.relative}/data")
            .resolveWith(varsConfig)
            .withFallback(FileSystemStorageConfigs.settingsWithoutRootDirectory());

        InvalidConfigurationException exception = assertThrows(InvalidConfigurationException.class, () -> {
            new FileSystemStorageResource("test-storage", config);
        });
        assertTrue(exception.getMessage().contains("must be an absolute path"));
    }

    @Test
    void testVariableExpansion_NoVariables() {
        // Test that paths without variables still work
        Path plainDir = tempDir.resolve("no-variables");
        Config config = FileSystemStorageConfigs.settings(plainDir.toAbsolutePath());

        requestWriter(new FileSystemStorageResource("test-storage", config));

        assertTrue(Files.isDirectory(plainDir),
            "A path without variables should be used as it stands: " + plainDir);
    }

    @Test
    void testVariableExpansion_JavaTempDir() {
        String javaTmpDir = System.getProperty("java.io.tmpdir");
        assertNotNull(javaTmpDir, "java.io.tmpdir should be defined");

        Path testDir = Path.of(javaTmpDir, "evochora-test");
        createdDirectories.add(testDir);
        
        // Use ConfigFactory.parseMap for variable definitions to avoid systemProperties() caching issues
        Config varsConfig = ConfigFactory.parseMap(Map.of("java.io.tmpdir", javaTmpDir));
        Config config = ConfigFactory.parseString("root-directory = ${java.io.tmpdir}/evochora-test")
            .resolveWith(varsConfig)
            .withFallback(FileSystemStorageConfigs.settingsWithoutRootDirectory());

        requestWriter(new FileSystemStorageResource("test-storage", config));

        assertTrue(Files.isDirectory(testDir),
            "The system property should be expanded and the directory created under it: " + testDir);
    }

    @Test
    void testConstruction_CreatesNoDirectory() {
        Path missing = tempDir.resolve("never-written");
        Config config = FileSystemStorageConfigs.settings(missing.toAbsolutePath());

        FileSystemStorageResource readOnly = new FileSystemStorageResource("test-storage", config);
        readOnly.getWrappedResource(new ResourceContext(
            "test-service", "storage-port", IBatchStorageRead.class, "test-storage", ConfigFactory.empty())).orElseThrow();

        assertFalse(Files.exists(missing),
            "Building the storage and asking for a reader must leave the filesystem untouched: " + missing);
    }

    @Test
    void testRequestingAWriter_CreatesTheDirectory() {
        Path missing = tempDir.resolve("written-later");
        Config config = FileSystemStorageConfigs.settings(missing.toAbsolutePath());

        requestWriter(new FileSystemStorageResource("test-storage", config));

        assertTrue(Files.isDirectory(missing),
            "Asking for a writer should create the root directory: " + missing);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "soon"})
    void testBindingWindow_NotAPositiveWholeNumber_Throws(String window) {
        Path missing = tempDir.resolve("never-prepared");
        FileSystemStorageResource resource = new FileSystemStorageResource("test-storage",
            FileSystemStorageConfigs.settings(missing.toAbsolutePath()));

        for (Class<?> requiredInterface : List.of(IBatchStorageRead.class, IBatchStorageWrite.class)) {
            InvalidConfigurationException thrown = assertThrows(InvalidConfigurationException.class,
                () -> resource.getWrappedResource(new ResourceContext("test-service", "storage-port", requiredInterface,
                    "test-storage", ConfigFactory.parseMap(Map.of("metrics-window", window)))).orElseThrow());
            assertTrue(thrown.getMessage().startsWith("setting 'metrics-window' must be "), thrown.getMessage());
        }
        assertFalse(Files.exists(missing), "A writer that is refused must not prepare the storage: " + missing);
    }

    @Test
    void testBindingWindow_NamedOrMissing_IsAccepted() {
        for (Class<?> requiredInterface : List.of(IBatchStorageRead.class, IBatchStorageWrite.class)) {
            assertNotNull(storage.getWrappedResource(new ResourceContext("test-service", "storage-port", requiredInterface,
                "test-storage", ConfigFactory.parseMap(Map.of("metrics-window", "10s")))).orElseThrow());
            assertNotNull(storage.getWrappedResource(new ResourceContext("test-service", "storage-port", requiredInterface,
                "test-storage", ConfigFactory.empty())).orElseThrow());
        }
    }

    /** The rate is an average over the window: the same write counts for less in a longer one. */
    @ParameterizedTest
    @ValueSource(ints = {1000, 4000})
    void testMetricsWindow_TheRateOfTheWritesIsAveragedOverIt(int windowSeconds) throws IOException {
        FileSystemStorageResource measured = new FileSystemStorageResource("test-storage", ConfigFactory.parseString(
            "metrics-window = " + windowSeconds + "s").withFallback(FileSystemStorageConfigs.settings(tempDir.toAbsolutePath())));

        measured.writeMetadata(createMetadata("measured-run"));

        assertEquals(1.0 / windowSeconds, measured.getMetrics().get("writes_per_sec").doubleValue());
    }

    /** Asks the storage for a writer, as a service that writes to it does when it is built. */
    private static void requestWriter(FileSystemStorageResource resource) {
        resource.getWrappedResource(new ResourceContext(
            "test-service", "storage-port", IBatchStorageWrite.class, "test-storage", ConfigFactory.empty())).orElseThrow();
    }

    @Test
    void testFindMetadataPath_Success() throws IOException {
        String runId = "test-sim-123";
        
        // Write metadata file
        SimulationMetadata metadata = SimulationMetadata.newBuilder()
                .setSimulationRunId(runId)
                .setStartTimeMs(System.currentTimeMillis())
                .setInitialSeed(42)
                .build();
        
        StoragePath writtenPath = storage.writeMetadata(metadata);
        
        // Find metadata path
        java.util.Optional<StoragePath> foundPath = storage.findMetadataPath(runId);
        
        assertTrue(foundPath.isPresent(), "Metadata path should be found");
        assertEquals(writtenPath.asString(), foundPath.get().asString(), 
                "Found path should match written path");
        
        // Verify we can read the metadata back
        SimulationMetadata readMetadata = storage.readMessage(foundPath.get(), SimulationMetadata.parser());
        assertEquals(runId, readMetadata.getSimulationRunId());
    }

    @Test
    void testWriteMetadata_IsReadBackThroughItsRun() throws IOException {
        SimulationMetadata metadata = createMetadata("read-back-run");

        storage.writeMetadata(metadata);

        StoragePath found = storage.findMetadataPath("read-back-run").orElseThrow();
        assertEquals(metadata, storage.readMessage(found, SimulationMetadata.parser()));
        assertFalse(storage.findMetadataPath("other-run").isPresent(), "Another run finds no metadata");
    }

    @Test
    void testWriteMetadata_WithoutARun_Throws() {
        IllegalArgumentException noMetadata = assertThrows(IllegalArgumentException.class,
            () -> storage.writeMetadata(null));
        assertTrue(noMetadata.getMessage().contains("metadata"), noMetadata.getMessage());

        IllegalArgumentException noRun = assertThrows(IllegalArgumentException.class,
            () -> storage.writeMetadata(SimulationMetadata.newBuilder().setInitialSeed(42).build()));
        assertTrue(noRun.getMessage().contains("''"), "Message should name the empty run id: " + noRun.getMessage());

        IllegalArgumentException slash = assertThrows(IllegalArgumentException.class,
            () -> storage.writeMetadata(createMetadata("a/b")));
        assertTrue(slash.getMessage().contains("'a/b'"), slash.getMessage());
        assertFalse(Files.exists(tempDir.resolve("runs")), "Nothing is written for metadata without a run");
    }

    /**
     * Every method that takes a run id refuses a value that is no run id, and names it, rather
     * than answering that nothing was found.
     */
    @Test
    void testEveryMethodTakingARunId_RejectsNullEmptyAndASlash() {
        for (String notARunId : java.util.Arrays.asList(null, "", "test-sim/", "runs/test-sim", "test-sim/raw/")) {
            String named = "'" + notARunId + "'";
            List<org.junit.jupiter.api.function.Executable> calls = List.of(
                () -> storage.findMetadataPath(notARunId),
                () -> storage.findLastBatchFile(notARunId),
                () -> storage.findBatchFileContaining(notARunId, 5),
                () -> storage.listBatchFiles(notARunId, null, 10, 0, Long.MAX_VALUE,
                    IBatchStorageRead.SortOrder.ASCENDING),
                () -> storage.listBatchFiles(notARunId, null, 10),
                () -> storage.listBatchFiles(notARunId, null, 10, IBatchStorageRead.SortOrder.DESCENDING),
                () -> storage.listBatchFiles(notARunId, null, 10, 5),
                () -> storage.listBatchFiles(notARunId, null, 10, 5, 50));
            for (org.junit.jupiter.api.function.Executable call : calls) {
                IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class, call,
                    "A call with " + named + " should be rejected");
                assertTrue(thrown.getMessage().contains(named), "Message should name the value: " + thrown.getMessage());
            }
        }
    }

    @Test
    void testListRunIds_ListsOnlyTheFoldersOfRuns() throws IOException {
        String run = "20260101-00000000-aaaaaaaa-0000-0000-0000-000000000001";
        String beside = "20260101-00000000-aaaaaaaa-0000-0000-0000-000000000002";
        storage.writeMetadata(createMetadata(run));
        Files.createDirectories(tempDir.resolve(beside));

        assertEquals(List.of(run), storage.listRunIds(java.time.Instant.EPOCH),
            "Only a folder under runs is a run; a folder beside it is not");
    }

    @Test
    void testFindMetadataPath_NotFound() throws IOException {
        String runId = "non-existent-sim";
        
        // Try to find metadata for non-existent run
        java.util.Optional<StoragePath> foundPath = storage.findMetadataPath(runId);
        
        assertFalse(foundPath.isPresent(), "Metadata path should not be found for non-existent run");
    }

    @Test
    void testFindMetadataPath_NullRunId() {
        assertThrows(IllegalArgumentException.class, () -> storage.findMetadataPath(null),
                "findMetadataPath should throw IllegalArgumentException for null runId");
    }

    /**
     * Reading follows symbolic links, as the operating system does, so the listing follows them
     * too: a linked file and a file in a linked directory are found, and a link back into the walk
     * fails it. The metadata is found without a walk: only the folder of the run is read, so the
     * link below it does not stand in the way.
     */
    @Test
    @DisabledOnOs(value = OS.WINDOWS, disabledReason = "Creating a symbolic link needs a privilege there")
    void testFindMetadataPath_FollowsSymbolicLinks() throws IOException {
        StoragePath written = storage.writeMetadata(createMetadata("source-run"));
        storage.writeChunkBatchStreaming(List.of(createChunk(0, 9, 10).toBuilder()
                .setSimulationRunId("source-run").build()).iterator());
        Path sourceRun = tempDir.resolve("runs/source-run");
        Path metadataFile = tempDir.resolve(written.asString());

        Path linkedFileRun = Files.createDirectories(tempDir.resolve("runs/linked-file-run"));
        Files.createSymbolicLink(linkedFileRun.resolve(metadataFile.getFileName()), metadataFile);
        assertTrue(storage.findMetadataPath("linked-file-run").isPresent(), "a linked file is found");

        Files.createSymbolicLink(tempDir.resolve("runs/linked-dir-run"), sourceRun);
        assertTrue(storage.findMetadataPath("linked-dir-run").isPresent(), "a file in a linked directory is found");
        assertEquals(1, storage.listBatchFiles("linked-dir-run", null, 10).getFilenames().size(),
                "a batch file in a linked directory is found");

        Files.createSymbolicLink(sourceRun.resolve("loop"), sourceRun);
        IOException failure = assertThrows(IOException.class, () -> storage.listBatchFiles("source-run", null, 10));
        assertTrue(failure.getCause() instanceof FileSystemLoopException, "a link back into the walk fails it");
        assertTrue(storage.findMetadataPath("source-run").isPresent(),
                "the metadata is found from the folder of the run alone, without walking below it");
    }

    // ========================================================================
    // Chunk Batch Tests (Delta Compression)
    // ========================================================================

    private TickDataChunk createChunk(long firstTick, long lastTick, int tickCount) {
        TickData snapshot = TickData.newBuilder()
                .setTickNumber(firstTick)
                .setSimulationRunId("test-sim")
                .setCaptureTimeMs(System.currentTimeMillis())
                .setCellColumns(CellDataColumns.newBuilder()
                        .addFlatIndices(0)
                        .addMoleculeData(100)
                        .addOwnerIds(1)
                        .build())
                .build();

        TickDataChunk.Builder chunkBuilder = TickDataChunk.newBuilder()
                .setSimulationRunId("test-sim")
                .setFirstTick(firstTick)
                .setLastTick(lastTick)
                .setTickCount(tickCount)
                .setSnapshot(snapshot);

        // Add deltas if tickCount > 1
        for (long tick = firstTick + 1; tick <= lastTick; tick++) {
            TickDelta delta = TickDelta.newBuilder()
                    .setTickNumber(tick)
                    .setCaptureTimeMs(System.currentTimeMillis())
                    .setDeltaType(DeltaType.INCREMENTAL)
                    .setChangedCells(CellDataColumns.newBuilder()
                            .addFlatIndices((int) tick)
                            .addMoleculeData((int) (100 + tick))
                            .addOwnerIds(1)
                            .build())
                    .build();
            chunkBuilder.addDeltas(delta);
        }

        return chunkBuilder.build();
    }

    @Test
    void testWriteChunkBatch_ReadChunkBatch_RoundTrip() throws Exception {
        // Create chunks
        TickDataChunk chunk1 = createChunk(0, 9, 10);
        TickDataChunk chunk2 = createChunk(10, 19, 10);
        List<TickDataChunk> batch = List.of(chunk1, chunk2);

        // Write
        StoragePath path = storage.writeChunkBatchStreaming(batch.iterator()).path();
        assertNotNull(path);
        assertTrue(path.asString().startsWith("runs/test-sim/"));
        assertTrue(path.asString().contains("batch_"));

        // Read
        List<TickDataChunk> readBatch = new ArrayList<>();
        storage.forEachChunk(path, readBatch::add);
        assertEquals(2, readBatch.size());
        assertEquals(chunk1, readBatch.get(0));
        assertEquals(chunk2, readBatch.get(1));
    }

    @Test
    void testWriteChunkBatch_ChunkWithoutARun_Throws() {
        for (String notARunId : List.of("", "a/b")) {
            TickDataChunk chunk = createChunk(0, 9, 10).toBuilder().setSimulationRunId(notARunId).build();

            IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class,
                () -> storage.writeChunkBatchStreaming(List.of(chunk).iterator()));
            assertTrue(thrown.getMessage().contains("'" + notARunId + "'"),
                "Message should name the value: " + thrown.getMessage());
        }
        assertFalse(Files.exists(tempDir.resolve("runs")), "Nothing is written for a chunk without a run");
    }

    @Test
    void testWriteChunkBatch_EmptyBatch_Throws() {
        assertThrows(IllegalArgumentException.class, 
                () -> storage.writeChunkBatchStreaming(List.<TickDataChunk>of().iterator()));
    }

    @Test
    void testForEachChunk_NotFound() {
        StoragePath nonExistentPath = StoragePath.of("runs/test-sim/000/000/batch_not_found.pb");
        assertThrows(NoSuchFileException.class, () -> storage.forEachChunk(nonExistentPath, chunk -> {}));
        assertThrows(NoSuchFileException.class, () -> storage.forEachRawChunk(nonExistentPath, chunk -> {}));
    }

    // ========================================================================
    // listBatchFiles Deduplication Tests
    // ========================================================================

    @Test
    @ExpectLog(level = LogLevel.WARN, loggerPattern = ".*AbstractBatchStorageResource.*",
               messagePattern = ".*Duplicate batch files for firstTick.*")
    void testListBatchFiles_Deduplication_KeepsSmallerLastTick() throws IOException {
        // Simulate crash scenario: two files with same firstTick but different lastTick
        // This happens when a batch file is being written during crash

        // Create two batch files manually with same firstTick (0) but different lastTick
        // File 1: batch_0_9 (the complete file before crash)
        TickDataChunk chunk1 = createChunk(0, 9, 10);
        storage.writeChunkBatchStreaming(List.of(chunk1).iterator());

        // File 2: batch_0_19 (partial file from crash - simulated by writing directly)
        // We need to manually create this file since writeChunkBatchStreaming would use different folder
        File batchDir = new File(tempDir.toFile(), "runs/test-sim/000/000");
        batchDir.mkdirs();
        File duplicateFile = new File(batchDir, "batch_0000000000000000000_0000000000000000019.pb");
        // Write minimal content (just to make the file exist)
        TickDataChunk chunk2 = createChunk(0, 19, 20);
        try (java.io.OutputStream out = Files.newOutputStream(duplicateFile.toPath())) {
            chunk2.writeDelimitedTo(out);
        }

        // List batch files - should only return one (the one with smaller lastTick)
        BatchFileListResult result = storage.listBatchFiles("test-sim", null, 10);

        assertEquals(1, result.getFilenames().size(),
                "Should deduplicate to 1 file when same firstTick");
        assertTrue(result.getFilenames().get(0).asString().contains("_0000000000000000009.pb"),
                "Should keep the file with smaller lastTick (9, not 19)");
    }

    @Test
    void testListBatchFiles_NoDuplicates_ReturnsAll() throws IOException {
        // Write multiple batch files with different firstTick values
        TickDataChunk chunk1 = createChunk(0, 9, 10);
        TickDataChunk chunk2 = createChunk(10, 19, 10);
        TickDataChunk chunk3 = createChunk(20, 29, 10);

        storage.writeChunkBatchStreaming(List.of(chunk1).iterator());
        storage.writeChunkBatchStreaming(List.of(chunk2).iterator());
        storage.writeChunkBatchStreaming(List.of(chunk3).iterator());

        // List batch files - should return all 3
        BatchFileListResult result = storage.listBatchFiles("test-sim", null, 10);

        assertEquals(3, result.getFilenames().size(), "Should return all 3 unique batch files");
    }

    @Test
    void testListBatchFiles_UnparsableNames_AreListedAndNeverTakenForDuplicates() throws IOException {
        storage.writeChunkBatchStreaming(List.of(createChunk(0, 9, 10)).iterator());
        Path folder = tempDir.resolve("runs/test-sim/000/000");
        Files.writeString(folder.resolve("batch_first.pb"), "x");
        Files.writeString(folder.resolve("batch_second.pb"), "x");

        BatchFileListResult result = storage.listBatchFiles("test-sim", null, 10);

        assertEquals(List.of(
                "runs/test-sim/000/000/batch_0000000000000000000_0000000000000000009.pb",
                "runs/test-sim/000/000/batch_first.pb",
                "runs/test-sim/000/000/batch_second.pb"),
            result.getFilenames().stream().map(StoragePath::asString).toList(),
            "Every file whose name cannot be parsed keeps its place, beside the others");
    }

    // ========================================================================
    // findLastBatchFile Tests
    // ========================================================================

    @Test
    void testFindLastBatchFile_Success() throws IOException {
        // Write multiple batch files
        TickDataChunk chunk1 = createChunk(0, 9, 10);
        TickDataChunk chunk2 = createChunk(10, 19, 10);
        TickDataChunk chunk3 = createChunk(100, 109, 10);

        storage.writeChunkBatchStreaming(List.of(chunk1).iterator());
        storage.writeChunkBatchStreaming(List.of(chunk2).iterator());
        StoragePath lastPath = storage.writeChunkBatchStreaming(List.of(chunk3).iterator()).path();

        // Find last batch file
        java.util.Optional<org.evochora.datapipeline.api.resources.storage.StoragePath> found =
            storage.findLastBatchFile("test-sim");

        assertTrue(found.isPresent(), "Should find last batch file");
        assertEquals(lastPath.asString(), found.get().asString(),
            "Should return the batch file with highest tick numbers");
    }

    @Test
    void testFindLastBatchFile_NullRunId_ThrowsException() {
        assertThrows(IllegalArgumentException.class,
            () -> storage.findLastBatchFile(null),
            "Should throw IllegalArgumentException for null runId");
    }

    @Test
    void testFindLastBatchFile_NonExistentDirectory_ReturnsEmpty() throws IOException {
        java.util.Optional<org.evochora.datapipeline.api.resources.storage.StoragePath> found =
            storage.findLastBatchFile("non-existent-run");

        assertFalse(found.isPresent(), "Should return empty for non-existent directory");
    }

    @Test
    void testFindLastBatchFile_EmptyDirectory_ReturnsEmpty() throws IOException {
        // Create empty directory structure
        File emptyDir = new File(tempDir.toFile(), "runs/empty-run/000/000");
        emptyDir.mkdirs();

        java.util.Optional<org.evochora.datapipeline.api.resources.storage.StoragePath> found =
            storage.findLastBatchFile("empty-run");

        assertFalse(found.isPresent(), "Should return empty for directory with no batch files");
    }

    @Test
    void testFindLastBatchFile_MultipleFolders_ReturnsLastBatch() throws IOException {
        // Create batch files in different folder levels
        // Folder structure: 000/000, 000/001, 001/000
        TickDataChunk chunk1 = createChunk(0, 9, 10);           // -> 000/000
        TickDataChunk chunk2 = createChunk(100_000, 100_009, 10); // -> 000/001
        TickDataChunk chunk3 = createChunk(100_000_000, 100_000_009, 10); // -> 001/000

        storage.writeChunkBatchStreaming(List.of(chunk1).iterator());
        storage.writeChunkBatchStreaming(List.of(chunk2).iterator());
        StoragePath lastPath = storage.writeChunkBatchStreaming(List.of(chunk3).iterator()).path();

        // Find last batch file - should be in folder 001/000
        java.util.Optional<org.evochora.datapipeline.api.resources.storage.StoragePath> found =
            storage.findLastBatchFile("test-sim");

        assertTrue(found.isPresent(), "Should find last batch file across folders");
        assertEquals(lastPath.asString(), found.get().asString(),
            "Should return batch from highest numbered folder");
    }

    @Test
    void testFindLastBatchFile_EmptySubdirectory_BacktracksToNextFolder() throws IOException {
        // Write batch to 000/000
        TickDataChunk chunk = createChunk(0, 9, 10);
        StoragePath expectedPath = storage.writeChunkBatchStreaming(List.of(chunk).iterator()).path();

        // Create empty folder 000/001 (higher numbered but empty)
        File emptyHigherFolder = new File(tempDir.toFile(), "runs/test-sim/000/001");
        emptyHigherFolder.mkdirs();

        // findLastBatchFile should backtrack from empty 001 to 000
        java.util.Optional<org.evochora.datapipeline.api.resources.storage.StoragePath> found =
            storage.findLastBatchFile("test-sim");

        assertTrue(found.isPresent(), "Should find batch file after backtracking from empty folder");
        assertEquals(expectedPath.asString(), found.get().asString(),
            "Should return batch from non-empty folder after backtracking");
    }

    @Test
    @ExpectLog(level = LogLevel.WARN, loggerPattern = ".*AbstractBatchStorageResource.*",
               messagePattern = ".*Duplicate batch files for firstTick.*")
    void testFindLastBatchFile_Deduplication_PrefersSmallerLastTick() throws IOException {
        // Write a normal batch file
        TickDataChunk chunk1 = createChunk(100, 109, 10);
        storage.writeChunkBatchStreaming(List.of(chunk1).iterator());

        // Manually create a duplicate file with same firstTick but larger lastTick
        // (simulates crash scenario)
        File batchDir = new File(tempDir.toFile(), "runs/test-sim/000/000");
        File duplicateFile = new File(batchDir, "batch_0000000000000000100_0000000000000000119.pb");
        TickDataChunk chunk2 = createChunk(100, 119, 20);
        try (java.io.OutputStream out = Files.newOutputStream(duplicateFile.toPath())) {
            chunk2.writeDelimitedTo(out);
        }

        // Find last batch file - should prefer the one with smaller lastTick (109)
        java.util.Optional<org.evochora.datapipeline.api.resources.storage.StoragePath> found =
            storage.findLastBatchFile("test-sim");

        assertTrue(found.isPresent(), "Should find batch file");
        assertTrue(found.get().asString().contains("_0000000000000000109.pb"),
            "Should prefer batch file with smaller lastTick for deduplication");
    }

    @Test
    void testFindLastBatchFile_IgnoresTmpFiles() throws IOException {
        // Write a normal batch file
        TickDataChunk chunk = createChunk(0, 9, 10);
        StoragePath normalPath = storage.writeChunkBatchStreaming(List.of(chunk).iterator()).path();

        // Create a .tmp file that would sort higher
        File batchDir = new File(tempDir.toFile(), "runs/test-sim/000/000");
        File tmpFile = new File(batchDir, "batch_0000000000000001000_0000000000000001009.pb.tmp");
        tmpFile.createNewFile();

        // Find last batch file - should ignore .tmp file
        java.util.Optional<org.evochora.datapipeline.api.resources.storage.StoragePath> found =
            storage.findLastBatchFile("test-sim");

        assertTrue(found.isPresent(), "Should find batch file");
        assertEquals(normalPath.asString(), found.get().asString(),
            "Should ignore .tmp files and return valid batch file");
    }

    // ========================================================================
    // findBatchFileContaining Tests
    // ========================================================================

    @Test
    void testFindBatchFileContaining_TickInsideRange_ReturnsThatBatch() throws IOException {
        storage.writeChunkBatchStreaming(List.of(createChunk(0, 9, 10)).iterator());
        StoragePath middlePath = storage.writeChunkBatchStreaming(List.of(createChunk(10, 19, 10)).iterator()).path();
        storage.writeChunkBatchStreaming(List.of(createChunk(20, 29, 10)).iterator());

        java.util.Optional<StoragePath> found = storage.findBatchFileContaining("test-sim", 15);

        assertTrue(found.isPresent(), "Should find the batch covering tick 15");
        assertEquals(middlePath.asString(), found.get().asString());
    }

    @Test
    void testFindBatchFileContaining_TickOnRangeBounds_ReturnsThatBatch() throws IOException {
        storage.writeChunkBatchStreaming(List.of(createChunk(0, 9, 10)).iterator());
        StoragePath secondPath = storage.writeChunkBatchStreaming(List.of(createChunk(10, 19, 10)).iterator()).path();

        assertEquals(secondPath.asString(),
            storage.findBatchFileContaining("test-sim", 10).orElseThrow().asString(),
            "First tick of a batch is covered by that batch");
        assertEquals(secondPath.asString(),
            storage.findBatchFileContaining("test-sim", 19).orElseThrow().asString(),
            "Last tick of a batch is covered by that batch");
    }

    @Test
    void testFindBatchFileContaining_TickBehindTheLastRecordingOfABatch_ReturnsThatBatch() throws IOException {
        StoragePath firstPath = storage.writeChunkBatchStreaming(List.of(createChunk(0, 9, 10)).iterator()).path();
        storage.writeChunkBatchStreaming(List.of(createChunk(20, 29, 10)).iterator());

        java.util.Optional<StoragePath> found = storage.findBatchFileContaining("test-sim", 15);

        assertTrue(found.isPresent(), "A batch's range reaches up to the first tick of the next batch");
        assertEquals(firstPath.asString(), found.get().asString());
    }

    @Test
    void testFindBatchFileContaining_TickBeforeFirstBatch_ReturnsEmpty() throws IOException {
        // A run forked from another begins where its window begins; nothing precedes it
        storage.writeChunkBatchStreaming(List.of(createChunk(150_000, 150_009, 10)).iterator());

        java.util.Optional<StoragePath> found = storage.findBatchFileContaining("test-sim", 0);

        assertFalse(found.isPresent(), "No batch covers a tick before the run's first batch");
    }

    @Test
    void testFindBatchFileContaining_TickBehindTheLastBatch_ReturnsTheLastBatch() throws IOException {
        StoragePath lastPath = storage.writeChunkBatchStreaming(List.of(createChunk(0, 9, 10)).iterator()).path();

        java.util.Optional<StoragePath> found = storage.findBatchFileContaining("test-sim", 1000);

        assertTrue(found.isPresent(), "The last batch has no follower to end its range");
        assertEquals(lastPath.asString(), found.get().asString());
    }

    @Test
    void testFindBatchFileContaining_MultipleFolders_ReturnsBatchFromMatchingFolder() throws IOException {
        storage.writeChunkBatchStreaming(List.of(createChunk(0, 9, 10)).iterator());
        StoragePath higherPath = storage.writeChunkBatchStreaming(
            List.of(createChunk(100_000_000, 100_000_009, 10)).iterator()).path();

        java.util.Optional<StoragePath> found = storage.findBatchFileContaining("test-sim", 100_000_005);

        assertTrue(found.isPresent(), "Should find the batch across folder levels");
        assertEquals(higherPath.asString(), found.get().asString());
    }

    @Test
    void testFindBatchFileContaining_NonExistentRun_ReturnsEmpty() throws IOException {
        assertFalse(storage.findBatchFileContaining("non-existent-run", 5).isPresent(),
            "Should return empty for a run without storage");
    }

    @Test
    void testFindBatchFileContaining_InvalidArguments_ThrowsException() {
        assertThrows(IllegalArgumentException.class,
            () -> storage.findBatchFileContaining(null, 5),
            "Should throw IllegalArgumentException for null runId");
        assertThrows(IllegalArgumentException.class,
            () -> storage.findBatchFileContaining("test-sim", -1),
            "Should throw IllegalArgumentException for a negative tick");
    }

    @Test
    void testFindBatchFileContaining_BatchStartsInPrecedingFolder_StepsBack() throws IOException {
        // The batch starts in folder 000/000 and reaches into the tick range of folder 000/001
        StoragePath spanningPath = storage.writeChunkBatchStreaming(
            List.of(createChunk(99_990, 100_010, 21)).iterator()).path();
        storage.writeChunkBatchStreaming(List.of(createChunk(100_020, 100_029, 10)).iterator());

        java.util.Optional<StoragePath> found = storage.findBatchFileContaining("test-sim", 100_005);

        assertTrue(found.isPresent(), "Should step back into the preceding folder");
        assertEquals(spanningPath.asString(), found.get().asString());
    }

    @Test
    void testFindBatchFileContaining_FolderHoldsOnlyLaterBatches_StepsBackToThePrecedingBatch() throws IOException {
        StoragePath spanningPath = storage.writeChunkBatchStreaming(
            List.of(createChunk(99_990, 100_010, 21)).iterator()).path();
        storage.writeChunkBatchStreaming(List.of(createChunk(100_020, 100_029, 10)).iterator());

        java.util.Optional<StoragePath> found = storage.findBatchFileContaining("test-sim", 100_015);

        assertTrue(found.isPresent(), "The batch before the tick's folder holds the tick in its range");
        assertEquals(spanningPath.asString(), found.get().asString());
    }

    @Test
    void testFindBatchFileContaining_FolderStructureDoesNotMatchRun_Throws() throws IOException {
        storage.writeChunkBatchStreaming(List.of(createChunk(0, 9, 10)).iterator());

        FileSystemStorageResource deeperStorage = new FileSystemStorageResource("deeper-storage",
            ConfigFactory.parseString("folder-structure { levels = [100000000, 100000, 1000] }")
                .withFallback(config));

        IllegalStateException containing = assertThrows(IllegalStateException.class,
            () -> deeperStorage.findBatchFileContaining("test-sim", 5));
        assertTrue(containing.getMessage().contains("Run 'test-sim'"), "Message should name the run");
        assertTrue(containing.getMessage().contains("tick 5"), "Message should name the requested tick");
        assertTrue(containing.getMessage().contains("1000"), "Message should name the configured levels");

        IllegalStateException last = assertThrows(IllegalStateException.class,
            () -> deeperStorage.findLastBatchFile("test-sim"));
        assertTrue(last.getMessage().contains("Run 'test-sim'"), "Message should name the run");
    }

    @Test
    @ExpectLog(level = LogLevel.WARN, loggerPattern = ".*AbstractBatchStorageResource.*",
               messagePattern = ".*Duplicate batch files for firstTick.*")
    void testFindLastBatchFile_MultipleFolders_DeduplicatesInLeaf() throws IOException {
        storage.writeChunkBatchStreaming(List.of(createChunk(0, 9, 10)).iterator());
        StoragePath completePath = storage.writeChunkBatchStreaming(
            List.of(createChunk(100_000_000, 100_000_009, 10)).iterator()).path();

        // A crash during a write leaves a second file with the same first tick
        File batchDir = new File(tempDir.toFile(), "runs/test-sim/001/000");
        File duplicateFile = new File(batchDir, "batch_0000000000100000000_0000000000100000019.pb");
        try (java.io.OutputStream out = Files.newOutputStream(duplicateFile.toPath())) {
            createChunk(100_000_000, 100_000_019, 20).writeDelimitedTo(out);
        }

        java.util.Optional<StoragePath> found = storage.findLastBatchFile("test-sim");

        assertTrue(found.isPresent(), "Should find the last batch file across folder levels");
        assertEquals(completePath.asString(), found.get().asString(),
            "Should keep the complete file with the smaller lastTick");
    }

    @Test
    void testFindBatchFileContaining_EmptyLeavesBeforeTarget_StepsBackToTheFile() throws IOException {
        // Folder levels of 1000 and 100 put every hundred ticks into their own leaf
        FileSystemStorageResource smallFolders = new FileSystemStorageResource("small-folders",
            ConfigFactory.parseString("folder-structure { levels = [1000, 100] }").withFallback(config));

        // One batch in leaf 000/000, reaching into the tick range of leaf 000/003
        StoragePath spanningPath = smallFolders.writeChunkBatchStreaming(
            List.of(createChunk(90, 350, 261)).iterator()).path();

        // A crash between creating a folder and writing its file leaves a leaf without one
        new File(tempDir.toFile(), "runs/test-sim/000/001").mkdirs();
        new File(tempDir.toFile(), "runs/test-sim/000/002").mkdirs();
        new File(tempDir.toFile(), "runs/test-sim/000/003").mkdirs();

        java.util.Optional<StoragePath> found = smallFolders.findBatchFileContaining("test-sim", 320);

        assertTrue(found.isPresent(), "Should step back over the empty leaves");
        assertEquals(spanningPath.asString(), found.get().asString());
    }

    @Test
    void testFindLastBatchFile_EmptyLeavesAfterLastBatch_StepsBackToTheFile() throws IOException {
        StoragePath batchPath = storage.writeChunkBatchStreaming(List.of(createChunk(0, 9, 10)).iterator()).path();

        new File(tempDir.toFile(), "runs/test-sim/000/001").mkdirs();
        new File(tempDir.toFile(), "runs/test-sim/000/002").mkdirs();

        java.util.Optional<StoragePath> found = storage.findLastBatchFile("test-sim");

        assertTrue(found.isPresent(), "Should step back over the empty leaves");
        assertEquals(batchPath.asString(), found.get().asString());
    }

    // ========================================================================
    // listBatchFiles Sort Order Tests
    // ========================================================================

    @Test
    void testListBatchFiles_Descending_SingleResult_ReturnsLastBatch() throws IOException {
        for (int i = 0; i < 10; i++) {
            storage.writeChunkBatchStreaming(List.of(createChunk(i * 10, i * 10 + 9, 10)).iterator());
        }

        BatchFileListResult result = storage.listBatchFiles("test-sim", null, 1,
            IBatchStorageRead.SortOrder.DESCENDING);

        assertEquals(1, result.getFilenames().size(), "Should return one file");
        assertTrue(result.getFilenames().get(0).asString().contains("batch_0000000000000000090_"),
            "Should return the batch with the highest ticks, was: " + result.getFilenames().get(0).asString());
    }

    @Test
    void testListBatchFiles_Descending_ReturnsLastFilesNewestFirst() throws IOException {
        for (int i = 0; i < 10; i++) {
            storage.writeChunkBatchStreaming(List.of(createChunk(i * 10, i * 10 + 9, 10)).iterator());
        }

        BatchFileListResult result = storage.listBatchFiles("test-sim", null, 3,
            IBatchStorageRead.SortOrder.DESCENDING);

        assertEquals(3, result.getFilenames().size(), "Should return three files");
        assertTrue(result.getFilenames().get(0).asString().contains("batch_0000000000000000090_"),
            "First should be the highest, was: " + result.getFilenames().get(0).asString());
        assertTrue(result.getFilenames().get(1).asString().contains("batch_0000000000000000080_"),
            "Second should follow descending, was: " + result.getFilenames().get(1).asString());
        assertTrue(result.getFilenames().get(2).asString().contains("batch_0000000000000000070_"),
            "Third should follow descending, was: " + result.getFilenames().get(2).asString());
    }

    @Test
    void testListBatchFiles_Descending_PagesNewestFirst() throws IOException {
        for (int i = 0; i < 10; i++) {
            storage.writeChunkBatchStreaming(List.of(createChunk(i * 10, i * 10 + 9, 10)).iterator());
        }

        BatchFileListResult firstPage = storage.listBatchFiles("test-sim", null, 3,
            IBatchStorageRead.SortOrder.DESCENDING);
        assertTrue(firstPage.isTruncated(), "Seven files follow the first three");
        BatchFileListResult secondPage = storage.listBatchFiles("test-sim", firstPage.getNextContinuationToken(), 3,
            IBatchStorageRead.SortOrder.DESCENDING);

        assertEquals(3, secondPage.getFilenames().size(), "The second page holds three files");
        assertTrue(secondPage.getFilenames().get(0).asString().contains("batch_0000000000000000060_"),
            "The second page continues behind the first, was: " + secondPage.getFilenames().get(0).asString());
        assertTrue(secondPage.getFilenames().get(2).asString().contains("batch_0000000000000000040_"),
            "The second page keeps the descending order, was: " + secondPage.getFilenames().get(2).asString());
        assertTrue(secondPage.isTruncated(), "Four files still follow");
    }

    // ========================================================================
    // Folder Structure Limit Tests
    // ========================================================================

    @Test
    void testConstructor_LevelRatioTooLarge_Throws() {
        InvalidConfigurationException thrown = assertThrows(InvalidConfigurationException.class,
            () -> new FileSystemStorageResource("too-wide-storage",
                ConfigFactory.parseString("folder-structure { levels = [1000000, 100] }").withFallback(config)),
            "A level holding 10000 folders should be rejected");
        assertTrue(thrown.getMessage().contains("1000000"), "Message should name the configured levels");
    }

    @Test
    void testWriteChunkBatch_TickBeyondFolderLevels_Throws() {
        FileSystemStorageResource smallFolders = new FileSystemStorageResource("small-folders",
            ConfigFactory.parseString("folder-structure { levels = [1000, 100] }").withFallback(config));

        IllegalStateException thrown = assertThrows(IllegalStateException.class,
            () -> smallFolders.writeChunkBatchStreaming(
                List.of(createChunk(1_000_000, 1_000_009, 10)).iterator()),
            "A tick of 1000 times the outermost divisor has no folder name");
        assertTrue(thrown.getMessage().contains("1000000"), "Message should name the tick");
        assertTrue(thrown.getMessage().contains("configure a further level"),
            "Message should name the way out");
    }

    @Test
    void testFindLastBatchFile_FullLevelOfThousandFolders_IsAccepted() throws IOException {
        // The first 10^8 ticks fill the second level completely: folders 000 to 999
        for (int folder = 0; folder < 999; folder++) {
            assertTrue(new File(tempDir.toFile(), String.format("runs/test-sim/000/%03d", folder)).mkdirs(),
                "Should create the folder");
        }
        storage.writeChunkBatchStreaming(List.of(createChunk(99_900_000L, 99_900_009L, 10)).iterator());

        java.util.Optional<StoragePath> last = storage.findLastBatchFile("test-sim");

        assertTrue(last.isPresent(), "A level of exactly 1000 folders is the full width of a 3-digit name");
        assertTrue(last.get().asString().contains("000/999/"), "The last folder should hold the last batch");
    }

    @Test
    void testFindLastBatchFile_LevelHoldsTooManyFolders_Throws() throws IOException {
        for (int folder = 0; folder <= 1000; folder++) {
            assertTrue(new File(tempDir.toFile(), String.format("runs/wide-run/%04d", folder)).mkdirs(),
                "Should create the folder");
        }

        IllegalStateException thrown = assertThrows(IllegalStateException.class,
            () -> storage.findLastBatchFile("wide-run"),
            "A level of 1001 folders should be rejected");
        assertTrue(thrown.getMessage().contains("runs/wide-run/"), "Message should name the folder");
    }

    private void moveContent(Path from, Path to) throws IOException {
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(from)) {
            for (Path entry : entries) {
                Files.move(entry, to.resolve(entry.getFileName()));
            }
        }
    }

    /**
     * The drive of a storage that is lost leaves an empty directory in its place: a write fails there
     * and leaves it empty, and the same resource writes again once the content is back.
     */
    @Test
    void testWriting_LocationLost_FailsCreatesNothingAndSucceedsOnceItIsBack() throws IOException {
        Path root = Files.createDirectory(tempDir.resolve("root"));
        Path drive = Files.createDirectory(tempDir.resolve("drive"));
        FileSystemStorageResource lost = new FileSystemStorageResource("test-storage",
            FileSystemStorageConfigs.settings(root));
        requestWriter(lost);
        lost.writeMetadata(createMetadata("test-sim"));

        moveContent(root, drive);
        IOException batch = assertThrows(IOException.class,
            () -> lost.writeChunkBatchStreaming(List.of(createChunk(0, 9, 10)).iterator()));
        IOException metadata = assertThrows(IOException.class, () -> lost.writeMetadata(createMetadata("test-sim")));
        for (IOException thrown : List.of(batch, metadata)) {
            assertEquals("Storage 'test-storage' not found at " + root, thrown.getMessage());
            assertTrue(thrown.getCause() instanceof NoSuchFileException, "The cause should be kept: " + thrown.getCause());
        }
        assertEquals(0, root.toFile().list().length, "Nothing may be created where the storage was");

        moveContent(drive, root);
        StoragePath path = lost.writeChunkBatchStreaming(List.of(createChunk(0, 9, 10)).iterator()).path();
        lost.writeMetadata(createMetadata("other-sim"));
        assertTrue(Files.exists(root.resolve(path.asString())), "The batch should be written after the return");
        assertTrue(lost.findMetadataPath("other-sim").isPresent(), "The metadata should be written after the return");
    }

    /** The location is lost while a batch is written: its last step creates no folder either. */
    @Test
    void testWriteChunkBatch_LocationLostWhileWriting_CreatesNothing() throws IOException {
        Path root = Files.createDirectory(tempDir.resolve("root"));
        Path drive = Files.createDirectory(tempDir.resolve("drive"));
        FileSystemStorageResource lost = new FileSystemStorageResource("test-storage",
            FileSystemStorageConfigs.settings(root)) {
            @Override
            protected void finalizeStreamingWrite(String tempHandle, String finalPhysicalPath) throws IOException {
                moveContent(root, drive);
                super.finalizeStreamingWrite(tempHandle, finalPhysicalPath);
            }
        };

        IOException thrown = assertThrows(IOException.class,
            () -> lost.writeChunkBatchStreaming(List.of(createChunk(0, 9, 10)).iterator()));

        assertEquals("Storage 'test-storage' not found at " + root, thrown.getMessage());
        assertEquals(0, root.toFile().list().length, "Nothing may be created where the storage was");
    }

    /** A folder that cannot be created for another reason than a lost location keeps its own message. */
    @Test
    void testWriting_FolderCannotBeCreated_KeepsItsMessage() throws IOException {
        requestWriter(storage);
        Path inTheWay = Files.createFile(tempDir.resolve("runs/test-sim"));

        IOException metadata = assertThrows(IOException.class, () -> storage.writeMetadata(createMetadata("test-sim")));
        assertEquals("Failed to create parent directories for: " + inTheWay.resolve("metadata.pb"), metadata.getMessage());
        assertNotNull(metadata.getCause());

        IOException batch = assertThrows(IOException.class,
            () -> storage.writeChunkBatchStreaming(List.of(createChunk(0, 9, 10)).iterator()));
        assertEquals("Failed to create directory: " + inTheWay.resolve("000").resolve("000"), batch.getMessage());
        assertNotNull(batch.getCause());
    }

    @Test
    void testWriting_WithoutABinding_OpensTheStorage() throws IOException {
        storage.writeChunkBatchStreaming(List.of(createChunk(0, 9, 10)).iterator());
        assertFalse(storage.identifier().isEmpty(), "Writing a batch should open the storage");

        Path other = tempDir.resolve("other");
        FileSystemStorageResource unbound = new FileSystemStorageResource("test-storage",
            FileSystemStorageConfigs.settings(other));
        unbound.writeMetadata(createMetadata("test-sim"));
        assertFalse(unbound.identifier().isEmpty(), "Writing metadata should open the storage");
        assertTrue(Files.isDirectory(other.resolve("names")), "Opening creates every folder of the storage");
    }

    @Test
    void testPutRaw_KeyAtTheRoot_IsWrittenWithoutAFolder() throws IOException {
        requestWriter(storage);

        storage.putRaw("root-key", new byte[] {1, 2, 3});

        assertArrayEquals(new byte[] {1, 2, 3}, storage.getRaw("root-key"));
    }

    /**
     * A batch file always holds at least one chunk — the writer refuses an empty batch — so a file
     * that reads as empty was cut off before its data reached the disk. Every read path has to
     * report it rather than read it as a batch without chunks, which a consumer would take as done.
     */
    @Test
    void testReadingAnEmptyBatchFile_FailsOnEveryReadPath() throws Exception {
        Path folder = Files.createDirectories(tempDir.resolve("runs/test-sim/000/000"));
        Files.createFile(folder.resolve("batch_0000000000000000000_0000000000000000009.pb.zst"));
        StoragePath path = StoragePath.of("runs/test-sim/000/000/batch_0000000000000000000_0000000000000000009.pb.zst");

        IOException whole = assertThrows(IOException.class, () -> storage.forEachChunk(path, chunk -> {}),
            "Reading whole chunks should reject an empty batch file");
        IOException filtered = assertThrows(IOException.class,
            () -> storage.forEachChunk(path, ChunkFieldFilter.SNAPSHOT_ONLY, chunk -> {}),
            "Reading filtered chunks should reject an empty batch file");
        IOException raw = assertThrows(IOException.class, () -> storage.forEachRawChunk(path, chunk -> {}),
            "Reading raw chunks should reject an empty batch file");

        for (IOException thrown : List.of(whole, filtered, raw)) {
            assertTrue(thrown.getMessage().contains(path.asString()), "Message should name the file: " + thrown.getMessage());
        }
    }
}
