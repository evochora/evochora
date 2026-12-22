package org.evochora.datapipeline.resources.topics;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalInt;
import java.util.concurrent.atomic.AtomicLong;

import org.evochora.datapipeline.api.memory.IMemoryEstimatable;
import org.evochora.datapipeline.api.memory.MemoryEstimate;
import org.evochora.datapipeline.api.memory.SimulationParameters;
import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.api.resources.topics.ITopicReader;
import org.evochora.datapipeline.api.resources.topics.ITopicWriter;
import org.evochora.datapipeline.backends.h2.H2ConnectionPool;
import org.evochora.datapipeline.backends.h2.H2SchemaUtil;
import org.evochora.util.ConfigReader;
import org.h2.api.ErrorCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.protobuf.Message;
import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Acknowledgment token for H2-based topics.
 * <p>
 * Contains both the row ID and claim version to enable stale ACK detection.
 * When a message is reassigned (timeout), the claim version is incremented.
 * This prevents the original (stale) consumer from successfully acknowledging
 * a message that was already reassigned to another consumer.
 *
 * @param rowId The database row ID (primary key).
 * @param claimVersion The claim version at the time of read (for stale ACK detection).
 */
record AckToken(long rowId, int claimVersion) {}

/**
 * H2 database-based topic implementation with HikariCP connection pooling.
 * <p>
 * This implementation uses an H2 file-based database to provide:
 * <ul>
 *   <li><strong>Persistence:</strong> Messages survive process restarts</li>
 *   <li><strong>Multi-Writer:</strong> Concurrent writes via H2 MVCC and HikariCP pooling</li>
 *   <li><strong>Connection Pooling:</strong> HikariCP for efficient connection management</li>
 *   <li><strong>Explicit ACK:</strong> Junction table tracks acknowledgments per consumer group</li>
 *   <li><strong>Consumer Groups:</strong> Junction table ensures proper isolation</li>
 *   <li><strong>Competing Consumers:</strong> A reader claims a message for its consumer group
 *       with a row in the junction table; a claim not acknowledged within {@code claimTimeout}
 *       can be taken over</li>
 *   <li><strong>Permanent Storage:</strong> Messages never deleted (historical replay support)</li>
 *   <li><strong>Type Agnostic:</strong> Dynamic type resolution from google.protobuf.Any (no config needed)</li>
 *   <li><strong>Simplicity:</strong> Standard JDBC, no API limitations</li>
 * </ul>
 * <p>
 * <strong>Thread Safety:</strong>
 * This class is thread-safe. Multiple writers and readers can operate concurrently.
 * HikariCP manages connection thread safety internally.
 *
 * @param <T> The message type (must be a Protobuf {@link Message}).
 */
