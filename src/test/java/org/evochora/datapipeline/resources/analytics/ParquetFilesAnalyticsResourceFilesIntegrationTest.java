package org.evochora.datapipeline.resources.analytics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.evochora.datapipeline.api.analytics.ManifestEntry;
import org.evochora.datapipeline.api.analytics.TableDescription;
import org.evochora.datapipeline.api.analytics.TableKind;
import org.evochora.datapipeline.api.resources.analytics.AnalyticsCatalog;
import org.evochora.datapipeline.api.resources.database.dto.TickRange;
import org.evochora.junit.extensions.logging.ExpectLog;
import org.evochora.junit.extensions.logging.LogLevel;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import com.typesafe.config.ConfigFactory;

/**
 * Tests of what only {@link ParquetFilesAnalyticsResource} has: the files it writes, their names
 * and folders, what it leaves after a repeated or emptied chunk, what survives reopening, and the
 * weaker promise of the interface for a write with several ranges.
 * The contract of the interfaces is tested by {@link ParquetFilesAnalyticsResourceTest}.
 */
@Tag("integration")
@ExtendWith(LogWatchExtension.class)
class ParquetFilesAnalyticsResourceFilesIntegrationTest {

    private static final String RUN = "20260101-00000000-aaaaaaaa-0000-0000-0000-000000000001";
    private static final String VITALS = "vitals";

    @TempDir
    Path dir;

    private ParquetFilesAnalyticsResource store;

    private ParquetFilesAnalyticsResource open(Map<String, Object> more) {
        Map<String, Object> options = AnalyticsStoreOptions.parquetFiles(root(), dir.resolve("tmp"));
        options.putAll(more);
        store = new ParquetFilesAnalyticsResource("analytics-store", ConfigFactory.parseMap(options));
        return store;
    }

    @AfterEach
    void close() {
        if (store != null) {
            store.close();
        }
    }

    private Path root() {
        return dir.resolve("storage");
    }

    private Path tableDirectory() {
        return root().resolve(RUN).resolve("analytics").resolve(VITALS);
    }

    private static TableDescription vitals() {
        return new TableDescription(VITALS, "Living organisms.", TableKind.TIME_SERIES, 10,
            List.of(
                new TableDescription.Column("tick", "BIGINT", false, "The recorded tick."),
                new TableDescription.Column("alive", "INTEGER", false, "Organisms alive at the tick.")));
    }

    private static List<Object[]> rows(TickRange range, int alive) {
        List<Object[]> rows = new ArrayList<>();
        for (long tick = range.minTick(); tick <= range.maxTick(); tick += 10) {
            rows.add(new Object[] {tick, alive});
        }
        return rows;
    }

    private List<Path> chunkFiles() throws IOException {
        try (Stream<Path> files = Files.walk(tableDirectory())) {
            return files.filter(file -> file.getFileName().toString().endsWith(".parquet")).sorted().toList();
        }
    }

    private static List<Integer> alive(Path file) throws Exception {
        List<Integer> values = new ArrayList<>();
        try (Connection connection = DriverManager.getConnection("jdbc:duckdb:");
             Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("SELECT alive FROM read_parquet('"
                 + file.toAbsolutePath().toString().replace("\\", "/") + "') ORDER BY tick")) {
            while (result.next()) {
                values.add(result.getInt(1));
            }
        }
        return values;
    }

    @Test
    void removingARunLeavesTheBatchesInTheDirectoryOfTheRun() throws Exception {
        open(Map.of());
        store.describeTable(RUN, vitals(), List.of());
        store.replaceRows(RUN, VITALS, List.of(new TickRange(0, 49)), rows(new TickRange(0, 49), 5));
        Path batch = Files.createDirectories(root().resolve(RUN).resolve("raw")).resolve("batch_0_49.pb");
        Files.writeString(batch, "batch");

        store.deleteRun(RUN);

        assertThat(root().resolve(RUN).resolve("analytics")).doesNotExist();
        assertThat(batch).hasContent("batch");
    }

    @Test
    void aMissingOptionIsRefusedWithItsName() {
        for (String option : List.of("rootDirectory", "folderStructure", "tempDirectory", "memoryLimit")) {
            Map<String, Object> options = AnalyticsStoreOptions.parquetFiles(root(), dir.resolve("tmp"));
            options.remove(option);
            String named = "folderStructure".equals(option) ? "folderStructure.levels" : option;

            assertThatThrownBy(() -> new ParquetFilesAnalyticsResource("analytics-store", ConfigFactory.parseMap(options)))
                .as(option).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("analytics-store").hasMessageContaining(named);
        }
    }

