package org.evochora.datapipeline.resources.database;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Comparator;
import java.util.Map;
import java.util.UUID;

import org.evochora.datapipeline.api.resources.database.IDatabaseReader;
import org.evochora.datapipeline.api.resources.IResource;
import org.evochora.datapipeline.backends.h2.H2SchemaUtil;
import org.evochora.junit.extensions.logging.ExpectLog;
import org.evochora.junit.extensions.logging.LogLevel;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Unit tests for H2Database resource.
 * <p>
 * Tests focus on schema name sanitization logic without requiring actual database operations.
 */
@Tag("unit")
@ExtendWith(LogWatchExtension.class)
class H2DatabaseTest {

    private H2Database database;
    private Path tempDbDirectory;

    @BeforeEach
    void setUp() {
        // Use in-memory database for testing
        String dbUrl = "jdbc:h2:mem:test-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;MODE=PostgreSQL";
        Config config = ConfigFactory.parseString("jdbc-url = \"" + dbUrl + "\"")
            .withFallback(H2DatabaseConfigs.settingsWithoutChunks());
        database = new H2Database("test-db", config);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (database != null) {
            database.close();
        }
        // Clean up temporary database directories created during tests
        if (tempDbDirectory != null && Files.exists(tempDbDirectory)) {
            Files.walk(tempDbDirectory)
                .sorted(Comparator.reverseOrder())
                .map(Path::toFile)
                .forEach(file -> {
                    if (!file.delete()) {
                        System.err.println("Failed to delete: " + file);
                    }
                });
            tempDbDirectory = null;
        }
    }

    // ===== Tests for JDBC URL Construction =====

    @Test
    void testJdbcUrl_MissingConfiguration() {
        // When jdbc-url is not provided, it should throw exception
        Config config = H2DatabaseConfigs.settingsWithoutChunks();
        
        InvalidConfigurationException exception = assertThrows(
            InvalidConfigurationException.class,
            () -> new H2Database("test", config)
        );
        
        assertEquals("setting 'jdbc-url' is missing", exception.getMessage());
    }

    @Test
    void testJdbcUrl_WithUndefinedVariable() {
        // When jdbc-url contains undefined variable, HOCON's resolve() throws ConfigException.UnresolvedSubstitution
        com.typesafe.config.ConfigException.UnresolvedSubstitution exception = assertThrows(
            com.typesafe.config.ConfigException.UnresolvedSubstitution.class,
            () -> ConfigFactory.parseString(
                "jdbc-url = \"jdbc:h2:\"${this_var_does_not_exist_9999}\"/data;MODE=PostgreSQL\""
            ).resolve()
        );
        
        assertTrue(exception.getMessage().contains("this_var_does_not_exist_9999"));
    }

    // ===== Tests for Connection Acquisition =====

    @Test
    void anInterruptedWaitForAConnectionIsNoDatabaseError() throws Exception {
        // A pool of one connection, which a reader holds, so that the next request has to wait
        String dbUrl = "jdbc:h2:mem:test-interrupt-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;MODE=PostgreSQL";
        String runId = "run-" + UUID.randomUUID();
        try (Connection setup = DriverManager.getConnection(dbUrl, "sa", "")) {
            H2SchemaUtil.setupRunSchema(setup, runId, (connection, schemaName) -> { });
        }
        H2Database pool = new H2Database("interrupt-db",
                ConfigFactory.parseString("jdbc-url = \"" + dbUrl + "\"\nmax-pool-size = 1")
                    .withFallback(H2DatabaseConfigs.settingsWithoutChunks()));
        try (IDatabaseReader _ = pool.createReader(runId)) {
            // The waiting caller is being stopped, as a service is when its node shuts down
            Thread.currentThread().interrupt();
            assertThrows(SQLException.class, pool::findLatestRunId);

            assertTrue(Thread.interrupted(), "the interrupt flag must survive the failed acquisition");
            assertTrue(pool.getErrors().isEmpty(), "an interrupted wait is no error of the database");
        } finally {
            pool.close();
        }
    }

    // ===== Tests for Metrics =====

    @Test
    void testMetrics_PoolMetricsAvailable() {
        // Verify that HikariCP pool metrics are exposed
        Map<String, Number> metrics = database.getMetrics();
        
        // Base metrics (from AbstractDatabaseResource)
        assertNotNull(metrics.get("queries_executed"));
        assertNotNull(metrics.get("rows_inserted"));
        
        // H2-specific pool metrics (should be available even without active queries)
        assertNotNull(metrics.get("h2_pool_active_connections"), "Should expose active connections metric");
        assertNotNull(metrics.get("h2_pool_idle_connections"), "Should expose idle connections metric");
        assertNotNull(metrics.get("h2_pool_total_connections"), "Should expose total connections metric");
        assertNotNull(metrics.get("h2_pool_threads_awaiting"), "Should expose threads awaiting metric");
        
        // Verify initial state (no active connections yet)
        assertEquals(0, metrics.get("h2_pool_active_connections").intValue(),
                "Active connections should be 0 initially");
    }

    @Test
    void testMetrics_DiskWriteRate() {
        // Verify disk write rate metric is available
        Map<String, Number> metrics = database.getMetrics();
        
        assertNotNull(metrics.get("h2_disk_writes_per_sec"), "Should expose disk writes per second");
        
        // Initial value should be 0 (no operations yet)
        assertEquals(0.0, metrics.get("h2_disk_writes_per_sec").doubleValue(), 0.01);
    }

    @Test
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "H2 database 'test-db' cannot acquire a connection for .*")
    void testFailedConnectionAcquisition_MarksResourceFailed() {
        assertTrue(database.isHealthy(), "Fresh database should be healthy");
        assertEquals(IResource.UsageState.ACTIVE, database.getUsageState());

        // A closed pool can no longer hand out connections, which makes the database
        // unusable for every caller - the same observable condition as a dead H2 store.
        H2Database closed = database;
        database = null;
        closed.close();

        assertThrows(SQLException.class, () -> closed.createReader("SIM_TEST"));

        assertFalse(closed.isHealthy(), "Database that cannot hand out connections is not healthy");
        assertEquals(IResource.UsageState.FAILED, closed.getUsageState());
        assertTrue(closed.getErrors().stream()
                .anyMatch(error -> "CONNECTION_ACQUIRE_FAILED".equals(error.errorType())),
            "Failed acquisition must be recorded so the resource state is visible");
    }
}


