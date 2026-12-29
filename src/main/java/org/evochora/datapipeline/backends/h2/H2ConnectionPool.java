package org.evochora.datapipeline.backends.h2;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Optional;

import org.evochora.util.CauseChain;
import org.h2.api.ErrorCode;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariConfigMXBean;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;

/**
 * A HikariCP connection pool on an H2 database, opened for one resource.
 * <p>
 * Every resource that keeps its data in H2 opens its database here, from the values it read from
 * its own settings. This class reads no configuration.
 * <p>
 * Key features:
 * <ul>
 *   <li>The directory of the database file is created before the first connection, so that H2
 *       does not fail on a missing directory with traces of its own.</li>
 *   <li>A database that cannot be opened fails with a message for the operator: a file locked by
 *       another process, wrong credentials, or the cause H2 gave.</li>
 *   <li>The size of the page cache a resource asks for is set through
 *       {@link H2PageCacheRegistry}, which refuses a size that contradicts the one another resource
 *       asked for the same file. Closing the pool gives the resource's claim back.</li>
 * </ul>
 * <p>
 * This class offers the operations of {@link HikariDataSource} the resources use rather than the
 * {@link HikariDataSource} itself, so that a resource cannot close the pool without giving its
 * claim on the page cache back.
 * <p>
 * <strong>Thread Safety:</strong> thread-safe, as {@link HikariDataSource} is.
 */
public final class H2ConnectionPool implements AutoCloseable {

    private static final String H2_URL_PREFIX = "jdbc:h2:";

    /** How the database part of a URL begins for a database in memory. */
    private static final String IN_MEMORY_PREFIX = "mem:";

    private final HikariDataSource dataSource;

    /**
     * The resource's claim on the size of the page cache; null when the resource asked for none or
     * its database lies in memory.
     */
    private final H2PageCacheRegistry.Claim pageCacheClaim;

    private H2ConnectionPool(HikariDataSource dataSource, H2PageCacheRegistry.Claim pageCacheClaim) {
        this.dataSource = dataSource;
        this.pageCacheClaim = pageCacheClaim;
    }

    /**
     * Says what is wrong with a size a resource wants to ask for the page cache, for the resource to
     * report where it reads the size.
     *
     * @param bytes the size, in bytes
     * @return the fault, as the end of a sentence that begins with the setting, or an empty value if
     *         {@link #open} takes the size
     */
    public static Optional<String> faultOfPageCacheSize(long bytes) {
        return H2PageCacheRegistry.faultOfSize(bytes);
    }

    /**
     * Opens a connection pool on an H2 database for a resource and sets the size of the page cache
     * the resource asks for.
     * <p>
     * A size equal to the one in force is not set again, so that the cache another resource on the
     * same file filled stays filled. Without a size, the page cache is left as it is. For a database
     * in memory, which has no page cache, a size does not apply and the pool opens without one.
     *
     * @param resourceName  the name of the resource, used as the pool's name and in messages
     * @param jdbcUrl       the JDBC URL of the database; must not name {@code CACHE_SIZE}
     * @param username      the user to connect as
     * @param password      the user's password
     * @param maxPoolSize   the most connections the pool opens
     * @param minIdle       the fewest idle connections the pool keeps
     * @param pageCacheSize the size of the page cache the resource asks for, in bytes, one in which
     *                      {@link #faultOfPageCacheSize} finds no fault; empty to leave the page cache
     *                      as it is
     * @return the open pool, which the resource closes when it closes
     * @throws IllegalArgumentException if the URL names {@code CACHE_SIZE}, or another resource
     *                                  asked for a different size for the same database file
     * @throws RuntimeException         if the directory of the database cannot be created, or the
     *                                  database cannot be opened or does not answer
     */
    public static H2ConnectionPool open(String resourceName, String jdbcUrl, String username, String password,
                                        int maxPoolSize, int minIdle, Optional<Long> pageCacheSize) {
        H2PageCacheRegistry.refuseSizeInUrl(jdbcUrl);
        String database = database(jdbcUrl);
        if (jdbcUrl.startsWith(H2_URL_PREFIX) && !database.startsWith(IN_MEMORY_PREFIX)) {
            createDatabaseDirectory(database);
        }

        HikariDataSource dataSource =
            startPool(resourceName, jdbcUrl, database, username, password, maxPoolSize, minIdle);
        if (pageCacheSize.isEmpty()) {
            return new H2ConnectionPool(dataSource, null);
        }
        try {
            return new H2ConnectionPool(dataSource,
                H2PageCacheRegistry.claim(resourceName, pageCacheSize.get(), dataSource));
        } catch (SQLException e) {
            dataSource.close();
            throw new RuntimeException(String.format("cannot set the page cache of database %s: %s",
                database, e.getMessage()), e);
        } catch (RuntimeException e) {
            dataSource.close();
            throw e;
        }
    }

    /**
     * Hands out a connection of the pool, waiting for one as HikariCP does.
     *
     * @return a connection, which the caller closes to give it back
     * @throws SQLException if no connection can be had in time, or the caller was interrupted
     */
    public Connection getConnection() throws SQLException {
        return dataSource.getConnection();
    }

    /**
     * Tells whether the pool is closed.
     *
     * @return true once {@link #close()} has run
     */
    public boolean isClosed() {
        return dataSource.isClosed();
    }

