package org.evochora.datapipeline.resources.analytics;

import java.io.IOException;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.duckdb.DuckDBConnection;
import org.evochora.datapipeline.api.analytics.ManifestEntry;
import org.evochora.datapipeline.api.analytics.TableDescription;
import org.evochora.datapipeline.api.resources.analytics.AnalyticsCatalog;
import org.evochora.datapipeline.api.resources.database.dto.TickRange;
import org.evochora.datapipeline.utils.paths.FileTrees;
import org.evochora.datapipeline.utils.paths.FolderLevels;

import com.google.gson.JsonParseException;
import com.typesafe.config.Config;

/**
 * An analytics store kept as Parquet files in the directories of the runs, one file per chunk and
 * table.
 * <p>
 * Key features:
 * <ul>
 *   <li><strong>Layout.</strong> Below {@code rootDirectory}, the directory that holds one
 *       directory per run, a run keeps its analytics in {@value #ANALYTICS_DIRECTORY}, and each
 *       table there in a directory named by its id:
 *       <pre>
 * &lt;rootDirectory&gt;/&lt;runId&gt;/analytics/&lt;tableId&gt;/table.json
 * &lt;rootDirectory&gt;/&lt;runId&gt;/analytics/&lt;tableId&gt;/000/000/0000000000000000000-0000000000000000049.parquet
 *       </pre>
 *       {@value #TABLE_FILE} holds the {@link TableDescription} of the table and the
 *       {@link ManifestEntry}s of the cards that draw it, as one JSON object with the members
 *       {@code table} and {@code cards}, so that a table and its cards are replaced together.
 *       A chunk's file is named by the first and the last tick of the chunk, each
 *       with as many digits as the greatest tick has, so that the names of a folder sort by tick.
 *       Its folder below the table follows from its first tick by {@link FolderLevels}, as the
 *       folder of a batch file does.</li>
 *   <li><strong>Replacing by tick range.</strong> {@link #replaceRows} writes the rows of each
 *       range into a temporary file beside the range's file and moves it onto that name in one
 *       step, which replaces a file written before; a range without rows removes its file. A
 *       file holds rows always, so a table with a file holds rows.</li>
 *   <li><strong>Answers.</strong> {@link #readParquet} finds the files of the asked ticks by their
 *       names and computes the answer from them with DuckDB, at any tick interval.</li>
 * </ul>
 * <p>
 * <strong>What it guarantees.</strong> Each range of a write is replaced as a whole: a reader sees
 * a range's file as it was or as it is after the call. The ranges of one call are not replaced
 * together: a reader can see some of them replaced and others not yet, and a call that fails on
 * its second range leaves its first replaced. Two writers of the same chunk at the same time leave
 * one file, that of the writer that moved its file last. Before the first file is written, the
 * whole call is checked, including that no range begins at the first tick of a file written
 * before and ends elsewhere. A chunk written without rows leaves no file, so the store no longer
 * knows its range, and a chunk that begins at the same tick and ends elsewhere is then accepted.
 * <p>
 * <strong>Reading while the table is written.</strong> Walks of the directories skip entries that
 * vanish while they are walked, such as the temporary file of a write that is moved into place.
 * <p>
 * <strong>Many small files.</strong> The store keeps one file per chunk and table, and an answer
 * reads all files of the asked ticks. A table over a long run is therefore thousands of small
 * files, and a read of all of it opens every one.
 * <p>
 * <strong>Names.</strong> A run id and a table id name a directory each; the rule of names of the
 * interfaces keeps every one a name that each supported file system can store and that never
 * meets a temporary file. A table id that differs only in case from
 * another table of the run is refused when the table is described, as the contract of
 * {@link #describeTable} asks, whatever the file system does with case; two columns whose names
 * differ only in case are refused as well.
 * <p>
 * <strong>Changes of structure.</strong> The store does not guard a change of a table's structure
 * against a write that runs at the same moment; that takes two indexers that disagree about the
 * table's structure, and reads of the table then fail until the run's analytics are indexed
 * again.
 * <p>
 * <strong>Options</strong>, beside those {@link AbstractAnalyticsResource} reads, among them
 * {@code maxRetries} and {@code retryBackoffMs} for a move Windows refuses. Every one has to be
 * given; the values stand in {@code reference.conf}, and a missing one fails the store:
 * <ul>
 *   <li>{@code rootDirectory}: the directory that holds one directory per run, the one the
 *       storage resource of the batches is configured with. Created when it is missing.</li>
 *   <li>{@code folderStructure.levels}: the ticks per folder on each level below a table,
 *       outermost first, by the rules of {@link FolderLevels}.</li>
 * </ul>
 * A DuckDB database in memory, bounded by {@code memoryLimit} and {@code threads}, writes the
 * files and computes the answers.
 * <p>
 * <strong>Leftovers.</strong> A write that fails or is abandoned leaves only a temporary file,
 * whose name ends in {@code .tmp}; every listing of the store skips it, as those of the storage
 * resource do.
 * <p>
 * <strong>Thread Safety:</strong> Thread-safe. Several threads, and several processes on the same
 * directories, may write and read at the same time.
 */
