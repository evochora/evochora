package org.evochora.datapipeline.resources.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import org.evochora.datapipeline.api.contracts.SimulationMetadata;
import org.evochora.datapipeline.api.resources.IResource;
import org.evochora.datapipeline.api.resources.IWrappedResource;
import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.api.resources.storage.IBatchStorageRead;
import org.evochora.datapipeline.api.resources.storage.IBatchStorageRun;
import org.evochora.datapipeline.api.resources.storage.IBatchStorageWrite;
import org.evochora.datapipeline.resources.storage.wrappers.MonitoredBatchStorageReader;
import org.evochora.datapipeline.utils.RunIds;
import org.evochora.junit.extensions.logging.AllowLog;
import org.evochora.junit.extensions.logging.ExpectLog;
import org.evochora.junit.extensions.logging.LogLevel;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.ConfigFactory;

/**
 * Tests that a file system storage enters one run id per name, whoever comes first, keeps an
 * identifier that opening it for writing gives it, is not created anew where its location is lost, hands out the binding {@code storage-run},
 * and removes a run with the entry of its name.
 */
@Tag("integration")
@ExtendWith(LogWatchExtension.class)
class FileSystemStorageRunNamesTest {

    private static final String NAME = "my-run";
    private static final String FIRST = RunIds.of(Instant.parse("2026-01-01T00:00:00Z"), NAME);
    private static final String SECOND = RunIds.of(Instant.parse("2026-01-02T00:00:00Z"), NAME);

    @TempDir
    Path dir;

    private FileSystemStorageResource storage() {
        return new FileSystemStorageResource("test-storage", FileSystemStorageConfigs.settings(dir));
    }

    private FileSystemStorageResource storage(boolean createIfMissing) {
        return storage(dir, createIfMissing);
    }

    private static FileSystemStorageResource storage(Path root, boolean createIfMissing) {
        return new FileSystemStorageResource("test-storage", ConfigFactory
            .parseString("create-if-missing = " + createIfMissing).withFallback(FileSystemStorageConfigs.settings(root)));
    }

    private static ResourceContext binding(Class<?> requiredInterface) {
        return new ResourceContext("test-service", "storage-port", requiredInterface, "test-storage", ConfigFactory.empty());
    }

    // ---------------------------------------------------------------- names

    @Test
    void aNameEnteredIsFound() throws IOException {
        FileSystemStorageResource storage = storage();

        assertThat(storage.findRunId(NAME)).isEmpty();
        assertThat(storage.enterRunId(NAME, FIRST)).isEqualTo(FIRST);
        assertThat(storage.findRunId(NAME)).hasValue(FIRST);
        assertThat(storage().findRunId(NAME)).as("another resource on the same storage").hasValue(FIRST);
    }

    @Test
    void aSecondRunIdForTheSameNameGetsTheFirst() throws IOException {
        storage().enterRunId(NAME, FIRST);

        assertThat(storage().enterRunId(NAME, SECOND)).isEqualTo(FIRST);
        assertThat(storage().findRunId(NAME)).hasValue(FIRST);
    }

    @Test
    void anInvalidNameIsRejectedByBothMethods() {
        FileSystemStorageResource storage = storage();

        assertThatThrownBy(() -> storage.findRunId("My-Run"))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("'My-Run'");
        assertThatThrownBy(() -> storage.enterRunId("My-Run", FIRST))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("'My-Run'");
        assertThat(dir.resolve("names")).doesNotExist();
    }

    @Test
    void aRunIdOfAnotherNameOrNoRunIdIsRejected() {
        FileSystemStorageResource storage = storage();
        String otherName = RunIds.of(Instant.EPOCH, "other-run");

        assertThatThrownBy(() -> storage.enterRunId(NAME, otherName))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Run id '" + otherName + "' states the name 'other-run', not '" + NAME + "'");
        assertThatThrownBy(() -> storage.enterRunId(NAME, NAME))
            .isInstanceOf(IllegalArgumentException.class).hasMessage("Not a run id: '" + NAME + "'");
        assertThatThrownBy(() -> storage.enterRunId(NAME, null))
            .isInstanceOf(IllegalArgumentException.class).hasMessage("Not a run id: 'null'");
        assertThat(dir.resolve("names")).doesNotExist();
    }

