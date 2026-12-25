package org.evochora.node.processes.http.api.analytics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.evochora.datapipeline.api.analytics.ManifestEntry;
import org.evochora.datapipeline.api.analytics.TableDescription;
import org.evochora.datapipeline.api.analytics.TableKind;
import org.evochora.datapipeline.api.resources.analytics.IAnalyticsDataReader;
import org.evochora.datapipeline.api.resources.database.dto.TickRange;
import org.evochora.datapipeline.resources.analytics.AnalyticsStoreSettings;
import org.evochora.datapipeline.resources.analytics.DuckDbAnalyticsResource;
import org.evochora.datapipeline.utils.RunIds;
import org.evochora.junit.extensions.logging.ExpectLog;
import org.evochora.junit.extensions.logging.LogLevel;
import org.evochora.node.processes.http.JavalinFactory;
import org.evochora.node.spi.ControllerDependencies;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

import io.javalin.Javalin;
import io.javalin.testtools.JavalinTest;

/**
 * Tests the analytics endpoints against an analytics store kept in memory, filled through its
 * writer.
 */
@Tag("unit")
class AnalyticsControllerTest {

    private static final String RUN = "20250202-12000000-run";

    /** A table with one row per recorded tick, every ten ticks, whose births are counted since the row before. */
    private static final TableDescription POP = new TableDescription("pop",
        "The living organisms; it's one row per recorded tick.", TableKind.TIME_SERIES, 10,
        List.of(new TableDescription.Column("tick", "BIGINT", false, "The recorded tick the row describes."),
            new TableDescription.Column("alive", "INTEGER", false, "Organisms alive at the tick."),
            new TableDescription.Column("births", "BIGINT", true, "Births since the recorded tick before.")));

    /** A table of events, one row per death. */
    private static final TableDescription DEATHS = new TableDescription("deaths", "One row per death.",
        TableKind.EVENTS, 10,
        List.of(new TableDescription.Column("tick", "BIGINT", false, "The recorded tick of the death."),
            new TableDescription.Column("organism", "INTEGER", false, "The organism that died.")));

    @TempDir
    Path dir;

    private DuckDbAnalyticsResource store;

    @BeforeEach
    void openStore() {
        store = new DuckDbAnalyticsResource("analytics-store", ConfigFactory.parseMap(
            AnalyticsStoreSettings.duckDb(DuckDbAnalyticsResource.IN_MEMORY, tempDirectory())));
    }

    @AfterEach
    void closeStore() throws Exception {
        store.close();
    }

    @Test
    void theRunsAreListedNewestFirst() throws Exception {
        store.describeTable("20250101-12000000-older", POP, List.of());
        store.describeTable(RUN, POP, List.of());

        JavalinTest.test(app(ConfigFactory.empty()), (server, client) -> {
            JsonArray runs = JsonParser.parseString(client.get("/api/runs").body().string()).getAsJsonArray();
            assertThat(runs).hasSize(2);
            assertThat(runs.get(0).getAsJsonObject().get("runId").getAsString()).isEqualTo(RUN);
            assertThat(runs.get(0).getAsJsonObject().get("label").getAsString()).isEqualTo(RunIds.label(RUN))
                .isEqualTo("run");
            assertThat(runs.get(1).getAsJsonObject().get("runId").getAsString()).isEqualTo("20250101-12000000-older");
        });
    }

    @Test
    void theRunRangeIsTheFirstAndLastTickOfTheRun() throws Exception {
        writePop();

        JavalinTest.test(app(ConfigFactory.empty()), (server, client) -> {
            JsonObject range = JsonParser.parseString(client.get("/api/run-range?runId=" + RUN).body().string())
                .getAsJsonObject();
            assertThat(range.get("tickMin").getAsLong()).isZero();
            assertThat(range.get("tickMax").getAsLong()).isEqualTo(50);

            var unknown = client.get("/api/run-range?runId=20250303-12000000-unknown");
            assertThat(unknown.code()).isEqualTo(404);
            assertThat(unknown.body().string()).isEqualTo("No data found for run: 20250303-12000000-unknown");
        });
    }

