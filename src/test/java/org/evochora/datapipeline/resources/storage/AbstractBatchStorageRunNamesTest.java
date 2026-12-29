package org.evochora.datapipeline.resources.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.NoSuchFileException;
import java.time.Instant;
import java.util.List;
import java.util.TreeMap;

import org.evochora.datapipeline.api.contracts.TickDataChunk;
import org.evochora.datapipeline.api.resources.OperationalError;
import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.api.resources.storage.IBatchStorageRun;
import org.evochora.datapipeline.utils.RunIds;
import org.evochora.datapipeline.utils.compression.ICompressionCodec;
import org.evochora.junit.extensions.logging.ExpectLog;
import org.evochora.junit.extensions.logging.LogLevel;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.evochora.util.ConfigReader;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import com.typesafe.config.ConfigFactory;


/**
 * Tests what {@link AbstractBatchStorageResource} makes of the answers of a technology when it enters
 * the run id of a name and when it lists the runs, on a storage in memory whose entries another
 * start replaces or removes at a moment the test chooses.
 */
@Tag("unit")
@ExtendWith(LogWatchExtension.class)
class AbstractBatchStorageRunNamesTest {

    private static final String NAME = "my-run";
    private static final String ENTRY = "names/name-" + NAME;
    private static final String FIRST = RunIds.of(Instant.parse("2026-01-01T00:00:00Z"), NAME);
    private static final String SECOND = RunIds.of(Instant.parse("2026-01-02T00:00:00Z"), NAME);

    private static List<String> reported(AbstractBatchStorageResource storage) {
        return storage.getErrors().stream().map(OperationalError::errorType).toList();
    }

    @Test
    void anEntryThatWasCompleteAtTheFirstLookIsNotReported() throws IOException {
        MemoryStorage storage = new MemoryStorage(1);
        storage.enterRunId(NAME, FIRST);

        assertThat(storage.enterRunId(NAME, SECOND)).isEqualTo(FIRST);

        assertThat(storage.getErrors()).isEmpty();
    }

    @Test
    @ExpectLog(level = LogLevel.WARN, loggerPattern = ".*AbstractBatchStorageResource",
               messagePattern = "Another process is starting run 'my-run' in storage 'memory' at the same time; "
                   + "continuing with run '20260102-00000000-my-run'")
    void anEntryAnotherStartCompletedDuringTheWaitIsReported() throws IOException {
        MemoryStorage storage = new MemoryStorage(1) {
            @Override
            protected PutOutcome putRawIfAbsent(String key, byte[] data) throws IOException {
                if (!key.equals(ENTRY)) {
                    return super.putRawIfAbsent(key, data);
                }
                content.put(key, bytes(SECOND));
                return PutOutcome.APPEARED;
            }
        };

        assertThat(storage.enterRunId(NAME, FIRST)).isEqualTo(SECOND);

        assertThat(reported(storage)).containsExactly("NAME_ENTERED_TWICE");
    }

    @Test
    @ExpectLog(level = LogLevel.WARN, loggerPattern = ".*AbstractBatchStorageResource",
               messagePattern = "Another process is starting run 'my-run' in storage 'memory' at the same time; "
                   + "continuing with run '20260102-00000000-my-run'")
    void anEntryAnotherStartReplacedBeforeItIsReadBackIsReportedAndHolds() throws IOException {
        MemoryStorage storage = new MemoryStorage(1) {
            @Override
            protected PutOutcome putRawIfAbsent(String key, byte[] data) throws IOException {
                PutOutcome outcome = super.putRawIfAbsent(key, data);
                if (key.equals(ENTRY)) {
                    content.put(key, bytes(SECOND));
                }
                return outcome;
            }
        };

        assertThat(storage.enterRunId(NAME, FIRST)).isEqualTo(SECOND);

        assertThat(reported(storage)).containsExactly("NAME_ENTERED_TWICE");
    }

