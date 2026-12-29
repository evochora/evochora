package org.evochora.datapipeline.resources.analytics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.evochora.datapipeline.api.analytics.TableDescription;
import org.evochora.datapipeline.api.analytics.TableKind;
import org.evochora.datapipeline.api.resources.analytics.AnalyticsParquet;
import org.evochora.datapipeline.api.resources.database.dto.TickRange;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import com.typesafe.config.ConfigFactory;

/**
 * Tests of what {@link DuckDbAnalyticsResource} does beyond the contract of the interfaces, on a
 * database in memory: a write with several ranges is one transaction, reads run with a bounded
 * number of permits, run ids are told apart as DuckDB tells names apart, and a closed store says
 * that it is closed.
 */
@Tag("integration")
@ExtendWith(LogWatchExtension.class)
class DuckDbAnalyticsResourceGuaranteesTest {

    private static final String RUN = "20260101-00000000-aaaaaaaa-0000-0000-0000-000000000001";
    private static final String VITALS = "vitals";

    /** Ticks between two recorded ticks. */
    private static final long STEP = 10;

    /** Recorded ticks in one chunk. */
    private static final int TICKS_PER_CHUNK = 5;

    @TempDir
    Path dir;

    private DuckDbAnalyticsResource store;

    private DuckDbAnalyticsResource open(Map<String, Object> more) {
        Map<String, Object> settings = AnalyticsStoreSettings.duckDb(DuckDbAnalyticsResource.IN_MEMORY, dir.resolve("tmp"));
        settings.putAll(more);
        store = new DuckDbAnalyticsResource("analytics-store", ConfigFactory.parseMap(settings));
        return store;
    }

    @AfterEach
    void close() {
        if (store != null) {
            store.close();
        }
    }

    private static TableDescription vitals() {
        return new TableDescription(VITALS, "Living organisms.", TableKind.TIME_SERIES, 10,
            List.of(
                new TableDescription.Column("tick", "BIGINT", false, "The recorded tick."),
                new TableDescription.Column("alive", "INTEGER", false, "Organisms alive at the tick.")));
    }

    private static TickRange chunk(int index) {
        long span = STEP * TICKS_PER_CHUNK;
        return new TickRange(index * span, (index + 1) * span - 1);
    }

    /** The rows of a chunk: alive is the same value everywhere, so that a reader can tell writes apart. */
    private static List<Object[]> rows(int index, int offset) {
        List<Object[]> rows = new ArrayList<>();
        for (int i = 0; i < TICKS_PER_CHUNK; i++) {
            rows.add(new Object[] {chunk(index).minTick() + i * STEP, offset});
        }
        return rows;
    }

    /** The rows of several chunks, alive the same value in all of them. */
    private static List<Object[]> rowsOf(int offset, int... indexes) {
        List<Object[]> rows = new ArrayList<>();
        for (int index : indexes) {
            rows.addAll(rows(index, offset));
        }
        return rows;
    }

