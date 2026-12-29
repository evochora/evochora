package org.evochora.datapipeline.backends.h2;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;

import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.h2.mvstore.MVStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests of {@link H2ConnectionPool} and the size of the page cache it sets through
 * {@link H2PageCacheRegistry}.
 * <p>
 * The page cache exists only for a database in a file, so the tests open files in a temporary
 * directory. Their URLs keep a database open after its last connection, as the shipped
 * configuration does, so that a size outlasts the pool that set it; every test closes its pools
 * and shuts its databases down at its end, which also gives the pools' claims back.
 */
@Tag("integration")
@ExtendWith(LogWatchExtension.class)
class H2ConnectionPoolTest {

    private static final long MEGABYTE = 1024 * 1024;
    private static final int SIZE = 64;
    private static final int OTHER_SIZE = 32;
    private static final int ROWS = 500;

    @TempDir
    Path directory;

    private final List<H2ConnectionPool> pools = new ArrayList<>();
    private final Set<String> databases = new LinkedHashSet<>();

    @AfterEach
    void closePoolsAndShutDownDatabases() throws SQLException {
        pools.forEach(H2ConnectionPool::close);
        for (String url : databases) {
            try (Connection connection = DriverManager.getConnection(url, "sa", "");
                 Statement statement = connection.createStatement()) {
                statement.execute("SHUTDOWN");
            }
        }
    }

    @Test
    @DisplayName("A URL that names CACHE_SIZE, in whatever case, is refused before anything is opened")
    void refusesAUrlThatNamesTheCacheSize() {
        assertThatThrownBy(() -> open("index-database", url("db") + ";cache_size=65536", OptionalInt.empty()))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("CACHE_SIZE")
            .hasMessageContaining("cache-size");
        assertThat(directory.resolve("db.mv.db")).doesNotExist();
    }

    @Test
    @DisplayName("A size below one megabyte, between two megabytes or too large for H2 is a fault")
    void refusesASizeH2CannotBeGiven() {
        long largest = Integer.MAX_VALUE / 1024 * MEGABYTE;

        assertThat(H2ConnectionPool.faultOfPageCacheSize(0)).contains("must be at least 1MiB");
        assertThat(H2ConnectionPool.faultOfPageCacheSize(MEGABYTE - 1)).contains("must be at least 1MiB");
        assertThat(H2ConnectionPool.faultOfPageCacheSize(MEGABYTE)).isEmpty();
        assertThat(H2ConnectionPool.faultOfPageCacheSize(64_000_000)).contains("must be a multiple of 1MiB");
        assertThat(H2ConnectionPool.faultOfPageCacheSize(largest)).isEmpty();
        assertThat(H2ConnectionPool.faultOfPageCacheSize(largest + MEGABYTE)).contains("must be at most 2097151MiB");
    }

    @Test
    @DisplayName("The size asked for is in force, also for a connection opened without the pool")
    void setsTheSizeAskedFor() throws SQLException {
        H2ConnectionPool pool = open("index-database", url("db"), OptionalInt.of(SIZE));

        assertThat(pool.pageCacheMegabytes()).isEqualTo(SIZE);
        try (Connection connection = DriverManager.getConnection(url("db"), "sa", "")) {
            assertThat(megabytesInForce(connection)).isEqualTo(SIZE);
        }
    }

    @Test
    @DisplayName("A pool without a size leaves the size in force as it is")
    void aPoolWithoutASizeSetsNothing() throws SQLException {
        open("index-database", url("db"), OptionalInt.of(SIZE));

        H2ConnectionPool withoutSize = open("batch-topic", url("db"), OptionalInt.empty());

        assertThat(withoutSize.pageCacheMegabytes()).isEqualTo(SIZE);
    }

    @Test
    @DisplayName("A second pool on the same file with the same size sets nothing, and the cache stays filled")
    void theSameSizeForOneFileIsNotSetAgain() throws SQLException {
        H2ConnectionPool first = open("index-database", url("db"), OptionalInt.of(SIZE));
        try (Connection connection = first.getConnection()) {
            fillAndReadTwice(connection);
            assertThat(cacheHitRatio(connection)).isPositive();

            open("batch-topic", spelledDifferently("db"), OptionalInt.of(SIZE));

            assertThat(cacheHitRatio(connection)).isPositive();
        }
    }

    @Test
    @DisplayName("A size set once outlives new connections, while a URL naming CACHE_SIZE empties the cache")
    void aSizeSetOnceOutlivesNewConnections() throws SQLException {
        H2ConnectionPool pool = open("index-database", url("db"), OptionalInt.of(SIZE));
        try (Connection connection = pool.getConnection()) {
            fillAndReadTwice(connection);

            try (Connection newConnection = DriverManager.getConnection(url("db"), "sa", "")) {
                assertThat(cacheHitRatio(newConnection)).isPositive();
            }
            try (Connection namingTheSize = DriverManager.getConnection(url("db") + ";CACHE_SIZE=" + SIZE * 1024, "sa", "")) {
                assertThat(cacheHitRatio(namingTheSize)).isZero();
            }
        }
    }

