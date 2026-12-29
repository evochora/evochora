package org.evochora.datapipeline.services.indexers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.evochora.datapipeline.TestBindings;
import org.evochora.datapipeline.TestMetadataHelper;
import org.evochora.datapipeline.api.contracts.BatchInfo;
import org.evochora.datapipeline.api.contracts.MutationEvent;
import org.evochora.datapipeline.api.contracts.OrganismState;
import org.evochora.datapipeline.api.contracts.ProcFrame;
import org.evochora.datapipeline.api.contracts.RegisterValue;
import org.evochora.datapipeline.api.contracts.SimulationMetadata;
import org.evochora.datapipeline.api.contracts.StoredMutationEvents;
import org.evochora.datapipeline.api.contracts.TickData;
import org.evochora.datapipeline.api.contracts.TickDataChunk;
import org.evochora.datapipeline.api.contracts.Vector;
import org.evochora.datapipeline.api.resources.IResource;
import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.api.resources.database.IResourceSchemaAwareMetadataReader;
import org.evochora.datapipeline.api.resources.database.IResourceSchemaAwareMetadataWriter;
import org.evochora.datapipeline.api.resources.database.IResourceSchemaAwareOrganismDataWriter;
import org.evochora.datapipeline.api.resources.storage.IBatchStorageRead;
import org.evochora.datapipeline.api.resources.storage.IBatchStorageWrite;
import org.evochora.datapipeline.api.resources.storage.StoragePath;
import org.evochora.datapipeline.api.resources.topics.IResourceTopicReader;
import org.evochora.datapipeline.api.resources.topics.ITopicWriter;
import org.evochora.datapipeline.resources.database.H2Database;
import org.evochora.datapipeline.resources.database.H2StrategyConfigs;
import org.evochora.datapipeline.resources.storage.FileSystemStorageConfigs;
import org.evochora.datapipeline.resources.storage.FileSystemStorageResource;
import org.evochora.datapipeline.resources.topics.H2TopicResource;
import org.evochora.junit.extensions.logging.AllowLog;
import org.evochora.junit.extensions.logging.LogLevel;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.evochora.test.utils.ProtoTestUtils;
import org.evochora.runtime.isa.Instruction;
import org.evochora.runtime.model.Molecule;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Integration test for OrganismIndexer end-to-end (without HTTP layer).
 * <p>
 * Covers:
 * <ul>
 *   <li>Metadata indexing prerequisite</li>
 *   <li>TickData batch written to storage + topic notification</li>
 *   <li>OrganismIndexer consuming from topic and writing to H2 database</li>
 *   <li>Idempotency on redelivery</li>
 *   <li>Mutation events converted to the stored form and kept across later ticks</li>
 * </ul>
 */
@Tag("integration")
@ExtendWith(LogWatchExtension.class)
@AllowLog(level = LogLevel.WARN, loggerPattern = ".*OrganismIndexer.*", messagePattern = "Run .* was written by .* and is read by .*")
class OrganismIndexerIntegrationTest {

    private H2Database testDatabase;
    private FileSystemStorageResource testStorage;
    private H2TopicResource<BatchInfo> testBatchTopic;
    private OrganismIndexer<?> indexer;
    private String dbUrl;

    @TempDir
    Path tempStorageDir;

    @BeforeAll
    static void initInstructionSet() {
        Instruction.init();
    }

    @BeforeEach
    void setUp() {
        Config storageConfig = FileSystemStorageConfigs.settings(tempStorageDir.toAbsolutePath());
        testStorage = new FileSystemStorageResource("test-storage", storageConfig);

        dbUrl = "jdbc:h2:mem:test-organism-indexer-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;MODE=PostgreSQL";
        Config dbConfig = ConfigFactory.parseString(
                "jdbcUrl = \"" + dbUrl + "\"\n" +
                "username = \"sa\"\n" +
                "password = \"\"\n" +
                "maxPoolSize = 10\n" +
                "h2OrganismStrategy.settings.compression { enabled = true, codec = \"zstd\", level = 3 }\n"
        ).withFallback(H2StrategyConfigs.strategiesWithoutChunks());
        testDatabase = new H2Database("test-db", dbConfig);

        String topicJdbcUrl = "jdbc:h2:mem:test-batch-topic-org-" + UUID.randomUUID();
        Config topicConfig = ConfigFactory.parseString(
                "jdbcUrl = \"" + topicJdbcUrl + "\"\n" +
                "username = \"sa\"\n" +
                "password = \"\"\n" +
                "claimTimeout = 300\n" +
                "pollIntervalMs = 10"
        );
        testBatchTopic = new H2TopicResource<>("batch-topic", topicConfig);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (indexer != null) {
            indexer.stop();
        }
        if (testBatchTopic != null) {
            testBatchTopic.close();
        }
        if (testDatabase != null) {
            testDatabase.close();
        }
    }

