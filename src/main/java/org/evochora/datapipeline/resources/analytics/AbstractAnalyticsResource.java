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
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

import org.duckdb.DuckDBAppender;
import org.duckdb.DuckDBConnection;
import org.evochora.datapipeline.api.analytics.ColumnType;
import org.evochora.datapipeline.api.resources.IRunCleanup;
import org.evochora.datapipeline.api.analytics.ManifestEntry;
import org.evochora.datapipeline.api.analytics.TableDescription;
import org.evochora.datapipeline.api.analytics.TableKind;
import org.evochora.datapipeline.api.memory.IMemoryEstimatable;
import org.evochora.datapipeline.api.memory.MemoryEstimate;
import org.evochora.datapipeline.api.memory.SimulationParameters;
import org.evochora.datapipeline.api.resources.IContextualResource;
import org.evochora.datapipeline.api.resources.IWrappedResource;
import org.evochora.datapipeline.api.resources.ResourceContext;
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
import com.typesafe.config.Config;
import com.typesafe.config.ConfigException;

/**
 * What every analytics store that computes its answers with DuckDB does alike, whatever it keeps
 * its rows in.
 * <p>
 * A subclass decides where rows and descriptions are kept and how a write replaces a tick range.
 * The DuckDB engine belongs to this class all the same: the contract hands every answer out as
 * Parquet, every implementation computes it with the engine over a source it names, and what a
 * tick interval means is thus computed in one place. This class holds what does not depend on
 * where the rows are kept:
 * <ul>
 *   <li><strong>The DuckDB database</strong> the store runs its statements on, opened with the
 *       settings {@code memoryLimit} and {@code threads} and with {@code tempDirectory} as DuckDB's
 *       temporary directory, and the connections duplicated from it: every call borrows one of its
 *       own and returns it when it ends, so that no connection is used by two threads at once.</li>
 *   <li><strong>The rules a name, a description and the rows of a write follow</strong>, checked
 *       before anything is read or written: {@link #validateName}, {@link #validateDescription},
 *       {@link #validateRows} and {@link #distinctChunks}.</li>
 *   <li><strong>The answer of a read</strong>: {@link #readParquet} checks its arguments, waits for
 *       a read permit, has the subclass write the answer into a file under {@code tempDirectory}
 *       with {@link #copyAnswer} and hands the file out as a stream that deletes it when it is
 *       closed. {@link #answerQuery} computes the rows of an answer, as written or at a tick
 *       interval, from a relation the subclass names: a table of a database, or the Parquet files
 *       that hold the asked ticks.</li>
 *   <li><strong>The read permits</strong>: at most {@code maxConcurrentReads} calls of
 *       {@link #readParquet} and {@link #tickRange} run at a time; further ones wait. Queries that
 *       run at the same time share the memory limit, and many of them at once do not get slower
 *       under it but fail with DuckDB's out-of-memory error. A read holds its permit while the
 *       answer is computed; reading the returned stream needs none.</li>
 *   <li><strong>The resource around it</strong>: the wrapper for the usage type
 *       {@value #USAGE_ANALYTICS_WRITE}, the usage state, the memory estimate, the counters behind
 *       {@link #getMetrics()} and closing.</li>
 * </ul>
 * <p>
 * <strong>Options</strong> read here, beside those of the subclass. Every one has to be given; its
 * value and its explanation stand in {@code reference.conf}, and a missing one fails the store:
 * <ul>
 *   <li>{@code memoryLimit}: a size in the notation of the configuration, DuckDB's
 *       {@code memory_limit}. DuckDB takes this memory outside the Java heap.</li>
 *   <li>{@code maxConcurrentReads}: how many reads run at a time.</li>
 *   <li>{@code threads}: DuckDB's {@code threads}.</li>
 *   <li>{@code tempDirectory}: where the Parquet file of an answer is written before it is
 *       streamed, and DuckDB's {@code temp_directory}. Created when it is missing. The directory
 *       belongs to this store alone and is not shared with another: when the store opens, it
 *       deletes the answer files a store left in it.</li>
 *   <li>{@code metricsWindowSeconds}: the length of the sliding window of the latencies.</li>
 *   <li>{@code maxRetries}: how often an implementation repeats an attempt that met another
 *       caller reaching for the same thing at the same moment, the first attempt not counted.</li>
 *   <li>{@code retryBackoffMs}: the pause before the first repeat, at most
 *       {@value #MAX_RETRY_BACKOFF_MS} ms; {@link #pauseBeforeRepeat} doubles it with every
 *       further repeat up to that limit and takes a random part of it.</li>
 * </ul>
 * <p>
 * <strong>Errors.</strong> A call that breaks the contract of the interfaces fails with
 * {@link IllegalArgumentException}, {@link IllegalStateException} or
 * {@link AnalyticsNotFoundException}, and nothing is logged or recorded for it. A failure of the
 * store is logged as a warning, recorded, counted and thrown as an {@link IOException} by
 * {@link #readFailure} and {@link #writeFailure}; a connection that cannot be opened is logged and
 * recorded as an error. A sum that does not fit the type of its column fails the read with an
 * {@link IOException}, logged at DEBUG only. A call cut off because the store was closed fails
 * with an {@link IOException} that says so, logged at DEBUG only.
 * <p>
 * <strong>Monitoring.</strong> Recording a metric is an atomic counter or an entry in a sliding
 * window, and {@link #getMetrics()} runs no statement against DuckDB.
 * <p>
 * <strong>Thread Safety:</strong> Thread-safe; a subclass keeps what it adds thread-safe as well.
 */
