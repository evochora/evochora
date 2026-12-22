package org.evochora.datapipeline.resources.database.h2;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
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
import org.evochora.datapipeline.api.contracts.OrganismStateList;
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
 * SingleBlobOrgStrategy: Stores all organisms of a tick in a single BLOB.
 * <p>
 * <strong>Storage:</strong> one row per tick, its BLOB compressed with the configured codec.
 * <p>
 * <strong>Comparison with {@link RowPerOrganismStrategy}:</strong> that strategy writes one row
 * per organism and tick, this one a row per tick, whatever the number of organisms.
 * <p>
 * <strong>Query Performance:</strong> Must deserialize entire tick for single organism lookup.
 * <p>
 * <strong>Write Performance:</strong> one row per tick, written with a single MERGE.
 * <p>
 * <strong>Best For:</strong> Large runs where row count causes H2 MERGE slowdown.
 * 
 * @see IH2OrgStorageStrategy
 * @see AbstractH2OrgStorageStrategy
 */
public class SingleBlobOrgStrategy extends AbstractH2OrgStorageStrategy {

    /**
     * The settings of a {@link SingleBlobOrgStrategy}, read from its {@code settings} block. Every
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

    private static final String STATES_MERGE_SQL = "MERGE INTO organism_ticks (tick_number, organisms_blob) " +
            "KEY (tick_number) VALUES (?, ?)";

    /**
     * Creates the strategy from its settings.
     *
     * @param config the strategy's settings, as {@link Settings} reads them
     * @throws IllegalArgumentException if a setting is missing, unknown or out of its range
     * @throws com.typesafe.config.ConfigException.WrongType if a setting has the wrong type
     */
    public SingleBlobOrgStrategy(Config config) {
        this(new Settings(new ConfigReader("Organism strategy", config, Settings.KEYS)));
    }

    private SingleBlobOrgStrategy(Settings settings) {
        super(settings.base);
    }