    @Test
    void organismIndexer_endToEndAndIdempotent() throws Exception {
        String runId = "test-run-" + UUID.randomUUID();
        SimulationMetadata metadata = createMetadata(runId);

        indexMetadata(runId, metadata);

        // two ticks with same organism to test per-tick rows; only the first carries the
        // organism's mutation events, as the engine reports them exactly once. The birth of the
        // second organism rewrote its labels and mutated nothing
        OrganismState organism = buildOrganismState(1);
        OrganismState withMaskOnly = buildOrganismState(2);
        TickData tick1 = TickData.newBuilder()
                .setTickNumber(1L)
                .setSimulationRunId(runId)
                .addOrganisms(organism.toBuilder()
                        .addBirthMutations(MutationEvent.newBuilder()
                                .setPlugin("substitution")
                                .addCells(2 * 10 + 3)
                                .addOldValues(11)
                                .addNewValues(12)
                                .addDv(0).addDv(1)))
                .addOrganisms(withMaskOnly.toBuilder().setBirthLabelMask(0x80050))
                .build();
        TickData tick2 = TickData.newBuilder()
                .setTickNumber(2L)
                .setSimulationRunId(runId)
                .addOrganisms(organism)
                .addOrganisms(withMaskOnly)
                .build();

        // write batch and notify once
        writeBatchAndNotify(runId, List.of(tick1, tick2));

        Config config = ConfigFactory.parseString("""
            run-id = "%s"
            metadata-poll-interval-ms = 100
            metadata-max-poll-duration-ms = 5000
            insert-batch-size = 1
            flush-timeout-ms = 1000
            poll-interval-ms = 1000
            max-poll-duration-ms = 300000
            shutdown-timeout = 5
            """.formatted(runId));

        indexer = createOrganismIndexer("organism-indexer", config);
        indexer.start();

        await().atMost(10, TimeUnit.SECONDS)
                .until(() -> indexer.getMetrics().get("ticks_processed").longValue() >= 2);

        // Redelivery: send same batch again to test MERGE idempotency
        writeBatchAndNotify(runId, List.of(tick1, tick2));

        await().atMost(10, TimeUnit.SECONDS)
                .until(() -> indexer.getMetrics().get("batches_processed").longValue() >= 2);

        // Verify DB contents
        try (var conn = getConnectionForRun(runId)) {
            try (var rs = conn.createStatement().executeQuery("SELECT COUNT(*) AS cnt FROM organisms")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt("cnt")).isEqualTo(2);
            }
            // SingleBlobOrgStrategy stores all organisms per tick in one BLOB row
            try (var rs = conn.createStatement().executeQuery("SELECT COUNT(*) AS cnt FROM organism_ticks")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt("cnt")).isEqualTo(2); // two ticks (each with all organisms in one BLOB)
            }
            // The events of the first tick stand in the static row, placed relative to the
            // organism's origin, and the second tick without events has not cleared them
            try (var rs = conn.createStatement().executeQuery(
                    "SELECT birth_mutations FROM organisms WHERE organism_id = 1")) {
                assertThat(rs.next()).isTrue();
                StoredMutationEvents stored = StoredMutationEvents.parseFrom(rs.getBytes(1));
                assertThat(stored.getDimensions()).isEqualTo(2);
                assertThat(stored.getEventsCount()).isEqualTo(1);
                assertThat(stored.getEvents(0).getPlugin()).isEqualTo("substitution");
                assertThat(stored.getEvents(0).getRelativeCoordinatesList()).containsExactly(2, 3);
                assertThat(stored.getEvents(0).getNewValuesList()).containsExactly(12);
                assertThat(stored.getLabelMask()).isZero();
            }
            try (var rs = conn.createStatement().executeQuery(
                    "SELECT birth_mutations FROM organisms WHERE organism_id = 2")) {
                assertThat(rs.next()).isTrue();
                StoredMutationEvents stored = StoredMutationEvents.parseFrom(rs.getBytes(1));
                assertThat(stored.getEventsCount()).isZero();
                assertThat(stored.getLabelMask()).isEqualTo(0x80050);
            }
        }
    }

    private OrganismIndexer<?> createOrganismIndexer(String name, Config config) {
        ResourceContext dbMetaContext = new ResourceContext(
                name, "metadata", IResourceSchemaAwareMetadataReader.class, "test-db", ConfigFactory.empty());
        IResource wrappedDbMeta = testDatabase.getWrappedResource(dbMetaContext).orElseThrow();

        ResourceContext dbOrgContext = new ResourceContext(
                name, "database", IResourceSchemaAwareOrganismDataWriter.class, "test-db", ConfigFactory.empty());
        IResource wrappedDbOrg = testDatabase.getWrappedResource(dbOrgContext).orElseThrow();

        ResourceContext storageContext = new ResourceContext(
                name, "storage", IBatchStorageRead.class, "test-storage", ConfigFactory.empty());
        IResource wrappedStorage = testStorage.getWrappedResource(storageContext).orElseThrow();

        ResourceContext topicContext = new ResourceContext(
                name, "topic", IResourceTopicReader.class, "batch-topic",
                ConfigFactory.parseMap(Map.of("consumer-group", "test-organism-" + UUID.randomUUID())));
        IResource wrappedTopic = testBatchTopic.getWrappedResource(topicContext).orElseThrow();

        Map<String, IResource> resources = Map.of(
                "database", wrappedDbOrg,
                "storage", wrappedStorage,
                "topic", wrappedTopic,
                "metadata", wrappedDbMeta
        );

        return new OrganismIndexer<>(name, config, TestBindings.of(resources));
    }

    private SimulationMetadata createMetadata(String runId) {
        return SimulationMetadata.newBuilder()
                .setSimulationRunId(runId)
                .setResolvedConfigJson(TestMetadataHelper.builder()
                    .shape(10, 10)
                    .toroidal(false)
                    .samplingInterval(1)
                    .build())
                .setStartTimeMs(Instant.now().toEpochMilli())
                .setInitialSeed(42L)
                .build();
    }

    private void indexMetadata(String runId, SimulationMetadata metadata) throws Exception {
        // Write metadata file to storage (required for run validation in AbstractIndexer)
        ResourceContext storageWriteContext = new ResourceContext("test", "storage-port", IBatchStorageWrite.class, "test-storage", ConfigFactory.empty());
        org.evochora.datapipeline.api.resources.storage.IBatchStorageWrite batchWriter =
            (org.evochora.datapipeline.api.resources.storage.IBatchStorageWrite) testStorage.getWrappedResource(storageWriteContext).orElseThrow();
        batchWriter.writeMetadata(metadata);

        // Write metadata to database
        ResourceContext metaWriteContext = new ResourceContext("test", "metadata-port", IResourceSchemaAwareMetadataWriter.class, "test-db", ConfigFactory.empty());
        IResource wrapped = testDatabase.getWrappedResource(metaWriteContext).orElseThrow();
        IResourceSchemaAwareMetadataWriter writer = (IResourceSchemaAwareMetadataWriter) wrapped;
        writer.setSimulationRun(runId);
        writer.insertMetadata(metadata);
        ((AutoCloseable) writer).close();
    }

    private void writeBatchAndNotify(String runId, List<TickData> ticks) throws Exception {
        // Convert each tick to its own chunk (each chunk has tickCount=1)
        long firstTick = ticks.get(0).getTickNumber();
        long lastTick = ticks.get(ticks.size() - 1).getTickNumber();
        
        List<TickDataChunk> chunks = new java.util.ArrayList<>();
        for (TickData tick : ticks) {
            TickDataChunk chunk = TickDataChunk.newBuilder()
                    .setSimulationRunId(runId)
                    .setFirstTick(tick.getTickNumber())
                    .setLastTick(tick.getTickNumber())
                    .setTickCount(1)  // Each chunk contains exactly 1 tick
                    .setSnapshot(tick)
                    .build();
            chunks.add(chunk);
        }
        
        ResourceContext storageWriteContext = new ResourceContext(
                "test", "storage-port", IBatchStorageWrite.class, "test-storage", ConfigFactory.empty());
        IResource storageWriter = testStorage.getWrappedResource(storageWriteContext).orElseThrow();
        IBatchStorageWrite batchWriter = (IBatchStorageWrite) storageWriter;

        StoragePath batchPath = batchWriter.writeChunkBatchStreaming(chunks.iterator()).path();

        ResourceContext topicWriteContext = new ResourceContext("test", "topic-port", ITopicWriter.class, "batch-topic", ConfigFactory.empty());
        IResource topicWriterResource = testBatchTopic.getWrappedResource(topicWriteContext).orElseThrow();
        @SuppressWarnings("unchecked")
        ITopicWriter<BatchInfo> topicWriter = (ITopicWriter<BatchInfo>) topicWriterResource;

        topicWriter.setSimulationRun(runId);

        BatchInfo batchInfo = BatchInfo.newBuilder()
                .setSimulationRunId(runId)
                .setStoragePath(batchPath.asString())
                .setTickStart(firstTick)
                .setTickEnd(lastTick)
                .setWrittenAtMs(Instant.now().toEpochMilli())
                .build();
        topicWriter.send(batchInfo);
        topicWriter.close();
    }

    /** Opens a connection of its own to the database under test, with the run's schema set. */
    private Connection getConnectionForRun(String runId) throws SQLException {
        Connection conn = DriverManager.getConnection(dbUrl, "sa", "");
        org.evochora.datapipeline.backends.h2.H2SchemaUtil.setSchema(conn, runId);
        return conn;
    }

    private OrganismState buildOrganismState(int id) {
        Vector ip = Vector.newBuilder().addComponents(1).addComponents(2).build();
        Vector dv = Vector.newBuilder().addComponents(0).addComponents(1).build();
        Vector initialPos = Vector.newBuilder().addComponents(0).addComponents(0).build();
        Vector ipBeforeFetch = Vector.newBuilder().addComponents(1).addComponents(2).build();
        Vector dvBeforeFetch = Vector.newBuilder().addComponents(0).addComponents(1).build();

        // SETI %DR0, DATA:100 instruction
        int setiOpcode = Instruction.getInstructionIdByName("SETI") | org.evochora.runtime.Config.TYPE_CODE;
        int regArg = new Molecule(org.evochora.runtime.Config.TYPE_DATA, 0).toInt();
        int immArg = new Molecule(org.evochora.runtime.Config.TYPE_DATA, 100).toInt();

        return OrganismState.newBuilder()
                .setOrganismId(id)
                .setBirthTick(0)
                .setProgramId("prog-" + id)
                .setInitialPosition(initialPos)
                .setEnergy(100)
                .setIp(ip)
                .setDv(dv)
                .addDataPointers(Vector.newBuilder().addComponents(5).addComponents(5).build())
                .setActiveDpIndex(0)
                .addAllRegisters(ProtoTestUtils.buildFlatRegisters(new int[]{7}, new int[][]{{2, 3}}, null, null))
                .addDataStack(RegisterValue.newBuilder().setScalar(9).build())
                .addLocationStack(Vector.newBuilder().addComponents(4).addComponents(4).build())
                .addCallStack(ProcFrame.newBuilder()
                        .setAbsoluteReturnIp(Vector.newBuilder().addComponents(10).addComponents(10).build())
                        .build())
                .setInstructionFailed(true)
                .setFailureReason("integration-failure")
                .addFailureCallStack(ProcFrame.newBuilder()
                        .setAbsoluteReturnIp(Vector.newBuilder().addComponents(11).addComponents(11).build())
                        .build())
                // Instruction execution data
                .setInstructionOpcodeId(setiOpcode)
                .addInstructionRawArguments(regArg)
                .addInstructionRawArguments(immArg)
                .setInstructionEnergyCost(5)
                .setIpBeforeFetch(ipBeforeFetch)
                .setDvBeforeFetch(dvBeforeFetch)
                // Add register values before execution (required for annotation display)
                // SETI %DR0, DATA:10 - first argument is REGISTER (registerId=0)
                .putInstructionRegisterValuesBefore(0, RegisterValue.newBuilder().setScalar(42).build())
                .build();
    }
}