    /**
     * Gives the figures of the pool: its connections in use and idle, and the threads waiting.
     *
     * @return HikariCP's view of the running pool
     */
    public HikariPoolMXBean getHikariPoolMXBean() {
        return dataSource.getHikariPoolMXBean();
    }

    /**
     * Gives the settings of the pool that may change while it runs, such as its maximum size.
     *
     * @return HikariCP's settings of the running pool
     */
    public HikariConfigMXBean getHikariConfigMXBean() {
        return dataSource.getHikariConfigMXBean();
    }

    /**
     * Reads the size of the page cache in force for the database, whichever resource set it.
     *
     * @return the size in force, in MB; 0 for a database in memory, which has no page cache
     * @throws SQLException if no connection can be had or H2 does not answer
     */
    public int pageCacheMegabytes() throws SQLException {
        return H2PageCacheRegistry.megabytesInForce(dataSource);
    }

    /**
     * Closes the pool and gives the resource's claim on the size of the page cache back.
     * <p>
     * The database is not shut down: a resource that wants its file written and closed runs
     * {@code SHUTDOWN} first. Safe to call more than once.
     */
    @Override
    public void close() {
        try {
            dataSource.close();
        } finally {
            if (pageCacheClaim != null) {
                H2PageCacheRegistry.release(pageCacheClaim);
            }
        }
    }

    /**
     * Starts the HikariCP pool, which opens its first connections at once.
     * <p>
     * A file locked by another process and wrong credentials are recognised by H2's error codes,
     * carried by an {@link SQLException} anywhere in the cause chain.
     *
     * @param database the database, as {@link #database(String)} derives it
     * @throws RuntimeException with a message for the operator if the database cannot be opened
     */
    private static HikariDataSource startPool(String resourceName, String jdbcUrl, String database,
                                              String username, String password, int maxPoolSize, int minIdle) {
        HikariConfig hikariConfig = new HikariConfig();
        hikariConfig.setJdbcUrl(jdbcUrl);
        hikariConfig.setDriverClassName("org.h2.Driver"); // Explicitly set driver for Fat JAR compatibility
        hikariConfig.setMaximumPoolSize(maxPoolSize);
        hikariConfig.setMinimumIdle(minIdle);
        hikariConfig.setUsername(username);
        hikariConfig.setPassword(password);
        hikariConfig.setPoolName(resourceName);

        try {
            return new HikariDataSource(hikariConfig);
        } catch (RuntimeException e) {
            SQLException h2Failure = CauseChain.find(e, SQLException.class);
            if (carriesErrorCode(e, ErrorCode.DATABASE_ALREADY_OPEN_1)) {
                throw new RuntimeException(String.format(
                    "database file %s.mv.db is in use by another process", database), e);
            }
            if (carriesErrorCode(e, ErrorCode.WRONG_USER_OR_PASSWORD)) {
                throw new RuntimeException(String.format("wrong user name or password for database %s", database), e);
            }
            throw new RuntimeException(String.format("cannot open database %s: %s",
                database, h2Failure != null ? h2Failure.getMessage() : e.getMessage()), e);
        }
    }

    /**
     * Tells whether an {@link SQLException} in the cause chain of a failure carries an H2 error code.
     *
     * @param failure   the failure
     * @param errorCode the code, one of {@link ErrorCode}
     * @return true if any link of the chain is an {@link SQLException} with that code
     */
    private static boolean carriesErrorCode(Throwable failure, int errorCode) {
        return CauseChain.links(failure).stream()
            .anyMatch(link -> link instanceof SQLException sqlException && sqlException.getErrorCode() == errorCode);
    }

    /**
     * Derives the database a JDBC URL names: what lies between {@code jdbc:h2:}, or
     * {@code jdbc:h2:file:}, and the first setting. {@code jdbc:h2:/data/db;MODE=PostgreSQL} and
     * {@code jdbc:h2:file:/data/db} both name the file {@code /data/db}, to which H2 adds
     * {@code .mv.db}; {@code jdbc:h2:mem:index} names the database {@code mem:index} in memory.
     *
     * @param jdbcUrl the JDBC URL of the database
     * @return the path of the database file, or the name of a database in memory
     */
    private static String database(String jdbcUrl) {
        String database = jdbcUrl.startsWith(H2_URL_PREFIX) ? jdbcUrl.substring(H2_URL_PREFIX.length()) : jdbcUrl;
        if (database.startsWith("file:")) {
            database = database.substring("file:".length());
        }
        int semicolonIndex = database.indexOf(';');
        return semicolonIndex >= 0 ? database.substring(0, semicolonIndex) : database;
    }

    /**
     * Creates the directory of the database file if it does not exist, before the first connection.
     * <p>
     * H2 would fail on a missing directory, or on a file system that is not mounted, with stack
     * traces of its own; checked here, the failure is one message naming the directory.
     *
     * @param databaseFile the path of the database file, as {@link #database(String)} derives it
     * @throws RuntimeException if the directory cannot be created
     */
    private static void createDatabaseDirectory(String databaseFile) {
        Path directory = Path.of(databaseFile).toAbsolutePath().getParent();
        if (directory == null || Files.isDirectory(directory)) {
            return;
        }
        try {
            Files.createDirectories(directory);
        } catch (IOException e) {
            throw new RuntimeException(String.format("cannot create directory %s for database %s%s",
                directory, databaseFile, e.getMessage() != null ? ": " + e.getMessage() : ""), e);
        }
    }
}
