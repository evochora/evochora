package org.evochora.datapipeline.resources.analytics;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import org.duckdb.DuckDBConnection;
import org.evochora.datapipeline.api.analytics.ManifestEntry;
import org.evochora.datapipeline.api.analytics.TableDescription;
import org.evochora.datapipeline.api.resources.analytics.AnalyticsCatalog;
import org.evochora.datapipeline.api.resources.analytics.AnalyticsNotFoundException;
import org.evochora.datapipeline.api.resources.database.dto.TickRange;
import org.evochora.util.CauseChain;
import org.evochora.util.ConfigReader;

import com.google.gson.JsonParseException;
import com.typesafe.config.Config;

/**
 * An analytics store kept in one DuckDB database, a file or a database in memory.
 * <p>
 * Key features:
 * <ul>
 *   <li><strong>One schema per run</strong>, named by the run id. A run is removed by dropping
 *       its schema.</li>
 *   <li><strong>One data table per described table</strong>, named by the table's id, with the
 *       columns of its {@link TableDescription}. A column's type is stored under its name in
 *       {@link org.evochora.datapipeline.api.analytics.ColumnType}, since DuckDB's names of these types are the same. The data tables
 *       have no primary key and no index.</li>
 *   <li><strong>Three catalog tables per run</strong>: {@value #TABLES_TABLE} holds one row per
 *       table with its id and its {@link TableDescription} as JSON, {@value #CARDS_TABLE} one row
 *       per card with the card's id, the id of the table it draws and its {@link ManifestEntry}
 *       as JSON, and {@value #CHUNKS_TABLE} one row per chunk written to a table, with the
 *       table's id and the first and the last tick of the chunk, keyed by the table and the
 *       first tick. Their names hold a {@code /}, which the rule of names of the interfaces
 *       keeps out of every table id, so a catalog table and a data table never share a name.</li>
 *   <li><strong>Replacing by tick range</strong>: {@link #replaceRows} writes the rows into a
 *       temporary table of its connection and then, in the same transaction, enters each chunk
 *       into {@value #CHUNKS_TABLE}, deletes what the data table holds for the ranges and inserts
 *       from the temporary table.</li>
 *   <li><strong>Answers as Parquet</strong>: {@link #readParquet} writes its answer with DuckDB's
 *       {@code COPY} into a file under {@code temp-directory} and hands it out as a stream that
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
 * <strong>Names.</strong> Run ids and table ids follow the rule of names of the interfaces. DuckDB
 * matches identifiers without regard to upper and lower case, also quoted ones. The store
 * therefore refuses what DuckDB would take for a name it already has: two columns of a table, a
 * table id beside another of the run, and a run id beside the schema of another run, whose names
 * differ only in case. The reading methods find a
 * run and a table by their exact names only.
 * <p>
 * <strong>Settings:</strong> {@code database} and the settings every analytics store has.
 * The memory limit, the threads and the temporary directory are applied to the database as
 * global settings right after it is opened, before the store runs any other statement.
 * <p>
 * <strong>Memory limit and concurrent reads.</strong> Queries that run at the same time share the
 * memory limit. Many of them at once do not get slower under the limit; some of them fail with
 * DuckDB's out-of-memory error. The store therefore lets only {@code max-concurrent-reads} of the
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
 *       up to {@code max-retries} times; the next attempt reads the state the other transaction
 *       committed. Before an attempt is repeated the thread waits, for a pause that starts at
 *       {@code retry-backoff-ms} and doubles with every further repeat up to a cap, of which a
 *       random part is taken, so that two callers that met do not meet again at once
 *       ({@link AbstractAnalyticsResource#pauseBeforeRepeat}). An interrupt while waiting ends the
 *       call. A transaction that still fails after the last repeat is a failure of the store.</li>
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
public class DuckDbAnalyticsResource extends AbstractAnalyticsResource {

    /**
     * The settings of a {@link DuckDbAnalyticsResource}, read from its {@code settings} block. Every
     * setting is required; the shipped values stand in {@code reference.conf}.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    private static final class Settings {

        private static final ConfigReader.Keys KEYS =
            new ConfigReader.Keys(AbstractAnalyticsResource.Settings.KEYS);
        private static final String DATABASE = KEYS.add("database");

        /** The absolute path of the database file, or null for a database in memory. */
        private final Path databaseFile;

        /** The settings every analytics store has. */
        private final AbstractAnalyticsResource.Settings base;

        /**
         * Reads the settings from the block of the resource.
         *
         * @param reader the reader of the block
         * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, of the wrong type or out of
         *                                       its range, or the database contains {@code ;}; the message
         *                                       names the setting
         */
        private Settings(ConfigReader reader) {
            String database = AbstractAnalyticsResource.Settings.requiredText(reader, DATABASE);
            if (database.contains(";")) {
                throw reader.invalid(DATABASE, "must not contain ';', which DuckDB's driver reads as the start of "
                    + "connection options, but was " + database);
            }
            databaseFile = IN_MEMORY.equals(database) ? null : Path.of(database).toAbsolutePath().normalize();
            base = new AbstractAnalyticsResource.Settings(reader);
        }
    }

    /** Name of the catalog table that holds one row per table of a run. */
    public static final String TABLES_TABLE = "catalog/tables";

    /** Name of the catalog table that holds one row per card of a run. */
    public static final String CARDS_TABLE = "catalog/cards";

    /** Name of the catalog table that holds one row per chunk written to a table of a run. */
    public static final String CHUNKS_TABLE = "catalog/chunks";


    /** The database file, or null for a database in memory. */
    private final Path databaseFile;

    /**
     * Opens the database and applies its settings.
     *
     * @param name    The name of the resource in the configuration
     * @param settings the resource's settings, as {@link Settings} reads them
     * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, unknown or out of its range
     * @throws IllegalStateException    if a directory cannot be created, the answer files left in
     *                                  the temporary directory cannot be deleted, or DuckDB cannot
     *                                  open the database
     */
    public DuckDbAnalyticsResource(String name, Config settings) {
        this(name, new Settings(ConfigReader.ofEntry(settings, Settings.KEYS)));
    }

    private DuckDbAnalyticsResource(String name, Settings settings) {
        super(name, settings.base, preparedDatabase(settings.databaseFile));
        this.databaseFile = settings.databaseFile;
    }

    /**
     * Creates the directory of the database file when it is missing.
     *
     * @param file The database file, or null for a database in memory
     * @return {@value #IN_MEMORY} or the path of the file
     */
    private static String preparedDatabase(Path file) {
        if (file == null) {
            return IN_MEMORY;
        }
        try {
            Files.createDirectories(file.getParent());
        } catch (IOException e) {
            throw new IllegalStateException(String.format("cannot create the directory %s of %s: %s",
                file.getParent(), Settings.DATABASE, CauseChain.messages(e)), e);
        }
        return file.toString();
    }

    // ---------------------------------------------------------------- writing

    /**
     * {@inheritDoc}
     * <p>
     * Besides the refusals of the interface, a table is refused with an
     * {@link IllegalArgumentException} whose run id differs only in case from that of a run the
     * store holds.
     * <p>
     * The schema of the run, its catalog tables and the data table are created when missing. A
     * data table that holds no row and whose structure differs from the given one is created again
     * with the given one. The description of the table and the set of its cards are replaced, all
     * in one transaction.
     */
    @Override
    public void describeTable(String runId, TableDescription table, List<ManifestEntry> cards) throws IOException {
        validateName("run id", runId);
        Objects.requireNonNull(table, "table");
        Objects.requireNonNull(cards, "cards");
        validateName("table id", table.id());
        validateDescription(table);
        String tableJson = gson.toJson(table);
        List<String> cardJson = new ArrayList<>(cards.size());
        validateCards(table, cards);
        for (ManifestEntry card : cards) {
            cardJson.add(gson.toJson(card));
        }

        try {
            retrying("describe", runId, table.id(), connection -> {
                writeDescription(connection, runId, table, tableJson, cards, cardJson);
                return null;
            });
        } catch (SQLException e) {
            throw writeFailure("DESCRIBE_FAILED", "describe", runId, table.id(), e);
        }
        log.debug("Analytics store '{}' described table '{}' of run '{}' with {} card(s)",
            resourceName, table.id(), runId, cards.size());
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
     * {@inheritDoc}
     * <p>
     * The call is one transaction: a reader sees all of its ranges replaced or none, and a call
     * that fails leaves none of them replaced. Two ranges of one call that begin at the same tick
     * and end at different ticks are refused like a range that ends elsewhere than before.
     */
    @Override
    public void replaceRows(String runId, String tableId, List<TickRange> tickRanges, List<Object[]> rows)
            throws IOException {
        validateName("run id", runId);
        validateName("table id", tableId);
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
            throw writeFailure("WRITE_FAILED", "write", runId, tableId, e);
        }
        recordWrite(rows.size(), chunks.size(), start);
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

    /**
     * {@inheritDoc}
     * <p>
     * The path of the database file, or the name DuckDB gives a database kept in memory.
     */
    @Override
    public String getLocation() {
        return databaseFile == null ? IN_MEMORY : databaseFile.toString();
    }

    /**
     * {@inheritDoc}
     * <p>
     * Drops the schema of the run with everything in it, in one transaction, and then runs a
     * {@code CHECKPOINT}: it hands the blocks the schema took over for reuse by later writes, and
     * gives them back to the file system where they lie at the end of the file. A run id that
     * differs only in case from the run the store holds is a run the store holds nothing of.
     */
    @Override
    public void deleteRun(String runId) throws IOException {
        validateName("run id", runId);
        try {
            boolean dropped = retrying("delete", runId, null, connection -> {
                try (Statement statement = connection.createStatement()) {
                    if (firstString(statement, "SELECT schema_name FROM information_schema.schemata"
                            + " WHERE catalog_name = current_database() AND schema_name = " + literal(runId)) == null) {
                        return false;
                    }
                    statement.execute("DROP SCHEMA " + identifier(runId) + " CASCADE");
                    return true;
                }
            });
            if (dropped) {
                checkpoint();
                log.debug("Analytics store '{}' removed run '{}'", resourceName, runId);
            }
        } catch (SQLException e) {
            throw writeFailure("DELETE_FAILED", "delete", runId, null, e);
        }
    }

    private void checkpoint() throws SQLException, IOException {
        DuckDBConnection connection = borrow();
        boolean reusable = false;
        try (Statement statement = connection.createStatement()) {
            statement.execute("CHECKPOINT");
            reusable = true;
        } finally {
            giveBack(connection, reusable);
        }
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
                         + " WHERE table_catalog = current_database() AND table_name = " + literal(TABLES_TABLE))) {
                    List<String> runs = new ArrayList<>();
                    while (result.next()) {
                        runs.add(result.getString(1));
                    }
                    return runs;
                }
            });
        } catch (SQLException e) {
            throw readFailure("READ_FAILED", "list the runs", null, null, e);
        }
    }

    /**
     * {@inheritDoc}
     * <p>
     * Not counted among the concurrent reads: it reads the small catalog tables of the run only.
     */
    @Override
    public AnalyticsCatalog readCatalog(String runId) throws IOException {
        validateName("run id", runId);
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
            throw readFailure("READ_FAILED", "read the catalog", runId, null, e);
        }
    }

    /**
     * Reads the smallest and the greatest tick over every data table of the run, in one
     * transaction.
     */
    @Override
    protected Optional<TickRange> findTickRange(String runId) throws SQLException, IOException {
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
    }

    /**
     * Reads the description and writes the answer from the data table in one transaction.
     */
    @Override
    protected long writeAnswer(String runId, String tableId, Long tickFrom, Long tickTo, Long tickInterval,
                               Path file) throws SQLException, IOException {
        return retrying("read", runId, tableId, connection -> {
            TableDescription table = selectDescription(connection, runId, tableId)
                .orElseThrow(() -> new NotFound(notFound(runId, tableId)));
            return copyAnswer(connection, qualified(runId, table.id()), table, tickFrom, tickTo, tickInterval, file);
        });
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

    // ---------------------------------------------------------------- transactions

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
     * the transaction failed on a conflict with another transaction, up to {@code max-retries}
     * times, after a pause before each repeat.
     *
     * @throws SQLException the failure of the last attempt, or of one that failed otherwise than on
     *                      a conflict
     */
    private <T> T retrying(String action, String runId, String tableId, TransactionWork<T> work)
            throws SQLException, IOException {
        for (int attempt = 1; ; attempt++) {
            DuckDBConnection connection = borrow();
            boolean reusable = false;
            String conflict;
            try {
                T result = inTransaction(connection, work);
                reusable = true;
                return result;
            } catch (NotFound e) {
                throw e.exception;
            } catch (SQLException e) {
                if (!isConflict(e) || attempt > maxRetries() || isClosed()) {
                    throw e;
                }
                countRepeatedAttempt();
                conflict = CauseChain.messages(e);
            } finally {
                giveBack(connection, reusable);
            }
            long pause = pauseBeforeRepeat(attempt, action + subject(runId, tableId));
            log.debug("Analytics store '{}': attempt {} to {}{} met another transaction and is repeated after a "
                + "pause of {} ms: {}", resourceName, attempt, action, subject(runId, tableId), pause, conflict);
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

    private static String qualified(String runId, String table) {
        return identifier(runId) + "." + identifier(table);
    }

    // ---------------------------------------------------------------- resource

    /**
     * Adds the counters of the store.
     * <p>
     * Metrics, beside those {@link AbstractAnalyticsResource#addCustomMetrics} names:
     * <ul>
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
        if (databaseFile != null) {
            metrics.put("database_file_bytes", databaseFile.toFile().length());
        }
    }
}