    @Test
    @DisplayName("Two sizes for one file are refused naming both sizes and the other resource, and the size in force stays")
    void twoSizesForOneFileAreRefused() throws SQLException {
        H2ConnectionPool first = open("index-database", url("db"), OptionalInt.of(SIZE));

        assertThatThrownBy(() -> open("batch-topic", spelledDifferently("db"), OptionalInt.of(OTHER_SIZE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("sets cache-size = " + OTHER_SIZE + "MiB and 'index-database' sets cache-size = " + SIZE
                + "MiB for database ");

        assertThat(first.pageCacheMegabytes()).isEqualTo(SIZE);
    }

    @Test
    @DisplayName("Another size for a file is taken once every pool that asked for the earlier one is closed")
    void anotherSizeIsTakenOnceTheEarlierClaimsAreGivenBack() throws SQLException {
        H2ConnectionPool first = open("index-database", url("db"), OptionalInt.of(SIZE));
        H2ConnectionPool second = open("batch-topic", url("db"), OptionalInt.of(SIZE));
        first.close();

        assertThatThrownBy(() -> open("metadata-topic", url("db"), OptionalInt.of(OTHER_SIZE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("batch-topic");

        second.close();
        H2ConnectionPool third = open("metadata-topic", url("db"), OptionalInt.of(OTHER_SIZE));

        assertThat(third.pageCacheMegabytes()).isEqualTo(OTHER_SIZE);
    }

    @Test
    @DisplayName("Databases in different files keep their own sizes")
    void differentFilesAreIndependent() throws SQLException {
        H2ConnectionPool one = open("index-database", url("one"), OptionalInt.of(SIZE));
        H2ConnectionPool other = open("batch-topic", url("other"), OptionalInt.of(OTHER_SIZE));

        assertThat(one.pageCacheMegabytes()).isEqualTo(SIZE);
        assertThat(other.pageCacheMegabytes()).isEqualTo(OTHER_SIZE);
    }

    @Test
    @DisplayName("A size does not apply to a database in memory: the pools open, compare nothing and report no page cache")
    void aSizeDoesNotApplyToADatabaseInMemory() throws SQLException {
        String memory = "jdbc:h2:mem:" + directory.getFileName() + ";DB_CLOSE_DELAY=-1";

        H2ConnectionPool withSize = open("index-database", memory, OptionalInt.of(SIZE));
        H2ConnectionPool withOtherSize = open("batch-topic", memory, OptionalInt.of(OTHER_SIZE));

        assertThat(withSize.pageCacheMegabytes()).isZero();
        assertThat(withOtherSize.pageCacheMegabytes()).isZero();
    }

    @Test
    @DisplayName("A refused pool is closed: none of its connections stays open")
    void aRefusedPoolIsClosed() throws SQLException {
        // A pool of exactly one connection, so that every further session on the database would
        // belong to the refused pool
        H2ConnectionPool first = H2ConnectionPool.open("index-database", url("db"), "sa", "", 1, 1, Optional.of(SIZE * MEGABYTE));
        pools.add(first);
        databases.add(url("db"));

        assertThatThrownBy(() -> open("batch-topic", url("db"), OptionalInt.of(OTHER_SIZE)))
            .isInstanceOf(IllegalArgumentException.class);

        try (Connection connection = first.getConnection();
             Statement statement = connection.createStatement();
             ResultSet sessions = statement.executeQuery("SELECT COUNT(*) FROM INFORMATION_SCHEMA.SESSIONS")) {
            assertThat(sessions.next()).isTrue();
            assertThat(sessions.getLong(1)).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("A database file locked elsewhere is named by its path, without the URL's settings")
    void aLockedDatabaseFileIsNamedByItsPath() {
        // An MVStore opened on the file holds its lock, as another process holding the database would
        Path file = directory.resolve("db.mv.db");
        MVStore lockHolder = new MVStore.Builder().fileName(file.toString()).open();
        try {
            assertThatThrownBy(() -> open("index-database", url("db") + ";MODE=PostgreSQL", OptionalInt.empty()))
                .hasMessage("database file " + file + " is in use by another process");
        } finally {
            lockHolder.close();
        }
    }

    @Test
    @DisplayName("Wrong credentials for an existing database are named as such")
    void wrongCredentialsAreNamedAsSuch() throws SQLException {
        DriverManager.getConnection(url("db"), "sa", "").close();
        databases.add(url("db"));

        assertThatThrownBy(() -> H2ConnectionPool.open("index-database", url("db"), "sa", "wrong", 2, 1, Optional.empty()))
            .hasMessage("wrong user name or password for database " + directory.resolve("db").toAbsolutePath());
    }

    @Test
    @DisplayName("Any other failure to open a database names the database and H2's message")
    void anyOtherFailureNamesTheDatabaseAndH2sMessage() {
        assertThatThrownBy(() -> open("index-database", url("db") + ";NO_SUCH_SETTING=1", OptionalInt.empty()))
            .hasMessageStartingWith("cannot open database " + directory.resolve("db").toAbsolutePath() + ": ")
            .hasMessageContaining("NO_SUCH_SETTING");
    }

    @Test
    @DisplayName("A directory that cannot be created names the directory and the database")
    void aDirectoryThatCannotBeCreatedNamesTheDirectoryAndTheDatabase() throws IOException {
        // A file where a directory of the database's path has to be
        Path blocker = Files.createFile(directory.resolve("blocker"));
        Path databaseFile = blocker.resolve("sub").resolve("db").toAbsolutePath();

        assertThatThrownBy(() -> open("index-database", "jdbc:h2:" + databaseFile, OptionalInt.empty()))
            .hasMessageStartingWith("cannot create directory " + databaseFile.getParent() + " for database "
                + databaseFile + ": ");
    }

    @Test
    @DisplayName("A path that passes through a missing directory with .. creates no directory on the detour")
    void aPathWithADetourCreatesNoDirectoryOnTheDetour() {
        open("index-database", spelledDifferently("db"), OptionalInt.empty());

        assertThat(directory.resolve("detour")).doesNotExist();
    }

    @Test
    @DisplayName("Closing a pool twice gives its claim back once and fails on neither call")
    void closingTwiceIsHarmless() throws SQLException {
        H2ConnectionPool pool = open("index-database", url("db"), OptionalInt.of(SIZE));
        H2ConnectionPool sameSize = open("batch-topic", url("db"), OptionalInt.of(SIZE));

        pool.close();
        pool.close();

        assertThat(pool.isClosed()).isTrue();
        assertThatThrownBy(() -> open("metadata-topic", url("db"), OptionalInt.of(OTHER_SIZE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("batch-topic");
        assertThat(sameSize.isClosed()).isFalse();
    }

    /**
     * Opens a pool and remembers it and its database for the clean-up. A refused pool leaves
     * nothing to clean up: a refusal for its URL comes before anything is opened, and one
     * for the file comes after another pool of the test opened that file.
     */
    private H2ConnectionPool open(String resourceName, String jdbcUrl, OptionalInt megabytes) {
        H2ConnectionPool pool = H2ConnectionPool.open(resourceName, jdbcUrl, "sa", "", 2, 1,
            megabytes.isPresent() ? Optional.of(megabytes.getAsInt() * MEGABYTE) : Optional.empty());
        pools.add(pool);
        databases.add(jdbcUrl);
        return pool;
    }

    private String url(String file) {
        return "jdbc:h2:" + directory.resolve(file).toAbsolutePath() + ";DB_CLOSE_DELAY=-1";
    }

    /** The URL of {@link #url(String)}, reached over a path with a detour. */
    private String spelledDifferently(String file) {
        return "jdbc:h2:" + directory.resolve("detour").resolve("..").resolve(file).toAbsolutePath()
            + ";DB_CLOSE_DELAY=-1";
    }

    /** Writes rows to disk and reads each of them twice, so that the second reading hits the cache. */
    private static void fillAndReadTwice(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE rows_of_bytes (id INT PRIMARY KEY, bytes VARBINARY)");
        }
        try (PreparedStatement insert = connection.prepareStatement("INSERT INTO rows_of_bytes VALUES (?, ?)")) {
            byte[] bytes = new byte[4096];
            for (int id = 0; id < ROWS; id++) {
                insert.setInt(1, id);
                insert.setBytes(2, bytes);
                insert.addBatch();
            }
            insert.executeBatch();
        }
        try (Statement statement = connection.createStatement()) {
            statement.execute("CHECKPOINT");
        }
        for (int reading = 0; reading < 2; reading++) {
            try (PreparedStatement select = connection.prepareStatement("SELECT bytes FROM rows_of_bytes WHERE id = ?")) {
                for (int id = 0; id < ROWS; id++) {
                    select.setInt(1, id);
                    try (ResultSet result = select.executeQuery()) {
                        assertThat(result.next()).isTrue();
                    }
                }
            }
        }
    }

    private static int cacheHitRatio(Connection connection) throws SQLException {
        return Integer.parseInt(setting(connection, "info.CACHE_HIT_RATIO"));
    }

    private static int megabytesInForce(Connection connection) throws SQLException {
        return Integer.parseInt(setting(connection, "info.CACHE_MAX_SIZE"));
    }

    private static String setting(Connection connection, String name) throws SQLException {
        try (PreparedStatement select = connection.prepareStatement(
                "SELECT SETTING_VALUE FROM INFORMATION_SCHEMA.SETTINGS WHERE SETTING_NAME = ?")) {
            select.setString(1, name);
            try (ResultSet result = select.executeQuery()) {
                assertThat(result.next()).isTrue();
                return result.getString(1);
            }
        }
    }
}