    @Test
    @ExpectLog(level = LogLevel.WARN, loggerPattern = ".*AbstractBatchStorageResource",
               messagePattern = "Name entry of run 'my-run' was temporarily missing in storage 'memory'")
    void anEntryThatIsGoneWhenReadBackIsReportedOnceAndEnteredAgainForAsLongAsTheTimeLasts() throws IOException {
        int losses = 4;
        LosingStorage storage = new LosingStorage(600, losses);

        assertThat(storage.enterRunId(NAME, FIRST)).isEqualTo(FIRST);

        assertThat(storage.attempts).isEqualTo(losses + 1);
        assertThat(storage.findRunId(NAME)).hasValue(FIRST);
        assertThat(reported(storage)).containsExactly("NAME_ENTRY_DISAPPEARED");
    }

    @Test
    @ExpectLog(level = LogLevel.WARN, loggerPattern = ".*AbstractBatchStorageResource",
               messagePattern = "Name entry of run 'my-run' was temporarily missing in storage 'memory'")
    void anEntryWithoutContentWhenReadBackIsReportedAndEnteredAgain() throws IOException {
        MemoryStorage storage = new MemoryStorage(1) {
            private boolean emptied;

            @Override
            protected byte[] getRaw(String key) throws IOException {
                if (key.equals(ENTRY) && !emptied) {
                    emptied = true;
                    content.remove(key);
                    return new byte[0];
                }
                return super.getRaw(key);
            }
        };

        assertThat(storage.enterRunId(NAME, FIRST)).isEqualTo(FIRST);

        assertThat(reported(storage)).containsExactly("NAME_ENTRY_DISAPPEARED");
    }

    @Test
    void anEntryThatStaysGoneFailsOnlyWhenTheTimeIsOverAndNotBeforeANewAttempt() {
        int timeoutMs = 20;
        LosingStorage storage = new LosingStorage(timeoutMs, Integer.MAX_VALUE);

        long begin = System.nanoTime();
        assertThatThrownBy(() -> storage.enterRunId(NAME, FIRST))
            .isInstanceOf(IOException.class)
            .hasMessage("Storage 'memory' could not enter the run id of name 'my-run': "
                + "its entry was gone or without content each time it was read back");

        // The time counts from the first read-back, so the call can never have taken less
        assertThat(System.nanoTime() - begin).isGreaterThanOrEqualTo(timeoutMs * 1_000_000L);
        // A pause of a millisecond before each new attempt leaves room for some twenty of them; without
        // one there would be thousands
        assertThat(storage.attempts).isBetween(2, 40);
        assertThat(storage.getErrors()).as("a call that fails throws and reports nothing").isEmpty();
    }

    @Test
    void anEntryThatIsGoneIsNotReportedWhereTheNextAttemptFails() {
        MemoryStorage storage = new MemoryStorage(20) {
            private boolean written;

            @Override
            protected PutOutcome putRawIfAbsent(String key, byte[] data) throws IOException {
                if (key.equals(ENTRY) && written) {
                    throw new IOException(notFoundMessage());
                }
                written = key.equals(ENTRY);
                return written ? PutOutcome.WROTE : super.putRawIfAbsent(key, data);
            }
        };

        assertThatThrownBy(() -> storage.enterRunId(NAME, FIRST))
            .isInstanceOf(IOException.class).hasMessage("Storage 'memory' not found at memory");

        assertThat(storage.getErrors()).isEmpty();
    }

    @Test
    @ExpectLog(level = LogLevel.WARN, loggerPattern = ".*AbstractBatchStorageResource",
               messagePattern = "Name entry of run 'my-run' was temporarily missing in storage 'memory'")
    void anEntryThatIsBackAtTheNextAttemptIsReported() throws IOException {
        MemoryStorage storage = new MemoryStorage(1) {
            private boolean missed;

            @Override
            protected byte[] getRaw(String key) throws IOException {
                if (key.equals(ENTRY) && !missed) {
                    missed = true;
                    throw new NoSuchFileException(key);
                }
                return super.getRaw(key);
            }
        };

        assertThat(storage.enterRunId(NAME, FIRST)).isEqualTo(FIRST);

        assertThat(reported(storage)).containsExactly("NAME_ENTRY_DISAPPEARED");
    }