    @Test
    void theManifestListsCardsAndTablesWithKindAndTickInterval() throws Exception {
        ManifestEntry card = card("pop", "pop");
        card.name = "Population";
        store.describeTable(RUN, POP, List.of(card));
        store.describeTable(RUN, DEATHS, List.of());

        JavalinTest.test(app(ConfigFactory.empty()), (server, client) -> {
            var response = client.get("/api/manifest?runId=" + RUN);
            assertThat(response.code()).isEqualTo(200);
            JsonObject manifest = JsonParser.parseString(response.body().string()).getAsJsonObject();

            JsonArray metrics = manifest.getAsJsonArray("metrics");
            assertThat(metrics).hasSize(1);
            JsonObject pop = metrics.get(0).getAsJsonObject();
            assertThat(pop.get("name").getAsString()).isEqualTo("Population");

            JsonArray tables = manifest.getAsJsonArray("tables");
            assertThat(tables).hasSize(2);
            JsonObject deaths = tables.get(0).getAsJsonObject();
            assertThat(deaths.get("id").getAsString()).isEqualTo("deaths");
            assertThat(deaths.get("kind").getAsString()).isEqualTo("EVENTS");
            JsonObject table = tables.get(1).getAsJsonObject();
            assertThat(table.get("id").getAsString()).isEqualTo("pop");
            assertThat(table.get("description").getAsString()).startsWith("The living organisms");
            assertThat(table.get("kind").getAsString()).isEqualTo("TIME_SERIES");
            assertThat(table.get("tickInterval").getAsInt()).isEqualTo(10);
            JsonObject births = table.getAsJsonArray("columns").get(2).getAsJsonObject();
            assertThat(births.get("name").getAsString()).isEqualTo("births");
            assertThat(births.get("type").getAsString()).isEqualTo("BIGINT");
            assertThat(births.get("aggregation").getAsString()).isEqualTo("SUM");
            assertThat(births.get("description").getAsString()).isEqualTo("Births since the recorded tick before.");
            assertThat(table.getAsJsonArray("columns").get(1).getAsJsonObject().get("aggregation").getAsString())
                .isEqualTo("SAMPLE");
        });
    }

    @Test
    void theManifestCarriesWhereEachCardStandsFromTheConfiguredPlugins() throws Exception {
        store.describeTable(RUN, POP, List.of(card("age_distribution", "pop"), card("population", "pop")));

        // The plugin names the card population first
        Config settings = ConfigFactory.parseString("""
            plugins.pop { class-name = "P", settings { }
              card { full-width = false, cards = ["population", "age_distribution"] } }
            pages.population { title = "Population", cards = [pop] }
            """);
        JavalinTest.test(app(settings), (server, client) -> {
            JsonArray metrics = JsonParser.parseString(client.get("/api/manifest?runId=" + RUN).body().string())
                .getAsJsonObject().getAsJsonArray("metrics");
            JsonObject first = metrics.get(0).getAsJsonObject();
            JsonObject second = metrics.get(1).getAsJsonObject();

            assertThat(first.get("id").getAsString()).isEqualTo("population");
            assertThat(first.get("group").getAsString()).isEqualTo("Population");
            assertThat(first.get("order").getAsInt()).isZero();
            assertThat(second.get("id").getAsString()).isEqualTo("age_distribution");
            assertThat(second.get("order").getAsInt()).isEqualTo(1);
        });
    }

    @Test
    @ExpectLog(level = LogLevel.WARN, messagePattern = "Run " + RUN + ": the card 'mutation_success' reads the table 'births', which this run holds nothing under and no plugin of this node writes.*")
    void aCardWhoseCompanionTableTheRunDoesNotHoldIsReported() throws Exception {
        ManifestEntry card = card("mutation_success", "pop");
        card.companions = List.of(new ManifestEntry.Companion("births", "q"), new ManifestEntry.Companion("deaths", "q"));
        store.describeTable(RUN, POP, List.of(card));
        // A table without a card of its own is held all the same
        store.describeTable(RUN, DEATHS, List.of());

        JavalinTest.test(app(ConfigFactory.empty()), (server, client) -> {
            assertThat(client.get("/api/manifest?runId=" + RUN).code()).isEqualTo(200);
        });
    }

    @Test
    void theManifestIsServedFromTheCacheWhileItsTimeToLiveLasts() throws Exception {
        store.describeTable(RUN, POP, List.of(card("pop", "pop")));

        JavalinTest.test(app(ConfigFactory.parseMap(Map.of("analytics-manifest-cache-ttl-seconds", 60))), (server, client) -> {
            assertThat(client.get("/api/manifest?runId=" + RUN).body().string()).doesNotContain("\"id\":\"deaths\"");
            store.describeTable(RUN, DEATHS, List.of(card("deaths", "deaths")));
            assertThat(client.get("/api/manifest?runId=" + RUN).body().string()).doesNotContain("\"id\":\"deaths\"");
        });
    }