    @Override
    public void createTables(Connection conn) throws SQLException {
        try (Statement stmt = conn.createStatement()) {
            createOrganismsTable(stmt);

            // Per-tick organism states table (BLOB strategy: one row per tick)
            H2SchemaUtil.executeDdlIfNotExists(
                stmt,
                "CREATE TABLE IF NOT EXISTS organism_ticks (" +
                "  tick_number BIGINT PRIMARY KEY," +
                "  organisms_blob BYTEA NOT NULL" +
                ")",
                "organism_ticks"
            );

            createTickStatsTable(stmt);
        }

        markTablesCreated();
        log.debug("Organism tables created with BLOB strategy");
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
     * Serializes all organisms of the tick into a single compressed BLOB via
     * {@link #serializeOrganisms(TickData)}. Organism metadata deduplication is
     * handled by {@link AbstractH2OrgStorageStrategy#addOrganismMetadataBatch(AbstractH2OrgStorageStrategy.StreamingSession, TickData)}.
     */
    @Override
    public void addOrganismTick(Connection conn, TickData tick, Map<Integer, byte[]> birthMutations)
            throws SQLException {
        StreamingSession session = ensureStreamingSession(conn);
        addOrganismMetadataBatch(session, tick);
        addBirthMutationsBatch(session, tick, birthMutations);
        addDeathTickBatch(session, tick);
        addTickStatsBatch(session, tick);

        // Per-tick BLOB (all organisms serialized + compressed)
        if (!tick.getOrganismsList().isEmpty()) {
            byte[] blob = serializeOrganisms(tick);
            PreparedStatement statesStmt = session.statesStmt();
            statesStmt.setLong(1, tick.getTickNumber());
            statesStmt.setBytes(2, blob);
            statesStmt.addBatch();
        }
    }

    /**
     * Serializes all organisms of a tick to compressed BLOB.
     */
    private byte[] serializeOrganisms(TickData tick) throws SQLException {
        try {
            OrganismStateList orgList = OrganismStateList.newBuilder()
                .addAllOrganisms(tick.getOrganismsList())
                .build();
            
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            try (OutputStream compressed = codec.wrapOutputStream(baos)) {
                orgList.writeTo(compressed);
            }
            
            return baos.toByteArray();
            
        } catch (IOException e) {
            throw new SQLException("Failed to serialize organisms for tick: " + tick.getTickNumber(), e);
        }
    }
    
    @Override
    public List<OrganismTickSummary> readOrganismsAtTick(Connection conn, long tickNumber) 
            throws SQLException {
        // 1. Read BLOB from database
        List<OrganismState> organisms = readOrganismsBlobForTick(conn, tickNumber);
        if (organisms.isEmpty()) {
            return new ArrayList<>();
        }
        
        // 2. Convert to DTOs. parent_id, birth_tick and genome_hash are immutable per organism
        //    and are carried by the serialized state itself, so the organisms table is not read.
        List<OrganismTickSummary> result = new ArrayList<>(organisms.size());
        for (OrganismState org : organisms) {
            int organismId = org.getOrganismId();

            Integer parentId = org.hasParentId() ? org.getParentId() : null;
            long birthTick = org.getBirthTick();
            long genomeHash = org.getGenomeHash();

            result.add(new OrganismTickSummary(
                organismId,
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
    
    @Override
    public OrganismState readSingleOrganismState(Connection conn, long tickNumber, int organismId) 
            throws SQLException {
        // Read the entire BLOB and filter for the specific organism
        // This is less efficient than row-per-organism for single lookups,
        // but much better for large-scale write performance
        
        List<OrganismState> organisms = readOrganismsBlobForTick(conn, tickNumber);
        
        // Find the specific organism
        for (OrganismState org : organisms) {
            if (org.getOrganismId() == organismId) {
                return org;
            }
        }
        
        return null;  // Not found
    }
    
    @Override
    public TickRange getAvailableTickRange(Connection conn) throws SQLException {
        String sql = "SELECT MIN(tick_number) as min_tick, MAX(tick_number) as max_tick FROM organism_ticks";
        
        try (PreparedStatement stmt = conn.prepareStatement(sql);
             ResultSet rs = stmt.executeQuery()) {
            
            if (!rs.next()) {
                return null;
            }
            
            long minTick = rs.getLong("min_tick");
            if (rs.wasNull()) {
                return null;  // Table is empty
            }
            long maxTick = rs.getLong("max_tick");
            
            return new TickRange(minTick, maxTick);
        }
    }
    
    // ==================== Helper Methods ====================
    
    /**
     * Reads and deserializes the organisms BLOB for a specific tick.
     */
    private List<OrganismState> readOrganismsBlobForTick(Connection conn, long tickNumber) 
            throws SQLException {
        String sql = "SELECT organisms_blob FROM organism_ticks WHERE tick_number = ?";
        
        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setLong(1, tickNumber);
            
            try (ResultSet rs = stmt.executeQuery()) {
                if (!rs.next()) {
                    return new ArrayList<>();  // No data for this tick
                }
                
                byte[] blobData = rs.getBytes("organisms_blob");
                if (blobData == null || blobData.length == 0) {
                    return new ArrayList<>();
                }
                
                // Auto-detect compression
                ICompressionCodec detectedCodec = CompressionCodecFactory.detectFromMagicBytes(blobData);
                
                // Decompress and deserialize
                try (ByteArrayInputStream bis = new ByteArrayInputStream(blobData);
                     InputStream decompressed = detectedCodec.wrapInputStream(bis)) {
                    
                    OrganismStateList orgList = OrganismStateList.parseFrom(decompressed);
                    return orgList.getOrganismsList();
                    
                } catch (IOException e) {
                    throw new SQLException("Failed to decompress/deserialize organisms for tick " + tickNumber, e);
                }
            }
        }
    }
}