    @Test
    @ExpectLog(level = LogLevel.WARN, loggerPattern = ".*AbstractBatchStorageResource",
               messagePattern = "Name entry of run 'my-run' was temporarily missing in storage 'memory'")
    @ExpectLog(level = LogLevel.WARN, loggerPattern = ".*AbstractBatchStorageResource",
               messagePattern = "Name entry of run 'my-run' was temporarily missing in storage 'memory'; "
                   + "the name may now refer to a new run")
    @ExpectLog(level = LogLevel.WARN, loggerPattern = ".*AbstractBatchStorageResource",
               messagePattern = "Another process is starting run 'my-run' in storage 'memory' at the same time; "
                   + "continuing with run '20260102-00000000-my-run'")
    void everyKindOfEventOfOneCallIsReportedOnceWhenTheCallReturns() throws IOException {
        MemoryStorage storage = new MemoryStorage(600) {
            private int attempt;

            @Override
            protected PutOutcome putRawIfAbsent(String key, byte[] data) throws IOException {
                if (!key.equals(ENTRY)) {
                    return super.putRawIfAbsent(key, data);
                }
                assertThat(getErrors()).as("nothing is reported before the name has an entry").isEmpty();
                attempt++;
                if (attempt == 1) {
                    return PutOutcome.WROTE;
                }
                if (attempt == 2) {
                    return PutOutcome.HELD;
                }
                content.put(key, bytes(SECOND));
                return PutOutcome.APPEARED;
            }
        };

        assertThat(storage.enterRunId(NAME, FIRST)).isEqualTo(SECOND);

        assertThat(reported(storage)).containsExactly("NAME_ENTRY_DISAPPEARED", "EXISTING_NAME_ENTRY_DISAPPEARED",
            "NAME_ENTERED_TWICE");
    }

    @Test
    @ExpectLog(level = LogLevel.WARN, loggerPattern = ".*AbstractBatchStorageResource",
               messagePattern = "Name entry of run 'my-run' was temporarily missing in storage 'memory'; "
                   + "the name may now refer to a new run")
    void anEntryThatExistedAndIsGoneWhenReadBackIsReportedAndTheNameIsEnteredAgain() throws IOException {
        MemoryStorage storage = new MemoryStorage(1) {
            private boolean removed;

            @Override
            protected byte[] getRaw(String key) throws IOException {
                if (key.equals(ENTRY) && !removed) {
                    removed = true;
                    content.remove(key);
                }
                return super.getRaw(key);
            }
        };
        storage.content.put(ENTRY, bytes(SECOND));

        assertThat(storage.enterRunId(NAME, FIRST)).as("the name means a new run").isEqualTo(FIRST);

        assertThat(reported(storage)).containsExactly("EXISTING_NAME_ENTRY_DISAPPEARED");
    }

    @Test
    @ExpectLog(level = LogLevel.WARN, loggerPattern = ".*AbstractBatchStorageResource",
               messagePattern = "Name entry of run 'my-run' was temporarily missing in storage 'memory'; "
                   + "the name may now refer to a new run")
    void anEntryAnotherStartCompletedThatIsGoneWhenReadBackIsReportedAsOneThatExisted() throws IOException {
        MemoryStorage storage = new MemoryStorage(1) {
            private boolean appeared;

            @Override
            protected PutOutcome putRawIfAbsent(String key, byte[] data) throws IOException {
                if (key.equals(ENTRY) && !appeared) {
                    appeared = true;
                    return PutOutcome.APPEARED;
                }
                return super.putRawIfAbsent(key, data);
            }
        };

        assertThat(storage.enterRunId(NAME, FIRST)).isEqualTo(FIRST);

        assertThat(reported(storage)).containsExactly("EXISTING_NAME_ENTRY_DISAPPEARED");
    }

    @Test
    void anInterruptEndsThePauseBeforeANewAttemptAndIsKept() {
        LosingStorage storage = new LosingStorage(1, Integer.MAX_VALUE);

        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(() -> storage.enterRunId(NAME, FIRST))
                .isInstanceOf(InterruptedIOException.class)
                .hasMessage("Storage 'memory' was interrupted while waiting for the entry 'names/name-my-run'");
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
        assertThat(storage.attempts).isEqualTo(1);
        assertThat(storage.getErrors()).isEmpty();
    }