public class H2TopicResource<T extends Message> extends AbstractTopicResource<T, AckToken> 
        implements IMemoryEstimatable {
    
    private static final Logger log = LoggerFactory.getLogger(H2TopicResource.class);
    
    /** The settings of this topic, which its readers read as well; never null. */
    private final Config settings;
    private final H2ConnectionPool connectionPool;
    private final int claimTimeoutSeconds;  // 0 = disabled, > 0 = timeout for stuck message reassignment
    private final long pollIntervalMs;  // Pause between two read attempts while a reader waits for a message
    private final AtomicLong stuckMessagesReassigned;  // O(1) metric for reassignments
    // Note: writeThroughput and readThroughput are now inherited from AbstractTopicResource
    
    // Synchronization for schema setup
    private final Object initLock = new Object();
    
    // Centralized table names (shared by all topics)
    private static final String MESSAGES_TABLE = "topic_messages";
    private static final String CONSUMER_GROUP_TABLE = "topic_consumer_group";
    
    /**
     * Creates a new H2TopicResource with HikariCP connection pooling.
     * <p>
     * <strong>Type Agnostic:</strong>
     * This resource does not require a {@code messageType} configuration. The concrete message type
     * is determined dynamically from the {@code google.protobuf.Any} type URL when messages are read.
     * <p>
     * <strong>HikariCP Configuration:</strong>
     * <ul>
     *   <li>{@code jdbcUrl} - JDBC URL of the database (required; must not name {@code CACHE_SIZE})</li>
     *   <li>{@code maxPoolSize} - Maximum number of connections (default: 10)</li>
     *   <li>{@code minIdle} - Minimum idle connections (default: 2)</li>
     *   <li>{@code cacheSizeMb} - Size of H2's page cache in MB, set as
     *       {@link H2ConnectionPool#open} describes it (optional; without it the page cache is
     *       left as it is)</li>
     *   <li>{@code username} - Database username (default: "sa")</li>
     *   <li>{@code password} - Database password (default: "")</li>
     *   <li>{@code claimTimeout} - Seconds before stuck message reassignment (default: 300, 0=disabled)</li>
     *   <li>{@code pollIntervalMs} - Milliseconds a reader pauses between two read attempts while
     *       waiting for a message (default: 500, must be positive)</li>
     *   <li>{@code metricsWindowSeconds} - Seconds over which the throughput metrics are averaged,
     *       where a binding names no window of its own (default: 30)</li>
     * </ul>
     *
     * @param name The resource name.
     * @param settings The configuration settings.
     * @throws RuntimeException if database initialization fails.
     */
    public H2TopicResource(String name, Config settings) {
        super(name, baseSettings(name, Objects.requireNonNull(settings, "Resource settings cannot be null")));
        this.settings = settings;
        
        // Get JDBC URL with variable expansion (same as H2Database)
        if (!settings.hasPath("jdbcUrl")) {
            throw new IllegalArgumentException("'jdbcUrl' must be configured for H2TopicResource.");
        }
        String jdbcUrl = settings.getString("jdbcUrl");
        
        // What the connection pool and the page cache are set up with
        String username = settings.hasPath("username") ? settings.getString("username") : "sa";
        String password = settings.hasPath("password") ? settings.getString("password") : "";
        int maxPoolSize = settings.hasPath("maxPoolSize") ? settings.getInt("maxPoolSize") : 10;
        int minIdle = settings.hasPath("minIdle") ? settings.getInt("minIdle") : 2;
        OptionalInt cacheSizeMb = settings.hasPath("cacheSizeMb")
            ? OptionalInt.of(settings.getInt("cacheSizeMb"))
            : OptionalInt.empty();
        
        this.claimTimeoutSeconds = settings.hasPath("claimTimeout")
            ? settings.getInt("claimTimeout")
            : 300;  // Default: 5 minutes

        this.pollIntervalMs = settings.hasPath("pollIntervalMs")
            ? settings.getLong("pollIntervalMs")
            : 500;
        if (pollIntervalMs <= 0) {
            throw new IllegalArgumentException(String.format(
                "'pollIntervalMs' must be positive for H2TopicResource '%s', but was %d", name, pollIntervalMs));
        }
        
        this.connectionPool = H2ConnectionPool.open(name, jdbcUrl, username, password, maxPoolSize, minIdle, cacheSizeMb);
        log.debug("H2 topic '{}' connection pool started (max={}, minIdle={}, claimTimeout={}s)", 
            name, maxPoolSize, minIdle, claimTimeoutSeconds);
        
        // Note: Tables are created LAZY in setSimulationRun() for schema isolation
        
        // Initialize H2-specific metrics
        this.stuckMessagesReassigned = new AtomicLong(0);
        // Note: writeThroughput and readThroughput are initialized by AbstractTopicResource
        
        log.debug("H2 topic resource '{}' initialized (claimTimeout={}s)", name, claimTimeoutSeconds);
    }
    
    /** Hands the metrics window of this topic, 30 seconds where it names none, to the settings every topic resource has. */
    private static AbstractTopicResource.Settings baseSettings(String name, Config settings) {
        int metricsWindowSeconds = settings.hasPath("metricsWindowSeconds")
            ? settings.getInt("metricsWindowSeconds")
            : 30;
        Config base = ConfigFactory.parseMap(Map.of("metrics-window-seconds", metricsWindowSeconds));
        return new AbstractTopicResource.Settings(
            new ConfigReader("Topic resource '" + name + "'", base, AbstractTopicResource.Settings.KEYS));
    }

    /**
     * Returns the settings of this topic, for the readers that read from them.
     *
     * @return the settings; never null
     */
    Config getSettings() {
        return settings;
    }

    /**
     * Gets a connection from the HikariCP pool.
     *
     * @return A database connection.
     * @throws SQLException if connection cannot be obtained.
     */
    protected Connection getConnection() throws SQLException {
        return connectionPool.getConnection();
    }
    
    /**
     * Returns the messages table name.
     *
     * @return "topic_messages"
     */
    protected String getMessagesTable() {
        return MESSAGES_TABLE;
    }
    
    /**
     * Returns the consumer group tracking table name.
     *
     * @return "topic_consumer_group"
     */
    protected String getConsumerGroupTable() {
        return CONSUMER_GROUP_TABLE;
    }
    
    /**
     * Returns the claim timeout in seconds.
     *
     * @return Claim timeout (0 = disabled).
     */
    protected int getClaimTimeoutSeconds() {
        return claimTimeoutSeconds;
    }

    /**
     * Returns the pause between two read attempts while a reader waits for a message.
     *
     * @return Poll interval in milliseconds (always positive).
     */
    protected long getPollIntervalMs() {
        return pollIntervalMs;
    }
    
    // Note: recordWrite() and recordRead() are inherited from AbstractTopicResource
    // They update both counter (messagesPublished/Received) and throughput (writeThroughput/readThroughput)
    
    /**
     * Records a stuck message reassignment.
     */
    protected void recordStuckMessageReassignment() {
        stuckMessagesReassigned.incrementAndGet();
    }
    
    /**
     * Creates centralized tables for topic messages and acknowledgments in the current schema.
     * <p>
     * <strong>Centralized Design (Shared Table Structure per Run):</strong>
     * Creates two shared tables in the current schema that are used by ALL topics in this simulation run:
     * <ul>
     *   <li>{@code topic_messages} - Stores messages from all topics</li>
     *   <li>{@code topic_consumer_group} - Tracks the claims and acknowledgments of every
     *       consumer group across all topics</li>
     * </ul>
     * <p>
     * The {@code topic_name} column enables logical partitioning within these shared tables.
     *
     * @param connection The database connection (already switched to target schema).
     * @throws SQLException if table creation fails.
     */
    private void createTablesInSchema(Connection connection) throws SQLException {
        // Create centralized messages table (shared by all topics)
        // This table only stores message payloads, no claim/ack state
        String createMessagesSql = """
            CREATE TABLE IF NOT EXISTS topic_messages (
                id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
                topic_name VARCHAR(255) NOT NULL,
                message_id VARCHAR(255) NOT NULL,
                timestamp BIGINT NOT NULL,
                envelope BYTEA NOT NULL,
                created_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP,
                
                CONSTRAINT uk_topic_message UNIQUE (topic_name, message_id)
            )
            """;
        
        // Create index for messages table
        String createIndexMessages = 
            "CREATE INDEX IF NOT EXISTS idx_topic_messages ON topic_messages (topic_name, id)";
        
        // Create centralized consumer group tracking table (shared by all topics)
        // Each consumer group has its own claim/ack state for each message
        String createConsumerGroupSql = """
            CREATE TABLE IF NOT EXISTS topic_consumer_group (
                topic_name VARCHAR(255) NOT NULL,
                consumer_group VARCHAR(255) NOT NULL,
                message_id VARCHAR(255) NOT NULL,
                claimed_by VARCHAR(255),
                claimed_at TIMESTAMP WITH TIME ZONE,
                claim_version INT DEFAULT 0,
                acknowledged_at TIMESTAMP WITH TIME ZONE,
                
                PRIMARY KEY (topic_name, consumer_group, message_id)
            )
            """;
        
        // Create indexes for consumer group table (optimized for queries)
        String createIndexUnclaimed = 
            "CREATE INDEX IF NOT EXISTS idx_consumer_group_unclaimed ON topic_consumer_group (topic_name, consumer_group, claimed_by, message_id)";
        String createIndexClaimed = 
            "CREATE INDEX IF NOT EXISTS idx_consumer_group_claimed ON topic_consumer_group (topic_name, consumer_group, claimed_at)";
        
        // Execute all CREATE statements (connection already provided by H2SchemaUtil.setupRunSchema)
        try (Statement stmt = connection.createStatement()) {
            // Use H2SchemaUtil for CREATE TABLE to handle concurrent initialization race conditions
            H2SchemaUtil.executeDdlIfNotExists(stmt, createMessagesSql, "topic_messages");
            executeIndexCreation(stmt, createIndexMessages, "idx_topic_messages");
            H2SchemaUtil.executeDdlIfNotExists(stmt, createConsumerGroupSql, "topic_consumer_group");
            executeIndexCreation(stmt, createIndexUnclaimed, "idx_consumer_group_unclaimed");
            executeIndexCreation(stmt, createIndexClaimed, "idx_consumer_group_claimed");
            log.debug("Created centralized topic tables for resource '{}'", getResourceName());
        }
    }
    
    /**
     * Executes CREATE INDEX statement with H2-specific error handling.
     * <p>
     * H2 has a bug where CREATE INDEX IF NOT EXISTS sometimes throws
     * "object already exists" exception even with IF NOT EXISTS clause.
     * This method catches and ignores such errors.
     *
     * @param stmt The statement to execute with.
     * @param sql The CREATE INDEX SQL.
     * @param indexName The index name for logging.
     * @throws SQLException if creation fails for reasons other than "already exists".
     */
    private void executeIndexCreation(Statement stmt, String sql, String indexName) throws SQLException {
        try {
            stmt.execute(sql);
        } catch (SQLException e) {
            // H2 error code 50000 = General error (includes "object already exists")
            if (e.getErrorCode() == 50000 && e.getMessage().contains("object already exists")) {
                log.debug("Index '{}' already exists, skipping creation", indexName);
            } else {
                throw e; // Re-throw if it's a different error
            }
        }
    }
    
    
    @Override
    protected ITopicReader<T, AckToken> createReaderDelegate(ResourceContext context) {
        return new H2TopicReaderDelegate<>(this, context);
    }
    
    @Override
    protected ITopicWriter<T> createWriterDelegate(ResourceContext context) {
        return new H2TopicWriterDelegate<>(this, context);
    }
    
    @Override
    protected UsageState getWriteUsageState() {
        // Fast checks (O(1), no blocking)
        if (connectionPool == null || connectionPool.isClosed()) {
            return UsageState.FAILED;
        }
        
        // Check if pool has available connections (HikariCP metrics are instant)
        int activeConnections = connectionPool.getHikariPoolMXBean().getActiveConnections();
        int maxPoolSize = connectionPool.getHikariPoolMXBean().getTotalConnections();
        
        if (activeConnections >= maxPoolSize) {
            return UsageState.WAITING;  // Pool exhausted, but temporary
        }
        
        return UsageState.ACTIVE;
    }
    
    @Override
    protected UsageState getReadUsageState() {
        // Same logic as writes - H2 MVCC allows concurrent reads/writes
        return getWriteUsageState();
    }
    
    @Override
    protected void addCustomMetrics(Map<String, Number> metrics) {
        super.addCustomMetrics(metrics);  // Includes aggregate metrics from AbstractTopicResource
        
        // H2-specific metrics
        metrics.put("stuck_messages_reassigned", stuckMessagesReassigned.get());
    }
    
    @Override
    protected void onSimulationRunSet(String simulationRunId) {
        synchronized (initLock) {
            try (Connection conn = getConnection()) {
                // Setup schema + tables for this run (called only once, guaranteed by AbstractTopicResource)
                H2SchemaUtil.setupRunSchema(conn, simulationRunId, (connection, _) -> createTablesInSchema(connection));
                
                log.debug("H2 topic '{}' setup complete for run: {}", getResourceName(), simulationRunId);
                
            } catch (SQLException e) {
                log.error("Failed to setup schema for topic '{}', run: {} - Cause: {}", getResourceName(), simulationRunId, e.getMessage());
                recordError("SCHEMA_SETUP_FAILED", "Schema setup failed", 
                    "Topic: " + getResourceName() + ", Run: " + simulationRunId + ", Cause: " + e.getMessage());
                throw new RuntimeException("Failed to setup schema for run: " + simulationRunId, e);
            }
        }
    }
    
    // ========================================================================
    // IMemoryEstimatable Implementation
    // ========================================================================

    /**
     * Estimates worst-case heap memory usage for this H2 topic resource.
     * <p>
     * H2TopicResource uses a separate HikariCP connection pool. The memory footprint
     * is primarily from connection overhead. Note that if this topic shares the same
     * H2 database file as H2Database, the MVStore overhead is NOT counted here
     * (it's counted in H2Database).
     * <p>
     * Components:
     * <ul>
     *   <li><b>Connection overhead</b>: a fixed size per connection of the pool
     *       ({@code maxPoolSize})</li>
     *   <li><b>Message buffer</b>: a fixed size for pending messages</li>
     * </ul>
     *
     * @param params Simulation parameters (not used for topic estimation)
     * @return List containing a single memory estimate for this topic
     */
    @Override
    public List<MemoryEstimate> estimateWorstCaseMemory(SimulationParameters params) {
        int poolSize = settings.hasPath("maxPoolSize") ? settings.getInt("maxPoolSize") : 10;
        
        // Topic connections are lighter (no BLOB reads), ~5 MB per connection
        long connectionOverhead = (long) poolSize * 5 * 1024 * 1024;
        
        // Message buffer for pending messages
        long messageBuffer = 10L * 1024 * 1024;
        
        long totalEstimate = connectionOverhead + messageBuffer;
        
        String description = String.format(
            "%d conn x 5MB + 10MB buffer",
            poolSize);
        
        return List.of(new MemoryEstimate(
            getResourceName(),
            totalEstimate,
            description,
            MemoryEstimate.Category.TOPIC
        ));
    }
    
    @Override
    public void close() throws Exception {
        // Step 1: Close all delegates (releases connections back to pool)
        super.close();

        // Step 2: Execute SHUTDOWN to ensure H2 MVStore flushes all pages to disk
        // This prevents "Double mark" corruption errors on next startup
        if (connectionPool != null && !connectionPool.isClosed()) {
            try (Connection conn = connectionPool.getConnection();
                 Statement stmt = conn.createStatement()) {
                stmt.execute("SHUTDOWN");
                log.debug("H2 topic '{}' shutdown command executed", getResourceName());
            } catch (SQLException e) {
                // A database already shut down takes no further statement; one closed by a failure
                // of its store is reported, as H2Database does
                if (e.getErrorCode() == ErrorCode.DATABASE_CALLED_AT_SHUTDOWN) {
                    log.debug("H2 topic '{}' already closed", getResourceName());
                } else if (e.getErrorCode() == ErrorCode.DATABASE_IS_CLOSED) {
                    log.warn("H2 topic '{}' was closed by a failure of its store: {}",
                        getResourceName(), e.getMessage());
                    recordError("DATABASE_CLOSED_BY_FAILURE", "Database closed by a failure of its store",
                        "Topic: " + getResourceName() + ", Error: " + e.getMessage());
                } else {
                    // Unexpected error - log warning, record it, and continue with pool close
                    log.warn("H2 topic '{}' shutdown command failed: {}",
                        getResourceName(), e.getMessage());
                    recordError("SHUTDOWN_FAILED", "SHUTDOWN failed",
                        "Topic: " + getResourceName() + ", Error: " + e.getMessage());
                }
            }

            // Step 3: Close connection pool
            connectionPool.close();
            log.debug("H2 topic '{}' connection pool closed", getResourceName());
        }
    }
}

