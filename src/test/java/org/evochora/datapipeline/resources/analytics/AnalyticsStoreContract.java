package org.evochora.datapipeline.resources.analytics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.evochora.datapipeline.api.analytics.ManifestEntry;
import org.evochora.datapipeline.api.analytics.TableDescription;
import org.evochora.datapipeline.api.analytics.TableKind;
import org.evochora.datapipeline.api.resources.analytics.AnalyticsCatalog;
import org.evochora.datapipeline.api.resources.analytics.AnalyticsNotFoundException;
import org.evochora.datapipeline.api.resources.analytics.AnalyticsParquet;
import org.evochora.datapipeline.api.resources.IRunCleanup;
import org.evochora.datapipeline.api.resources.analytics.IAnalyticsDataReader;
import org.evochora.datapipeline.api.resources.analytics.IAnalyticsDataWriter;
import org.evochora.datapipeline.api.resources.database.dto.TickRange;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

/**
 * The contract of {@link IAnalyticsDataWriter} and {@link IAnalyticsDataReader}, as tests every
 * implementation of the two has to pass.
 * <p>
 * A subclass supplies the store under test and inherits the tests. They use nothing but the two
 * interfaces, so what passes here is what an indexer and a controller can rely on whichever store
 * the configuration names.
 * <p>
 * The tables are those of three shapes an analytics plugin produces: a time series with one row
 * per recorded tick holding a state and a count, a time series with several rows per recorded
 * tick, and a list of events. The recorded ticks of the tests are {@value #STEP} apart and a chunk
 * holds {@value #TICKS_PER_CHUNK} of them.
 */
@ExtendWith(LogWatchExtension.class)
abstract class AnalyticsStoreContract {

    /** Ticks between two recorded ticks. */
    static final long STEP = 10;

    /** Recorded ticks in one chunk. */
    static final int TICKS_PER_CHUNK = 5;

    /** Ticks one chunk covers, from its first tick to the tick before the next chunk. */
    static final long CHUNK_SPAN = STEP * TICKS_PER_CHUNK;

    static final String RUN = "20260101-00000000-aaaaaaaa-0000-0000-0000-000000000001";
    static final String LATER_RUN = "20260102-00000000-bbbbbbbb-0000-0000-0000-000000000002";

    static final String VITALS = "vitals";
    static final String GENOMES = "genomes";
    static final String BIRTHS = "births";

    @TempDir
    Path tempDir;

    private IAnalyticsDataWriter writer;
    private IAnalyticsDataReader reader;
    private AutoCloseable store;

    /**
     * The store under test, as its two sides and the handle that closes it.
     *
     * @param writer The writing side
     * @param reader The reading side
     * @param closer Closes the store
     */
    record Store(IAnalyticsDataWriter writer, IAnalyticsDataReader reader, AutoCloseable closer) {
    }

    /**
     * Opens an empty store.
     *
     * @param directory A directory of the test's own, for a store that keeps files
     * @return The store
     * @throws Exception if the store cannot be opened
     */
    abstract Store openStore(Path directory) throws Exception;

    @BeforeEach
    void open() throws Exception {
        Store opened = openStore(tempDir.resolve("store"));
        writer = opened.writer();
        reader = opened.reader();
        store = opened.closer();
    }

    @AfterEach
    void close() throws Exception {
        store.close();
    }

    // ---------------------------------------------------------------- tables

    /** A time series with one row per recorded tick: a state, a text and a count. */
    private static TableDescription vitals() {
        return new TableDescription(VITALS, "Living organisms and deaths.", TableKind.TIME_SERIES, 10,
            List.of(
                new TableDescription.Column("tick", "BIGINT", false, "The recorded tick."),
                new TableDescription.Column("alive", "INTEGER", false, "Organisms alive at the tick."),
                new TableDescription.Column("phase", "VARCHAR", false, "A label of the tick."),
                new TableDescription.Column("deaths", "INTEGER", true, "Deaths since the recorded tick before.")));
    }

    /** A time series with several rows per recorded tick, one per genome. */
    private static TableDescription genomes() {
        return new TableDescription(GENOMES, "Organisms per genome.", TableKind.TIME_SERIES, 10,
            List.of(
                new TableDescription.Column("tick", "BIGINT", false, "The recorded tick."),
                new TableDescription.Column("genome_hash", "BIGINT", false, "Hash of the genome."),
                new TableDescription.Column("organisms", "INTEGER", false, "Organisms with the genome.")));
    }

    /** A list of events, one row per organism. */
    private static TableDescription births() {
        return new TableDescription(BIRTHS, "One row per organism.", TableKind.EVENTS, 10,
            List.of(
                new TableDescription.Column("tick", "BIGINT", false, "The recorded tick that reported the birth."),
                new TableDescription.Column("organism_id", "INTEGER", false, "Id of the newborn."),
                new TableDescription.Column("birth_tick", "BIGINT", false, "Tick of the birth."),
                new TableDescription.Column("mutated", "BOOLEAN", false, "Whether the genome differs from the parent's."),
                new TableDescription.Column("energy", "DOUBLE", false, "Energy at birth.")));
    }

    private static ManifestEntry card(String id, String tableId) {
        ManifestEntry entry = new ManifestEntry();
        entry.id = id;
        entry.tableId = tableId;
        entry.name = "Card " + id;
        entry.description = "Draws " + tableId + ".";
        return entry;
    }

