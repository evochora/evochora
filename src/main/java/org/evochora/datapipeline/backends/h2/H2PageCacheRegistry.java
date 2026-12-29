package org.evochora.datapipeline.backends.h2;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import javax.sql.DataSource;

/**
 * Registry of the sizes the resources in this JVM asked for the page cache of the H2 databases they
 * open: it sets a size, refuses a size that contradicts one in force, and knows who asked for which.
 * <p>
 * The page cache belongs to the database file, not to a connection and not to a resource: every
 * resource of this JVM that opens the same file shares it. H2 applies a {@code CACHE_SIZE} named in
 * a JDBC URL with every connection opened with that URL, and setting the size empties the cache even
 * when the size does not change. A pool opens connections again and again, so a size in the URL
 * would empty the cache again and again; a resource therefore hands its size over here, and a URL
 * that names one is refused.
 * <p>
 * Key features:
 * <ul>
 *   <li>A size already in force is not set again, so a second resource on a file leaves the cache
 *       the first one filled as it is.</li>
 *   <li>Two resources that ask for different sizes for one file are refused, whichever of them
 *       opens it second, naming both; neither size wins silently. Which file a connection works
 *       on is asked of H2, so two spellings of one path in two URLs make no difference.</li>
 *   <li>A file's sizes are forgotten with the last claim on it, so that a resource may ask for
 *       another size once every resource that asked for the earlier one has closed its pool.</li>
 *   <li>Files are independent of each other.</li>
 * </ul>
 * <p>
 * A resource does not call this class. It asks {@link H2ConnectionPool} for its size, which claims
 * it here and gives the claim back when it is closed.
 * <p>
 * A resource asks for a size in bytes. It is a whole number of megabytes, the unit in which H2 keeps
 * and reports the size and in which the sizes are compared here. They are converted to kilobytes only
 * for {@code SET CACHE_SIZE}, which takes that unit.
 * <p>
 * <strong>Thread Safety:</strong> the claims are static state, guarded by {@code claimLock}, which
 * is held from the comparison of a size with the claims to the claim's registration, so that two
 * resources opening one file at the same time cannot both pass the comparison.
 */
final class H2PageCacheRegistry {

    /** The kilobytes of one megabyte; {@code SET CACHE_SIZE} takes kilobytes. */
    private static final int KILOBYTES_PER_MEGABYTE = 1024;

    /** The bytes of one megabyte. */
    private static final long BYTES_PER_MEGABYTE = 1024L * KILOBYTES_PER_MEGABYTE;

    /** The largest size {@code SET CACHE_SIZE} takes, in megabytes: its kilobytes must fit an int. */
    private static final int MAX_MEGABYTES = Integer.MAX_VALUE / KILOBYTES_PER_MEGABYTE;

    /** The claims on each database file, keyed by the file as H2 reports it. Guarded by {@code claimLock}. */
    private static final Map<String, List<Claim>> claimsByFile = new HashMap<>();

    /** Synchronizes the comparison, setting and release of claims. */
    private static final Object claimLock = new Object();

    /** Not instantiable: this class holds only static state. */
    private H2PageCacheRegistry() {
    }

    /**
     * The size one resource asked for the page cache of one database file.
     * <p>
     * Every claim is an object of its own, even where two of them carry the same values, so that
     * releasing one leaves the other in place.
     */
    static final class Claim {

        private final String file;
        private final String resourceName;
        private final int megabytes;

        private Claim(String file, String resourceName, int megabytes) {
            this.file = file;
            this.resourceName = resourceName;
            this.megabytes = megabytes;
        }
    }

    /**
     * Refuses a JDBC URL that names the size of the page cache.
     *
     * @param jdbcUrl the JDBC URL of the resource
     * @throws IllegalArgumentException if the URL names {@code CACHE_SIZE}
     */
    static void refuseSizeInUrl(String jdbcUrl) {
        if (jdbcUrl.toUpperCase(Locale.ROOT).contains(";CACHE_SIZE=")) {
            throw new IllegalArgumentException("jdbc-url names CACHE_SIZE, with which H2 empties the page cache"
                + " for every new connection: remove it and set cache-size instead");
        }
    }