    @Test
    void theIdentifierIsEnteredWithoutAReportWhereAnotherStartEntersItAtTheSameMoment() throws IOException {
        String identifier = "550e8400-e29b-41d4-a716-446655440000";
        MemoryStorage storage = new MemoryStorage(1) {
            @Override
            protected PutOutcome putRawIfAbsent(String key, byte[] data) throws IOException {
                content.put(key, bytes(identifier));
                return PutOutcome.APPEARED;
            }
        };

        storage.getWrappedResource(new ResourceContext("test-service", "port", IBatchStorageRun.class, "memory", ConfigFactory.empty())).orElseThrow();

        assertThat(storage.identifier()).isEqualTo(identifier);
        assertThat(storage.getErrors()).isEmpty();
    }

    @Test
    void aRunIsListedHoweverManyFoldersStandBeforeIt() throws IOException {
        int others = 10_000;
        MemoryStorage storage = new MemoryStorage(1);
        // Names that are no run ids and sort before every run id
        for (int i = 0; i < others; i++) {
            storage.content.put("runs/0-" + i + "/metadata.pb", new byte[] {1});
        }
        storage.content.put("runs/" + FIRST + "/metadata.pb", new byte[] {1});

        assertThat(storage.listRunIds(Instant.EPOCH)).containsExactly(FIRST);
        assertThat(storage.listRunIds()).hasSize(others + 1).endsWith(FIRST);
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * A storage in memory whose write of an absent key is indivisible, so that it never answers that
     * a content appeared. It offers what entering a name and listing runs need.
     */
    private static class MemoryStorage extends AbstractBatchStorageResource {

        /** The contents of the storage by their keys, in the order of the keys. */
        final TreeMap<String, byte[]> content = new TreeMap<>();

        MemoryStorage(int nameEntryTimeoutMs) {
            super("memory", new Settings(ConfigReader.ofEntry(ConfigFactory.parseString("""
                compression { enabled = false }
                folder-structure { levels = [1000] }
                metrics-window-seconds = 1
                name-entry-timeout-ms = %d
                create-if-missing = true
                """.formatted(nameEntryTimeoutMs)), Settings.KEYS)));
        }

        @Override
        protected PutOutcome putRawIfAbsent(String key, byte[] data) throws IOException {
            return content.putIfAbsent(key, data) == null ? PutOutcome.WROTE : PutOutcome.HELD;
        }

        @Override
        protected InputStream openRawStream(String key) throws IOException {
            byte[] data = content.get(key);
            if (data == null) {
                throw new NoSuchFileException(key);
            }
            return new ByteArrayInputStream(data);
        }

        @Override
        protected List<String> listRaw(String prefix, boolean listDirectories, String continuationToken,
                                       int maxResults, Long startTick, Long endTick) {
            return content.tailMap(continuationToken == null ? prefix : continuationToken).keySet().stream()
                .takeWhile(key -> key.startsWith(prefix))
                .map(key -> listDirectories ? key.substring(0, key.indexOf('/', prefix.length()) + 1) : key)
                .distinct()
                .filter(key -> continuationToken == null || key.compareTo(continuationToken) > 0)
                .limit(maxResults)
                .toList();
        }

        @Override
        protected void deleteRaw(String key) {
            content.remove(key);
        }

        @Override
        protected void deleteRawFolder(String prefix) {
            content.keySet().removeIf(key -> key.startsWith(prefix));
        }

        @Override
        public String getLocation() {
            return "memory";
        }

        @Override
        protected void putRaw(String key, byte[] data) {
            throw new UnsupportedOperationException();
        }

        @Override
        protected TempWriteResult writeChunksToTempFile(String folderPath, Iterable<TickDataChunk> chunks,
                                                        ICompressionCodec codec) {
            throw new UnsupportedOperationException();
        }

        @Override
        protected void finalizeStreamingWrite(String tempHandle, String finalPhysicalPath) {
            throw new UnsupportedOperationException();
        }
    }

    /** A storage in memory that loses the entry of the name the given number of times after writing it. */
    private static final class LosingStorage extends MemoryStorage {

        private final int losses;

        /** How often the entry of the name was written. */
        int attempts;

        LosingStorage(int nameEntryTimeoutMs, int losses) {
            super(nameEntryTimeoutMs);
            this.losses = losses;
        }

        @Override
        protected PutOutcome putRawIfAbsent(String key, byte[] data) throws IOException {
            PutOutcome outcome = super.putRawIfAbsent(key, data);
            if (key.equals(ENTRY) && attempts++ < losses) {
                content.remove(key);
            }
            return outcome;
        }
    }
}
