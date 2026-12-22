package org.evochora.datapipeline.resources.database.h2;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.evochora.datapipeline.api.contracts.OrganismState;
import org.evochora.datapipeline.api.contracts.TickData;
import org.evochora.datapipeline.api.resources.database.dto.OrganismTickSummary;
import org.evochora.datapipeline.api.resources.database.dto.TickRange;
import org.evochora.datapipeline.resources.database.OrganismStateConverter;
import org.evochora.datapipeline.backends.h2.H2SchemaUtil;
import org.evochora.datapipeline.utils.compression.CompressionCodecFactory;
import org.evochora.datapipeline.utils.compression.ICompressionCodec;
import org.evochora.util.ConfigReader;

import com.typesafe.config.Config;

/**
 * Row-per-organism storage strategy for H2 database.
 * <p>
 * This strategy stores one row per organism per tick in the {@code organism_states} table.
 * It provides <strong>backward compatibility</strong> with simulation runs created before
 * the BLOB-based {@link SingleBlobOrgStrategy} was introduced.
 * <p>
 * <strong>Table Schema:</strong>
 * <pre>
 * CREATE TABLE organism_states (
 *   tick_number        BIGINT NOT NULL,
 *   organism_id        INT    NOT NULL,
 *   runtime_state_blob BYTEA  NOT NULL,     -- OrganismState (compressed)
 *   PRIMARY KEY (tick_number, organism_id)
 * );
 * </pre>
 * <p>
 * <strong>Trade-offs vs SingleBlobOrgStrategy:</strong>
 * <ul>
 *   <li>Slower writes (one MERGE per organism vs one per tick)</li>
 *   <li>More rows (100 organisms × 200k ticks = 20M rows vs 200k rows)</li>
 *   <li>Better for single-organism queries (direct row lookup vs BLOB scan)</li>
 *   <li>Required for reading old simulation data</li>
 * </ul>
 * <p>
 * <strong>Configuration:</strong>
 * <pre>
 * h2OrganismStrategy {
 *   className = "org.evochora.datapipeline.resources.database.h2.RowPerOrganismStrategy"
 *   settings {
 *     compression {
 *       enabled = true
 *       codec = "zstd"
 *       level = 3
 *     }
 *   }
 * }
 * </pre>
 */
public class RowPerOrganismStrategy extends AbstractH2OrgStorageStrategy {

    /**
     * The settings of a {@link RowPerOrganismStrategy}, read from its {@code settings} block. Every
     * setting is required; the shipped values stand in {@code reference.conf}.
     */
    static final class Settings {

        private static final ConfigReader.Keys KEYS =
            new ConfigReader.Keys(AbstractH2OrgStorageStrategy.Settings.KEYS);

        /** The settings every organism strategy has. */
        final AbstractH2OrgStorageStrategy.Settings base;

        /**
         * Reads the settings from the block of the strategy.
         *
         * @param reader the reader of the block
         * @throws IllegalArgumentException if a setting is missing or out of its range; the message
         *                                  names the setting
         * @throws com.typesafe.config.ConfigException.WrongType if a setting has the wrong type
         */
        Settings(ConfigReader reader) {
            base = new AbstractH2OrgStorageStrategy.Settings(reader);
        }
    }

    private static final String STATES_MERGE_SQL =
            "MERGE INTO organism_states (" +
                    "tick_number, organism_id, runtime_state_blob" +
                    ") KEY (tick_number, organism_id) VALUES (?, ?, ?)";

    /**
     * Creates the strategy from its settings.
     *
     * @param config the strategy's settings, as {@link Settings} reads them
     * @throws IllegalArgumentException if a setting is missing, unknown or out of its range
     * @throws com.typesafe.config.ConfigException.WrongType if a setting has the wrong type
     */
    public RowPerOrganismStrategy(Config config) {
        this(new Settings(new ConfigReader("Organism strategy", config, Settings.KEYS)));
    }

    private RowPerOrganismStrategy(Settings settings) {
        super(settings.base);
    }

    @Override
    public void createTables(Connection conn) throws SQLException {
        try (Statement stmt = conn.createStatement()) {
            createOrganismsTable(stmt);

            // Per-tick organism state table (row-per-organism)
            H2SchemaUtil.executeDdlIfNotExists(
                    stmt,
                    "CREATE TABLE IF NOT EXISTS organism_states (" +
                            "  tick_number BIGINT NOT NULL," +
                            "  organism_id INT NOT NULL," +
                            "  runtime_state_blob BYTEA NOT NULL," +
                            "  PRIMARY KEY (tick_number, organism_id)" +
                            ")",
                    "organism_states"
            );

            createTickStatsTable(stmt);
        }

        conn.commit();
        markTablesCreated();
    }

    // ========================================================================
    // Streaming write methods (per-tick addBatch / commit)
    // ========================================================================

    @Override
    protected String getStreamStatesMergeSql() {
        return STATES_MERGE_SQL;
    }