    /** The values of alive the table holds, read through an answer of the store. */
    private Set<Integer> alive() throws Exception {
        Path file = Files.createTempFile(dir, "answer-", ".parquet");
        try (AnalyticsParquet answer = store.readParquet(RUN, VITALS, null, null, null)) {
            Files.copy(answer.content(), file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        Set<Integer> values = new HashSet<>();
        try (Connection connection = DriverManager.getConnection("jdbc:duckdb:");
             Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("SELECT alive FROM read_parquet('"
                 + file.toAbsolutePath().toString().replace("\\", "/") + "')")) {
            while (result.next()) {
                values.add(result.getInt(1));
            }
        }
        Files.delete(file);
        return values;
    }

    @Test
    void thePauseBeforeARepeatGrowsIsCappedAndStaysWithinItsRandomRange() {
        long backoff = 5;
        long previousLongest = 0;
        long longestInAll = 0;
        for (int repeat = 1; repeat <= 9; repeat++) {
            long shortest = AbstractAnalyticsResource.retryPauseMillis(repeat, backoff, 0.0);
            long longest = AbstractAnalyticsResource.retryPauseMillis(repeat, backoff, Math.nextDown(1.0));
            assertThat(longest).as("repeat %d", repeat)
                .isLessThanOrEqualTo(AbstractAnalyticsResource.MAX_RETRY_BACKOFF_MS)
                .isGreaterThanOrEqualTo(previousLongest)
                .isBetween(shortest, 2 * shortest + 1);
            assertThat(AbstractAnalyticsResource.retryPauseMillis(repeat, backoff, 0.5)).isBetween(shortest, longest);
            previousLongest = longest;
            longestInAll += longest;
        }
        assertThat(AbstractAnalyticsResource.retryPauseMillis(1, backoff, Math.nextDown(1.0))).isLessThanOrEqualTo(backoff);
        assertThat(previousLongest).as("the last pause is capped")
            .isEqualTo(AbstractAnalyticsResource.MAX_RETRY_BACKOFF_MS - 1);
        assertThat(longestInAll).as("nine repeats wait about a second at most").isBetween(800L, 1300L);
    }

    @Test
    void aWriteWithSeveralRangesThatFailsReplacesNoneOfThem() throws Exception {
        open(Map.of());
        store.describeTable(RUN, vitals(), List.of());
        store.replaceRows(RUN, VITALS, List.of(chunk(0), chunk(1)), rowsOf(100, 0, 1));
        TickRange chunkOneEndingElsewhere = new TickRange(chunk(1).minTick(), chunk(2).maxTick());

        // The first range is replaced before the second is found to end elsewhere than before
        assertThatThrownBy(() -> store.replaceRows(RUN, VITALS, List.of(chunk(0), chunkOneEndingElsewhere),
            rows(0, 900)))
            .isInstanceOf(IllegalArgumentException.class);

        assertThat(alive()).containsExactly(100);
    }

    @Test
    void aReaderSeesEveryRangeOfAWriteReplacedOrNone() throws Exception {
        open(Map.of());
        store.describeTable(RUN, vitals(), List.of());
        store.replaceRows(RUN, VITALS, List.of(chunk(0), chunk(1), chunk(2)), rowsOf(0, 0, 1, 2));
        int writes = 15;
        AtomicBoolean writing = new AtomicBoolean(true);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Void> writer = pool.submit(() -> {
                try {
                    for (int w = 1; w <= writes; w++) {
                        store.replaceRows(RUN, VITALS, List.of(chunk(0), chunk(1), chunk(2)), rowsOf(w, 0, 1, 2));
                    }
                } finally {
                    writing.set(false);
                }
                return null;
            });
            Future<List<Set<Integer>>> reader = pool.submit(() -> {
                List<Set<Integer>> seen = new ArrayList<>();
                do {
                    seen.add(alive());
                } while (writing.get());
                return seen;
            });

            writer.get(60, TimeUnit.SECONDS);
            assertThat(reader.get(60, TimeUnit.SECONDS)).allSatisfy(values -> assertThat(values).hasSize(1));
        } finally {
            pool.shutdownNow();
        }
        assertThat(alive()).containsExactly(writes);
    }

    @Test
    void aReaderSeesAChunkThatIsEmptiedAndFilledWholeOrNotAtAll() throws Exception {
        open(Map.of());
        store.describeTable(RUN, vitals(), List.of());
        int chunks = 4;
        int rounds = 6;
        AtomicBoolean writing = new AtomicBoolean(true);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Void> writer = pool.submit(() -> {
                try {
                    for (int round = 1; round <= rounds; round++) {
                        for (int index = 0; index < chunks; index++) {
                            List<Object[]> rows = (round + index) % 2 == 0 ? List.of() : rows(index, round);
                            store.replaceRows(RUN, VITALS, List.of(chunk(index)), rows);
                        }
                    }
                } finally {
                    writing.set(false);
                }
                return null;
            });
            Future<Integer> reader = pool.submit(() -> {
                int answers = 0;
                do {
                    for (List<Integer> ofOneChunk : aliveByChunk().values()) {
                        assertThat(ofOneChunk).hasSize(TICKS_PER_CHUNK);
                        assertThat(Set.copyOf(ofOneChunk)).hasSize(1);
                    }
                    answers++;
                } while (writing.get());
                return answers;
            });

            writer.get(60, TimeUnit.SECONDS);
            assertThat(reader.get(60, TimeUnit.SECONDS)).isPositive();
        } finally {
            pool.shutdownNow();
        }
    }