    /** The tick range of a chunk: from its first tick to the tick before the next chunk. */
    private static TickRange chunk(int index) {
        return new TickRange(index * CHUNK_SPAN, (index + 1) * CHUNK_SPAN - 1);
    }

    /** The rows a chunk of the vitals table holds: at its n-th recorded tick, n deaths. */
    private static List<Object[]> vitalRows(int chunkIndex, int aliveOffset) {
        List<Object[]> rows = new ArrayList<>();
        for (int i = 0; i < TICKS_PER_CHUNK; i++) {
            long tick = chunkIndex * CHUNK_SPAN + i * STEP;
            rows.add(new Object[] {tick, aliveOffset + (int) (tick / STEP), "p" + chunkIndex, i});
        }
        return rows;
    }

    private void writeVitals(String run, int... chunks) throws IOException {
        writer.describeTable(run, vitals(), List.of());
        for (int index : chunks) {
            writer.replaceRows(run, VITALS, List.of(chunk(index)), vitalRows(index, 100));
        }
    }

    // ---------------------------------------------------------------- reading helpers

    /**
     * Reads rows from the store and returns them as lists of values, in the order of the file.
     */
    private List<List<Object>> rows(String run, String table, Long from, Long to, Long interval) throws Exception {
        Path file = fetch(run, table, from, to, interval);
        try (Connection connection = DriverManager.getConnection("jdbc:duckdb:");
             Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("SELECT * FROM read_parquet('" + sqlPath(file) + "')")) {
            int columns = result.getMetaData().getColumnCount();
            List<List<Object>> rows = new ArrayList<>();
            while (result.next()) {
                List<Object> row = new ArrayList<>(columns);
                for (int column = 1; column <= columns; column++) {
                    row.add(result.getObject(column));
                }
                rows.add(row);
            }
            return rows;
        }
    }

    private List<List<Object>> rows(String run, String table) throws Exception {
        return rows(run, table, null, null, null);
    }