    /**
     * Says what is wrong with a size for the page cache.
     * <p>
     * H2 would raise a size below one megabyte to one without saying so, it keeps and reports whole
     * megabytes only, and {@code SET CACHE_SIZE} takes no size whose kilobytes exceed an int.
     *
     * @param bytes the size, in bytes
     * @return the fault, as the end of a sentence that begins with the setting, or an empty value if H2
     *         can be given the size
     */
    static Optional<String> faultOfSize(long bytes) {
        if (bytes < BYTES_PER_MEGABYTE) {
            return Optional.of("must be at least 1MiB");
        }
        if (bytes % BYTES_PER_MEGABYTE != 0) {
            return Optional.of("must be a multiple of 1MiB");
        }
        if (bytes / BYTES_PER_MEGABYTE > MAX_MEGABYTES) {
            return Optional.of("must be at most " + MAX_MEGABYTES + "MiB");
        }
        return Optional.empty();
    }

    /**
     * Claims a size for the page cache of a database, and sets it unless it is in force already.
     * <p>
     * The size is compared with the claims other resources hold on the same file; any of them with
     * a different size refuses this one. The size must be one in which {@link #faultOfSize(long)} finds
     * no fault. The claim is registered only once the connection
     * this takes from the data source has been given back, so that a failure leaves no claim behind.
     * A database in memory has no page cache: for it nothing is set, compared or registered.
     *
     * @param resourceName the resource that asks for the size, named in a refusal
     * @param bytes        the size asked for, in bytes
     * @param dataSource   the data source of the resource, which opens the database
     * @return the claim, to be given back through {@link #release(Claim)}; null for a database in
     *         memory
     * @throws IllegalArgumentException if another resource holds a claim with a different size on
     *                                  the same file
     * @throws SQLException             if no connection can be had or H2 does not answer a statement
     */
    static Claim claim(String resourceName, long bytes, DataSource dataSource) throws SQLException {
        int megabytes = Math.toIntExact(bytes / BYTES_PER_MEGABYTE);
        synchronized (claimLock) {
            String file;
            try (Connection connection = dataSource.getConnection();
                 Statement statement = connection.createStatement()) {
                file = databaseFile(statement);
                if (file == null) {
                    return null;
                }
                for (Claim other : claimsByFile.getOrDefault(file, List.of())) {
                    if (other.megabytes != megabytes) {
                        throw new IllegalArgumentException(String.format(
                            "sets cache-size = %dMiB and '%s' sets cache-size = %dMiB for database %s,"
                                + " which has one page cache: give both the same size",
                            megabytes, other.resourceName, other.megabytes, file));
                    }
                }
                if (megabytesInForce(statement) != megabytes) {
                    statement.execute("SET CACHE_SIZE " + megabytes * KILOBYTES_PER_MEGABYTE);
                }
            }
            Claim claim = new Claim(file, resourceName, megabytes);
            claimsByFile.computeIfAbsent(file, key -> new ArrayList<>()).add(claim);
            return claim;
        }
    }

    /**
     * Gives a claim back. The size stays in force; it no longer binds a resource that opens the
     * file later.
     * <p>
     * Safe to call for a claim already given back (no-op).
     *
     * @param claim the claim {@link #claim(String, long, DataSource)} returned
     */
    static void release(Claim claim) {
        synchronized (claimLock) {
            List<Claim> claims = claimsByFile.get(claim.file);
            if (claims != null && claims.remove(claim) && claims.isEmpty()) {
                claimsByFile.remove(claim.file);
            }
        }
    }

    /**
     * Reads the size of the page cache in force for a database.
     *
     * @param dataSource a data source that opens the database
     * @return the size in force, in MB; 0 for a database in memory, which has no page cache
     * @throws SQLException if no connection can be had or H2 does not answer the statement
     */
    static int megabytesInForce(DataSource dataSource) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            return megabytesInForce(statement);
        }
    }

    private static int megabytesInForce(Statement statement) throws SQLException {
        try (ResultSet result = statement.executeQuery(
                "SELECT SETTING_VALUE FROM INFORMATION_SCHEMA.SETTINGS WHERE SETTING_NAME = 'info.CACHE_MAX_SIZE'")) {
            return result.next() ? Integer.parseInt(result.getString(1)) : 0;
        }
    }

    /** The file of the database a statement works on, as H2 reports it; null for a database in memory. */
    private static String databaseFile(Statement statement) throws SQLException {
        try (ResultSet result = statement.executeQuery("SELECT DATABASE_PATH()")) {
            result.next();
            return result.getString(1);
        }
    }
}