    /** The values of alive the table holds, by the chunk of their tick, read through an answer of the store. */
    private Map<Long, List<Integer>> aliveByChunk() throws Exception {
        Path file = Files.createTempFile(dir, "answer-", ".parquet");
        try (AnalyticsParquet answer = store.readParquet(RUN, VITALS, null, null, null)) {
            Files.copy(answer.content(), file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        Map<Long, List<Integer>> values = new java.util.HashMap<>();
        try (Connection connection = DriverManager.getConnection("jdbc:duckdb:");
             Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("SELECT tick, alive FROM read_parquet('"
                 + file.toAbsolutePath().toString().replace("\\", "/") + "')")) {
            while (result.next()) {
                values.computeIfAbsent(result.getLong(1) / (STEP * TICKS_PER_CHUNK), chunk -> new ArrayList<>())
                    .add(result.getInt(2));
            }
        }
        Files.delete(file);
        return values;
    }

    @Test
    void withOneReadAtATimeEveryOneOfManyReadsIsAnswered() throws Exception {
        open(Map.of("max-concurrent-reads", 1));
        store.describeTable(RUN, vitals(), List.of());
        store.replaceRows(RUN, VITALS, List.of(chunk(0)), rows(0, 7));
        int readers = 4;
        int readsEach = 5;
        ExecutorService pool = Executors.newFixedThreadPool(readers);
        try {
            List<Future<Long>> results = new ArrayList<>();
            for (int r = 0; r < readers; r++) {
                Callable<Long> work = () -> {
                    long rows = 0;
                    for (int i = 0; i < readsEach; i++) {
                        try (AnalyticsParquet answer = store.readParquet(RUN, VITALS, null, null, null)) {
                            answer.content().readAllBytes();
                            rows += answer.rowCount();
                        }
                        assertThat(store.tickRange(RUN)).isPresent();
                    }
                    return rows;
                };
                results.add(pool.submit(work));
            }
            for (Future<Long> result : results) {
                assertThat(result.get(60, TimeUnit.SECONDS)).isEqualTo((long) readsEach * TICKS_PER_CHUNK);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void anAnswerThatIsStillOpenHoldsNoReadPermit() throws Exception {
        open(Map.of("max-concurrent-reads", 1));
        store.describeTable(RUN, vitals(), List.of());
        store.replaceRows(RUN, VITALS, List.of(chunk(0)), rows(0, 7));
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (AnalyticsParquet first = store.readParquet(RUN, VITALS, null, null, null)) {
            // With the only permit held by the open answer, this read would never be answered
            Future<Long> second = pool.submit(() -> {
                try (AnalyticsParquet answer = store.readParquet(RUN, VITALS, null, null, null)) {
                    return answer.rowCount();
                }
            });

            assertThat(second.get(60, TimeUnit.SECONDS)).isEqualTo((long) TICKS_PER_CHUNK);
            assertThat(first.rowCount()).isEqualTo(TICKS_PER_CHUNK);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void aReadOfAnInterruptedThreadDoesNotWaitForAPermit() throws Exception {
        open(Map.of());
        store.describeTable(RUN, vitals(), List.of());

        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(() -> store.readParquet(RUN, VITALS, null, null, null))
                .isInstanceOf(InterruptedIOException.class);
            assertThat(Thread.currentThread().isInterrupted()).as("the interrupt is kept").isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void aRunIdThatDiffersOnlyInCaseFromAnotherRunIsRefused() throws Exception {
        open(Map.of());
        store.describeTable(RUN, vitals(), List.of());

        assertThatThrownBy(() -> store.describeTable(RUN.toUpperCase(java.util.Locale.ROOT), vitals(), List.of()))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining(RUN);

        assertThat(store.listRunIds()).containsExactly(RUN);
    }

    @Test
    void aClosedStoreSaysSoAndCountsNoError() throws Exception {
        open(Map.of());
        store.describeTable(RUN, vitals(), List.of());

        store.close();

        assertThatThrownBy(() -> store.replaceRows(RUN, VITALS, List.of(chunk(0)), rows(0, 1)))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("closed");
        assertThatThrownBy(() -> store.readParquet(RUN, VITALS, null, null, null))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("closed");
        assertThat(store.isHealthy()).isTrue();
        assertThat(store.getMetrics()).containsEntry("write_errors", 0L).containsEntry("read_errors", 0L);
    }
}