    /**
     * {@inheritDoc}
     * <p>
     * Writes one row per organism per tick, holding the organism's complete state in a
     * compressed {@code runtime_state_blob}. Organism metadata deduplication is handled by
     * {@link AbstractH2OrgStorageStrategy#addOrganismMetadataBatch(AbstractH2OrgStorageStrategy.StreamingSession, TickData)}.
     */
    @Override
    public void addOrganismTick(Connection conn, TickData tick, Map<Integer, byte[]> birthMutations)
            throws SQLException {
        StreamingSession session = ensureStreamingSession(conn);
        addOrganismMetadataBatch(session, tick);
        addBirthMutationsBatch(session, tick, birthMutations);
        addDeathTickBatch(session, tick);
        addTickStatsBatch(session, tick);

        // Per-tick organism states (one row per organism)
        PreparedStatement statesStmt = session.statesStmt();
        ICompressionCodec codec = getCodec();
        long tickNumber = tick.getTickNumber();

        for (OrganismState org : tick.getOrganismsList()) {
            statesStmt.setLong(1, tickNumber);
            statesStmt.setInt(2, org.getOrganismId());
            statesStmt.setBytes(3, buildRuntimeStateBlob(org, codec));
            statesStmt.addBatch();
        }
    }

    /**
     * Builds the compressed runtime_state_blob from an OrganismState.
     * <p>
     * The blob holds the organism's state exactly as the indexer received it, and nothing of it is
     * kept anywhere else in this table: a state copied field by field loses every field nobody
     * remembered to copy, including every field added later. Its static fields are also in the
     * organisms table, and are read from there.
     */
    private byte[] buildRuntimeStateBlob(OrganismState org, ICompressionCodec codec) {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            try (OutputStream out = codec.wrapOutputStream(baos)) {
                org.writeTo(out);
            }
            return baos.toByteArray();
        } catch (Exception e) {
            throw new RuntimeException("Failed to compress runtime_state_blob", e);
        }
    }

    /**
     * Decompresses a runtime_state_blob into the OrganismState it holds.
     */
    private OrganismState decompressRuntimeState(byte[] blobBytes) throws SQLException {
        try {
            ICompressionCodec codec = CompressionCodecFactory.detectFromMagicBytes(blobBytes);
            try (java.io.ByteArrayInputStream bais = new java.io.ByteArrayInputStream(blobBytes);
                 java.io.InputStream in = codec.wrapInputStream(bais)) {
                return OrganismState.parseFrom(in);
            }
        } catch (Exception e) {
            throw new SQLException("Failed to decompress runtime_state_blob", e);
        }
    }

    @Override
    public List<OrganismTickSummary> readOrganismsAtTick(Connection conn, long tickNumber)
            throws SQLException {
        String sql = """
                SELECT s.organism_id, s.runtime_state_blob, o.parent_id, o.birth_tick, o.genome_hash
                FROM organism_states s
                LEFT JOIN organisms o ON s.organism_id = o.organism_id
                WHERE s.tick_number = ?
                ORDER BY s.organism_id
                """;

        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setLong(1, tickNumber);
            try (ResultSet rs = stmt.executeQuery()) {
                List<OrganismTickSummary> result = new ArrayList<>();
                while (rs.next()) {
                    OrganismState org = decompressRuntimeState(rs.getBytes("runtime_state_blob"));

                    // Static info from organisms table (may be null if JOIN fails)
                    int parentIdRaw = rs.getInt("parent_id");
                    Integer parentId = rs.wasNull() ? null : parentIdRaw;
                    long birthTick = rs.getLong("birth_tick");
                    long genomeHash = rs.getLong("genome_hash");

                    result.add(new OrganismTickSummary(
                            rs.getInt("organism_id"),
                            org.getEnergy(),
                            OrganismStateConverter.vectorToArray(org.getIp()),
                            OrganismStateConverter.vectorToArray(org.getDv()),
                            OrganismStateConverter.dataPointersToArray(org),
                            org.getActiveDpIndex(),
                            parentId,
                            birthTick,
                            org.getEntropyRegister(),
                            genomeHash,
                            org.getIsDead(),
                            org.hasDeathTick() ? org.getDeathTick() : -1L
                    ));
                }
                return result;
            }
        }
    }

    @Override
    public OrganismState readSingleOrganismState(Connection conn, long tickNumber, int organismId)
            throws SQLException {
        String sql = """
                SELECT runtime_state_blob
                FROM organism_states
                WHERE tick_number = ? AND organism_id = ?
                """;

        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setLong(1, tickNumber);
            stmt.setInt(2, organismId);

            try (ResultSet rs = stmt.executeQuery()) {
                if (!rs.next()) {
                    return null; // Not found
                }
                return decompressRuntimeState(rs.getBytes("runtime_state_blob"));
            }
        }
    }

    @Override
    public TickRange getAvailableTickRange(Connection conn) throws SQLException {
        String sql = "SELECT MIN(tick_number) as min_tick, MAX(tick_number) as max_tick FROM organism_states";

        try (PreparedStatement stmt = conn.prepareStatement(sql);
             ResultSet rs = stmt.executeQuery()) {

            if (!rs.next()) {
                return null;
            }

            long minTick = rs.getLong("min_tick");
            if (rs.wasNull()) {
                return null; // Table is empty
            }
            long maxTick = rs.getLong("max_tick");

            return new TickRange(minTick, maxTick);

        } catch (SQLException e) {
            // Table doesn't exist yet
            if (e.getErrorCode() == 42104 || e.getErrorCode() == 42102 ||
                    (e.getMessage() != null && e.getMessage().contains("Table") && e.getMessage().contains("not found"))) {
                return null;
            }
            throw e;
        }
    }
}