public class ParquetFilesAnalyticsResource extends AbstractAnalyticsResource {

    /** Name of the directory of a run that holds its analytics tables. */
    public static final String ANALYTICS_DIRECTORY = "analytics";

    /** Name of the file in a table's directory that holds its description and its cards. */
    public static final String TABLE_FILE = "table.json";

    /** Digits of a tick in the name of a chunk's file: those of the greatest tick. */
    private static final int TICK_DIGITS = String.valueOf(Long.MAX_VALUE).length();
    private static final String TICK_FORMAT = "%0" + TICK_DIGITS + "d";
    private static final String CHUNK_SUFFIX = ".parquet";
    private static final Pattern CHUNK_NAME =
        Pattern.compile("(\\d{" + TICK_DIGITS + "})-(\\d{" + TICK_DIGITS + "})\\.parquet");
    private static final String TEMP_SUFFIX = ".tmp";

    /**
     * What {@value #TABLE_FILE} holds.
     *
     * @param table The description of the table
     * @param cards The cards that draw it
     */
    private record TableFile(TableDescription table, List<ManifestEntry> cards) {
    }

    private final Path rootDirectory;
    private final FolderLevels folderLevels;


    /**
     * Opens the store on its directories.
     *
     * @param name    The name of the resource in the configuration
     * @param options The options of the resource, as the class describes them
     * @throws IllegalArgumentException if an option is missing or has a value the store cannot use
     * @throws IllegalStateException    if a directory cannot be created or DuckDB cannot open its
     *                                  database
     */
    public ParquetFilesAnalyticsResource(String name, Config options) {
        this(name, options, rootDirectoryOption(name, options), folderLevelsOption(name, options));
    }

    private ParquetFilesAnalyticsResource(String name, Config options, Path rootDirectory, FolderLevels folderLevels) {
        super(name, options, IN_MEMORY);
        this.rootDirectory = rootDirectory;
        this.folderLevels = folderLevels;
        try {
            createDirectory(name, rootDirectory, "rootDirectory");
        } catch (RuntimeException e) {
            close();
            throw e;
        }
        log.debug("Analytics store '{}' keeps its files under {} (folderStructure.levels={})",
            name, rootDirectory, folderLevels);
    }

    private static Path rootDirectoryOption(String name, Config options) {
        return Path.of(requiredString(name, options, "rootDirectory")).toAbsolutePath().normalize();
    }

    private static FolderLevels folderLevelsOption(String name, Config options) {
        require(name, options, FolderLevels.OPTION);
        return new FolderLevels(options.getLongList(FolderLevels.OPTION));
    }

    // ---------------------------------------------------------------- paths

    private Path analyticsDirectory(String runId) {
        return rootDirectory.resolve(runId).resolve(ANALYTICS_DIRECTORY);
    }