    /** Writes an answer of the store to a file and checks the row count it states. */
    private Path fetch(String run, String table, Long from, Long to, Long interval) throws Exception {
        Path file = Files.createTempFile(tempDir, "answer-", ".parquet");
        long stated;
        try (AnalyticsParquet answer = reader.readParquet(run, table, from, to, interval)) {
            stated = answer.rowCount();
            Files.copy(answer.content(), file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        assertThat(scalar("SELECT COUNT(*) FROM read_parquet('" + sqlPath(file) + "')"))
            .as("the row count the answer states").isEqualTo(stated);
        return file;
    }

    private static long scalar(String sql) throws SQLException {
        try (Connection connection = DriverManager.getConnection("jdbc:duckdb:");
             Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery(sql)) {
            result.next();
            return result.getLong(1);
        }
    }

    private static String sqlPath(Path file) {
        return file.toAbsolutePath().toString().replace("\\", "/").replace("'", "''");
    }

    private static List<Object> row(Object... values) {
        return Arrays.asList(values);
    }

    private List<Long> ticks(String run, String table) throws Exception {
        return rows(run, table).stream().map(row -> (Long) row.get(0)).toList();
    }

    // ---------------------------------------------------------------- writing and replacing

    @Test
    void writtenRowsAreReadBackInTickOrderWhateverTheOrderOfWriting() throws Exception {
        writeVitals(RUN, 2, 0, 1);

        List<List<Object>> rows = rows(RUN, VITALS);

        assertThat(rows).hasSize(3 * TICKS_PER_CHUNK);
        assertThat(rows.get(0)).isEqualTo(row(0L, 100, "p0", 0));
        assertThat(rows.get(6)).isEqualTo(row(60L, 106, "p1", 1));
        assertThat(ticks(RUN, VITALS)).isSorted();
    }

    @Test
    void aRepeatedChunkLeavesEveryRowOnce() throws Exception {
        writeVitals(RUN, 0, 1);

        writer.replaceRows(RUN, VITALS, List.of(chunk(1)), vitalRows(1, 100));

        assertThat(ticks(RUN, VITALS)).doesNotHaveDuplicates().hasSize(2 * TICKS_PER_CHUNK);
    }

    @Test
    void aChunkWrittenWithOthersAndRepeatedAloneReplacesOnlyItsOwnTicks() throws Exception {
        writer.describeTable(RUN, vitals(), List.of());
        List<Object[]> together = new ArrayList<>(vitalRows(0, 100));
        together.addAll(vitalRows(1, 100));
        together.addAll(vitalRows(2, 100));
        writer.replaceRows(RUN, VITALS, List.of(chunk(0), chunk(1), chunk(2)), together);

        writer.replaceRows(RUN, VITALS, List.of(chunk(2)), vitalRows(2, 500));

        List<List<Object>> rows = rows(RUN, VITALS);
        assertThat(rows).hasSize(3 * TICKS_PER_CHUNK);
        assertThat(rows.get(9).get(1)).as("alive of the last tick of chunk 1").isEqualTo(109);
        assertThat(rows.get(10).get(1)).as("alive of the first tick of chunk 2").isEqualTo(510);
    }

    @Test
    void chunksNotNextToEachOtherLeaveTheChunkBetweenThemAlone() throws Exception {
        writeVitals(RUN, 1);
        List<Object[]> outer = new ArrayList<>(vitalRows(0, 100));
        outer.addAll(vitalRows(2, 100));

        writer.replaceRows(RUN, VITALS, List.of(chunk(0), chunk(2)), outer);

        assertThat(ticks(RUN, VITALS)).doesNotHaveDuplicates().hasSize(3 * TICKS_PER_CHUNK);
    }

    @Test
    void aRangeWithoutRowsIsEmptied() throws Exception {
        writeVitals(RUN, 0, 1);

        writer.replaceRows(RUN, VITALS, List.of(chunk(1)), List.of());

        assertThat(ticks(RUN, VITALS)).hasSize(TICKS_PER_CHUNK).allMatch(tick -> tick < CHUNK_SPAN);
    }

    @Test
    void theLastTickOfARangeBelongsToIt() throws Exception {
        writer.describeTable(RUN, births(), List.of());
        long lastTickOfChunk = chunk(0).maxTick();

        writer.replaceRows(RUN, BIRTHS, List.of(chunk(0)), List.<Object[]>of(new Object[] {lastTickOfChunk, 1, 3L, true, 0.5}));
        writer.replaceRows(RUN, BIRTHS, List.of(chunk(0)), List.<Object[]>of(new Object[] {lastTickOfChunk, 2, 4L, false, 1.5}));

        assertThat(rows(RUN, BIRTHS)).containsExactly(row(lastTickOfChunk, 2, 4L, false, 1.5));
    }

    @Test
    void aRowOutsideTheRangesIsRefusedAndNothingIsWritten() throws Exception {
        writeVitals(RUN, 0);
        List<Object[]> rows = new ArrayList<>(vitalRows(0, 900));
        rows.add(new Object[] {chunk(1).minTick(), 1, "p1", 0});

        assertThatThrownBy(() -> writer.replaceRows(RUN, VITALS, List.of(chunk(0)), rows))
            .isInstanceOf(IllegalArgumentException.class);

        assertThat(rows(RUN, VITALS).get(0).get(1)).as("alive as written before the refused call").isEqualTo(100);
        assertThat(ticks(RUN, VITALS)).hasSize(TICKS_PER_CHUNK);
    }

    @Test
    void aRowWithAnotherNumberOfValuesThanColumnsIsRefused() throws Exception {
        writer.describeTable(RUN, vitals(), List.of());

        assertThatThrownBy(() -> writer.replaceRows(RUN, VITALS, List.of(chunk(0)),
            List.<Object[]>of(new Object[] {0L, 1})))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aWriteWithoutATickRangeIsRefused() throws Exception {
        writer.describeTable(RUN, vitals(), List.of());

        assertThatThrownBy(() -> writer.replaceRows(RUN, VITALS, List.of(), List.of()))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void writingToATableThatWasNotDescribedIsNotFound() {
        assertThatThrownBy(() -> writer.replaceRows(RUN, VITALS, List.of(chunk(0)), vitalRows(0, 100)))
            .isInstanceOf(AnalyticsNotFoundException.class);
    }

    @Test
    void nullsAndEveryColumnTypeSurviveTheStore() throws Exception {
        writer.describeTable(RUN, births(), List.of());

        writer.replaceRows(RUN, BIRTHS, List.of(chunk(0)), List.of(
            new Object[] {0L, 7, 3L, true, 2.25},
            new Object[] {10L, 8, null, null, null}));

        assertThat(rows(RUN, BIRTHS)).containsExactly(row(0L, 7, 3L, true, 2.25), row(10L, 8, null, null, null));
    }

    @Test
    void theRowsOfOneRunDoNotShowInAnother() throws Exception {
        writeVitals(RUN, 0);
        writeVitals(LATER_RUN, 0, 1);

        assertThat(ticks(RUN, VITALS)).hasSize(TICKS_PER_CHUNK);
        assertThat(ticks(LATER_RUN, VITALS)).hasSize(2 * TICKS_PER_CHUNK);
    }

    @Test
    void severalWritersFillOneTableAtTheSameTime() throws Exception {
        writer.describeTable(RUN, vitals(), List.of());
        int writers = 4;
        int chunksEach = 5;
        ExecutorService pool = Executors.newFixedThreadPool(writers);
        try {
            List<Future<Void>> results = new ArrayList<>();
            for (int w = 0; w < writers; w++) {
                int own = w;
                Callable<Void> work = () -> {
                    // Each writer takes every fourth chunk and writes each of them twice, as
                    // competing indexers do with the batches of a run and their redeliveries
                    for (int pass = 0; pass < 2; pass++) {
                        for (int index = own; index < writers * chunksEach; index += writers) {
                            writer.replaceRows(RUN, VITALS, List.of(chunk(index)), vitalRows(index, 100));
                        }
                    }
                    return null;
                };
                results.add(pool.submit(work));
            }
            for (Future<Void> result : results) {
                result.get(60, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(ticks(RUN, VITALS)).doesNotHaveDuplicates().hasSize(writers * chunksEach * TICKS_PER_CHUNK);
    }

    @Test
    void theSameChunksWrittenBySeveralWritersAtTheSameTimeStandOnce() throws Exception {
        writer.describeTable(RUN, vitals(), List.of());
        int writers = 4;
        int chunks = 10;
        ExecutorService pool = Executors.newFixedThreadPool(writers);
        java.util.concurrent.CyclicBarrier together = new java.util.concurrent.CyclicBarrier(writers);
        try {
            List<Future<Void>> results = new ArrayList<>();
            for (int w = 0; w < writers; w++) {
                Callable<Void> work = () -> {
                    // Every writer writes every chunk, as when a batch is delivered to a second
                    // indexer while the first still works on it
                    for (int index = 0; index < chunks; index++) {
                        together.await(30, TimeUnit.SECONDS);
                        writer.replaceRows(RUN, VITALS, List.of(chunk(index)), vitalRows(index, 100));
                    }
                    return null;
                };
                results.add(pool.submit(work));
            }
            for (Future<Void> result : results) {
                result.get(120, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(ticks(RUN, VITALS)).doesNotHaveDuplicates().hasSize(chunks * TICKS_PER_CHUNK);
    }

    @Test
    void aChunkGivenWithAnotherEndThanBeforeIsRefused() throws Exception {
        writeVitals(RUN, 0);
        TickRange longer = new TickRange(chunk(0).minTick(), chunk(1).maxTick());

        assertThatThrownBy(() -> writer.replaceRows(RUN, VITALS, List.of(longer), vitalRows(0, 900)))
            .isInstanceOf(IllegalArgumentException.class);

        assertThat(rows(RUN, VITALS).get(0).get(1)).as("alive as written before the refused call").isEqualTo(100);
    }

    @Test
    void aValueOfAnotherClassThanItsColumnTakesIsRefused() throws Exception {
        writer.describeTable(RUN, vitals(), List.of());

        // alive is an INTEGER column and takes no Long; tick is a BIGINT column and takes no Integer
        assertThatThrownBy(() -> writer.replaceRows(RUN, VITALS, List.of(chunk(0)),
            List.<Object[]>of(new Object[] {0L, 5L, "p", 0})))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> writer.replaceRows(RUN, VITALS, List.of(chunk(0)),
            List.<Object[]>of(new Object[] {0, 5, "p", 0})))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> writer.replaceRows(RUN, VITALS, List.of(chunk(0)),
            List.<Object[]>of(new Object[] {null, 5, "p", 0})))
            .isInstanceOf(IllegalArgumentException.class);

        assertThat(rows(RUN, VITALS)).isEmpty();
    }

    @Test
    void twoRowsOfOneTickInATableWithASummedColumnAreRefused() throws Exception {
        writer.describeTable(RUN, vitals(), List.of());
        writer.describeTable(RUN, genomes(), List.of());

        assertThatThrownBy(() -> writer.replaceRows(RUN, VITALS, List.of(chunk(0)),
            List.<Object[]>of(new Object[] {0L, 5, "p", 0}, new Object[] {0L, 6, "q", 1})))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining(VITALS).hasMessageContaining("tick 0");
        assertThat(rows(RUN, VITALS)).isEmpty();

        // A table without a summed column holds as many rows of one tick as it is given
        writer.replaceRows(RUN, GENOMES, List.of(chunk(0)),
            List.<Object[]>of(new Object[] {0L, 1L, 5}, new Object[] {0L, 2L, 6}));
        assertThat(rows(RUN, GENOMES)).hasSize(2);
    }

    @Test
    void readsAreAnsweredWhileTheChunksOfTheTableAreReplaced() throws Exception {
        int chunks = 4;
        int rounds = 6;
        int readers = 2;
        writeVitals(RUN, 0, 1, 2, 3);
        java.util.concurrent.atomic.AtomicBoolean written = new java.util.concurrent.atomic.AtomicBoolean();
        ExecutorService pool = Executors.newFixedThreadPool(readers + 1);
        try {
            Future<Void> writing = pool.submit(() -> {
                try {
                    // Every chunk is written again with other rows, as a chunk that is recorded
                    // again is while somebody looks at the table
                    for (int round = 1; round <= rounds; round++) {
                        for (int index = 0; index < chunks; index++) {
                            writer.replaceRows(RUN, VITALS, List.of(chunk(index)), vitalRows(index, round * 1000));
                        }
                    }
                    return null;
                } finally {
                    written.set(true);
                }
            });
            List<Future<Integer>> reading = new ArrayList<>();
            for (int r = 0; r < readers; r++) {
                reading.add(pool.submit(() -> {
                    int answers = 0;
                    do {
                        Map<Long, List<List<Object>>> byChunk = new LinkedHashMap<>();
                        for (List<Object> row : rows(RUN, VITALS)) {
                            byChunk.computeIfAbsent((Long) row.get(0) / CHUNK_SPAN, chunk -> new ArrayList<>()).add(row);
                        }
                        assertThat(byChunk).hasSize(chunks);
                        for (List<List<Object>> ofOneChunk : byChunk.values()) {
                            // alive is the offset of one write plus the tick's number: the rows of
                            // a chunk an answer holds are all of them, from one write
                            assertThat(ofOneChunk).hasSize(TICKS_PER_CHUNK);
                            assertThat(ofOneChunk)
                                .extracting(row -> (Integer) row.get(1) - (int) ((Long) row.get(0) / STEP))
                                .containsOnly((Integer) ofOneChunk.get(0).get(1) - (int) ((Long) ofOneChunk.get(0).get(0) / STEP));
                        }
                        answers++;
                    } while (!written.get());
                    return answers;
                }));
            }
            writing.get(120, TimeUnit.SECONDS);
            for (Future<Integer> answers : reading) {
                assertThat(answers.get(120, TimeUnit.SECONDS)).isPositive();
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void severalWritersDescribeTheSameTableAtTheSameTime() throws Exception {
        int writers = 4;
        ExecutorService pool = Executors.newFixedThreadPool(writers);
        try {
            List<Future<Void>> results = new ArrayList<>();
            for (int w = 0; w < writers; w++) {
                Callable<Void> work = () -> {
                    writer.describeTable(RUN, vitals(), List.of(card("vitals_card", VITALS)));
                    writer.describeTable(RUN, births(), List.of());
                    return null;
                };
                results.add(pool.submit(work));
            }
            for (Future<Void> result : results) {
                result.get(60, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        AnalyticsCatalog catalog = reader.readCatalog(RUN);
        assertThat(catalog.tables()).extracting(TableDescription::id).containsExactly(BIRTHS, VITALS);
        assertThat(catalog.cards()).hasSize(1);
    }

    // ---------------------------------------------------------------- reading

    @Test
    void tickBoundsNarrowTheRowsAndIncludeBothEnds() throws Exception {
        writeVitals(RUN, 0, 1);

        List<List<Object>> rows = rows(RUN, VITALS, 20L, 60L, null);

        assertThat(rows).extracting(row -> row.get(0)).containsExactly(20L, 30L, 40L, 50L, 60L);
    }

    @Test
    void anAnswerWithoutRowsStillHoldsTheColumns() throws Exception {
        writeVitals(RUN, 0);

        Path file = fetch(RUN, VITALS, 10_000L, 20_000L, null);

        try (Connection connection = DriverManager.getConnection("jdbc:duckdb:");
             Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("DESCRIBE SELECT * FROM read_parquet('" + sqlPath(file) + "')")) {
            Map<String, String> columns = new LinkedHashMap<>();
            while (result.next()) {
                columns.put(result.getString("column_name"), result.getString("column_type"));
            }
            assertThat(columns).containsExactly(
                Map.entry("tick", "BIGINT"), Map.entry("alive", "INTEGER"),
                Map.entry("phase", "VARCHAR"), Map.entry("deaths", "INTEGER"));
        }
    }

    @Test
    void atAnIntervalAStateIsThatOfTheFirstRowOfItsRangeAndACountTheSumOverIt() throws Exception {
        writeVitals(RUN, 0, 1, 2, 3);

        // Two chunks to a range: ten recorded ticks, whose deaths are 0..4 twice
        List<List<Object>> rows = rows(RUN, VITALS, null, null, 2 * CHUNK_SPAN);

        assertThat(rows).containsExactly(
            row(0L, 100, "p0", 20),
            row(100L, 110, "p2", 20));
    }

    @Test
    void atAnIntervalThatIsNoMultipleOfTheRecordingStepARowCarriesTheFirstTickOfItsRange() throws Exception {
        writeVitals(RUN, 0);

        // Ranges of 25 ticks over the recorded ticks 0, 10, 20, 30, 40
        List<List<Object>> rows = rows(RUN, VITALS, null, null, 25L);

        assertThat(rows).containsExactly(
            row(0L, 100, "p0", 0 + 1 + 2),
            row(25L, 103, "p0", 3 + 4));
    }

    @Test
    void atAnIntervalAStateThatIsNullInTheFirstRowStaysNull() throws Exception {
        writer.describeTable(RUN, vitals(), List.of());
        writer.replaceRows(RUN, VITALS, List.of(chunk(0)), List.of(
            new Object[] {0L, null, null, 1},
            new Object[] {10L, 7, "late", 2}));

        assertThat(rows(RUN, VITALS, null, null, CHUNK_SPAN)).containsExactly(row(0L, null, null, 3));
    }

    @Test
    void atAnIntervalATableWithSeveralRowsPerTickReturnsTheRowsOfTheFirstTickOfEachRange() throws Exception {
        writer.describeTable(RUN, genomes(), List.of());
        writer.replaceRows(RUN, GENOMES, List.of(chunk(0), chunk(1)), List.of(
            new Object[] {0L, 11L, 5}, new Object[] {0L, 12L, 6},
            new Object[] {10L, 11L, 9},
            new Object[] {60L, 13L, 2}, new Object[] {60L, 11L, 4},
            new Object[] {70L, 13L, 8}));

        List<List<Object>> rows = rows(RUN, GENOMES, null, null, CHUNK_SPAN);

        assertThat(rows).containsExactlyInAnyOrder(
            row(0L, 11L, 5), row(0L, 12L, 6),
            row(50L, 13L, 2), row(50L, 11L, 4));
        assertThat(rows).extracting(row -> row.get(0)).isSorted();
    }

    @Test
    void withALowerBoundTheRangesAreCountedFromIt() throws Exception {
        writeVitals(RUN, 0, 1);

        // From tick 20 on, ranges of one chunk's length: 20..69 and 70..119
        List<List<Object>> rows = rows(RUN, VITALS, 20L, null, CHUNK_SPAN);

        assertThat(rows).containsExactly(
            row(20L, 102, "p0", 2 + 3 + 4 + 0 + 1),
            row(70L, 107, "p1", 2 + 3 + 4));
    }

    @Test
    void anUpperBoundCutsTheLastRangeShort() throws Exception {
        writeVitals(RUN, 0, 1);

        // Up to tick 60: the second range holds the recorded ticks 50 and 60 only
        List<List<Object>> rows = rows(RUN, VITALS, null, 60L, CHUNK_SPAN);

        assertThat(rows).containsExactly(
            row(0L, 100, "p0", 10),
            row(50L, 105, "p1", 0 + 1));
    }

    @Test
    void aRangeWithoutARowIsLeftOut() throws Exception {
        writeVitals(RUN, 0, 3);

        assertThat(rows(RUN, VITALS, null, null, CHUNK_SPAN)).extracting(row -> row.get(0)).containsExactly(0L, 150L);
    }

    @Test
    void aSumThatDoesNotFitItsColumnFailsTheRead() throws Exception {
        writer.describeTable(RUN, vitals(), List.of());
        writer.replaceRows(RUN, VITALS, List.of(chunk(0)), List.of(
            new Object[] {0L, 1, "p", Integer.MAX_VALUE},
            new Object[] {10L, 1, "p", 1}));

        assertThatThrownBy(() -> rows(RUN, VITALS, null, null, CHUNK_SPAN)).isInstanceOf(IOException.class);
    }

    @Test
    void anIntervalIsRefusedForAListOfEvents() throws Exception {
        writer.describeTable(RUN, births(), List.of());

        assertThatThrownBy(() -> reader.readParquet(RUN, BIRTHS, null, null, CHUNK_SPAN))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void anIntervalBelowOneIsRefused() throws Exception {
        writer.describeTable(RUN, vitals(), List.of());

        assertThatThrownBy(() -> reader.readParquet(RUN, VITALS, null, null, 0L))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aNegativeTickBoundIsRefused() throws Exception {
        writer.describeTable(RUN, vitals(), List.of());

        assertThatThrownBy(() -> reader.readParquet(RUN, VITALS, -1L, null, null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> reader.readParquet(RUN, VITALS, null, -1L, CHUNK_SPAN))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void anUnknownTableAndAnUnknownRunAreNotFound() throws Exception {
        writer.describeTable(RUN, vitals(), List.of());

        assertThatThrownBy(() -> reader.readParquet(RUN, "nothing", null, null, null))
            .isInstanceOf(AnalyticsNotFoundException.class);
        assertThatThrownBy(() -> reader.readParquet(LATER_RUN, VITALS, null, null, null))
            .isInstanceOf(AnalyticsNotFoundException.class);
    }

    @Test
    void theParquetCarriesTheDescriptionsOfTheTableAndItsColumns() throws Exception {
        writeVitals(RUN, 0);

        Path file = fetch(RUN, VITALS, null, null, null);

        Map<String, String> metadata = new LinkedHashMap<>();
        try (Connection connection = DriverManager.getConnection("jdbc:duckdb:");
             Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery(
                 "SELECT decode(key) AS k, decode(value) AS v FROM parquet_kv_metadata('" + sqlPath(file) + "')")) {
            while (result.next()) {
                metadata.put(result.getString("k"), result.getString("v"));
            }
        }
        assertThat(metadata).containsAllEntriesOf(vitals().asKeyValueMetadata());
    }

    // ---------------------------------------------------------------- describing

    @Test
    void theCatalogListsTablesAndCardsByTheirIds() throws Exception {
        writer.describeTable(RUN, vitals(), List.of(card("z_card", VITALS), card("a_card", VITALS)));
        writer.describeTable(RUN, births(), List.of());

        AnalyticsCatalog catalog = reader.readCatalog(RUN);

        assertThat(catalog.tables()).containsExactly(births(), vitals());
        assertThat(catalog.cards()).extracting(card -> card.id).containsExactly("a_card", "z_card");
        assertThat(catalog.cards()).extracting(card -> card.tableId).containsOnly(VITALS);
        assertThat(catalog.cards().get(0).name).isEqualTo("Card a_card");
    }

    @Test
    void aCardThatNamesNoTableIsRefused() {
        assertThatThrownBy(() -> writer.describeTable(RUN, vitals(), List.of(card("lost_card", null))))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("lost_card").hasMessageContaining("names no table");
    }

    @Test
    void describingATableAgainReplacesItsTextsAndItsCards() throws Exception {
        writer.describeTable(RUN, vitals(), List.of(card("old_card", VITALS), card("kept_card", VITALS)));
        writeVitals(RUN, 0);
        TableDescription reworded = new TableDescription(VITALS, "Other words.", TableKind.TIME_SERIES,
            vitals().tickInterval(), vitals().columns());

        writer.describeTable(RUN, reworded, List.of(card("kept_card", VITALS)));

        AnalyticsCatalog catalog = reader.readCatalog(RUN);
        assertThat(catalog.tables()).containsExactly(reworded);
        assertThat(catalog.cards()).extracting(card -> card.id).containsExactly("kept_card");
        assertThat(ticks(RUN, VITALS)).as("the rows written before").hasSize(TICKS_PER_CHUNK);
    }

    @Test
    void otherColumnsAreRefusedOnceTheTableHoldsRows() throws Exception {
        writeVitals(RUN, 0);
        List<TableDescription.Column> withOneMore = new ArrayList<>(vitals().columns());
        withOneMore.add(new TableDescription.Column("births", "INTEGER", true, "Births."));
        TableDescription changed = new TableDescription(VITALS, vitals().description(), TableKind.TIME_SERIES,
            vitals().tickInterval(), withOneMore);

        assertThatThrownBy(() -> writer.describeTable(RUN, changed, List.of()))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining(VITALS)
            .hasMessageContaining("births");

        assertThat(reader.readCatalog(RUN).tables()).containsExactly(vitals());
    }

    @Test
    void aColumnOfAnotherTypeIsRefusedOnceTheTableHoldsRows() throws Exception {
        writeVitals(RUN, 0);
        List<TableDescription.Column> retyped = new ArrayList<>(vitals().columns());
        retyped.set(1, new TableDescription.Column("alive", "BIGINT", false, "Organisms alive at the tick."));
        TableDescription changed = new TableDescription(VITALS, vitals().description(), TableKind.TIME_SERIES,
            vitals().tickInterval(), retyped);

        assertThatThrownBy(() -> writer.describeTable(RUN, changed, List.of()))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("alive");
    }

    @Test
    void otherColumnsAreAcceptedWhileTheTableHoldsNoRow() throws Exception {
        writer.describeTable(RUN, vitals(), List.of());
        TableDescription narrower = new TableDescription(VITALS, vitals().description(), TableKind.TIME_SERIES,
            vitals().tickInterval(), vitals().columns().subList(0, 2));

        writer.describeTable(RUN, narrower, List.of());
        writer.replaceRows(RUN, VITALS, List.of(chunk(0)), List.<Object[]>of(new Object[] {0L, 3}));

        assertThat(rows(RUN, VITALS)).containsExactly(row(0L, 3));
    }

    @Test
    void howATableIsReadMayChangeWhileItHoldsRows() throws Exception {
        writeVitals(RUN, 0);
        List<TableDescription.Column> alsoSummed = new ArrayList<>(vitals().columns());
        alsoSummed.set(1, new TableDescription.Column("alive", "INTEGER", true, "Organisms counted at the tick."));
        TableDescription reread = new TableDescription(VITALS, vitals().description(), TableKind.TIME_SERIES,
            vitals().tickInterval(), alsoSummed);

        writer.describeTable(RUN, reread, List.of());

        // The stored rows are those written before, now added up over the range in both columns
        assertThat(rows(RUN, VITALS, null, null, CHUNK_SPAN)).containsExactly(
            row(0L, 100 + 101 + 102 + 103 + 104, "p0", 10));
    }

    @Test
    void aDescriptionThatIsNotSoundInItselfIsRefused() {
        TableDescription.Column tick = new TableDescription.Column("tick", "BIGINT", false, "The recorded tick.");
        TableDescription.Column count = new TableDescription.Column("n", "INTEGER", true, "A count.");

        List<TableDescription> unsound = List.of(
            new TableDescription("no_kind", "Text.", null, 10, List.of(tick)),
            new TableDescription("no_text", null, TableKind.TIME_SERIES, 10, List.of(tick)),
            new TableDescription("no_interval", "Text.", TableKind.TIME_SERIES, 0, List.of(tick)),
            new TableDescription("no_column_text", "Text.", TableKind.TIME_SERIES, 10,
                List.of(tick, new TableDescription.Column("n", "INTEGER", false, null))),
            new TableDescription("unknown_type", "Text.", TableKind.TIME_SERIES, 10,
                List.of(tick, new TableDescription.Column("n", "DECIMAL", false, "A number."))),
            new TableDescription("summed_text", "Text.", TableKind.TIME_SERIES, 10,
                List.of(tick, new TableDescription.Column("label", "VARCHAR", true, "A label."))),
            new TableDescription("summed_events", "Text.", TableKind.EVENTS, 10, List.of(tick, count)),
            new TableDescription("same_name_twice", "Text.", TableKind.TIME_SERIES, 10,
                List.of(tick, count, new TableDescription.Column("N", "INTEGER", false, "The same name."))));

        for (TableDescription description : unsound) {
            assertThatThrownBy(() -> writer.describeTable(RUN, description, List.of()))
                .as(description.id()).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void aTableIdThatDiffersOnlyInCaseFromAnotherIsRefused() throws Exception {
        writer.describeTable(RUN, vitals(), List.of());
        TableDescription shouting = new TableDescription("VITALS", vitals().description(), TableKind.TIME_SERIES,
            vitals().tickInterval(), vitals().columns());

        assertThatThrownBy(() -> writer.describeTable(RUN, shouting, List.of()))
            .isInstanceOf(IllegalArgumentException.class);

        assertThat(reader.readCatalog(RUN).tables()).extracting(TableDescription::id).containsExactly(VITALS);
    }

    @Test
    void aTableWhoseFirstColumnIsNotTheTickIsRefused() {
        TableDescription withoutTick = new TableDescription("odd", "No tick first.", TableKind.TIME_SERIES,
            10, List.of(
                new TableDescription.Column("alive", "INTEGER", false, "Organisms alive."),
                new TableDescription.Column("tick", "BIGINT", false, "The recorded tick.")));

        assertThatThrownBy(() -> writer.describeTable(RUN, withoutTick, List.of()))
            .isInstanceOf(IllegalArgumentException.class);
    }

    /** The vitals table under another id. */
    private static TableDescription vitalsNamed(String id) {
        return new TableDescription(id, vitals().description(), vitals().kind(), vitals().tickInterval(),
            vitals().columns());
    }

    @Test
    void namesOfAsciiLettersDigitsDashesAndUnderscoresAreTaken() throws Exception {
        String run = "20260103-120000-cccccccc-0000-0000-0000-000000000003";

        for (String table : List.of("vital_stats", "Table-2")) {
            writer.describeTable(run, vitalsNamed(table), List.of());
            writer.replaceRows(run, table, List.of(chunk(0)), vitalRows(0, 100));
            assertThat(rows(run, table)).as(table).hasSize(TICKS_PER_CHUNK);
        }

        assertThat(reader.readCatalog(run).tables()).extracting(TableDescription::id)
            .containsExactly("Table-2", "vital_stats");
        assertThat(reader.tickRange(run)).isPresent();
    }

    @Test
    void aNameOfOtherCharactersOrOfAWindowsDeviceIsRefusedByEveryMethod() throws Exception {
        writeVitals(RUN, 0);

        for (String name : List.of("a/b", "a.b", "a:b", "a b", "\u00e4", "", "..", "con", "COM1", "nul")) {
            assertThatThrownBy(() -> writer.describeTable(name, vitals(), List.of()))
                .as("run '%s' described", name).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> writer.describeTable(RUN, vitalsNamed(name), List.of()))
                .as("table '%s' described", name).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> writer.replaceRows(name, VITALS, List.of(chunk(0)), List.of()))
                .as("run '%s' written", name).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> writer.replaceRows(RUN, name, List.of(chunk(0)), List.of()))
                .as("table '%s' written", name).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> reader.readCatalog(name))
                .as("catalog of run '%s'", name).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> reader.tickRange(name))
                .as("tick range of run '%s'", name).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> reader.readParquet(name, VITALS, null, null, null))
                .as("run '%s' read", name).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> reader.readParquet(RUN, name, null, null, null))
                .as("table '%s' read", name).isInstanceOf(IllegalArgumentException.class);
        }

        assertThat(reader.listRunIds()).containsExactly(RUN);
        assertThat(ticks(RUN, VITALS)).hasSize(TICKS_PER_CHUNK);
    }

    // ---------------------------------------------------------------- runs

    @Test
    void runsAreListedOnceATableIsDescribed() throws Exception {
        assertThat(reader.listRunIds()).isEmpty();

        writer.describeTable(RUN, vitals(), List.of());
        writer.describeTable(LATER_RUN, vitals(), List.of());

        assertThat(reader.listRunIds()).containsExactlyInAnyOrder(RUN, LATER_RUN);
    }

    @Test
    void aRemovedRunIsGoneAndTheOtherRunsStay() throws Exception {
        IRunCleanup cleanup = (IRunCleanup) store;
        writeVitals(RUN, 0, 1);
        writeVitals(LATER_RUN, 0);
        assertThat(cleanup.listRunIds()).containsExactlyInAnyOrder(RUN, LATER_RUN);

        cleanup.deleteRun(RUN);

        assertThat(cleanup.listRunIds()).containsExactly(LATER_RUN);
        assertThat(reader.listRunIds()).containsExactly(LATER_RUN);
        assertThat(reader.readCatalog(RUN).tables()).isEmpty();
        assertThat(reader.tickRange(RUN)).isEmpty();
        assertThat(ticks(LATER_RUN, VITALS)).hasSize(TICKS_PER_CHUNK);
    }

    @Test
    void aRemovedRunCanBeWrittenAgainFromNothing() throws Exception {
        IRunCleanup cleanup = (IRunCleanup) store;
        writeVitals(RUN, 0, 1, 2);

        cleanup.deleteRun(RUN);
        writeVitals(RUN, 1);

        assertThat(ticks(RUN, VITALS)).hasSize(TICKS_PER_CHUNK);
    }

    @Test
    void removingARunTheStoreHoldsNothingOfDoesNothing() throws Exception {
        IRunCleanup cleanup = (IRunCleanup) store;
        writeVitals(RUN, 0);

        cleanup.deleteRun(LATER_RUN);
        cleanup.deleteRun(LATER_RUN);

        assertThat(cleanup.listRunIds()).containsExactly(RUN);
        assertThat(ticks(RUN, VITALS)).hasSize(TICKS_PER_CHUNK);
    }

    @Test
    void aRunIdTheStoreDoesNotTakeIsRefusedOnRemoval() {
        IRunCleanup cleanup = (IRunCleanup) store;

        assertThatThrownBy(() -> cleanup.deleteRun("a/b")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> cleanup.deleteRun("..")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theTickRangeOfARunSpansAllItsTables() throws Exception {
        writeVitals(RUN, 1);
        writer.describeTable(RUN, births(), List.of());
        writer.replaceRows(RUN, BIRTHS, List.of(chunk(4)), List.<Object[]>of(new Object[] {230L, 1, 225L, false, 1.0}));

        assertThat(reader.tickRange(RUN)).contains(new TickRange(50, 230));
    }

    @Test
    void aRunWithoutRowsHasNoTickRangeAndAnUnknownRunNeitherThatNorACatalog() throws Exception {
        writer.describeTable(RUN, vitals(), List.of());

        assertThat(reader.tickRange(RUN)).isEmpty();
        assertThat(reader.tickRange(LATER_RUN)).isEmpty();
        assertThat(reader.readCatalog(LATER_RUN).tables()).isEmpty();
        assertThat(reader.readCatalog(LATER_RUN).cards()).isEmpty();
    }
}