    @Test
    void aManifestWithoutCardsIsNotCached() throws Exception {
        JavalinTest.test(app(ConfigFactory.parseMap(Map.of("analytics-manifest-cache-ttl-seconds", 60))), (server, client) -> {
            assertThat(client.get("/api/manifest?runId=" + RUN).body().string()).contains("\"metrics\":[]");
            store.describeTable(RUN, POP, List.of(card("pop", "pop")));
            assertThat(client.get("/api/manifest?runId=" + RUN).body().string()).contains("\"id\":\"pop\"");
        });
    }

    @Test
    void parquetWithoutIntervalReturnsEveryRowWithTheDescriptions() throws Exception {
        writePop();

        JavalinTest.test(app(ConfigFactory.empty()), (server, client) -> {
            HttpResponse<byte[]> response = parquet(server.port(), "runId=" + RUN + "&table=pop");
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.headers().firstValue("Content-Type")).hasValue("application/octet-stream");
            assertThat(response.headers().firstValue("X-Row-Count")).hasValue("6");
            Path served = save(response.body());

            assertThat(rows(served)).containsExactly(
                List.of(0L, 5, 0L), List.of(10L, 6, 1L), List.of(20L, 7, 2L),
                List.of(30L, 8, 3L), List.of(40L, 9, 4L), List.of(50L, 10, 5L));
            assertThat(keyValueMetadata(served)).containsExactly(
                Map.entry("description", "The living organisms; it's one row per recorded tick."),
                Map.entry("description.tick", "The recorded tick the row describes."),
                Map.entry("description.alive", "Organisms alive at the tick."),
                Map.entry("description.births", "Births since the recorded tick before."));
        });
    }

    @Test
    void parquetWithIntervalReturnsOneRowPerTickRangeCountedFromTickFrom() throws Exception {
        writePop();

        JavalinTest.test(app(ConfigFactory.empty()), (server, client) -> {
            HttpResponse<byte[]> response = parquet(server.port(), "runId=" + RUN + "&table=pop&tickFrom=10&interval=20");
            assertThat(response.statusCode()).isEqualTo(200);

            // The ranges 10-29, 30-49 and 50-69: alive as at the first row, births summed
            assertThat(rows(save(response.body()))).containsExactly(
                List.of(10L, 6, 3L), List.of(30L, 8, 7L), List.of(50L, 10, 5L));
        });
    }

    @Test
    void anIntervalOnATableOfEventsIsRefused() throws Exception {
        store.describeTable(RUN, DEATHS, List.of());
        store.replaceRows(RUN, "deaths", List.of(new TickRange(0, 59)), List.<Object[]>of(new Object[] {10L, 1}));

        JavalinTest.test(app(ConfigFactory.empty()), (server, client) -> {
            assertThat(client.get("/api/parquet?runId=" + RUN + "&table=deaths&interval=20").code()).isEqualTo(400);
        });
    }

    @Test
    void namesOutsideTheRuleAreRefusedAndWhatTheStoreDoesNotHoldIsNotFound() throws Exception {
        writePop();

        JavalinTest.test(app(ConfigFactory.empty()), (server, client) -> {
            assertThat(client.get("/api/parquet?runId=bad.run&table=pop").code()).isEqualTo(400);
            assertThat(client.get("/api/parquet?runId=" + RUN + "&table=bad.table").code()).isEqualTo(400);
            assertThat(client.get("/api/parquet?runId=" + RUN + "&table=pop&interval=x").code()).isEqualTo(400);
            assertThat(client.get("/api/parquet?runId=20250303-12000000-unknown&table=pop").code()).isEqualTo(404);
            assertThat(client.get("/api/parquet?runId=" + RUN + "&table=unknown").code()).isEqualTo(404);
            assertThat(client.get("/api/parquet?runId=" + RUN + "&table=pop&tickFrom=1000").code()).isEqualTo(404);
        });
    }

    @Test
    void anAnsweredParquetRequestLeavesNoFileInTheStoresTempDirectory() throws Exception {
        writePop();

        JavalinTest.test(app(ConfigFactory.empty()), (server, client) -> {
            assertThat(client.get("/api/parquet?runId=" + RUN + "&table=pop").code()).isEqualTo(200);
            assertThat(client.get("/api/parquet?runId=" + RUN + "&table=pop&tickFrom=1000").code()).isEqualTo(404);
            try (Stream<Path> files = Files.walk(tempDirectory())) {
                assertThat(files.filter(Files::isRegularFile).toList()).isEmpty();
            }
        });
    }

    /** Describes the table {@link #POP} and writes its rows at the ticks 0 to 50. */
    private void writePop() throws Exception {
        store.describeTable(RUN, POP, List.of());
        List<Object[]> rows = new ArrayList<>();
        for (int i = 0; i <= 5; i++) {
            rows.add(new Object[] {i * 10L, 5 + i, (long) i});
        }
        store.replaceRows(RUN, "pop", List.of(new TickRange(0, 59)), rows);
    }

    private static ManifestEntry card(String id, String tableId) {
        ManifestEntry card = new ManifestEntry();
        card.id = id;
        card.tableId = tableId;
        return card;
    }

    @Test
    void aFaultOfTheSettingsNamesTheSetting() {
        assertRejected("", "setting 'analytics-manifest-cache-ttl-seconds' is missing");
        assertRejected("analyticsManifestCacheTtlSeconds = 30", "unknown setting 'analyticsManifestCacheTtlSeconds'. "
            + "Known settings: analytics-manifest-cache-ttl-seconds, page-order, pages, plugins");
        String ttl = "analytics-manifest-cache-ttl-seconds = 30, ";
        assertRejected(ttl + "pages {}, page-order = []", "setting 'plugins' is missing");
        assertRejected(ttl + "plugins {}, page-order = []", "setting 'pages' is missing");
        assertRejected(ttl + "plugins {}, pages {}", "setting 'page-order' is missing");
        assertRejected(ttl + "pages {}, page-order = [], plugins = births",
            "setting 'plugins' must be a block, but was \"births\"");
        assertRejected(ttl + "pages {}, page-order = [], plugins = [births]",
            "setting 'plugins' must be a block, but was a list");
        assertRejected(ttl + "plugins {}, page-order = [births], pages.population { title = P, cards = [] }",
            "setting 'page-order' names 'births', which has no entry under pages. Entries: population");
    }

    private void assertRejected(String settings, String message) {
        ControllerDependencies dependencies = new ControllerDependencies(Map.of(IAnalyticsDataReader.class, store));
        assertThatThrownBy(() -> new AnalyticsController(dependencies, ConfigFactory.parseString(settings)))
            .isExactlyInstanceOf(InvalidConfigurationException.class).hasMessage(message);
    }

    private Path tempDirectory() {
        return dir.resolve("analytics-tmp");
    }

    /**
     * The controller over the store; settings that name no manifest cache lifetime, no plugins, no pages
     * or no order of the pages get a lifetime, no plugin, no page and an empty order.
     */
    private Javalin app(Config settings) {
        ControllerDependencies dependencies = new ControllerDependencies(Map.of(IAnalyticsDataReader.class, store));
        AnalyticsController controller = new AnalyticsController(dependencies,
            settings.withFallback(ConfigFactory.parseString(
                "analytics-manifest-cache-ttl-seconds = 30, plugins {}, pages {}, page-order = []")));
        return JavalinFactory.create(config -> controller.registerRoutes(config.routes, "/api"));
    }

    /**
     * Asks the parquet endpoint; the test client reads a body as text only, which a Parquet file is not.
     */
    private static HttpResponse<byte[]> parquet(int port, String query) throws Exception {
        return HttpClient.newHttpClient().send(
            HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/parquet?" + query)).build(),
            HttpResponse.BodyHandlers.ofByteArray());
    }

    private Path save(byte[] parquet) throws Exception {
        Path file = Files.createTempFile(dir, "served-", ".parquet");
        Files.write(file, parquet);
        return file;
    }

    private static List<List<Object>> rows(Path parquet) throws Exception {
        List<List<Object>> rows = new ArrayList<>();
        try (Connection connection = DriverManager.getConnection("jdbc:duckdb:");
             Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("SELECT tick, alive, births FROM read_parquet('"
                 + parquet.toString().replace("\\", "/") + "')")) {
            while (result.next()) {
                rows.add(List.of(result.getLong(1), result.getInt(2), result.getLong(3)));
            }
        }
        return rows;
    }

    private static Map<String, String> keyValueMetadata(Path parquet) throws Exception {
        Map<String, String> metadata = new LinkedHashMap<>();
        try (Connection connection = DriverManager.getConnection("jdbc:duckdb:");
             Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("SELECT decode(key), decode(value) FROM parquet_kv_metadata('"
                 + parquet.toString().replace("\\", "/") + "')")) {
            while (result.next()) {
                metadata.put(result.getString(1), result.getString(2));
            }
        }
        return metadata;
    }
}