    private Path tableDirectory(String runId, String tableId) {
        return analyticsDirectory(runId).resolve(tableId);
    }

    private static String chunkFileName(TickRange chunk) {
        return String.format(TICK_FORMAT, chunk.minTick()) + "-" + String.format(TICK_FORMAT, chunk.maxTick())
            + CHUNK_SUFFIX;
    }

    private Path chunkFile(Path tableDirectory, TickRange chunk) {
        return tableDirectory.resolve(folderLevels.folderPath(chunk.minTick())).resolve(chunkFileName(chunk));
    }

    /**
     * Reads the range of a chunk's file from its name.
     *
     * @return The range, or empty for a name of another kind
     */
    private static Optional<TickRange> chunkOf(Path file) {
        Matcher matcher = CHUNK_NAME.matcher(file.getFileName().toString());
        if (!matcher.matches()) {
            return Optional.empty();
        }
        long first = Long.parseLong(matcher.group(1));
        long last = Long.parseLong(matcher.group(2));
        return first <= last ? Optional.of(new TickRange(first, last)) : Optional.empty();
    }

    /**
     * Moves a finished file onto its name in one step, replacing a file that stands there.
     * <p>
     * Windows refuses the move while another move onto the same name runs, as two indexers cause
     * that describe the same table when they start; the other move is over a moment later, so a
     * refused move is repeated up to {@code maxRetries} times, after the pause
     * {@link AbstractAnalyticsResource#pauseBeforeRepeat} waits.
     *
     * @throws IOException if the file cannot be moved, also after the last attempt, or the thread
     *                     is interrupted while it waits
     */
    private void moveIntoPlace(Path temp, Path file) throws IOException {
        for (int attempt = 1; ; attempt++) {
            try {
                Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                return;
            } catch (AccessDeniedException e) {
                if (attempt > maxRetries()) {
                    throw e;
                }
                countRepeatedAttempt();
                long pause = pauseBeforeRepeat(attempt, "move a file onto " + file);
                log.debug("Analytics store '{}': attempt {} to move a file onto {} was refused and is repeated after a "
                    + "pause of {} ms", resourceName, attempt, file, pause);
            }
        }
    }

