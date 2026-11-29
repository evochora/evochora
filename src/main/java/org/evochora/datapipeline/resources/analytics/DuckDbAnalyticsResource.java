package org.evochora.datapipeline.resources.analytics;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.duckdb.DuckDBAppender;
import org.duckdb.DuckDBConnection;
import org.evochora.datapipeline.api.analytics.ColumnType;
import org.evochora.datapipeline.api.analytics.ManifestEntry;
import org.evochora.datapipeline.api.analytics.TableDescription;
import org.evochora.datapipeline.api.analytics.TableKind;
import org.evochora.datapipeline.api.memory.IMemoryEstimatable;
import org.evochora.datapipeline.api.memory.MemoryEstimate;
import org.evochora.datapipeline.api.memory.SimulationParameters;
import org.evochora.datapipeline.api.resources.IContextualResource;
import org.evochora.datapipeline.api.resources.IWrappedResource;
import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.api.resources.analytics.AnalyticsCatalog;
import org.evochora.datapipeline.api.resources.analytics.AnalyticsNotFoundException;
import org.evochora.datapipeline.api.resources.analytics.AnalyticsParquet;
import org.evochora.datapipeline.api.resources.analytics.IAnalyticsDataReader;
import org.evochora.datapipeline.api.resources.analytics.IAnalyticsDataWriter;
import org.evochora.datapipeline.api.resources.database.dto.TickRange;
import org.evochora.datapipeline.resources.AbstractResource;
import org.evochora.datapipeline.resources.analytics.wrappers.MonitoredAnalyticsDataWriter;
import org.evochora.datapipeline.utils.monitoring.SlidingWindowPercentiles;
import org.evochora.util.CauseChain;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import com.typesafe.config.Config;
import com.typesafe.config.ConfigException;
import com.typesafe.config.ConfigFactory;

/**
 * An analytics store kept in one DuckDB database, a file or a database in memory.
 * <p>
 * Key features:
 * <ul>
 *   <li><strong>One schema per run</strong>, named by the run id. A run is removed by dropping
 *       its schema.</li>
 *   <li><strong>One data table per described table</strong>, named by the table's id, with the
 *       columns of its {@link TableDescription}. A column's type is stored under its name in
 *       {@link ColumnType}, since DuckDB's names of these types are the same. The data tables
 *       have no primary key and no index.</li>
 *   <li><strong>Three catalog tables per run</strong>: {@value #TABLES_TABLE} holds one row per
 *       table with its id and its {@link TableDescription} as JSON, {@value #CARDS_TABLE} one row
 *       per card with the card's id, the id of the table it draws and its {@link ManifestEntry}
 *       as JSON, and {@value #CHUNKS_TABLE} one row per chunk written to a table, with the
 *       table's id and the first and the last tick of the chunk, keyed by the table and the
 *       first tick. Their names contain a {@code /}, which the id of a plugin's table does not
 *       hold, since a store of files names a directory by that id; and {@link #describeTable}
 *       refuses any of the names as a table id, so a catalog table and a data table never share
 *       a name.</li>
 *   <li><strong>Replacing by tick range</strong>: {@link #replaceRows} writes the rows into a
 *       temporary table of its connection and then, in the same transaction, enters each chunk
 *       into {@value #CHUNKS_TABLE}, deletes what the data table holds for the ranges and inserts
 *       from the temporary table.</li>
 *   <li><strong>Answers as Parquet</strong>: {@link #readParquet} writes its answer with DuckDB's
 *       {@code COPY} into a file under {@code tempDirectory} and hands it out as a stream that
 *       deletes the file when it is closed.</li>
 * </ul>
 * <p>
 * <strong>Rules of the class.</strong> The class uses only what DuckDB also offers on a database
 * reached through its remote protocol:
 * <ul>
 *   <li>a table of the store is always addressed with its schema;</li>
 *   <li>rows reach a table of the store by one {@code INSERT ... SELECT} from a temporary table of
 *       the connection;</li>
 *   <li>no prepared statement with parameters runs against a table of the store; a value in a
 *       statement against a table of the store is a number or a string literal whose single
 *       quotes are doubled, and every identifier is quoted, its double quotes doubled. An
 *       appender fills the temporary table.</li>
 * </ul>
 * <p>
 * <strong>More than the interface promises.</strong> A call of {@link #replaceRows} is one
 * transaction whatever number of ranges it carries: a reader sees all of its ranges replaced or
 * none, and a call that fails leaves none of them replaced.
 * <p>
 * <strong>Names.</strong> DuckDB matches identifiers without regard to upper and lower case, also
 * quoted ones. The store therefore refuses what DuckDB would take for a name it already has: two
 * columns of a table, a table id beside another of the run or beside a catalog table, and a run id
 * beside the schema of another run, whose names differ only in case. The reading methods find a
 * run and a table by their exact names only.
 * <p>
 * <strong>Options.</strong>
 * <ul>
 *   <li>{@code database} (required): the database as DuckDB names it, a file path or
 *       {@value #IN_MEMORY}. The directory of a file is created when it is missing.</li>
 *   <li>{@code memoryLimit} (default {@value #DEFAULT_MEMORY_LIMIT}): a size in the notation of
 *       the configuration, DuckDB's {@code memory_limit}. DuckDB takes this memory outside the
 *       Java heap.</li>
 *   <li>{@code maxConcurrentReads} (default {@value #DEFAULT_MAX_CONCURRENT_READS}): how many
 *       calls of {@link #readParquet} and {@link #tickRange} run at a time; further ones wait.</li>
 *   <li>{@code threads} (default {@value #DEFAULT_THREADS}): DuckDB's {@code threads}.</li>
 *   <li>{@code tempDirectory} (required): where the Parquet file of an answer is written before it
 *       is streamed, and DuckDB's {@code temp_directory}. Created when it is missing. The
 *       directory belongs to this store alone and is not shared with another: when the store
 *       opens, it deletes the answer files a store left in it.</li>
 *   <li>{@code metricsWindowSeconds} (default {@value #DEFAULT_METRICS_WINDOW_SECONDS}): the
 *       length of the sliding window of the latencies.</li>
 * </ul>
 * The memory limit, the threads and the temporary directory are applied to the database as
 * global settings right after it is opened, before the store runs any other statement.
 * <p>
 * <strong>Memory limit and concurrent reads.</strong> Queries that run at the same time share the
 * memory limit. Many of them at once do not get slower under the limit; some of them fail with
 * DuckDB's out-of-memory error. The store therefore lets only {@code maxConcurrentReads} of the
 * reads that scan data tables run at a time, and the two settings are changed together. A read
 * holds its permit while DuckDB computes the answer; reading the returned stream needs none,
 * because the answer stands in a file by then. Writes are not counted: an indexer writes the
 * rows of one commit at a time.
 * <p>
 * <strong>Concurrency.</strong> Every write and every read borrows a connection of its own,
 * duplicated from the one the database was opened with and returned when the call ends; no
 * connection is used by two threads at once. DuckDB runs transactions with optimistic
 * concurrency, and the database orders the writers:
 * <ul>
 *   <li>Two writes of the same chunk meet in {@value #CHUNKS_TABLE}. When the chunk was written
 *       before, both delete its row there and the later one fails at once with a conflict; when
 *       it was not, both insert it and the later one fails at its commit on the primary key.
 *       Writes of different chunks touch different rows and run side by side.</li>
 *   <li>Two descriptions of a run, or a description and a write, can collide in the catalog of the
 *       database, when both create the same schema or table, or one recreates a table the other
 *       writes to.</li>
 *   <li>A transaction that failed on such a conflict is rolled back and run again from its start,
 *       up to {@value #MAX_TRANSACTION_ATTEMPTS} times in all; the next attempt reads the state the
 *       other transaction committed. Conflicts end after a round each, because the transaction
 *       that caused one commits. A transaction that still fails after the last attempt is a
 *       failure of the store.</li>
 *   <li>A conflict is told by DuckDB's message: one that begins with
 *       {@code TransactionContext Error}, which DuckDB reports for write-write conflicts in the
 *       catalog and in rows and for a commit that fails, or with {@code Constraint Error} and
 *       names a primary key. The only primary key of the store is that of
 *       {@value #CHUNKS_TABLE}, and a call enters each of its chunks once, so such a violation
 *       always means another writer of the same chunk.</li>
 *   <li>Reads each run in a transaction of their own and see the store as it was when that
 *       transaction began.</li>
 * </ul>
 * <p>
 * <strong>Errors.</strong> A call that breaks the contract of the interfaces fails with
 * {@link IllegalArgumentException}, {@link IllegalStateException} or
 * {@link AnalyticsNotFoundException}, and nothing is logged or recorded for it. A store that
 * cannot read or write logs a warning, records the error and throws an {@link IOException}; one
 * that cannot open a connection logs and records it as an error. A sum that does not fit the type
 * of its column fails the read with an {@link IOException} as well; it is a property of the rows
 * asked for, not a fault of the store, and is logged at DEBUG only. A call cut off because the
 * store was closed fails with an {@link IOException} that says so, logged at DEBUG only.
 * <p>
 * <strong>Monitoring.</strong> Recording a metric is an atomic counter or an entry in a sliding
 * window. {@link #getMetrics()} reads these and the size of the database file from the file
 * system and runs no statement against DuckDB, so a status request never waits for a write.
 * <p>
 * <strong>Closing.</strong> {@link #close()} closes every connection the store handed out and the
 * one it opened the database with. No {@code CHECKPOINT} is run before: DuckDB checkpoints a
 * database when its last connection closes, which folds the write-ahead log into the file, and a
 * log left behind by a process that was killed is replayed when the file is opened next.
 * <p>
 * <strong>Thread Safety:</strong> Thread-safe. Several threads may write and read at the same
 * time.
 */