    // How many callers see the entry before the first has filled it is up to the scheduler
    @Test
    @AllowLog(level = LogLevel.WARN, loggerPattern = ".*AbstractBatchStorageResource",
              messagePattern = "Another process is starting run 'my-run' in storage 'test-storage' at the same time; "
                  + "continuing with run '.*-my-run'")
    void manyCallersEnteringDifferentRunIdsForOneNameAtOnceAllGetTheSameOne() throws Exception {
        int callers = 16;
        List<String> runIds = new ArrayList<>();
        for (int i = 0; i < callers; i++) {
            runIds.add(RunIds.of(Instant.EPOCH.plusSeconds(i), NAME));
        }
        CountDownLatch ready = new CountDownLatch(callers);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(callers);
        try {
            List<Future<String>> answers = new ArrayList<>();
            for (String runId : runIds) {
                // One resource per caller, as one per node
                FileSystemStorageResource storage = storage();
                answers.add(executor.submit(() -> {
                    ready.countDown();
                    start.await();
                    return storage.enterRunId(NAME, runId);
                }));
            }
            ready.await();
            start.countDown();

            Set<String> entered = new HashSet<>();
            for (Future<String> answer : answers) {
                entered.add(answer.get(10, TimeUnit.SECONDS));
            }
            assertThat(entered).hasSize(1);
            assertThat(runIds).contains(entered.iterator().next());
            assertThat(storage().findRunId(NAME)).hasValue(entered.iterator().next());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void anEntryWithoutContentIsNoEntry() throws IOException {
        Files.createDirectories(dir.resolve("names"));
        Files.createFile(dir.resolve("names").resolve("name-" + NAME));

        assertThat(storage().findRunId(NAME)).isEmpty();
    }

    @Test
    @ExpectLog(level = LogLevel.WARN, loggerPattern = ".*FileSystemStorageResource.*",
               messagePattern = "Storage 'test-storage' removed the entry 'names/name-my-run', which was left without content")
    void anEntryLeftWithoutContentIsRemovedAfterTheWaitAndTheNameIsEntered() throws IOException {
        Files.createDirectories(dir.resolve("names"));
        Files.createFile(dir.resolve("names").resolve("name-" + NAME));
        FileSystemStorageResource storage = new FileSystemStorageResource("test-storage",
            ConfigFactory.parseString("name-entry-timeout-ms = 20").withFallback(FileSystemStorageConfigs.settings(dir)));

        assertThat(storage.enterRunId(NAME, FIRST)).isEqualTo(FIRST);

        assertThat(storage.findRunId(NAME)).hasValue(FIRST);
        assertThat(storage.getErrors()).singleElement()
            .satisfies(error -> assertThat(error.errorType()).isEqualTo("ENTRY_WITHOUT_CONTENT_REMOVED"));
    }

    /** Starts entering {@link #FIRST} and returns once the call waits for the content of the entry. */
    private static FutureTask<String> enterFirstUntilItWaits(FileSystemStorageResource storage) {
        FutureTask<String> entering = new FutureTask<>(() -> storage.enterRunId(NAME, FIRST));
        Thread thread = new Thread(entering, "entering");
        thread.setDaemon(true);
        thread.start();
        // The call sleeps between two reads of an entry without content and nowhere else
        await().atMost(10, TimeUnit.SECONDS).until(() -> thread.getState() == Thread.State.TIMED_WAITING);
        return entering;
    }

    @Test
    @ExpectLog(level = LogLevel.WARN, loggerPattern = ".*AbstractBatchStorageResource",
               messagePattern = "Another process is starting run 'my-run' in storage 'test-storage' at the same time; "
                   + "continuing with run '20260102-00000000-my-run'")
    void anEntryThatGetsItsContentFromAnotherCallerDuringTheWaitHoldsAndIsReported() throws Exception {
        Path entry = Files.createDirectories(dir.resolve("names")).resolve("name-" + NAME);
        Files.createFile(entry);
        FileSystemStorageResource storage = storage();
        FutureTask<String> entering = enterFirstUntilItWaits(storage);

        Files.writeString(entry, SECOND);

        assertThat(entering.get(10, TimeUnit.SECONDS)).isEqualTo(SECOND);
        assertThat(storage.getErrors()).singleElement()
            .satisfies(error -> assertThat(error.errorType()).isEqualTo("NAME_ENTERED_TWICE"));
    }

    @Test
    void anEntryWithoutContentThatGoesDuringTheWaitIsEnteredByTheCallThatWaited() throws Exception {
        Path entry = Files.createDirectories(dir.resolve("names")).resolve("name-" + NAME);
        Files.createFile(entry);
        FileSystemStorageResource storage = storage();
        FutureTask<String> entering = enterFirstUntilItWaits(storage);

        Files.delete(entry);

        assertThat(entering.get(10, TimeUnit.SECONDS)).isEqualTo(FIRST);
        assertThat(storage.findRunId(NAME)).hasValue(FIRST);
        assertThat(storage.getErrors()).isEmpty();
    }

    @Test
    void anInterruptEndsTheWaitForContentAndIsKept() throws IOException {
        Files.createDirectories(dir.resolve("names"));
        Files.createFile(dir.resolve("names").resolve("name-" + NAME));
        FileSystemStorageResource storage = storage();
        storage.getWrappedResource(binding(IBatchStorageRun.class)).orElseThrow();

        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(() -> storage.enterRunId(NAME, FIRST)).isInstanceOf(InterruptedIOException.class);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
        assertThat(dir.resolve("names").resolve("name-" + NAME)).isEmptyFile();
    }

    // ---------------------------------------------------------------- identifier

    @Test
    void theIdentifierExistsAfterABindingForWritingAndIsTheSameForAnotherResource() throws IOException {
        FileSystemStorageResource storage = storage();
        assertThatThrownBy(storage::identifier).as("after construction")
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("Storage 'test-storage' has no identifier");

        storage.getWrappedResource(binding(IBatchStorageRead.class)).orElseThrow();
        assertThatThrownBy(storage::identifier).as("after a binding for reading")
            .isInstanceOf(IllegalStateException.class);
        assertThat(dir).as("a storage that is only read is left as it was found").isEmptyDirectory();

        storage.getWrappedResource(binding(IBatchStorageWrite.class)).orElseThrow();
        String identifier = storage.identifier();
        assertThat(identifier).matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

        FileSystemStorageResource other = storage();
        assertThat(other.identifier()).isEqualTo(identifier);
        other.getWrappedResource(binding(IBatchStorageRun.class)).orElseThrow();
        assertThat(other.identifier()).as("a second binding for writing keeps it").isEqualTo(identifier);
    }

    // ---------------------------------------------------------------- opening

    @ParameterizedTest
    @ValueSource(classes = {IBatchStorageWrite.class, IBatchStorageRun.class})
    void theFirstBindingForWritingCreatesTheFoldersOfRunsAndNames(Class<?> requiredInterface) throws IOException {
        storage().getWrappedResource(binding(requiredInterface)).orElseThrow();

        assertThat(dir.resolve("runs")).isEmptyDirectory();
        assertThat(dir.resolve("names")).isEmptyDirectory();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void openingAStorageThatLacksItsFoldersCreatesThem(boolean createIfMissing) throws IOException {
        Files.writeString(dir.resolve("storage-id"), "an-identifier");

        FileSystemStorageResource storage = storage(createIfMissing);
        storage.getWrappedResource(binding(IBatchStorageWrite.class)).orElseThrow();

        assertThat(dir.resolve("runs")).isEmptyDirectory();
        assertThat(dir.resolve("names")).isEmptyDirectory();
        assertThat(storage.identifier()).isEqualTo("an-identifier");
    }

    @Test
    void enteringANameWithoutABindingOpensTheStorage() throws IOException {
        FileSystemStorageResource storage = storage();

        storage.enterRunId(NAME, FIRST);

        assertThat(storage.identifier()).isNotEmpty();
        assertThat(dir.resolve("runs")).isEmptyDirectory();
    }

    @Test
    void aFolderThatCannotBeCreatedFailsTheOpeningWhichIsTriedAgain() throws IOException {
        Path inTheWay = Files.createFile(dir.resolve("names"));
        FileSystemStorageResource storage = storage();
        String message = "Failed to create directory: " + inTheWay;

        assertThatThrownBy(() -> storage.getWrappedResource(binding(IBatchStorageRun.class)).orElseThrow())
            .isInstanceOf(IllegalArgumentException.class).hasMessage(message)
            .hasCauseInstanceOf(FileAlreadyExistsException.class);
        assertThatThrownBy(() -> storage.enterRunId(NAME, FIRST)).as("a write reports it as a failed write")
            .isInstanceOf(IOException.class).hasMessage(message)
            .hasCauseInstanceOf(IllegalArgumentException.class);

        Files.delete(inTheWay);
        assertThat(storage.enterRunId(NAME, FIRST)).as("an opening that failed does not count").isEqualTo(FIRST);
    }

    @Test
    void manyCallersThatOpenOneResourceAtOnceAllWrite() throws Exception {
        int callers = 16;
        FileSystemStorageResource storage = storage();
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(callers);
        try {
            List<Future<String>> answers = new ArrayList<>();
            for (int i = 0; i < callers; i++) {
                String name = "run-" + i;
                boolean binds = i % 2 == 0;
                answers.add(executor.submit(() -> {
                    start.await();
                    if (binds) {
                        storage.getWrappedResource(binding(IBatchStorageRun.class)).orElseThrow();
                    }
                    return storage.enterRunId(name, RunIds.of(Instant.EPOCH, name));
                }));
            }
            start.countDown();

            for (int i = 0; i < callers; i++) {
                assertThat(answers.get(i).get(10, TimeUnit.SECONDS)).isEqualTo(RunIds.of(Instant.EPOCH, "run-" + i));
            }
        } finally {
            executor.shutdownNow();
        }
    }

    // ---------------------------------------------------------------- a location that is lost

    /** Moves everything in the root directory away, as a drive that is gone leaves its mount point. */
    private static void moveContent(Path from, Path to) throws IOException {
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(from)) {
            for (Path entry : entries) {
                Files.move(entry, to.resolve(entry.getFileName()));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void enteringANameFailsWhileTheStorageIsLostAndSucceedsOnceItIsBack(boolean createIfMissing) throws IOException {
        Path root = Files.createDirectory(dir.resolve("root"));
        Path drive = Files.createDirectory(dir.resolve("drive"));
        new FileSystemStorageResource("test-storage", FileSystemStorageConfigs.settings(root))
            .getWrappedResource(binding(IBatchStorageWrite.class)).orElseThrow();
        FileSystemStorageResource storage = storage(root, createIfMissing);
        storage.getWrappedResource(binding(IBatchStorageRun.class)).orElseThrow();

        moveContent(root, drive);
        assertThatThrownBy(() -> storage.enterRunId(NAME, FIRST))
            .isInstanceOf(IOException.class).hasMessage("Storage 'test-storage' not found at " + root)
            .hasCauseInstanceOf(NoSuchFileException.class);
        assertThat(root).isEmptyDirectory();
        assertThat(storage.getErrors()).isEmpty();

        moveContent(drive, root);
        assertThat(storage.enterRunId(NAME, FIRST)).isEqualTo(FIRST);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aFurtherBindingForWritingFailsWhereTheStorageIsLostAndCreatesNothing(boolean createIfMissing)
            throws IOException {
        Path root = Files.createDirectory(dir.resolve("root"));
        Path drive = Files.createDirectory(dir.resolve("drive"));
        new FileSystemStorageResource("test-storage", FileSystemStorageConfigs.settings(root))
            .getWrappedResource(binding(IBatchStorageWrite.class)).orElseThrow();
        FileSystemStorageResource storage = storage(root, createIfMissing);
        storage.getWrappedResource(binding(IBatchStorageWrite.class)).orElseThrow();

        moveContent(root, drive);
        for (Class<?> requiredInterface : List.of(IBatchStorageWrite.class, IBatchStorageRun.class)) {
            assertThatThrownBy(() -> storage.getWrappedResource(binding(requiredInterface)).orElseThrow())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Storage 'test-storage' not found at " + root);
        }
        assertThat(root).isEmptyDirectory();

        Files.delete(root);
        assertThatThrownBy(() -> storage.getWrappedResource(binding(IBatchStorageWrite.class)).orElseThrow()).as("the root itself is gone")
            .isInstanceOf(IllegalArgumentException.class);
        assertThat(root).doesNotExist();

        Files.createDirectory(root);
        moveContent(drive, root);
        storage.getWrappedResource(binding(IBatchStorageRun.class)).orElseThrow();
    }

    @Test
    void aFurtherBindingForWritingFailsWhereTheIdentifierCannotBeRead() throws IOException {
        FileSystemStorageResource storage = storage();
        storage.getWrappedResource(binding(IBatchStorageWrite.class)).orElseThrow();
        Files.delete(dir.resolve("storage-id"));
        Files.createDirectory(dir.resolve("storage-id"));

        assertThatThrownBy(() -> storage.getWrappedResource(binding(IBatchStorageRun.class)).orElseThrow())
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("Storage 'test-storage' cannot read its identifier: ");
    }

    @Test
    void theBindingForRunsGivesTheStorageAnIdentifier() throws IOException {
        FileSystemStorageResource storage = storage();

        IBatchStorageRun run = (IBatchStorageRun) storage.getWrappedResource(binding(IBatchStorageRun.class)).orElseThrow();

        assertThat(run.identifier()).isEqualTo(storage.identifier());
    }

    // ---------------------------------------------------------------- a storage that is not created

    private static FileSystemStorageResource notCreated(Path root) {
        return storage(root, false);
    }

    @ParameterizedTest
    @ValueSource(classes = {IBatchStorageWrite.class, IBatchStorageRun.class})
    void aStorageThatIsNotToBeCreatedFailsWhereNoneLiesAndLeavesThePlaceAsItWas(Class<?> requiredInterface) throws IOException {
        Path missing = dir.resolve("missing");
        Path empty = Files.createDirectory(dir.resolve("empty"));

        for (Path root : List.of(missing, empty)) {
            assertThatThrownBy(() -> notCreated(root).getWrappedResource(binding(requiredInterface)).orElseThrow())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Storage 'test-storage' not found at " + root
                    + "; not created because create-if-missing is false");
        }

        assertThat(missing).doesNotExist();
        assertThat(empty).isEmptyDirectory();
    }

    @ParameterizedTest
    @ValueSource(classes = {IBatchStorageWrite.class, IBatchStorageRun.class})
    void aStorageThatIsNotToBeCreatedIsBoundWhereItLies(Class<?> requiredInterface) throws IOException {
        storage().getWrappedResource(binding(IBatchStorageWrite.class)).orElseThrow();
        String identifier = storage().identifier();

        FileSystemStorageResource storage = notCreated(dir);
        storage.getWrappedResource(binding(requiredInterface)).orElseThrow();

        assertThat(storage.identifier()).isEqualTo(identifier);
    }

    @Test
    void aStorageThatIsNotToBeCreatedFailsWhereItsIdentifierCannotBeRead() throws IOException {
        Files.createDirectory(dir.resolve("storage-id"));

        assertThatThrownBy(() -> notCreated(dir).getWrappedResource(binding(IBatchStorageWrite.class)).orElseThrow())
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("Storage 'test-storage' cannot read its identifier: ");
    }

    @Test
    void aStorageThatIsNotToBeCreatedIsReadWhereNoneLies() throws IOException {
        FileSystemStorageResource storage = notCreated(dir.resolve("missing"));

        storage.getWrappedResource(binding(IBatchStorageRead.class)).orElseThrow();

        assertThat(storage.findRunId(NAME)).isEmpty();
        assertThat(dir).isEmptyDirectory();
    }

    // ---------------------------------------------------------------- binding

    @Test
    void theBindingForRunsEntersAndFindsANameAndReadsAsAReader() throws Exception {
        FileSystemStorageResource storage = storage();

        IWrappedResource wrapped = storage.getWrappedResource(binding(IBatchStorageRun.class)).orElseThrow();

        assertThat(wrapped).isInstanceOf(IBatchStorageRun.class).isInstanceOf(MonitoredBatchStorageReader.class);
        assertThat(wrapped.getResourceName()).isEqualTo(storage.getResourceName());
        IBatchStorageRun run = (IBatchStorageRun) wrapped;
        assertThat(run.enterRunId(NAME, FIRST)).isEqualTo(FIRST);
        assertThat(run.enterRunId(NAME, SECOND)).isEqualTo(FIRST);
        assertThat(run.findRunId(NAME)).hasValue(FIRST);
        assertThat(storage.getUsageState()).isEqualTo(IResource.UsageState.ACTIVE);

        storage.writeMetadata(SimulationMetadata.newBuilder().setSimulationRunId(FIRST).setInitialSeed(1).build());
        run.readMessage(run.findMetadataPath(FIRST).orElseThrow(), SimulationMetadata.parser());
        assertThat(((MonitoredBatchStorageReader) wrapped).getMetrics().get("messages_read")).isEqualTo(1L);
    }

    @Test
    void theBindingForRunsRejectsAMetricsWindowBeforeItPreparesTheStorage() {
        Path missing = dir.resolve("never-prepared");
        FileSystemStorageResource storage = new FileSystemStorageResource("test-storage",
            FileSystemStorageConfigs.settings(missing));

        assertThatThrownBy(() -> storage.getWrappedResource(new ResourceContext("test-service", "storage-port",
                IBatchStorageRun.class, "test-storage", ConfigFactory.parseMap(Map.of("metrics-window-seconds", "0")))).orElseThrow())
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'metrics-window-seconds' must be at least 1, but was 0");
        assertThat(missing).doesNotExist();
    }

    @Test
    void aNamedRunIsListedByTheTimeItStarted() throws IOException {
        FileSystemStorageResource storage = storage();
        storage.writeMetadata(SimulationMetadata.newBuilder().setSimulationRunId(FIRST).setInitialSeed(1).build());

        assertThat(storage.listRunIds(Instant.parse("2025-12-31T23:59:59Z"))).containsExactly(FIRST);
        assertThat(storage.listRunIds(Instant.parse("2026-01-01T00:00:01Z"))).isEmpty();
    }

    // ---------------------------------------------------------------- removing a run

    @Test
    void theRunsAreTheFoldersOfRunsAndTheRunIdsOfEntriesWithoutAFolder() throws IOException {
        FileSystemStorageResource storage = storage();
        storage.writeMetadata(SimulationMetadata.newBuilder().setSimulationRunId(FIRST).setInitialSeed(1).build());
        storage.enterRunId(NAME, FIRST);
        String onlyEntered = RunIds.of(Instant.EPOCH, "only-entered");
        storage.enterRunId("only-entered", onlyEntered);
        String withoutName = "legacy-run";
        Files.createDirectories(dir.resolve("runs").resolve(withoutName));

        assertThat(storage.listRunIds()).containsExactlyInAnyOrder(FIRST, onlyEntered, withoutName);
    }

    @Test
    void removingARunRemovesItsFolderAndTheEntryOfItsName() throws IOException {
        FileSystemStorageResource storage = storage();
        storage.writeMetadata(SimulationMetadata.newBuilder().setSimulationRunId(FIRST).setInitialSeed(1).build());
        storage.enterRunId(NAME, FIRST);

        storage.deleteRun(FIRST);

        assertThat(dir.resolve("runs").resolve(FIRST)).doesNotExist();
        assertThat(storage.findRunId(NAME)).isEmpty();
        assertThat(storage.listRunIds()).isEmpty();
        assertThat(storage.findMetadataPath(FIRST)).isEmpty();
    }

    @Test
    void removingARunLeavesTheEntryOfItsNameWhereItNamesAnotherRun() throws IOException {
        FileSystemStorageResource storage = storage();
        storage.enterRunId(NAME, FIRST);
        storage.writeMetadata(SimulationMetadata.newBuilder().setSimulationRunId(SECOND).setInitialSeed(1).build());

        storage.deleteRun(SECOND);

        assertThat(dir.resolve("runs").resolve(SECOND)).doesNotExist();
        assertThat(storage.findRunId(NAME)).hasValue(FIRST);
        assertThat(storage.listRunIds()).containsExactly(FIRST);
    }

    @Test
    void removingARunTheStorageHoldsNothingOfLeavesTheStorageAsItIs() throws IOException {
        Path missing = dir.resolve("never-written");
        FileSystemStorageResource storage = new FileSystemStorageResource("test-storage",
            FileSystemStorageConfigs.settings(missing));

        assertThat(storage.listRunIds()).isEmpty();
        storage.deleteRun(FIRST);

        assertThat(missing).doesNotExist();
        assertThatThrownBy(() -> storage.deleteRun("a/b")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void removingARunLeavesTheFolderOfARunSpelledOtherwise() throws IOException {
        Path folder = Files.createDirectories(dir.resolve("runs").resolve("abc"));

        storage().deleteRun("ABC");

        assertThat(folder).isDirectory();
        assertThat(storage().listRunIds()).containsExactly("abc");
    }

    @Test
    void bothListingsReadTheFoldersOfRunsBeyondOnePage() throws IOException {
        List<String> runIds = new ArrayList<>();
        for (int i = 0; i < 1_001; i++) {
            String runId = RunIds.of(Instant.EPOCH.plusSeconds(i), NAME);
            runIds.add(runId);
            Files.createDirectories(dir.resolve("runs").resolve(runId));
        }

        assertThat(storage().listRunIds()).isEqualTo(runIds);
        assertThat(storage().listRunIds(Instant.EPOCH.minusSeconds(1))).isEqualTo(runIds);
    }

    @Test
    void theLocationIsTheRootDirectory() {
        assertThat(storage().getLocation()).isEqualTo(dir.toString());
    }
}