    /**
     * Writes bytes under a name in one step: into a temporary file beside it, then moved onto the
     * name, which replaces a file standing there.
     */
    private void publish(Path file, byte[] content) throws IOException {
        Path temp = temporaryFileFor(file);
        try {
            Files.write(temp, content);
            moveIntoPlace(temp, file);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static Path temporaryFileFor(Path file) {
        return file.resolveSibling(file.getFileName() + "." + UUID.randomUUID() + TEMP_SUFFIX);
    }

    /**
     * Returns the entry of a directory whose name equals the given one but for case, if there is
     * one.
     */
    private static Optional<String> otherCase(Path directory, String name) throws IOException {
        if (!Files.isDirectory(directory)) {
            return Optional.empty();
        }
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(directory)) {
            for (Path entry : entries) {
                String other = entry.getFileName().toString();
                if (other.equalsIgnoreCase(name) && !other.equals(name)) {
                    return Optional.of(other);
                }
            }
        }
        return Optional.empty();
    }

    // ---------------------------------------------------------------- descriptions

    private Optional<TableFile> readTableFile(Path tableDirectory) throws IOException {
        Path file = tableDirectory.resolve(TABLE_FILE);
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        TableFile read = parse(file, TableFile.class);
        if (read.table() == null) {
            throw new IOException("the file " + file + " holds no description");
        }
        return Optional.of(read.cards() == null ? new TableFile(read.table(), List.of()) : read);
    }

    private Optional<TableDescription> readDescription(Path tableDirectory) throws IOException {
        return readTableFile(tableDirectory).map(TableFile::table);
    }

    private <T> T parse(Path file, Type type) throws IOException {
        try {
            T value = gson.fromJson(Files.readString(file, StandardCharsets.UTF_8), type);
            if (value == null) {
                throw new IOException("the file " + file + " is empty");
            }
            return value;
        } catch (JsonParseException e) {
            throw new IOException("the file " + file + " cannot be read: " + e.getMessage(), e);
        }
    }

    /**
     * Tells whether a table holds a file of a chunk, which always holds rows.
     */
    private static boolean holdsRows(Path tableDirectory) throws IOException {
        for (Path file : FileTrees.regularFilesUnder(tableDirectory)) {
            if (chunkOf(file).isPresent()) {
                return true;
            }
        }
        return false;
    }

    // ---------------------------------------------------------------- writing

    /**
     * {@inheritDoc}
     * <p>
     * The description and the cards are written into one file of the table's directory in one
     * step.
     */
    @Override
    public void describeTable(String runId, TableDescription table, List<ManifestEntry> cards) throws IOException {
        validateName("run id", runId);
        Objects.requireNonNull(table, "table");
        Objects.requireNonNull(cards, "cards");
        validateName("table id", table.id());
        validateDescription(table);
        Path tableDirectory = tableDirectory(runId, table.id());
        validateCards(table, cards);
        byte[] content = gson.toJson(new TableFile(table, List.copyOf(cards))).getBytes(StandardCharsets.UTF_8);

        try {
            Optional<String> otherTable = otherCase(tableDirectory.getParent(), table.id());
            if (otherTable.isPresent()) {
                throw new IllegalArgumentException("Table id '" + table.id() + "' differs only in case from the table '"
                    + otherTable.get() + "' of run '" + runId + "'");
            }
            Optional<TableFile> existing = readTableFile(tableDirectory);
            if (existing.isPresent() && !structureOf(existing.get().table()).equals(structureOf(table))
                    && holdsRows(tableDirectory)) {
                throw new IllegalStateException("Table '" + table.id() + "' of run '" + runId
                    + "' holds rows and cannot take another structure: " + difference(existing.get().table(), table));
            }
            Files.createDirectories(tableDirectory);
            publish(tableDirectory.resolve(TABLE_FILE), content);
        } catch (IOException e) {
            throw writeFailure("DESCRIBE_FAILED", "describe", runId, table.id(), e);
        }
        log.debug("Analytics store '{}' described table '{}' of run '{}' with {} card(s)",
            resourceName, table.id(), runId, cards.size());
    }

    /**
     * {@inheritDoc}
     * <p>
     * Each range is written into its own file, one after the other. Two ranges of one call that
     * begin at the same tick and end at different ticks are refused like a range that ends
     * elsewhere than before, and so is a range that begins before tick 0, which has no file name.
     * A row is written into the file of the first of the given ranges that holds its tick.
     */
    @Override
    public void replaceRows(String runId, String tableId, List<TickRange> tickRanges, List<Object[]> rows)
            throws IOException {
        validateName("run id", runId);
        validateName("table id", tableId);
        Path tableDirectory = tableDirectory(runId, tableId);
        Objects.requireNonNull(tickRanges, "tickRanges");
        Objects.requireNonNull(rows, "rows");
        if (tickRanges.isEmpty()) {
            throw new IllegalArgumentException("Rows of table '" + tableId + "' are written with at least one tick range");
        }
        List<TickRange> chunks = distinctChunks(tableId, tickRanges);
        for (TickRange chunk : chunks) {
            if (chunk.minTick() < 0) {
                throw new IllegalArgumentException("The tick range " + chunk + " of table '" + tableId
                    + "' begins before tick 0");
            }
        }
        long start = System.nanoTime();

        TableDescription table;
        Map<TickRange, Path> files = new LinkedHashMap<>();
        try {
            table = readDescription(tableDirectory).orElse(null);
            if (table != null) {
                validateRows(table, tickRanges, rows);
                for (TickRange chunk : chunks) {
                    files.put(chunk, checkedChunkFile(tableDirectory, tableId, chunk));
                }
            }
        } catch (IOException e) {
            throw writeFailure("WRITE_FAILED", "write", runId, tableId, e);
        }
        if (table == null) {
            throw notFound(runId, tableId);
        }

        Map<TickRange, List<Object[]>> rowsByChunk = new LinkedHashMap<>();
        for (TickRange chunk : chunks) {
            rowsByChunk.put(chunk, new ArrayList<>());
        }
        for (Object[] row : rows) {
            long tick = (Long) row[0];
            for (TickRange chunk : chunks) {
                if (tick >= chunk.minTick() && tick <= chunk.maxTick()) {
                    rowsByChunk.get(chunk).add(row);
                    break;
                }
            }
        }

        DuckDBConnection connection = borrow();
        boolean reusable = false;
        try {
            for (TickRange chunk : chunks) {
                writeChunk(connection, table, files.get(chunk), rowsByChunk.get(chunk));
            }
            reusable = true;
        } catch (SQLException | IOException e) {
            throw writeFailure("WRITE_FAILED", "write", runId, tableId, e);
        } finally {
            giveBack(connection, reusable);
        }
        recordWrite(rows.size(), chunks.size(), start);
    }

    /**
     * Returns the file of a chunk, refusing a chunk whose first tick begins a file written before
     * that ends elsewhere.
     */
    private Path checkedChunkFile(Path tableDirectory, String tableId, TickRange chunk) throws IOException {
        Path file = chunkFile(tableDirectory, chunk);
        Path folder = file.getParent();
        if (Files.isDirectory(folder)) {
            String prefix = String.format(TICK_FORMAT, chunk.minTick()) + "-";
            try (DirectoryStream<Path> entries = Files.newDirectoryStream(folder, prefix + "*" + CHUNK_SUFFIX)) {
                for (Path entry : entries) {
                    Optional<TickRange> written = chunkOf(entry);
                    if (written.isPresent() && written.get().maxTick() != chunk.maxTick()) {
                        throw new IllegalArgumentException("The chunk of table '" + tableId + "' that begins at tick "
                            + chunk.minTick() + " was written with the last tick " + written.get().maxTick()
                            + ", not " + chunk.maxTick());
                    }
                }
            }
        }
        return file;
    }

    /**
     * Writes the rows of one chunk into its file in one step, or removes the file when the chunk
     * has no row.
     *
     * @throws IOException if the file cannot be written
     */
    private void writeChunk(DuckDBConnection connection, TableDescription table, Path file, List<Object[]> rows)
            throws SQLException, IOException {
        if (rows.isEmpty()) {
            Files.deleteIfExists(file);
            return;
        }
        Files.createDirectories(file.getParent());
        Path temp = temporaryFileFor(file);
        try {
            stage(connection, table, rows);
            try (Statement statement = connection.createStatement()) {
                statement.execute("COPY (SELECT " + columnList(table, null) + " FROM " + stagingTable()
                    + " ORDER BY " + identifier(TICK) + ") TO " + literal(sqlPath(temp))
                    + " (FORMAT PARQUET, CODEC 'ZSTD')");
                statement.execute("DROP TABLE " + stagingTable());
            }
            moveIntoPlace(temp, file);
        } finally {
            deleteQuietly(temp);
        }
    }

    /**
     * {@inheritDoc}
     * <p>
     * The path of the directory that holds one directory per run.
     */
    @Override
    public String getLocation() {
        return rootDirectory.toString();
    }

    /**
     * {@inheritDoc}
     * <p>
     * Removes the run's {@value #ANALYTICS_DIRECTORY} directory with everything in it. The
     * directory of the run stays, since it holds the batches of the storage resource as well. A
     * run id that differs only in case from the name of a run's directory is a run the store holds
     * nothing of, whatever the file system does with case.
     */
    @Override
    public void deleteRun(String runId) throws IOException {
        validateName("run id", runId);
        try {
            if (!holdsDirectoryNamed(rootDirectory, runId)) {
                return;
            }
            Path analytics = analyticsDirectory(runId);
            if (!Files.isDirectory(analytics)) {
                return;
            }
            Files.walkFileTree(analytics, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                    Files.delete(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path directory, IOException failure) throws IOException {
                    if (failure != null) {
                        throw failure;
                    }
                    Files.delete(directory);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            throw writeFailure("DELETE_FAILED", "delete", runId, null, e);
        }
        log.debug("Analytics store '{}' removed run '{}'", resourceName, runId);
    }

    private static boolean holdsDirectoryNamed(Path directory, String name) throws IOException {
        if (!Files.isDirectory(directory)) {
            return false;
        }
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(directory)) {
            for (Path entry : entries) {
                if (entry.getFileName().toString().equals(name) && Files.isDirectory(entry)) {
                    return true;
                }
            }
        }
        return false;
    }

    // ---------------------------------------------------------------- reading

    /**
     * {@inheritDoc}
     * <p>
     * Not counted among the concurrent reads: it reads directories and the descriptions only.
     */
    @Override
    public List<String> listRunIds() throws IOException {
        List<String> runs = new ArrayList<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(rootDirectory)) {
            for (Path run : entries) {
                if (holdsDescribedTable(run.resolve(ANALYTICS_DIRECTORY))) {
                    runs.add(run.getFileName().toString());
                }
            }
        } catch (IOException e) {
            throw readFailure("READ_FAILED", "list the runs", null, null, e);
        }
        return runs;
    }

    private static boolean holdsDescribedTable(Path analytics) throws IOException {
        if (!Files.isDirectory(analytics)) {
            return false;
        }
        try (DirectoryStream<Path> tables = Files.newDirectoryStream(analytics)) {
            for (Path table : tables) {
                if (Files.isRegularFile(table.resolve(TABLE_FILE))) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Lists the directories of the described tables of a run.
     */
    private List<Path> describedTableDirectories(String runId) throws IOException {
        List<Path> directories = new ArrayList<>();
        Path analytics = analyticsDirectory(runId);
        if (!Files.isDirectory(analytics)) {
            return directories;
        }
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(analytics)) {
            for (Path tableDirectory : entries) {
                if (Files.isRegularFile(tableDirectory.resolve(TABLE_FILE))) {
                    directories.add(tableDirectory);
                }
            }
        }
        return directories;
    }

    /**
     * {@inheritDoc}
     * <p>
     * Not counted among the concurrent reads: it reads the descriptions only.
     */
    @Override
    public AnalyticsCatalog readCatalog(String runId) throws IOException {
        validateName("run id", runId);
        List<TableDescription> tables = new ArrayList<>();
        List<ManifestEntry> cards = new ArrayList<>();
        try {
            for (Path tableDirectory : describedTableDirectories(runId)) {
                Optional<TableFile> table = readTableFile(tableDirectory);
                if (table.isPresent()) {
                    tables.add(table.get().table());
                    cards.addAll(table.get().cards());
                }
            }
        } catch (IOException e) {
            throw readFailure("READ_FAILED", "read the catalog", runId, null, e);
        }
        tables.sort(Comparator.comparing(TableDescription::id));
        cards.sort(Comparator.comparing(card -> card.id));
        return new AnalyticsCatalog(tables, cards);
    }

    /**
     * Reads the smallest tick of the first file and the greatest tick of the last file of every
     * described table of the run.
     */
    @Override
    protected Optional<TickRange> findTickRange(String runId) throws SQLException, IOException {
        List<Path> firstFiles = new ArrayList<>();
        List<Path> lastFiles = new ArrayList<>();
        try {
            for (Path tableDirectory : describedTableDirectories(runId)) {
                outermostFile(tableDirectory, Comparator.naturalOrder()).ifPresent(firstFiles::add);
                outermostFile(tableDirectory, Comparator.reverseOrder()).ifPresent(lastFiles::add);
            }
        } catch (IOException e) {
            throw readFailure("READ_FAILED", "read the tick range", runId, null, e);
        }
        if (firstFiles.isEmpty()) {
            return Optional.empty();
        }
        return tickRangeOf(firstFiles, lastFiles);
    }

    private Optional<TickRange> tickRangeOf(List<Path> firstFiles, List<Path> lastFiles)
            throws SQLException, IOException {
        DuckDBConnection connection = borrow();
        boolean reusable = false;
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("SELECT (SELECT min(" + identifier(TICK) + ") FROM "
                 + parquetFiles(firstFiles) + "), (SELECT max(" + identifier(TICK) + ") FROM "
                 + parquetFiles(lastFiles) + ")")) {
            result.next();
            long first = result.getLong(1);
            Optional<TickRange> range = result.wasNull()
                ? Optional.empty()
                : Optional.of(new TickRange(first, result.getLong(2)));
            reusable = true;
            return range;
        } finally {
            giveBack(connection, reusable);
        }
    }

    /**
     * Finds the file of a table whose name comes first in the given order, descending through the
     * folders in that order and passing over folders that hold no file.
     */
    private static Optional<Path> outermostFile(Path directory, Comparator<String> order) throws IOException {
        List<Path> entries = new ArrayList<>();
        if (!Files.isDirectory(directory)) {
            return Optional.empty();
        }
        try (DirectoryStream<Path> listing = Files.newDirectoryStream(directory)) {
            listing.forEach(entries::add);
        }
        entries.sort(Comparator.comparing(entry -> entry.getFileName().toString(), order));
        for (Path entry : entries) {
            if (Files.isDirectory(entry)) {
                Optional<Path> file = outermostFile(entry, order);
                if (file.isPresent()) {
                    return file;
                }
            } else if (chunkOf(entry).isPresent()) {
                return Optional.of(entry);
            }
        }
        return Optional.empty();
    }

    /**
     * Writes the answer from the files whose chunks overlap the asked ticks.
     */
    @Override
    protected long writeAnswer(String runId, String tableId, Long tickFrom, Long tickTo, Long tickInterval,
                               Path file) throws SQLException, IOException {
        Path tableDirectory = tableDirectory(runId, tableId);
        long from = tickFrom != null ? tickFrom : 0L;
        long to = tickTo != null ? tickTo : Long.MAX_VALUE;
        TableDescription table;
        List<Path> files = new ArrayList<>();
        try {
            table = readDescription(tableDirectory).orElse(null);
            if (table != null) {
                for (Path entry : FileTrees.regularFilesUnder(tableDirectory)) {
                    chunkOf(entry)
                        .filter(chunk -> chunk.minTick() <= to && chunk.maxTick() >= from)
                        .ifPresent(chunk -> files.add(entry));
                }
                files.sort(Comparator.comparing(entry -> entry.getFileName().toString()));
            }
        } catch (IOException e) {
            throw readFailure("READ_FAILED", "read", runId, tableId, e);
        }
        if (table == null) {
            throw notFound(runId, tableId);
        }
        String relation = files.isEmpty() ? emptyRelation(table) : parquetFiles(files);
        DuckDBConnection connection = borrow();
        boolean reusable = false;
        try {
            long rows = copyAnswer(connection, relation, table, tickFrom, tickTo, tickInterval, file);
            reusable = true;
            return rows;
        } finally {
            giveBack(connection, reusable);
        }
    }

    /**
     * Builds a relation with the columns of a table and no row, for a table that holds no file in
     * the asked ticks.
     */
    private static String emptyRelation(TableDescription table) {
        StringBuilder select = new StringBuilder("(SELECT ");
        List<TableDescription.Column> columns = table.columns();
        for (int i = 0; i < columns.size(); i++) {
            if (i > 0) {
                select.append(", ");
            }
            select.append("CAST(NULL AS ").append(columns.get(i).type()).append(") AS ")
                .append(identifier(columns.get(i).name()));
        }
        return select.append(" WHERE false)").toString();
    }

    private static String parquetFiles(List<Path> files) {
        StringBuilder list = new StringBuilder("read_parquet([");
        for (int i = 0; i < files.size(); i++) {
            if (i > 0) {
                list.append(", ");
            }
            list.append(literal(sqlPath(files.get(i))));
        }
        return list.append("])").toString();
    }
}