public class DuckDbAnalyticsResource extends AbstractResource
        implements IAnalyticsDataWriter, IAnalyticsDataReader, IContextualResource, IMemoryEstimatable, AutoCloseable {

    /** The value of {@code database} that keeps the store in memory. */
    public static final String IN_MEMORY = ":memory:";

    /** DuckDB's memory limit when {@code memoryLimit} is not configured. */
    public static final String DEFAULT_MEMORY_LIMIT = "256MB";

    /** How many reads run at a time when {@code maxConcurrentReads} is not configured. */
    public static final int DEFAULT_MAX_CONCURRENT_READS = 10;

    /** DuckDB's number of threads when {@code threads} is not configured. */
    public static final int DEFAULT_THREADS = 1;

    /** Length of the sliding metric window in seconds when {@code metricsWindowSeconds} is not configured. */
    public static final int DEFAULT_METRICS_WINDOW_SECONDS = 30;

    /** How often a transaction runs in all before a conflict with other transactions fails it. */
    public static final int MAX_TRANSACTION_ATTEMPTS = 10;

    /** The usage type a service binds the store under to write to it. */
    public static final String USAGE_ANALYTICS_WRITE = "analytics-write";

    /** Name of the catalog table that holds one row per table of a run. */
    public static final String TABLES_TABLE = "catalog/tables";

    /** Name of the catalog table that holds one row per card of a run. */
    public static final String CARDS_TABLE = "catalog/cards";

    /** Name of the catalog table that holds one row per chunk written to a table of a run. */
    public static final String CHUNKS_TABLE = "catalog/chunks";

    private static final List<String> CATALOG_TABLES = List.of(TABLES_TABLE, CARDS_TABLE, CHUNKS_TABLE);

    private static final String STAGING_TABLE = "rows_to_write";
    private static final String ANSWER_PREFIX = "answer-";
    private static final String ANSWER_SUFFIX = ".parquet";
    private static final String TICK = "tick";

    private static final Logger log = LoggerFactory.getLogger(DuckDbAnalyticsResource.class);

    private final Gson gson = new Gson();

    private final Path databaseFile;
    private final long memoryLimitBytes;
    private final Path tempDirectory;
    private final Semaphore readPermits;

    private final DuckDBConnection database;
    private final ConcurrentLinkedDeque<DuckDBConnection> idleConnections = new ConcurrentLinkedDeque<>();
    private final Set<DuckDBConnection> openConnections = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean closed = new AtomicBoolean();

    private final AtomicLong rowsWritten = new AtomicLong();
    private final AtomicLong tickRangesReplaced = new AtomicLong();
    private final AtomicLong writes = new AtomicLong();
    private final AtomicLong writeErrors = new AtomicLong();
    private final AtomicLong transactionsRepeated = new AtomicLong();
    private final AtomicLong reads = new AtomicLong();
    private final AtomicLong rowsRead = new AtomicLong();
    private final AtomicLong readErrors = new AtomicLong();
    private final SlidingWindowPercentiles writeLatency;
    private final SlidingWindowPercentiles readLatency;

    /**
     * Opens the database and applies its settings.
     *
     * @param name    The name of the resource in the configuration
     * @param options The options of the resource, as the class describes them
     * @throws IllegalArgumentException if an option is missing or has a value the store cannot use
     * @throws IllegalStateException    if a directory cannot be created, the answer files left in
     *                                  the temporary directory cannot be deleted, or DuckDB cannot
     *                                  open the database
     */
    public DuckDbAnalyticsResource(String name, Config options) {
        super(name, options);

        String target = requiredString(options, "database");
        if (target.contains(";")) {
            throw new IllegalArgumentException("Analytics store '" + name + "': database '" + target
                + "' contains ';', which DuckDB's driver reads as the start of connection options");
        }
        this.memoryLimitBytes = memoryLimit(name, options);
        int threads = positive(name, options, "threads", DEFAULT_THREADS);
        int maxConcurrentReads = positive(name, options, "maxConcurrentReads", DEFAULT_MAX_CONCURRENT_READS);
        int windowSeconds = positive(name, options, "metricsWindowSeconds", DEFAULT_METRICS_WINDOW_SECONDS);
        this.readPermits = new Semaphore(maxConcurrentReads, true);
        this.tempDirectory = Path.of(requiredString(options, "tempDirectory")).toAbsolutePath().normalize();
        createDirectory(name, tempDirectory, "tempDirectory");
        deleteAnswersLeftBehind(name, tempDirectory);

        if (IN_MEMORY.equals(target)) {
            this.databaseFile = null;
        } else {
            this.databaseFile = Path.of(target).toAbsolutePath().normalize();
            createDirectory(name, databaseFile.getParent(), "database");
        }
        this.database = open(name, threads);
        this.writeLatency = new SlidingWindowPercentiles(windowSeconds);
        this.readLatency = new SlidingWindowPercentiles(windowSeconds);
        log.debug("Analytics store '{}' opened {} (memoryLimit={}, maxConcurrentReads={}, threads={}, tempDirectory={})",
            name, databaseFile == null ? IN_MEMORY : databaseFile,
            SimulationParameters.formatBytes(memoryLimitBytes), maxConcurrentReads, threads, tempDirectory);
    }

    private static String requiredString(Config options, String key) {
        if (!options.hasPath(key) || options.getString(key).isBlank()) {
            throw new IllegalArgumentException("Analytics store: option '" + key + "' is required");
        }
        return options.getString(key);
    }

    private static int positive(String name, Config options, String key, int defaultValue) {
        int value = options.hasPath(key) ? options.getInt(key) : defaultValue;
        if (value < 1) {
            throw new IllegalArgumentException("Analytics store '" + name + "': " + key + " must be at least 1, got " + value);
        }
        return value;
    }

    private static long memoryLimit(String name, Config options) {
        long bytes;
        try {
            bytes = options.withFallback(ConfigFactory.parseMap(Map.of("memoryLimit", DEFAULT_MEMORY_LIMIT)))
                .getBytes("memoryLimit");
        } catch (ConfigException.BadValue | ConfigException.WrongType e) {
            throw new IllegalArgumentException("Analytics store '" + name + "': memoryLimit must be a size such as "
                + DEFAULT_MEMORY_LIMIT + ": " + e.getMessage(), e);
        }
        if (bytes < 1) {
            throw new IllegalArgumentException("Analytics store '" + name + "': memoryLimit must be greater than zero");
        }
        return bytes;
    }

    private static void createDirectory(String name, Path directory, String option) {
        try {
            Files.createDirectories(directory);
        } catch (IOException e) {
            String message = String.format("Analytics store '%s' cannot create the directory %s of %s: %s",
                name, directory, option, CauseChain.messages(e));
            log.error(message);
            throw new IllegalStateException(message, e);
        }
    }

    /**
     * Deletes the answer files a store left in the temporary directory when it stopped without
     * closing them. Only files named as this class names an answer are deleted; DuckDB's own files
     * in the directory are DuckDB's.
     */
    private static void deleteAnswersLeftBehind(String name, Path directory) {
        try (DirectoryStream<Path> answers = Files.newDirectoryStream(directory, ANSWER_PREFIX + "*" + ANSWER_SUFFIX)) {
            for (Path answer : answers) {
                Files.deleteIfExists(answer);
                log.debug("Analytics store '{}' deleted the answer {} left behind", name, answer);
            }
        } catch (IOException e) {
            String message = String.format("Analytics store '%s' cannot delete the answers left in %s: %s",
                name, directory, CauseChain.messages(e));
            log.error(message);
            throw new IllegalStateException(message, e);
        }
    }

    private DuckDBConnection open(String name, int threads) {
        String url = "jdbc:duckdb:" + (databaseFile == null ? IN_MEMORY : databaseFile.toString());
        DuckDBConnection connection = null;
        try {
            connection = (DuckDBConnection) DriverManager.getConnection(url);
            try (Statement statement = connection.createStatement()) {
                statement.execute("SET GLOBAL memory_limit = " + literal(memoryLimitBytes + "B"));
                statement.execute("SET GLOBAL threads = " + threads);
                statement.execute("SET GLOBAL temp_directory = " + literal(sqlPath(tempDirectory)));
            }
            return connection;
        } catch (SQLException e) {
            if (connection != null) {
                closeQuietly(connection);
            }
            String message = String.format("Analytics store '%s' cannot open the database %s: %s",
                name, databaseFile == null ? IN_MEMORY : databaseFile, CauseChain.messages(e));
            log.error(message);
            throw new IllegalStateException(message, e);
        }
    }

    // ---------------------------------------------------------------- writing

    /**
     * {@inheritDoc}
     * <p>
     * Besides the refusals of the interface, a table is refused with an
     * {@link IllegalArgumentException} whose id is empty or differs only in case from the name of
     * a catalog table, or whose run id differs only in case from that of a run the store holds.
     * <p>
     * The schema of the run, its catalog tables and the data table are created when missing. A
     * data table that holds no row and whose structure differs from the given one is created again
     * with the given one. The description of the table and the set of its cards are replaced, all
     * in one transaction.
     */
    @Override
    public void describeTable(String runId, TableDescription table, List<ManifestEntry> cards) throws IOException {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(table, "table");
        Objects.requireNonNull(cards, "cards");
        validateDescription(table);
        String tableJson = gson.toJson(table);
        List<String> cardJson = new ArrayList<>(cards.size());
        for (ManifestEntry card : cards) {
            Objects.requireNonNull(card, "card");
            if (card.id == null) {
                throw new IllegalArgumentException("A card of table '" + table.id() + "' has no id");
            }
            cardJson.add(gson.toJson(card));
        }

        try {
            retrying("describe", runId, table.id(), connection -> {
                writeDescription(connection, runId, table, tableJson, cards, cardJson);
                return null;
            });
        } catch (SQLException e) {
            throw failure("DESCRIBE_FAILED", "describe", runId, table.id(), e, writeErrors);
        }
        log.debug("Analytics store '{}' described table '{}' of run '{}' with {} card(s)",
            resourceName, table.id(), runId, cards.size());
    }

    private static void validateDescription(TableDescription table) {
        String id = table.id();
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("A table needs an id");
        }
        for (String catalogTable : CATALOG_TABLES) {
            if (catalogTable.equalsIgnoreCase(id)) {
                throw new IllegalArgumentException("'" + id + "' is the name of a catalog table of the store");
            }
        }
        if (table.kind() == null) {
            throw new IllegalArgumentException("Table '" + id + "' has no kind");
        }
        if (table.description() == null || table.description().isBlank()) {
            throw new IllegalArgumentException("Table '" + id + "' has no description");
        }
        List<TableDescription.Column> columns = table.columns();
        if (columns == null || columns.isEmpty()) {
            throw new IllegalArgumentException("Table '" + id + "' has no column");
        }
        TableDescription.Column first = columns.get(0);
        if (!TICK.equals(first.name()) || !ColumnType.BIGINT.getSqlType().equals(first.type())) {
            throw new IllegalArgumentException("The first column of table '" + id + "' must be "
                + TICK + " " + ColumnType.BIGINT.getSqlType() + ", got " + first.name() + " " + first.type());
        }
        Set<String> names = new HashSet<>();
        for (TableDescription.Column column : columns) {
            String name = column.name();
            if (name == null || name.isEmpty()) {
                throw new IllegalArgumentException("A column of table '" + id + "' has no name");
            }
            if (!names.add(name.toLowerCase(Locale.ROOT))) {
                throw new IllegalArgumentException("Table '" + id + "' has the column '" + name
                    + "' twice; names that differ only in case are the same name");
            }
            if (column.description() == null || column.description().isBlank()) {
                throw new IllegalArgumentException("Column '" + name + "' of table '" + id + "' has no description");
            }
            ColumnType type = ColumnType.named(column.type()).orElseThrow(() -> new IllegalArgumentException(
                "Column '" + name + "' of table '" + id + "' has the type " + column.type()
                    + ", which is no type of " + ColumnType.class.getSimpleName()));
            if (column.summed() && !type.isIntegral()) {
                throw new IllegalArgumentException("Column '" + name + "' of table '" + id + "' is summed but of type "
                    + type.getSqlType() + "; only whole numbers are summed");
            }
            if (column.summed() && table.kind() == TableKind.EVENTS) {
                throw new IllegalArgumentException("Column '" + name + "' of table '" + id + "' is summed in a table of kind "
                    + TableKind.EVENTS);
            }
        }
    }

    private void writeDescription(Connection connection, String runId, TableDescription table, String tableJson,
                                  List<ManifestEntry> cards, List<String> cardJson) throws SQLException {
        String tables = qualified(runId, TABLES_TABLE);
        String cardsTable = qualified(runId, CARDS_TABLE);
        String data = qualified(runId, table.id());
        String id = literal(table.id());
        try (Statement statement = connection.createStatement()) {
            String otherRun = firstString(statement, "SELECT schema_name FROM information_schema.schemata"
                + " WHERE catalog_name = current_database() AND lower(schema_name) = lower(" + literal(runId) + ")"
                + " AND schema_name <> " + literal(runId));
            if (otherRun != null) {
                throw new IllegalArgumentException("Run id '" + runId + "' differs only in case from the run '"
                    + otherRun + "' the store holds");
            }
            statement.execute("CREATE SCHEMA IF NOT EXISTS " + identifier(runId));
            statement.execute("CREATE TABLE IF NOT EXISTS " + tables + " (table_id VARCHAR, description VARCHAR)");
            statement.execute("CREATE TABLE IF NOT EXISTS " + cardsTable
                + " (card_id VARCHAR, table_id VARCHAR, entry VARCHAR)");
            statement.execute("CREATE TABLE IF NOT EXISTS " + qualified(runId, CHUNKS_TABLE)
                + " (table_id VARCHAR, first_tick BIGINT, last_tick BIGINT, PRIMARY KEY (table_id, first_tick))");

            String otherTable = firstString(statement, "SELECT table_id FROM " + tables
                + " WHERE lower(table_id) = lower(" + id + ") AND table_id <> " + id);
            if (otherTable != null) {
                throw new IllegalArgumentException("Table id '" + table.id() + "' differs only in case from the table '"
                    + otherTable + "' of run '" + runId + "'");
            }

            Optional<TableDescription> existing = selectDescription(statement, runId, table.id());
            if (existing.isPresent() && !structureOf(existing.get()).equals(structureOf(table))) {
                if (holdsRows(statement, data)) {
                    throw new IllegalStateException("Table '" + table.id() + "' of run '" + runId
                        + "' holds rows and cannot take another structure: " + difference(existing.get(), table));
                }
                statement.execute("DROP TABLE " + data);
                statement.execute("CREATE TABLE " + data + " " + columnDefinitions(table));
            } else {
                statement.execute("CREATE TABLE IF NOT EXISTS " + data + " " + columnDefinitions(table));
            }

            statement.execute("DELETE FROM " + tables + " WHERE table_id = " + id);
            statement.execute("INSERT INTO " + tables + " VALUES (" + id + ", " + literal(tableJson) + ")");
            statement.execute("DELETE FROM " + cardsTable + " WHERE table_id = " + id);
            if (!cards.isEmpty()) {
                StringBuilder insert = new StringBuilder("INSERT INTO ").append(cardsTable).append(" VALUES ");
                for (int i = 0; i < cards.size(); i++) {
                    if (i > 0) {
                        insert.append(", ");
                    }
                    insert.append('(').append(literal(cards.get(i).id)).append(", ").append(id).append(", ")
                        .append(literal(cardJson.get(i))).append(')');
                }
                statement.execute(insert.toString());
            }
        }
    }

    private static String firstString(Statement statement, String query) throws SQLException {
        try (ResultSet result = statement.executeQuery(query)) {
            return result.next() ? result.getString(1) : null;
        }
    }

    private static boolean holdsRows(Statement statement, String table) throws SQLException {
        try (ResultSet result = statement.executeQuery("SELECT EXISTS (SELECT 1 FROM " + table + ")")) {
            result.next();
            return result.getBoolean(1);
        }
    }

    /**
     * The structure of a table, what the store holds its rows to: the name and the type of each
     * column, in their order.
     */
    private static List<String> structureOf(TableDescription table) {
        List<String> columns = new ArrayList<>(table.columns().size());
        for (TableDescription.Column column : table.columns()) {
            columns.add(column.name() + " " + column.type());
        }
        return columns;
    }

    /**
     * Says how the structure of a new description differs from the one a table holds rows under.
     */
    private static String difference(TableDescription held, TableDescription given) {
        List<String> before = structureOf(held);
        List<String> after = structureOf(given);
        List<String> differences = new ArrayList<>();
        for (int i = 0; i < Math.max(before.size(), after.size()); i++) {
            String was = i < before.size() ? before.get(i) : null;
            String is = i < after.size() ? after.get(i) : null;
            if (was == null) {
                differences.add("column " + (i + 1) + " '" + is + "' is new");
            } else if (is == null) {
                differences.add("column " + (i + 1) + " '" + was + "' is missing");
            } else if (!was.equals(is)) {
                differences.add("column " + (i + 1) + " is '" + was + "', the new description makes it '" + is + "'");
            }
        }
        return String.join("; ", differences);
    }

    private static String columnDefinitions(TableDescription table) {
        StringBuilder definitions = new StringBuilder("(");
        List<TableDescription.Column> columns = table.columns();
        for (int i = 0; i < columns.size(); i++) {
            if (i > 0) {
                definitions.append(", ");
            }
            definitions.append(identifier(columns.get(i).name())).append(' ').append(columns.get(i).type());
        }
        return definitions.append(')').toString();
    }

    /**
     * {@inheritDoc}
     * <p>
     * The call is one transaction: a reader sees all of its ranges replaced or none, and a call
     * that fails leaves none of them replaced. Two ranges of one call that begin at the same tick
     * and end at different ticks are refused like a range that ends elsewhere than before.
     */
    @Override
    public void replaceRows(String runId, String tableId, List<TickRange> tickRanges, List<Object[]> rows)
            throws IOException {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(tableId, "tableId");
        Objects.requireNonNull(tickRanges, "tickRanges");
        Objects.requireNonNull(rows, "rows");
        if (tickRanges.isEmpty()) {
            throw new IllegalArgumentException("Rows of table '" + tableId + "' are written with at least one tick range");
        }
        List<TickRange> chunks = distinctChunks(tableId, tickRanges);
        long start = System.nanoTime();
        try {
            retrying("write", runId, tableId, connection -> {
                TableDescription table = selectDescription(connection, runId, tableId)
                    .orElseThrow(() -> new NotFound(notFound(runId, tableId)));
                validateRows(table, tickRanges, rows);
                if (!rows.isEmpty()) {
                    stage(connection, table, rows);
                }
                replace(connection, runId, table, chunks, !rows.isEmpty());
                return null;
            });
        } catch (SQLException e) {
            throw failure("WRITE_FAILED", "write", runId, tableId, e, writeErrors);
        }
        writes.incrementAndGet();
        rowsWritten.addAndGet(rows.size());
        tickRangesReplaced.addAndGet(chunks.size());
        writeLatency.record(System.nanoTime() - start);
    }

    /**
     * Returns the ranges of a call with each range once, refusing two that begin at the same tick
     * and end at different ticks.
     */
    private static List<TickRange> distinctChunks(String tableId, List<TickRange> tickRanges) {
        Map<Long, TickRange> byFirstTick = new LinkedHashMap<>();
        for (TickRange range : tickRanges) {
            Objects.requireNonNull(range, "tickRange");
            TickRange other = byFirstTick.putIfAbsent(range.minTick(), range);
            if (other != null && other.maxTick() != range.maxTick()) {
                throw new IllegalArgumentException("Two tick ranges of a write to table '" + tableId + "' begin at tick "
                    + range.minTick() + " and end at " + other.maxTick() + " and " + range.maxTick());
            }
        }
        return new ArrayList<>(byFirstTick.values());
    }

    private static void validateRows(TableDescription table, List<TickRange> tickRanges, List<Object[]> rows) {
        List<TableDescription.Column> columns = table.columns();
        for (int r = 0; r < rows.size(); r++) {
            Object[] row = rows.get(r);
            if (row == null || row.length != columns.size()) {
                throw new IllegalArgumentException("Row " + r + " of table '" + table.id() + "' has "
                    + (row == null ? "no" : String.valueOf(row.length)) + " values, the table has "
                    + columns.size() + " columns");
            }
            for (int c = 0; c < row.length; c++) {
                Object value = row[c];
                Class<?> expected = typeOf(columns.get(c)).getJavaType();
                if (value != null && value.getClass() != expected) {
                    throw new IllegalArgumentException("Row " + r + " of table '" + table.id() + "': column '"
                        + columns.get(c).name() + "' of type " + columns.get(c).type() + " takes a "
                        + expected.getSimpleName() + ", got a " + value.getClass().getSimpleName());
                }
            }
            if (row[0] == null) {
                throw new IllegalArgumentException("Row " + r + " of table '" + table.id() + "' has no tick");
            }
            long tick = (Long) row[0];
            if (!liesInOne(tick, tickRanges)) {
                throw new IllegalArgumentException("Row " + r + " of table '" + table.id() + "' has the tick "
                    + tick + ", which lies in none of the tick ranges " + tickRanges);
            }
        }
    }

    private static ColumnType typeOf(TableDescription.Column column) {
        return ColumnType.named(column.type()).orElseThrow(() -> new IllegalStateException(
            "Column '" + column.name() + "' was stored with the type " + column.type() + ", which is no type of "
                + ColumnType.class.getSimpleName()));
    }

    private static boolean liesInOne(long tick, List<TickRange> tickRanges) {
        for (TickRange range : tickRanges) {
            if (tick >= range.minTick() && tick <= range.maxTick()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Writes the rows into the temporary table of the connection, created with the table's columns
     * in the running transaction.
     */
    private static void stage(DuckDBConnection connection, TableDescription table, List<Object[]> rows)
            throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE OR REPLACE TEMP TABLE " + identifier(STAGING_TABLE) + " "
                + columnDefinitions(table));
        }
        List<TableDescription.Column> columns = table.columns();
        try (DuckDBAppender appender = connection.createAppender("temp", "main", STAGING_TABLE)) {
            for (Object[] row : rows) {
                appender.beginRow();
                for (int c = 0; c < row.length; c++) {
                    append(appender, typeOf(columns.get(c)), row[c]);
                }
                appender.endRow();
            }
            appender.flush();
        }
    }

    private static void append(DuckDBAppender appender, ColumnType type, Object value) throws SQLException {
        if (value == null) {
            appender.appendNull();
            return;
        }
        switch (type) {
            case BIGINT -> appender.append((long) (Long) value);
            case INTEGER -> appender.append((int) (Integer) value);
            case DOUBLE -> appender.append((double) (Double) value);
            case VARCHAR -> appender.append((String) value);
            case BOOLEAN -> appender.append((boolean) (Boolean) value);
        }
    }

    /**
     * Enters the chunks into {@value #CHUNKS_TABLE}, deletes the rows of their ranges and inserts
     * the staged rows, all in the running transaction.
     */
    private static void replace(Connection connection, String runId, TableDescription table,
                                List<TickRange> chunks, boolean insert) throws SQLException {
        String data = qualified(runId, table.id());
        String chunksTable = qualified(runId, CHUNKS_TABLE);
        String id = literal(table.id());
        StringBuilder delete = new StringBuilder("DELETE FROM ").append(data).append(" WHERE ");
        try (Statement statement = connection.createStatement()) {
            for (int i = 0; i < chunks.size(); i++) {
                TickRange chunk = chunks.get(i);
                String key = " WHERE table_id = " + id + " AND first_tick = " + chunk.minTick();
                try (ResultSet result = statement.executeQuery("SELECT last_tick FROM " + chunksTable + key)) {
                    if (result.next()) {
                        long lastTick = result.getLong(1);
                        if (lastTick != chunk.maxTick()) {
                            throw new IllegalArgumentException("The chunk of table '" + table.id() + "' that begins at tick "
                                + chunk.minTick() + " was written with the last tick " + lastTick + ", not "
                                + chunk.maxTick());
                        }
                    }
                }
                // Deleting the row of a chunk written before and inserting it again makes two
                // writers of the chunk meet on this row, whether it was there or not
                statement.execute("DELETE FROM " + chunksTable + key);
                statement.execute("INSERT INTO " + chunksTable + " VALUES (" + id + ", " + chunk.minTick() + ", "
                    + chunk.maxTick() + ")");
                if (i > 0) {
                    delete.append(" OR ");
                }
                delete.append('(').append(identifier(TICK)).append(" BETWEEN ").append(chunk.minTick())
                    .append(" AND ").append(chunk.maxTick()).append(')');
            }
            statement.execute(delete.toString());
            if (insert) {
                String columns = columnList(table, null);
                statement.execute("INSERT INTO " + data + " (" + columns + ") SELECT " + columns + " FROM "
                    + stagingTable() + " ORDER BY " + identifier(TICK));
                statement.execute("DROP TABLE " + stagingTable());
            }
        }
    }

    private static String stagingTable() {
        return identifier("temp") + "." + identifier("main") + "." + identifier(STAGING_TABLE);
    }

    // ---------------------------------------------------------------- reading

    /**
     * {@inheritDoc}
     * <p>
     * Not counted among the concurrent reads: it reads the catalog of the database only.
     */
    @Override
    public List<String> listRunIds() throws IOException {
        try {
            return retrying("list the runs", null, null, connection -> {
                try (Statement statement = connection.createStatement();
                     ResultSet result = statement.executeQuery("SELECT table_schema FROM information_schema.tables"
                         + " WHERE table_catalog = current_database() AND table_name = " + literal(TABLES_TABLE)
                         + " ORDER BY table_schema DESC")) {
                    List<String> runs = new ArrayList<>();
                    while (result.next()) {
                        runs.add(result.getString(1));
                    }
                    return runs;
                }
            });
        } catch (SQLException e) {
            throw failure("READ_FAILED", "list the runs", null, null, e, readErrors);
        }
    }

    /**
     * {@inheritDoc}
     * <p>
     * Not counted among the concurrent reads: it reads the small catalog tables of the run only.
     */
    @Override
    public AnalyticsCatalog readCatalog(String runId) throws IOException {
        Objects.requireNonNull(runId, "runId");
        try {
            return retrying("read the catalog", runId, null, connection -> {
                try (Statement statement = connection.createStatement()) {
                    if (!runExists(statement, runId)) {
                        return new AnalyticsCatalog(List.of(), List.of());
                    }
                    List<TableDescription> tables = new ArrayList<>();
                    try (ResultSet result = statement.executeQuery("SELECT description FROM "
                            + qualified(runId, TABLES_TABLE) + " ORDER BY table_id")) {
                        while (result.next()) {
                            tables.add(parse(result.getString(1), TableDescription.class, runId));
                        }
                    }
                    List<ManifestEntry> cards = new ArrayList<>();
                    try (ResultSet result = statement.executeQuery("SELECT entry FROM "
                            + qualified(runId, CARDS_TABLE) + " ORDER BY card_id")) {
                        while (result.next()) {
                            cards.add(parse(result.getString(1), ManifestEntry.class, runId));
                        }
                    }
                    return new AnalyticsCatalog(tables, cards);
                }
            });
        } catch (SQLException e) {
            throw failure("READ_FAILED", "read the catalog", runId, null, e, readErrors);
        }
    }

    /**
     * {@inheritDoc}
     * <p>
     * Counted among the concurrent reads, since it reads every data table of the run.
     */
    @Override
    public Optional<TickRange> tickRange(String runId) throws IOException {
        Objects.requireNonNull(runId, "runId");
        acquireReadPermit("read the tick range of run '" + runId + "'");
        try {
            return retrying("read the tick range", runId, null, connection -> {
                try (Statement statement = connection.createStatement()) {
                    if (!runExists(statement, runId)) {
                        return Optional.<TickRange>empty();
                    }
                    List<String> tableIds = new ArrayList<>();
                    try (ResultSet result = statement.executeQuery("SELECT table_id FROM "
                            + qualified(runId, TABLES_TABLE))) {
                        while (result.next()) {
                            tableIds.add(result.getString(1));
                        }
                    }
                    if (tableIds.isEmpty()) {
                        return Optional.<TickRange>empty();
                    }
                    StringBuilder union = new StringBuilder();
                    for (String tableId : tableIds) {
                        if (union.length() > 0) {
                            union.append(" UNION ALL ");
                        }
                        union.append("SELECT min(").append(identifier(TICK)).append(") AS lo, max(")
                            .append(identifier(TICK)).append(") AS hi FROM ").append(qualified(runId, tableId));
                    }
                    try (ResultSet result = statement.executeQuery("SELECT min(lo), max(hi) FROM (" + union + ")")) {
                        result.next();
                        long first = result.getLong(1);
                        if (result.wasNull()) {
                            return Optional.<TickRange>empty();
                        }
                        return Optional.of(new TickRange(first, result.getLong(2)));
                    }
                }
            });
        } catch (SQLException e) {
            throw failure("READ_FAILED", "read the tick range", runId, null, e, readErrors);
        } finally {
            readPermits.release();
        }
    }

    /**
     * {@inheritDoc}
     * <p>
     * Counted among the concurrent reads. The call holds its permit until the answer stands in its
     * file; reading and closing the returned stream needs none.
     */
    @Override
    public AnalyticsParquet readParquet(String runId, String tableId, Long tickFrom, Long tickTo, Long tickInterval)
            throws IOException {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(tableId, "tableId");
        if ((tickFrom != null && tickFrom < 0) || (tickTo != null && tickTo < 0)) {
            throw new IllegalArgumentException("A tick bound is not negative, got from " + tickFrom + " to " + tickTo);
        }
        if (tickInterval != null && tickInterval < 1) {
            throw new IllegalArgumentException("A tick interval is at least 1, got " + tickInterval);
        }
        long start = System.nanoTime();
        Path file = tempDirectory.resolve(ANSWER_PREFIX + UUID.randomUUID() + ANSWER_SUFFIX);
        long rowCount;
        acquireReadPermit("read table '" + tableId + "' of run '" + runId + "'");
        try {
            rowCount = retrying("read", runId, tableId, connection -> {
                TableDescription table = selectDescription(connection, runId, tableId)
                    .orElseThrow(() -> new NotFound(notFound(runId, tableId)));
                if (tickInterval != null && table.kind() == TableKind.EVENTS) {
                    throw new IllegalArgumentException("Table '" + tableId + "' is a list of "
                        + TableKind.EVENTS + " and is read without a tick interval");
                }
                try (Statement statement = connection.createStatement()) {
                    statement.execute("COPY (" + answerQuery(runId, table, tickFrom, tickTo, tickInterval) + ") TO "
                        + literal(sqlPath(file)) + " (FORMAT PARQUET, CODEC 'ZSTD'"
                        + keyValueMetadataOption(table) + ")");
                    return statement.getLargeUpdateCount();
                }
            });
        } catch (SQLException e) {
            deleteQuietly(file);
            if (isConversionError(e) && !closed.get()) {
                readErrors.incrementAndGet();
                log.debug("Analytics store '{}' cannot answer table '{}' of run '{}' at interval {}: {}",
                    resourceName, tableId, runId, tickInterval, CauseChain.messages(e));
                throw new IOException("A sum of table '" + tableId + "' of run '" + runId
                    + "' does not fit the type of its column: " + CauseChain.messages(e), e);
            }
            throw failure("READ_FAILED", "read", runId, tableId, e, readErrors);
        } catch (IOException | RuntimeException e) {
            deleteQuietly(file);
            throw e;
        } finally {
            readPermits.release();
        }
        InputStream content;
        try {
            content = Files.newInputStream(file);
        } catch (IOException e) {
            deleteQuietly(file);
            readErrors.incrementAndGet();
            String message = String.format("Analytics store '%s' cannot open the answer %s for table '%s' of run '%s': %s",
                resourceName, file, tableId, runId, CauseChain.messages(e));
            log.warn(message);
            recordError("READ_FAILED", "Failed to read", message);
            throw new IOException(message, e);
        }
        reads.incrementAndGet();
        rowsRead.addAndGet(rowCount);
        readLatency.record(System.nanoTime() - start);
        return new AnalyticsParquet(rowCount, new DeletingInputStream(content, file));
    }

    private void acquireReadPermit(String what) throws InterruptedIOException {
        try {
            readPermits.acquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.debug("Analytics store '{}' interrupted while waiting to {}", resourceName, what);
            throw new InterruptedIOException("Interrupted while waiting to " + what);
        }
    }

    /**
     * Builds the query that selects the answer of {@link #readParquet}, ordered by tick.
     */
    private static String answerQuery(String runId, TableDescription table, Long tickFrom, Long tickTo,
                                      Long tickInterval) {
        String data = qualified(runId, table.id()) + " AS " + identifier("r");
        String tick = identifier("r") + "." + identifier(TICK);
        String filter = tickBounds(tick, tickFrom, tickTo);
        if (tickInterval == null) {
            return "SELECT " + columnList(table, "r") + " FROM " + data + filter + " ORDER BY " + tick;
        }
        long interval = tickInterval;
        // The ranges are counted from the lower bound of the request, so that every range of an
        // answer covers the same number of ticks whatever stretch is asked for
        long first = tickFrom != null ? tickFrom : 0L;
        String range = rangeOf(tick, first, interval);
        StringBuilder select = new StringBuilder("SELECT ").append(first).append(" + ").append(range).append(" * ")
            .append(interval).append(" AS ").append(identifier(TICK));
        List<TableDescription.Column> columns = table.columns();
        boolean summed = columns.stream().anyMatch(TableDescription.Column::summed);
        for (TableDescription.Column column : columns.subList(1, columns.size())) {
            String value = identifier("r") + "." + identifier(column.name());
            select.append(", ");
            if (!summed) {
                select.append(value);
            } else if (column.summed()) {
                select.append("CAST(sum(").append(value).append(") AS ").append(column.type()).append(')');
            } else {
                select.append("first(").append(value).append(" ORDER BY ").append(tick).append(')');
            }
            select.append(" AS ").append(identifier(column.name()));
        }
        if (summed) {
            // One row per recorded tick: each range becomes one row of samples and sums
            return select + " FROM " + data + filter + " GROUP BY " + range + " ORDER BY 1";
        }
        // Without a sum a recorded tick can have several rows, and the range keeps all rows of its
        // first recorded tick
        String inner = qualified(runId, table.id()) + " AS " + identifier("f");
        String innerTick = identifier("f") + "." + identifier(TICK);
        String innerFilter = tickBounds(innerTick, tickFrom, tickTo);
        return select + " FROM " + data + (filter.isEmpty() ? " WHERE " : filter + " AND ") + tick
            + " IN (SELECT min(" + innerTick + ") FROM " + inner + innerFilter + " GROUP BY "
            + rangeOf(innerTick, first, interval) + ") ORDER BY 1";
    }

    /**
     * Builds the expression that numbers the tick range a tick falls into.
     *
     * @param tick     The expression of the tick
     * @param first    The tick the ranges are counted from
     * @param interval The number of ticks a range covers
     * @return The expression, zero for the range that begins at {@code first}
     */
    private static String rangeOf(String tick, long first, long interval) {
        return "((" + tick + " - " + first + ") // " + interval + ")";
    }

    /**
     * Builds the condition that keeps the rows between the two ticks.
     *
     * @return {@code " WHERE "} with the condition, or an empty text when neither tick is given
     */
    private static String tickBounds(String tick, Long tickFrom, Long tickTo) {
        StringBuilder where = new StringBuilder();
        if (tickFrom != null) {
            where.append(tick).append(" >= ").append(tickFrom.longValue());
        }
        if (tickTo != null) {
            if (where.length() > 0) {
                where.append(" AND ");
            }
            where.append(tick).append(" <= ").append(tickTo.longValue());
        }
        return where.length() > 0 ? " WHERE " + where : "";
    }

    private static String columnList(TableDescription table, String alias) {
        StringBuilder list = new StringBuilder();
        for (TableDescription.Column column : table.columns()) {
            if (list.length() > 0) {
                list.append(", ");
            }
            if (alias != null) {
                list.append(identifier(alias)).append('.');
            }
            list.append(identifier(column.name()));
        }
        return list.toString();
    }

    /**
     * Builds the {@code COPY} option that writes the table's descriptions into the Parquet file.
     */
    private static String keyValueMetadataOption(TableDescription table) {
        StringBuilder option = new StringBuilder(", KV_METADATA {");
        boolean first = true;
        for (Map.Entry<String, String> entry : table.asKeyValueMetadata().entrySet()) {
            if (!first) {
                option.append(", ");
            }
            first = false;
            option.append(literal(entry.getKey())).append(": ").append(literal(entry.getValue()));
        }
        return option.append('}').toString();
    }

    private static boolean isConversionError(SQLException e) {
        return e.getMessage() != null && e.getMessage().startsWith("Conversion Error");
    }

    // ---------------------------------------------------------------- descriptions

    private Optional<TableDescription> selectDescription(Connection connection, String runId, String tableId)
            throws SQLException {
        try (Statement statement = connection.createStatement()) {
            if (!runExists(statement, runId)) {
                return Optional.empty();
            }
            return selectDescription(statement, runId, tableId);
        }
    }

    private Optional<TableDescription> selectDescription(Statement statement, String runId, String tableId)
            throws SQLException {
        try (ResultSet result = statement.executeQuery("SELECT description FROM " + qualified(runId, TABLES_TABLE)
                + " WHERE table_id = " + literal(tableId))) {
            return result.next()
                ? Optional.of(parse(result.getString(1), TableDescription.class, runId))
                : Optional.empty();
        }
    }

    private static boolean runExists(Statement statement, String runId) throws SQLException {
        try (ResultSet result = statement.executeQuery("SELECT count(*) FROM information_schema.tables"
                + " WHERE table_catalog = current_database() AND table_schema = " + literal(runId)
                + " AND table_name = " + literal(TABLES_TABLE))) {
            result.next();
            return result.getLong(1) > 0;
        }
    }

    private <T> T parse(String json, Class<T> type, String runId) throws SQLException {
        try {
            T value = gson.fromJson(json, type);
            if (value == null) {
                throw new SQLException("an empty " + type.getSimpleName() + " stands among the descriptions of run '"
                    + runId + "'");
            }
            return value;
        } catch (JsonParseException e) {
            throw new SQLException("a " + type.getSimpleName() + " among the descriptions of run '" + runId
                + "' cannot be read: " + e.getMessage(), e);
        }
    }

    private AnalyticsNotFoundException notFound(String runId, String tableId) {
        return new AnalyticsNotFoundException("Analytics store '" + resourceName + "' holds no table '" + tableId
            + "' for run '" + runId + "'");
    }

    // ---------------------------------------------------------------- transactions and connections

    /**
     * Work done inside a transaction, on the connection the transaction runs on.
     *
     * @param <T> What the work returns
     */
    @FunctionalInterface
    private interface TransactionWork<T> {
        T run(DuckDBConnection connection) throws SQLException;
    }

    /**
     * Carries an {@link AnalyticsNotFoundException} out of a {@link TransactionWork}, which may
     * throw no checked exception but {@link SQLException}.
     */
    private static final class NotFound extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final transient AnalyticsNotFoundException exception;

        NotFound(AnalyticsNotFoundException exception) {
            super(exception.getMessage(), null, false, false);
            this.exception = exception;
        }
    }

    /**
     * Runs the work in a transaction on a borrowed connection, and runs it again on another when
     * the transaction failed on a conflict with another transaction, up to
     * {@link #MAX_TRANSACTION_ATTEMPTS} times in all.
     *
     * @throws SQLException the failure of the last attempt, or of one that failed otherwise than on
     *                      a conflict
     */
    private <T> T retrying(String action, String runId, String tableId, TransactionWork<T> work)
            throws SQLException, IOException {
        for (int attempt = 1; ; attempt++) {
            DuckDBConnection connection = borrow();
            boolean reusable = false;
            try {
                T result = inTransaction(connection, work);
                reusable = true;
                return result;
            } catch (NotFound e) {
                throw e.exception;
            } catch (SQLException e) {
                if (!isConflict(e) || attempt >= MAX_TRANSACTION_ATTEMPTS || closed.get()) {
                    throw e;
                }
                transactionsRepeated.incrementAndGet();
                log.debug("Analytics store '{}': attempt {} to {}{} met another transaction and is repeated: {}",
                    resourceName, attempt, action, subject(runId, tableId), CauseChain.messages(e));
            } finally {
                giveBack(connection, reusable);
            }
        }
    }

    /**
     * Tells a conflict with another transaction, which an attempt that starts again can resolve.
     */
    private static boolean isConflict(SQLException e) {
        String message = e.getMessage();
        if (message == null) {
            return false;
        }
        return message.startsWith("TransactionContext Error")
            || (message.startsWith("Constraint Error") && message.toLowerCase(Locale.ROOT).contains("primary key"));
    }

    /**
     * Runs the work in one transaction: commits when it returns, rolls back when it throws. After a
     * rollback that failed autocommit stays off, since the connection is not used again.
     */
    private static <T> T inTransaction(DuckDBConnection connection, TransactionWork<T> work) throws SQLException {
        connection.setAutoCommit(false);
        T result;
        try {
            result = work.run(connection);
            connection.commit();
        } catch (SQLException | RuntimeException e) {
            try {
                connection.rollback();
            } catch (SQLException rollback) {
                e.addSuppressed(rollback);
                throw e;
            }
            try {
                connection.setAutoCommit(true);
            } catch (SQLException autoCommit) {
                e.addSuppressed(autoCommit);
            }
            throw e;
        }
        connection.setAutoCommit(true);
        return result;
    }

    private DuckDBConnection borrow() throws IOException {
        if (closed.get()) {
            throw closedException(null);
        }
        DuckDBConnection connection = idleConnections.poll();
        if (connection != null) {
            return connection;
        }
        try {
            connection = database.duplicate();
        } catch (SQLException e) {
            if (closed.get()) {
                throw closedException(e);
            }
            String message = String.format("Analytics store '%s' cannot open a connection to its database: %s",
                resourceName, CauseChain.messages(e));
            log.error(message);
            recordError("CONNECTION_FAILED", "Failed to open a connection", message);
            throw new IOException(message, e);
        }
        openConnections.add(connection);
        if (closed.get()) {
            openConnections.remove(connection);
            closeQuietly(connection);
            throw closedException(null);
        }
        return connection;
    }

    /**
     * Returns a borrowed connection: for the next call when its call succeeded and the store is
     * open, closed otherwise, so that nothing a failed call left in it reaches another.
     */
    private void giveBack(DuckDBConnection connection, boolean reusable) {
        if (reusable && !closed.get()) {
            idleConnections.push(connection);
            return;
        }
        openConnections.remove(connection);
        closeQuietly(connection);
    }

    private static void closeQuietly(Connection connection) {
        try {
            connection.close();
        } catch (SQLException e) {
            log.debug("Closing a DuckDB connection failed: {}", CauseChain.messages(e));
        }
    }

    private static void deleteQuietly(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            log.debug("Deleting the answer file {} failed: {}", file, CauseChain.messages(e));
        }
    }

    private IOException closedException(Throwable cause) {
        return new IOException("Analytics store '" + resourceName + "' is closed", cause);
    }

    /**
     * Returns the exception to throw for a call that failed in the database. A call cut off by
     * {@link #close()} is no failure of the store and is logged at DEBUG only; any other failure
     * is logged, recorded and counted.
     */
    private IOException failure(String code, String action, String runId, String tableId, SQLException e,
                                AtomicLong errors) {
        if (closed.get()) {
            log.debug("Analytics store '{}' was closed while it was to {}{}: {}",
                resourceName, action, subject(runId, tableId), CauseChain.messages(e));
            return closedException(e);
        }
        errors.incrementAndGet();
        String message = String.format("Analytics store '%s' failed to %s%s: %s",
            resourceName, action, subject(runId, tableId), CauseChain.messages(e));
        log.warn(message);
        recordError(code, "Failed to " + action, message);
        return new IOException(message, e);
    }

    private static String subject(String runId, String tableId) {
        return (tableId != null ? " table '" + tableId + "'" : "") + (runId != null ? " of run '" + runId + "'" : "");
    }

    /**
     * Writes a name as a quoted SQL identifier.
     *
     * @param name The name
     * @return The name in double quotes, with the double quotes inside it doubled
     */
    private static String identifier(String name) {
        return "\"" + name.replace("\"", "\"\"") + "\"";
    }

    /**
     * Writes a text as an SQL string literal.
     *
     * @param text The text
     * @return The text in single quotes, with the single quotes inside it doubled
     */
    private static String literal(String text) {
        return "'" + text.replace("'", "''") + "'";
    }

    private static String qualified(String runId, String table) {
        return identifier(runId) + "." + identifier(table);
    }

    private static String sqlPath(Path path) {
        return path.toAbsolutePath().toString().replace("\\", "/");
    }

    // ---------------------------------------------------------------- resource

    /**
     * Hands out the wrapper for a service binding.
     *
     * @param context The binding; its usage type must be {@value #USAGE_ANALYTICS_WRITE}
     * @return A {@link MonitoredAnalyticsDataWriter} that counts what the binding writes
     * @throws IllegalArgumentException if the usage type is missing or another one
     */
    @Override
    public IWrappedResource getWrappedResource(ResourceContext context) {
        if (context.usageType() == null) {
            throw new IllegalArgumentException(String.format(
                "Analytics store '%s' requires a usageType in the binding URI. Expected format: '%s:%s'",
                resourceName, USAGE_ANALYTICS_WRITE, resourceName));
        }
        if (!USAGE_ANALYTICS_WRITE.equals(context.usageType())) {
            throw new IllegalArgumentException(String.format(
                "Unsupported usage type '%s' for analytics store '%s'. Supported types: %s",
                context.usageType(), resourceName, USAGE_ANALYTICS_WRITE));
        }
        return new MonitoredAnalyticsDataWriter(this, options, context);
    }

    /**
     * Returns the state of the store, which is the same for every use of it.
     * <p>
     * The store serves the binding {@value #USAGE_ANALYTICS_WRITE} and the reading process that
     * holds the store itself alike, so the usage type, also an unknown one or none, does not change
     * the answer, as for the database resources.
     *
     * @param usageType The usage type; not consulted
     * @return {@link UsageState#ACTIVE} while the store has recorded no error,
     *         {@link UsageState#FAILED} otherwise
     */
    @Override
    public UsageState getUsageState(String usageType) {
        return isHealthy() ? UsageState.ACTIVE : UsageState.FAILED;
    }

    /**
     * Estimates the memory of the store: DuckDB's memory limit, which DuckDB takes outside the Java
     * heap and keeps as a cache once it has taken it.
     *
     * @param params The parameters of the simulation; the limit does not depend on them
     * @return One estimate of category {@link MemoryEstimate.Category#OUTSIDE_HEAP}
     */
    @Override
    public List<MemoryEstimate> estimateWorstCaseMemory(SimulationParameters params) {
        return List.of(new MemoryEstimate(getResourceName(), memoryLimitBytes,
            "DuckDB memory_limit " + SimulationParameters.formatBytes(memoryLimitBytes) + ", outside the Java heap",
            MemoryEstimate.Category.OUTSIDE_HEAP));
    }

    /**
     * Adds the counters of the store.
     * <p>
     * Metrics:
     * <ul>
     *   <li>{@code rows_written}, {@code tick_ranges_replaced}, {@code writes}: what the successful
     *       calls of {@link #replaceRows} wrote</li>
     *   <li>{@code write_errors}: descriptions and writes the store failed to carry out</li>
     *   <li>{@code transactions_repeated}: transactions run again because they met another
     *       transaction, which is how often two writers reached for the same chunk or changed the
     *       catalog at the same time</li>
     *   <li>{@code reads}, {@code rows_read}: successful calls of {@link #readParquet} and the
     *       rows of their answers</li>
     *   <li>{@code read_errors}: reads the store failed to answer</li>
     *   <li>{@code write_latency_ms}, {@code read_latency_ms}: average latency over the sliding
     *       window, in milliseconds</li>
     *   <li>{@code database_file_bytes}: the size of the database file; absent for a database in
     *       memory</li>
     * </ul>
     * No statement runs against DuckDB.
     *
     * @param metrics The map to add to
     */
    @Override
    protected void addCustomMetrics(Map<String, Number> metrics) {
        super.addCustomMetrics(metrics);
        metrics.put("rows_written", rowsWritten.get());
        metrics.put("tick_ranges_replaced", tickRangesReplaced.get());
        metrics.put("writes", writes.get());
        metrics.put("write_errors", writeErrors.get());
        metrics.put("transactions_repeated", transactionsRepeated.get());
        metrics.put("reads", reads.get());
        metrics.put("rows_read", rowsRead.get());
        metrics.put("read_errors", readErrors.get());
        metrics.put("write_latency_ms", writeLatency.getAverage() / 1_000_000.0);
        metrics.put("read_latency_ms", readLatency.getAverage() / 1_000_000.0);
        if (databaseFile != null) {
            metrics.put("database_file_bytes", databaseFile.toFile().length());
        }
    }

    /**
     * Closes every connection the store handed out and the database. Closing a closed store does
     * nothing.
     */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        for (DuckDBConnection connection : openConnections) {
            closeQuietly(connection);
        }
        openConnections.clear();
        idleConnections.clear();
        try {
            database.close();
        } catch (SQLException e) {
            String message = String.format("Analytics store '%s' could not close its database: %s",
                resourceName, CauseChain.messages(e));
            log.warn(message);
            recordError("CLOSE_FAILED", "Failed to close the database", message);
        }
        log.debug("Analytics store '{}' closed", resourceName);
    }

    // ---------------------------------------------------------------- helpers

    /**
     * The stream of an answer's Parquet file, which deletes the file when it is closed.
     */
    private static final class DeletingInputStream extends FilterInputStream {

        private final Path file;

        DeletingInputStream(InputStream in, Path file) {
            super(in);
            this.file = file;
        }

        @Override
        public void close() throws IOException {
            try {
                super.close();
            } finally {
                deleteQuietly(file);
            }
        }
    }
}