    @Test
    void aChunkIsAFileNamedByItsTicksInTheFoldersItsFirstTickFallsInto() throws Exception {
        open(Map.of("folderStructure", Map.of("levels", List.of(1000, 100))));
        store.describeTable(RUN, vitals(), List.of());
        TickRange chunk = new TickRange(12_345, 12_394);

        store.replaceRows(RUN, VITALS, List.of(chunk), rows(chunk, 1));

        assertThat(chunkFiles()).containsExactly(tableDirectory().resolve("012").resolve("003")
            .resolve("0000000000000012345-0000000000000012394.parquet"));
    }

    @Test
    void aFolderLevelThatDoesNotDivideTheOneAboveIsRefused() {
        assertThatThrownBy(() -> open(Map.of("folderStructure", Map.of("levels", List.of(1000, 300)))))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("folderStructure.levels");
    }

    @Test
    void aRepeatedChunkReplacesItsFileAndAnEmptiedOneRemovesIt() throws Exception {
        open(Map.of());
        store.describeTable(RUN, vitals(), List.of());
        TickRange chunk = new TickRange(0, 49);
        store.replaceRows(RUN, VITALS, List.of(chunk), rows(chunk, 1));

        store.replaceRows(RUN, VITALS, List.of(chunk), rows(chunk, 2));

        assertThat(chunkFiles()).hasSize(1);
        assertThat(alive(chunkFiles().get(0))).containsOnly(2);

        store.replaceRows(RUN, VITALS, List.of(chunk), List.of());

        assertThat(chunkFiles()).isEmpty();
    }

    @Test
    void aChunkIsHeldToTheEndItsFileNames() throws Exception {
        open(Map.of());
        store.describeTable(RUN, vitals(), List.of());
        TickRange chunk = new TickRange(0, 49);
        store.replaceRows(RUN, VITALS, List.of(chunk), rows(chunk, 1));
        Path written = chunkFiles().get(0);
        Files.move(written, written.resolveSibling("0000000000000000000-0000000000000000099.parquet"));

        assertThatThrownBy(() -> store.replaceRows(RUN, VITALS, List.of(chunk), rows(chunk, 2)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("99");
    }

    @Test
    void theDescriptionsLieInTheTablesDirectoryAndAreReadAfterReopening() throws Exception {
        ManifestEntry card = new ManifestEntry();
        card.id = "vitals_card";
        card.tableId = VITALS;
        card.name = "Vitals";
        open(Map.of()).describeTable(RUN, vitals(), List.of(card));
        store.close();

        AnalyticsCatalog catalog = open(Map.of()).readCatalog(RUN);

        assertThat(tableDirectory().resolve("table.json")).isRegularFile();
        assertThat(catalog.tables()).containsExactly(vitals());
        assertThat(catalog.cards()).extracting(entry -> entry.id).containsExactly("vitals_card");
        assertThat(store.listRunIds()).containsExactly(RUN);
    }

    @Test
    @ExpectLog(level = LogLevel.WARN, messagePattern = "Analytics store 'analytics-store' failed to write table 'vitals' of run '.*")
    void aWriteThatFailsOnItsSecondRangeLeavesTheFirstReplaced() throws Exception {
        // The interface promises each range as a whole, not the ranges of a call together
        open(Map.of());
        store.describeTable(RUN, vitals(), List.of());
        TickRange first = new TickRange(0, 49);
        TickRange second = new TickRange(50, 99);
        store.replaceRows(RUN, VITALS, List.of(first), rows(first, 1));
        // A directory with something in it where the second range's file goes cannot be replaced
        Path blocked = Files.createDirectories(tableDirectory().resolve("000").resolve("000")
            .resolve("0000000000000000050-0000000000000000099.parquet"));
        Files.writeString(blocked.resolve("inside"), "x");
        List<Object[]> both = new ArrayList<>(rows(first, 2));
        both.addAll(rows(second, 2));

        assertThatThrownBy(() -> store.replaceRows(RUN, VITALS, List.of(first, second), both))
            .isInstanceOf(IOException.class);

        assertThat(alive(tableDirectory().resolve("000").resolve("000")
            .resolve("0000000000000000000-0000000000000000049.parquet"))).containsOnly(2);
    }
}