public abstract class AbstractAnalyticsResource extends AbstractResource
        implements IAnalyticsDataWriter, IAnalyticsDataReader, IRunCleanup, IContextualResource, IMemoryEstimatable,
        AutoCloseable {

    /** The name DuckDB gives a database kept in memory. */
    public static final String IN_MEMORY = ":memory:";

    /** The longest pause before a repeat, in milliseconds, however often the pause has doubled. */
    public static final long MAX_RETRY_BACKOFF_MS = 320;

    /** The usage type a service binds the store under to write to it. */
    public static final String USAGE_ANALYTICS_WRITE = "analytics-write";

    /** Name of the first column of every table. */
    protected static final String TICK = "tick";

    /** What a run id and a table id consist of. */
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_-]+");

    /** The names Windows reserves for devices, which no file or directory can carry. */
    private static final Set<String> DEVICE_NAMES = Set.of("CON", "PRN", "AUX", "NUL",
        "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
        "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9");

    private static final String STAGING_TABLE = "rows_to_write";
    private static final String ANSWER_PREFIX = "answer-";
    private static final String ANSWER_SUFFIX = ".parquet";

    /** The logger of the concrete store, so that its lines carry the name of its class. */
    protected final Logger log = LoggerFactory.getLogger(getClass());

    /** Writes and reads the descriptions of tables and cards as JSON. */
    protected final Gson gson = new Gson();

    private final String database;
    private final long memoryLimitBytes;
    private final int maxRetries;
    private final long retryBackoffMs;
    private final Path tempDirectory;
    private final Semaphore readPermits;

    private final DuckDBConnection engine;
    private final ConcurrentLinkedDeque<DuckDBConnection> idleConnections = new ConcurrentLinkedDeque<>();
    private final Set<DuckDBConnection> openConnections = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean closed = new AtomicBoolean();

    private final AtomicLong rowsWritten = new AtomicLong();
    private final AtomicLong tickRangesReplaced = new AtomicLong();
    private final AtomicLong writes = new AtomicLong();
    private final AtomicLong writeErrors = new AtomicLong();
    private final AtomicLong reads = new AtomicLong();
    private final AtomicLong rowsRead = new AtomicLong();
    private final AtomicLong readErrors = new AtomicLong();

    private final AtomicLong attemptsRepeated = new AtomicLong();
    private final SlidingWindowPercentiles writeLatency;
    private final SlidingWindowPercentiles readLatency;

    /**
     * Reads the shared options, prepares the temporary directory and opens the database.
     *
     * @param name     The name of the resource in the configuration
     * @param options  The options of the resource
     * @param database {@value #IN_MEMORY}, or the path of a database file in a directory that
     *                 exists
     * @throws IllegalArgumentException if an option is missing or has a value the store cannot use
     * @throws IllegalStateException    if a directory cannot be created, the answer files left in
     *                                  the temporary directory cannot be deleted, or DuckDB cannot
     *                                  open the database
     */
    protected AbstractAnalyticsResource(String name, Config options, String database) {
        super(name, options);
        this.memoryLimitBytes = memoryLimit(name, options);
        int threads = positive(name, options, "threads");
        int maxConcurrentReads = positive(name, options, "maxConcurrentReads");
        int windowSeconds = positive(name, options, "metricsWindowSeconds");
        this.maxRetries = notNegative(name, options, "maxRetries");
        this.retryBackoffMs = notNegative(name, options, "retryBackoffMs");
        if (retryBackoffMs > MAX_RETRY_BACKOFF_MS) {
            throw new IllegalArgumentException("Analytics store '" + name + "': retryBackoffMs must not exceed "
                + MAX_RETRY_BACKOFF_MS + ", the longest pause between two attempts, got " + retryBackoffMs);
        }
        this.readPermits = new Semaphore(maxConcurrentReads, true);
        this.tempDirectory = Path.of(requiredString(name, options, "tempDirectory")).toAbsolutePath().normalize();
        createDirectory(name, tempDirectory, "tempDirectory");

        this.database = database;
        this.engine = open(name, threads);
        // The answers are cleared only once the database is open: a second process on the same
        // database file fails to open it and leaves the answers of the process that holds it
        try {
            deleteAnswersLeftBehind(name, tempDirectory);
        } catch (RuntimeException e) {
            closeQuietly(engine);
            throw e;
        }
        this.writeLatency = new SlidingWindowPercentiles(windowSeconds);
        this.readLatency = new SlidingWindowPercentiles(windowSeconds);
        log.debug("Analytics store '{}' opened {} (memoryLimit={}, maxConcurrentReads={}, threads={}, tempDirectory={})",
            name, database,
            SimulationParameters.formatBytes(memoryLimitBytes), maxConcurrentReads, threads, tempDirectory);
    }

    /**
     * Returns an option that has to be given.
     *
     * @param name    The name of the resource, for the message
     * @param options The options of the resource
     * @param key     The name of the option
     * @return Its value
     * @throws IllegalArgumentException if the option is missing or blank
     */
    protected static String requiredString(String name, Config options, String key) {
        require(name, options, key);
        if (options.getString(key).isBlank()) {
            throw new IllegalArgumentException("Analytics store '" + name + "': option '" + key + "' is empty");
        }
        return options.getString(key);
    }

    /**
     * Refuses a configuration that does not give an option.
     *
     * @param name    The name of the resource, for the message
     * @param options The options of the resource
     * @param key     The name of the option
     * @throws IllegalArgumentException if the option is missing
     */
    protected static void require(String name, Config options, String key) {
        if (!options.hasPath(key)) {
            throw new IllegalArgumentException("Analytics store '" + name + "': option '" + key + "' is required");
        }
    }

    private static int notNegative(String name, Config options, String key) {
        require(name, options, key);
        int value = options.getInt(key);
        if (value < 0) {
            throw new IllegalArgumentException("Analytics store '" + name + "': " + key + " must not be negative, got " + value);
        }
        return value;
    }

    private static int positive(String name, Config options, String key) {
        require(name, options, key);
        int value = options.getInt(key);
        if (value < 1) {
            throw new IllegalArgumentException("Analytics store '" + name + "': " + key + " must be at least 1, got " + value);
        }
        return value;
    }

    private static long memoryLimit(String name, Config options) {
        long bytes;
        try {
            require(name, options, "memoryLimit");
            bytes = options.getBytes("memoryLimit");
        } catch (ConfigException.BadValue | ConfigException.WrongType e) {
            throw new IllegalArgumentException("Analytics store '" + name + "': memoryLimit must be a size such as "
                + "256MB: " + e.getMessage(), e);
        }
        if (bytes < 1) {
            throw new IllegalArgumentException("Analytics store '" + name + "': memoryLimit must be greater than zero");
        }
        return bytes;
    }

    /**
     * Creates a directory the store needs, failing the store when that is not possible.
     *
     * @param name      The name of the resource
     * @param directory The directory
     * @param option    The option that names it, for the message
     * @throws IllegalStateException if the directory cannot be created
     */
    protected final void createDirectory(String name, Path directory, String option) {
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
    private void deleteAnswersLeftBehind(String name, Path directory) {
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
        String url = "jdbc:duckdb:" + database;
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
                name, database, CauseChain.messages(e));
            log.error(message);
            throw new IllegalStateException(message, e);
        }
    }

    // ---------------------------------------------------------------- the rules of names, descriptions and rows

    /**
     * Checks a run id or a table id against the rule of names the interfaces state: ASCII letters,
     * digits, {@code -} and {@code _}, at least one character, and no device name of Windows in
     * any case.
     *
     * @param what What the name names, for the message, such as {@code "run id"}
     * @param name The name
     * @throws IllegalArgumentException if the name breaks the rule
     */
    protected static void validateName(String what, String name) {
        if (name == null || !NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("The " + what + " '" + name + "' is no name an analytics store takes:"
                + " a name consists of the ASCII letters, the digits, '-' and '_'");
        }
        if (DEVICE_NAMES.contains(name.toUpperCase(Locale.ROOT))) {
            throw new IllegalArgumentException("The " + what + " '" + name + "' is no name an analytics store takes:"
                + " Windows reserves it for a device");
        }
    }

    /**
     * Checks that a description is sound in itself, as the contract of
     * {@link IAnalyticsDataWriter#describeTable} asks: an id, a kind, a text and a tick interval of
     * at least 1; {@code tick} of type {@code BIGINT} first; every column named, described and of
     * a type of {@link ColumnType}; no two names that differ only in case, since DuckDB takes them for one;
     * a summed column only of a whole-number type and never in a table of kind
     * {@link TableKind#EVENTS}.
     *
     * @param table The description
     * @throws IllegalArgumentException if the description breaks one of the rules
     */
    protected static void validateDescription(TableDescription table) {
        String id = table.id();
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("A table needs an id");
        }
        if (table.kind() == null) {
            throw new IllegalArgumentException("Table '" + id + "' has no kind");
        }
        if (table.description() == null || table.description().isBlank()) {
            throw new IllegalArgumentException("Table '" + id + "' has no description");
        }
        if (table.tickInterval() < 1) {
            throw new IllegalArgumentException("Table '" + id + "' has the tick interval " + table.tickInterval()
                + "; the ticks between two rows are at least 1");
        }
        List<TableDescription.Column> columns = table.columns();
        if (columns == null || columns.isEmpty()) {
            throw new IllegalArgumentException("Table '" + id + "' has no column");
        }
        TableDescription.Column first = columns.get(0);
        if (!TICK.equals(first.name()) || !ColumnType.BIGINT.getTypeName().equals(first.type())) {
            throw new IllegalArgumentException("The first column of table '" + id + "' must be "
                + TICK + " " + ColumnType.BIGINT.getTypeName() + ", got " + first.name() + " " + first.type());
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
                    + type.getTypeName() + "; only whole numbers are summed");
            }
            if (column.summed() && table.kind() == TableKind.EVENTS) {
                throw new IllegalArgumentException("Column '" + name + "' of table '" + id + "' is summed in a table of kind "
                    + TableKind.EVENTS);
            }
        }
    }

    /**
     * The structure of a table, what the store holds its rows to: the name and the type of each
     * column, in their order.
     *
     * @param table The description
     * @return One entry per column, its name and its type
     */
    protected static List<String> structureOf(TableDescription table) {
        List<String> columns = new ArrayList<>(table.columns().size());
        for (TableDescription.Column column : table.columns()) {
            columns.add(column.name() + " " + column.type());
        }
        return columns;
    }

    /**
     * Says how the structure of a new description differs from the one a table holds rows under.
     *
     * @param held  The description the rows were written under
     * @param given The new description
     * @return The differences, column by column
     */
    protected static String difference(TableDescription held, TableDescription given) {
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

    /**
     * Returns the ranges of a write with each range once, refusing two that begin at the same tick
     * and end at different ticks.
     *
     * @param tableId    The table written to, for the message
     * @param tickRanges The ranges of the write
     * @return The distinct ranges, in the order they were given
     * @throws IllegalArgumentException if two ranges begin at the same tick and end at different
     *                                  ticks
     */
    protected static List<TickRange> distinctChunks(String tableId, List<TickRange> tickRanges) {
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

    /**
     * Checks the cards of a table: every one has an id and names the table it draws.
     *
     * @param table The table the cards are described with
     * @param cards The cards
     * @throws IllegalArgumentException if a card has no id or names no table
     */
    protected static void validateCards(TableDescription table, List<ManifestEntry> cards) {
        for (ManifestEntry card : cards) {
            Objects.requireNonNull(card, "card");
            if (card.id == null) {
                throw new IllegalArgumentException("A card of table '" + table.id() + "' has no id");
            }
            if (card.tableId == null) {
                throw new IllegalArgumentException("The card '" + card.id + "' of table '" + table.id()
                    + "' names no table");
            }
        }
    }

    /**
     * Checks the rows of a write against the table and the ranges: the number of values, the class
     * of each value, a tick in every row and in one of the ranges, and for a table with a summed
     * column no two rows of the same tick.
     *
     * @param table      The description of the table
     * @param tickRanges The ranges of the write
     * @param rows       The rows
     * @throws IllegalArgumentException if a row breaks one of the rules
     */
    protected static void validateRows(TableDescription table, List<TickRange> tickRanges, List<Object[]> rows) {
        List<TableDescription.Column> columns = table.columns();
        Set<Long> summedTicks = columns.stream().anyMatch(TableDescription.Column::summed)
            ? new HashSet<>(rows.size() * 2) : null;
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
            if (!liesIn(tick, tickRanges)) {
                throw new IllegalArgumentException("Row " + r + " of table '" + table.id() + "' has the tick "
                    + tick + ", which lies in none of the tick ranges " + tickRanges);
            }
            if (summedTicks != null && !summedTicks.add(tick)) {
                throw new IllegalArgumentException("Table '" + table.id() + "' has a summed column and two rows "
                    + "of the tick " + tick + "; such a table holds one row per tick");
            }
        }
    }

    private static boolean liesIn(long tick, List<TickRange> tickRanges) {
        for (TickRange range : tickRanges) {
            if (tick >= range.minTick() && tick <= range.maxTick()) {
                return true;
            }
        }
        return false;
    }

    private static ColumnType typeOf(TableDescription.Column column) {
        return ColumnType.named(column.type()).orElseThrow(() -> new IllegalStateException(
            "Column '" + column.name() + "' was stored with the type " + column.type() + ", which is no type of "
                + ColumnType.class.getSimpleName()));
    }

    // ---------------------------------------------------------------- SQL

    /**
     * Writes the column definitions of a table for {@code CREATE TABLE}. A column's type is
     * written under its name in {@link ColumnType}, since DuckDB's names of these types are the
     * same.
     *
     * @param table The description
     * @return The definitions in parentheses
     */
    protected static String columnDefinitions(TableDescription table) {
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
     * Lists the columns of a table, quoted and in their order.
     *
     * @param table The description
     * @param alias The alias to qualify each column with, or null for none
     * @return The columns, separated by commas
     */
    protected static String columnList(TableDescription table, String alias) {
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
     * Writes rows into the temporary table of the connection, created anew with the table's
     * columns, in the transaction the connection runs, if any.
     *
     * @param connection The connection
     * @param table      The description of the table
     * @param rows       The rows, checked by {@link #validateRows}
     * @throws SQLException if DuckDB cannot write them
     */
    protected static void stage(DuckDBConnection connection, TableDescription table, List<Object[]> rows)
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
     * Names the temporary table {@link #stage} fills, with its catalog and schema.
     *
     * @return The qualified name
     */
    protected static String stagingTable() {
        return identifier("temp") + "." + identifier("main") + "." + identifier(STAGING_TABLE);
    }

    /**
     * Writes a name as a quoted SQL identifier.
     *
     * @param name The name
     * @return The name in double quotes, with the double quotes inside it doubled
     */
    protected static String identifier(String name) {
        return "\"" + name.replace("\"", "\"\"") + "\"";
    }

    /**
     * Writes a text as an SQL string literal.
     *
     * @param text The text
     * @return The text in single quotes, with the single quotes inside it doubled
     */
    protected static String literal(String text) {
        return "'" + text.replace("'", "''") + "'";
    }

    /**
     * Writes a path as DuckDB reads it in a string literal, with forward slashes.
     *
     * @param path The path
     * @return The absolute path
     */
    protected static String sqlPath(Path path) {
        return path.toAbsolutePath().toString().replace("\\", "/");
    }

    // ---------------------------------------------------------------- reading

    /**
     * {@inheritDoc}
     * <p>
     * Counted among the concurrent reads. The call holds its permit until the answer stands in its
     * file; reading and closing the returned stream needs none.
     */
    @Override
    public final AnalyticsParquet readParquet(String runId, String tableId, Long tickFrom, Long tickTo,
                                              Long tickInterval) throws IOException {
        validateName("run id", runId);
        validateName("table id", tableId);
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
            rowCount = writeAnswer(runId, tableId, tickFrom, tickTo, tickInterval, file);
        } catch (SQLException e) {
            deleteQuietly(file);
            if (isConversionError(e) && !closed.get()) {
                readErrors.incrementAndGet();
                log.debug("Analytics store '{}' cannot answer table '{}' of run '{}' at interval {}: {}",
                    resourceName, tableId, runId, tickInterval, CauseChain.messages(e));
                throw new IOException("A sum of table '" + tableId + "' of run '" + runId
                    + "' does not fit the type of its column: " + CauseChain.messages(e), e);
            }
            throw readFailure("READ_FAILED", "read", runId, tableId, e);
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

    /**
     * Writes the answer of {@link #readParquet} into a file, usually through {@link #copyAnswer}.
     * The arguments are checked and the read permit is held when this runs.
     *
     * @param runId        The run
     * @param tableId      The table
     * @param tickFrom     The smallest tick of a row, or null
     * @param tickTo       The greatest tick of a row, or null
     * @param tickInterval The length of a tick range, or null for the rows as written
     * @param file         The file to write, which does not exist yet
     * @return The number of rows of the answer
     * @throws IllegalArgumentException   if a tick interval is asked for a table of kind
     *                                    {@link TableKind#EVENTS}
     * @throws AnalyticsNotFoundException if the store holds no such table for the run
     * @throws SQLException               if DuckDB cannot compute or write the answer
     * @throws IOException                if the store cannot be read otherwise, already logged and
     *                                    recorded as {@link #readFailure} does
     */
    protected abstract long writeAnswer(String runId, String tableId, Long tickFrom, Long tickTo,
                                        Long tickInterval, Path file) throws SQLException, IOException;

    /**
     * Writes an answer into a Parquet file with the descriptions of the table and its columns as
     * key-value metadata.
     *
     * @param connection   The connection to run {@code COPY} on
     * @param relation     The relation that holds the rows of the table, as {@link #answerQuery}
     *                     takes it
     * @param table        The description of the table
     * @param tickFrom     The smallest tick of a row, or null
     * @param tickTo       The greatest tick of a row, or null
     * @param tickInterval The length of a tick range, or null for the rows as written
     * @param file         The file to write
     * @return The number of rows written
     * @throws IllegalArgumentException if a tick interval is asked for a table of kind
     *                                  {@link TableKind#EVENTS}
     * @throws SQLException             if DuckDB cannot compute or write the answer
     */
    protected static long copyAnswer(Connection connection, String relation, TableDescription table, Long tickFrom,
                                     Long tickTo, Long tickInterval, Path file) throws SQLException {
        if (tickInterval != null && table.kind() == TableKind.EVENTS) {
            throw new IllegalArgumentException("Table '" + table.id() + "' is a list of "
                + TableKind.EVENTS + " and is read without a tick interval");
        }
        try (Statement statement = connection.createStatement()) {
            statement.execute("COPY (" + answerQuery(relation, table, tickFrom, tickTo, tickInterval) + ") TO "
                + literal(sqlPath(file)) + " (FORMAT PARQUET, CODEC 'ZSTD'" + keyValueMetadataOption(table) + ")");
            return statement.getLargeUpdateCount();
        }
    }

    /**
     * Builds the query that selects the answer of {@link #readParquet}, ordered by tick, as the
     * contract of {@link IAnalyticsDataReader#readParquet} describes it.
     *
     * @param relation     The relation that holds the rows of the table: a table, a function such
     *                     as {@code read_parquet([...])} or a subquery in parentheses; it appears
     *                     twice in the query of a table without summed columns at an interval
     * @param table        The description of the table
     * @param tickFrom     The smallest tick of a row, and the tick the ranges are counted from;
     *                     or null
     * @param tickTo       The greatest tick of a row, or null
     * @param tickInterval The length of a tick range, or null for the rows as written
     * @return The query
     */
    protected static String answerQuery(String relation, TableDescription table, Long tickFrom, Long tickTo,
                                        Long tickInterval) {
        String data = relation + " AS " + identifier("r");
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
        String inner = relation + " AS " + identifier("f");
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

    /**
     * {@inheritDoc}
     * <p>
     * Counted among the concurrent reads, since it reads every table of the run.
     */
    @Override
    public final Optional<TickRange> tickRange(String runId) throws IOException {
        validateName("run id", runId);
        acquireReadPermit("read the tick range of run '" + runId + "'");
        try {
            return findTickRange(runId);
        } catch (SQLException e) {
            throw readFailure("READ_FAILED", "read the tick range", runId, null, e);
        } finally {
            readPermits.release();
        }
    }

    /**
     * Finds the smallest and the greatest tick the tables of a run hold rows for. The read permit
     * is held when this runs.
     *
     * @param runId The run
     * @return The ticks; empty while no table holds a row, and for an unknown run
     * @throws SQLException if DuckDB cannot read them
     * @throws IOException  if the store cannot be read otherwise, already logged and recorded as
     *                      {@link #readFailure} does
     */
    protected abstract Optional<TickRange> findTickRange(String runId) throws SQLException, IOException;

    /**
     * Returns how often an attempt that met another caller is repeated, the first attempt not
     * counted: the option {@code maxRetries}.
     *
     * @return The number of repeats
     */
    protected final int maxRetries() {
        return maxRetries;
    }

    /**
     * Waits before an attempt that met another caller is repeated, for the pause
     * {@link #retryPauseMillis} gives for the configured {@code retryBackoffMs} and a random part.
     *
     * @param repeat Which repeat follows, counted from 1
     * @param what   What is repeated, for the messages
     * @return The pause that was waited, in milliseconds
     * @throws InterruptedIOException if the thread is interrupted while it waits; the interrupt is
     *                                kept
     */
    protected final long pauseBeforeRepeat(int repeat, String what) throws InterruptedIOException {
        long pause = retryPauseMillis(repeat, retryBackoffMs, ThreadLocalRandom.current().nextDouble());
        try {
            Thread.sleep(pause);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.debug("Analytics store '{}' interrupted while waiting to {} again", resourceName, what);
            throw new InterruptedIOException("Interrupted while waiting to " + what + " again");
        }
        return pause;
    }

    /**
     * Gives the pause before a repeat: the longest pause for the repeat, which starts at the
     * backoff and doubles with every further repeat up to {@link #MAX_RETRY_BACKOFF_MS}, of which a
     * random part between half and the whole is taken, so that two callers that met fall apart.
     *
     * @param repeat    Which repeat follows, counted from 1
     * @param backoffMs The longest pause before the first repeat, {@code retryBackoffMs}
     * @param fraction  A random number from 0 up to but excluding 1, which picks the part
     * @return The pause in milliseconds
     */
    static long retryPauseMillis(int repeat, long backoffMs, double fraction) {
        long longest = backoffMs;
        for (int doubled = 1; doubled < repeat && longest < MAX_RETRY_BACKOFF_MS; doubled++) {
            longest *= 2;
        }
        longest = Math.min(longest, MAX_RETRY_BACKOFF_MS);
        return longest / 2 + (long) (fraction * (longest - longest / 2));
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

    // ---------------------------------------------------------------- connections and failures

    /**
     * Borrows a connection of the store's database for one call, duplicated from the one the
     * database was opened with when no returned one waits.
     *
     * @return The connection, for this call alone
     * @throws IOException if the store is closed, or a connection cannot be opened, which is logged
     *                     and recorded as an error
     */
    protected final DuckDBConnection borrow() throws IOException {
        if (closed.get()) {
            throw closedException(null);
        }
        DuckDBConnection connection = idleConnections.poll();
        if (connection != null) {
            return connection;
        }
        try {
            connection = engine.duplicate();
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
     *
     * @param connection The connection
     * @param reusable   Whether its call succeeded
     */
    protected final void giveBack(DuckDBConnection connection, boolean reusable) {
        if (reusable && !closed.get()) {
            idleConnections.push(connection);
            return;
        }
        openConnections.remove(connection);
        closeQuietly(connection);
    }

    private void closeQuietly(Connection connection) {
        try {
            connection.close();
        } catch (SQLException e) {
            log.debug("Closing a DuckDB connection failed: {}", CauseChain.messages(e));
        }
    }

    /**
     * Tells whether {@link #close()} has been called.
     *
     * @return {@code true} once the store is closed
     */
    protected final boolean isClosed() {
        return closed.get();
    }

    /**
     * Deletes a file of the store that is no longer needed, logging at DEBUG when that fails.
     *
     * @param file The file
     */
    protected final void deleteQuietly(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            log.debug("Deleting the file {} failed: {}", file, CauseChain.messages(e));
        }
    }

    private IOException closedException(Throwable cause) {
        return new IOException("Analytics store '" + resourceName + "' is closed", cause);
    }

    /**
     * Counts an attempt the store makes again because it met another call, for the metric
     * {@code attempts_repeated}. Every implementation counts its own kind of attempt here, so that
     * the metric means the same whichever one is configured.
     */
    protected final void countRepeatedAttempt() {
        attemptsRepeated.incrementAndGet();
    }

    /**
     * Returns the exception to throw for a description or a write the store failed to carry out,
     * logged, recorded and counted; for a call cut off by {@link #close()}, logged at DEBUG only.
     *
     * @param code    The error code to record
     * @param action  What the call was to do, for the message
     * @param runId   The run, or null
     * @param tableId The table, or null
     * @param cause   What went wrong
     * @return The exception to throw
     */
    protected final IOException writeFailure(String code, String action, String runId, String tableId, Exception cause) {
        return failure(code, action, runId, tableId, cause, writeErrors);
    }

    /**
     * Returns the exception to throw for a read the store failed to answer, logged, recorded and
     * counted; for a call cut off by {@link #close()}, logged at DEBUG only.
     *
     * @param code    The error code to record
     * @param action  What the call was to do, for the message
     * @param runId   The run, or null
     * @param tableId The table, or null
     * @param cause   What went wrong
     * @return The exception to throw
     */
    protected final IOException readFailure(String code, String action, String runId, String tableId, Exception cause) {
        return failure(code, action, runId, tableId, cause, readErrors);
    }

    private IOException failure(String code, String action, String runId, String tableId, Exception e,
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

    /**
     * Names the table and the run a call concerns, for a message.
     *
     * @param runId   The run, or null
     * @param tableId The table, or null
     * @return The words, with a leading space, or an empty text when neither is given
     */
    protected static String subject(String runId, String tableId) {
        return (tableId != null ? " table '" + tableId + "'" : "") + (runId != null ? " of run '" + runId + "'" : "");
    }

    /**
     * Returns the exception for a table the store holds nothing under.
     *
     * @param runId   The run
     * @param tableId The table
     * @return The exception to throw
     */
    protected final AnalyticsNotFoundException notFound(String runId, String tableId) {
        return new AnalyticsNotFoundException("Analytics store '" + resourceName + "' holds no table '" + tableId
            + "' for run '" + runId + "'");
    }

    /**
     * Counts a write that succeeded.
     *
     * @param rows       The rows it wrote
     * @param tickRanges The tick ranges it replaced
     * @param startNanos When it began, as {@link System#nanoTime()} gave it
     */
    protected final void recordWrite(int rows, int tickRanges, long startNanos) {
        writes.incrementAndGet();
        rowsWritten.addAndGet(rows);
        tickRangesReplaced.addAndGet(tickRanges);
        writeLatency.record(System.nanoTime() - startNanos);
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
    public final IWrappedResource getWrappedResource(ResourceContext context) {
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
    public final UsageState getUsageState(String usageType) {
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
    public final List<MemoryEstimate> estimateWorstCaseMemory(SimulationParameters params) {
        return List.of(new MemoryEstimate(getResourceName(), memoryLimitBytes,
            "DuckDB memory_limit " + SimulationParameters.formatBytes(memoryLimitBytes) + ", outside the Java heap",
            MemoryEstimate.Category.OUTSIDE_HEAP));
    }

    /**
     * Adds the counters every store keeps.
     * <p>
     * Metrics:
     * <ul>
     *   <li>{@code rows_written}, {@code tick_ranges_replaced}, {@code writes}: what the successful
     *       calls of {@link #replaceRows} wrote</li>
     *   <li>{@code write_errors}: descriptions and writes the store failed to carry out</li>
     *   <li>{@code reads}, {@code rows_read}: successful calls of {@link #readParquet} and the
     *       rows of their answers</li>
     *   <li>{@code read_errors}: reads the store failed to answer</li>
     *   <li>{@code attempts_repeated}: attempts the store made again because two calls reached for
     *       the same thing at the same moment, which {@link #countRepeatedAttempt} counts</li>
     *   <li>{@code write_latency_ms}, {@code read_latency_ms}: average latency over the sliding
     *       window, in milliseconds</li>
     * </ul>
     * No statement runs against DuckDB. A subclass that adds metrics calls this first.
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
        metrics.put("reads", reads.get());
        metrics.put("rows_read", rowsRead.get());
        metrics.put("read_errors", readErrors.get());
        metrics.put("attempts_repeated", attemptsRepeated.get());
        metrics.put("write_latency_ms", writeLatency.getAverage() / 1_000_000.0);
        metrics.put("read_latency_ms", readLatency.getAverage() / 1_000_000.0);
    }

    /**
     * Closes every connection the store handed out and the database. Closing a closed store does
     * nothing.
     */
    @Override
    public final void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        for (DuckDBConnection connection : openConnections) {
            closeQuietly(connection);
        }
        openConnections.clear();
        idleConnections.clear();
        try {
            engine.close();
        } catch (SQLException e) {
            String message = String.format("Analytics store '%s' could not close its database: %s",
                resourceName, CauseChain.messages(e));
            log.warn(message);
            recordError("CLOSE_FAILED", "Failed to close the database", message);
        }
        log.debug("Analytics store '{}' closed", resourceName);
    }

    /**
     * The stream of an answer's Parquet file, which deletes the file when it is closed.
     */
    private final class DeletingInputStream extends FilterInputStream {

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
