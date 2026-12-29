package org.evochora.datapipeline.services.analytics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.LongStream;

import org.evochora.datapipeline.TestBindings;
import org.evochora.datapipeline.TestMetadataHelper;
import org.evochora.datapipeline.api.analytics.ManifestEntry;
import org.evochora.datapipeline.api.analytics.TableDescription;
import org.evochora.datapipeline.api.analytics.TableKind;
import org.evochora.datapipeline.api.contracts.BatchInfo;
import org.evochora.datapipeline.api.contracts.DeltaType;
import org.evochora.datapipeline.api.contracts.OrganismState;
import org.evochora.datapipeline.api.contracts.SimulationMetadata;
import org.evochora.datapipeline.api.contracts.TickData;
import org.evochora.datapipeline.api.contracts.TickDataChunk;
import org.evochora.datapipeline.api.contracts.TickDelta;
import org.evochora.datapipeline.api.memory.MemoryEstimate;
import org.evochora.datapipeline.api.memory.EstimateAssumptions;
import org.evochora.datapipeline.api.memory.ObjectLayout;
import org.evochora.datapipeline.api.memory.SimulationParameters;
import org.evochora.datapipeline.api.resources.IResource;
import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.api.resources.analytics.AnalyticsCatalog;
import org.evochora.datapipeline.api.resources.analytics.AnalyticsParquet;
import org.evochora.datapipeline.api.resources.analytics.IAnalyticsDataWriter;
import org.evochora.datapipeline.api.resources.database.IResourceSchemaAwareMetadataReader;
import org.evochora.datapipeline.api.resources.database.IResourceSchemaAwareMetadataWriter;
import org.evochora.datapipeline.api.resources.database.dto.TickRange;
import org.evochora.datapipeline.api.resources.storage.StoragePath;
import org.evochora.datapipeline.api.resources.topics.IResourceTopicReader;
import org.evochora.datapipeline.api.resources.topics.ITopicWriter;
import org.evochora.datapipeline.api.services.IService;
import org.evochora.datapipeline.resources.analytics.AnalyticsStoreSettings;
import org.evochora.datapipeline.resources.analytics.DuckDbAnalyticsResource;
import org.evochora.datapipeline.resources.database.H2Database;
import org.evochora.datapipeline.resources.database.H2StrategyConfigs;
import org.evochora.datapipeline.resources.storage.FileSystemStorageConfigs;
import org.evochora.datapipeline.resources.storage.FileSystemStorageResource;
import org.evochora.datapipeline.resources.topics.H2TopicResource;
import org.evochora.datapipeline.services.indexers.AnalyticsIndexer;
import org.evochora.junit.extensions.logging.AllowLog;
import org.evochora.junit.extensions.logging.ExpectLog;
import org.evochora.junit.extensions.logging.LogLevel;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * End-to-end tests of the {@link AnalyticsIndexer}: batches announced on a topic are read from
 * storage, their recorded ticks handed to the plugins, and the plugins' rows written to an
 * analytics store, here a {@link DuckDbAnalyticsResource} in memory whose tables are read back
 * through its reading side.
 */
@Tag("integration")
@ExtendWith(LogWatchExtension.class)
@AllowLog(level = LogLevel.WARN, loggerPattern = ".*AnalyticsIndexer.*", messagePattern = "Run .* was written by .* and is read by .*")
class AnalyticsIndexerEndToEndTest {

    /** Simulation ticks between two recorded ticks of the runs of most tests. */
    private static final int STEP = 10;

    /** A flush timeout short enough for a test to wait it out several times. */
    private static final long FLUSH_TIMEOUT_MS = 100;

    private static final String POPULATION_PLUGIN = """
        population {
            class-name = "org.evochora.datapipeline.services.analytics.plugins.PopulationMetricsPlugin"
            settings { analysis-interval = 1 }
        }""";

    private H2Database testDatabase;
    private FileSystemStorageResource testStorage;
    private H2TopicResource<BatchInfo> testBatchTopic;
    private DuckDbAnalyticsResource store;
    private final List<AnalyticsIndexer<?>> indexers = new ArrayList<>();

    @TempDir
    Path tempStorageDir;

    @BeforeEach
    void setup() {
        testStorage = new FileSystemStorageResource("test-storage",
            FileSystemStorageConfigs.settings(tempStorageDir.toAbsolutePath()));

        testDatabase = new H2Database("test-db", ConfigFactory.parseString(
            "jdbcUrl = \"jdbc:h2:mem:test-analytics-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;MODE=PostgreSQL\"\n"
                + "username = \"sa\"\npassword = \"\"").withFallback(H2StrategyConfigs.strategiesWithoutChunks()));

        testBatchTopic = new H2TopicResource<>("batch-topic", ConfigFactory.parseString(
            "jdbcUrl = \"jdbc:h2:mem:test-analytics-topic-" + UUID.randomUUID() + "\"\n"
                + "username = \"sa\"\npassword = \"\"\nclaimTimeout = 300\npollIntervalMs = 10"));

        store = new DuckDbAnalyticsResource("analytics-store", ConfigFactory.parseMap(
            AnalyticsStoreSettings.duckDb(DuckDbAnalyticsResource.IN_MEMORY, tempStorageDir.resolve("analytics-tmp"))));
    }

    @AfterEach
    void cleanup() throws Exception {
        for (AnalyticsIndexer<?> indexer : indexers) {
            stop(indexer);
        }
        testBatchTopic.close();
        testDatabase.close();
        store.close();
    }

    private static void stop(AnalyticsIndexer<?> indexer) {
        if (indexer.getCurrentState() != IService.State.STOPPED && indexer.getCurrentState() != IService.State.ERROR) {
            indexer.stop();
            await().atMost(5, TimeUnit.SECONDS).until(() -> indexer.getCurrentState() == IService.State.STOPPED
                || indexer.getCurrentState() == IService.State.ERROR);
        }
    }

    // ---------------------------------------------------------------- repeated chunks

    @Test
    void theSameChunksDeliveredAgainInAnotherGroupingLeaveEveryRowOnce() throws Exception {
        String runId = newRun(STEP);
        List<StoragePath> chunks = new ArrayList<>();
        for (int c = 0; c < 4; c++) {
            chunks.add(writeBatch(chunk(runId, c * 25L * STEP, 25, STEP)));
        }
        AnalyticsIndexer<?> indexer = start(runId, 2, POPULATION_PLUGIN, store.getWrappedResource(binding()).orElseThrow());

        // Committed as (c1, c2) and (c3, c4)
        for (StoragePath chunk : chunks) {
            announce(runId, chunk);
        }
        await().atMost(15, TimeUnit.SECONDS).until(() -> batchesProcessed(indexer) == 4);

        // Delivered again and committed as (c2, c3), a grouping the table was not written in
        announce(runId, chunks.get(1));
        announce(runId, chunks.get(2));
        await().atMost(15, TimeUnit.SECONDS).until(() -> batchesProcessed(indexer) == 6);

        assertThat(ticks(runId, "population"))
            .containsExactlyElementsOf(LongStream.range(0, 100).map(i -> i * STEP).boxed().toList());
    }

    @Test
    void aChunkDeliveredAgainWhosePluginNowReturnsNoRowLeavesNoRowOfIt() throws Exception {
        String runId = newRun(STEP);
        StoragePath chunk = writeBatch(chunk(runId, 0, 5, STEP));
        AnalyticsIndexer<?> first = start(runId, 1, counted(""), store.getWrappedResource(binding()).orElseThrow());
        announce(runId, chunk);
        await().atMost(10, TimeUnit.SECONDS).until(() -> ticks(runId, "counted").size() == 5);
        stop(first);

        // A build whose plugin returns nothing for these recorded ticks indexes the chunk again
        AnalyticsIndexer<?> second = start(runId, 1, counted("skipMultiplesOf = 10"), store.getWrappedResource(binding()).orElseThrow());
        announce(runId, chunk);
        await().atMost(10, TimeUnit.SECONDS).until(() -> batchesProcessed(second) >= 1);

        assertThat(ticks(runId, "counted")).isEmpty();
    }

    // ---------------------------------------------------------------- rows

    @Test
    void theTablesAndCardsOfEveryPluginAreDescribedAtTheStart() throws Exception {
        String runId = newRun(STEP);

        start(runId, 1, POPULATION_PLUGIN + "," + counted(""), store.getWrappedResource(binding()).orElseThrow());

        await().atMost(10, TimeUnit.SECONDS).until(() -> store.readCatalog(runId).tables().size() == 2);
        AnalyticsCatalog catalog = store.readCatalog(runId);
        assertThat(catalog.tables()).extracting(TableDescription::id).containsExactly("counted", "population");
        TableDescription counted = catalog.tables().get(0);
        assertThat(counted.kind()).isEqualTo(TableKind.TIME_SERIES);
        assertThat(counted.columns()).extracting(TableDescription.Column::name).containsExactly("tick", "events", "alive");
        assertThat(counted.columns()).extracting(TableDescription.Column::summed).containsExactly(false, true, false);
        assertThat(counted.tickInterval()).isEqualTo(STEP);
        assertThat(catalog.cards()).extracting(card -> card.id).containsExactly("counted", "population");
    }

    @Test
    void theRowsOfATableAreThoseThePluginReturned() throws Exception {
        String runId = newRun(STEP);
        StoragePath chunk = writeBatch(chunk(runId, 0, 5, STEP));
        start(runId, 1, counted(""), store.getWrappedResource(binding()).orElseThrow());

        announce(runId, chunk);

        await().atMost(10, TimeUnit.SECONDS).until(() -> ticks(runId, "counted").size() == 5);
        assertThat(rows(runId, "counted")).containsExactly(
            List.of(0L, 0, 0), List.of(10L, 10, 1000), List.of(20L, 20, 2000),
            List.of(30L, 30, 3000), List.of(40L, 40, 4000));
    }

    @Test
    @ExpectLog(level = LogLevel.WARN, messagePattern = "Plugin wrong failed, its table 'wrong' is not written in this "
        + "commit: at the recorded tick 0: Metric 'wrong' returned a row of table 'wrong' with the tick 10 for the "
        + "recorded tick 0")
    @ExpectLog(level = LogLevel.WARN, messagePattern = "Batch .* could not be processed and is tried again; until then it is missing in the index: .*Analytics commit failed for 1 of 2 tables")
    void aRowWithTheTickOfAnotherRecordedTickIsTheFailureOfItsPlugin() throws Exception {
        String runId = newRun(STEP);
        StoragePath chunk = writeBatch(chunk(runId, 0, 5, STEP));
        String wrong = """
            wrong {
                class-name = "org.evochora.datapipeline.services.analytics.WrongTickTestPlugin"
                settings { analysis-interval = 1, step = %d }
            }""".formatted(STEP);
        AnalyticsIndexer<?> indexer = start(runId, 1, POPULATION_PLUGIN + "," + wrong, store.getWrappedResource(binding()).orElseThrow());

        announce(runId, chunk);

        await().atMost(10, TimeUnit.SECONDS).until(() -> hasError(indexer, "BATCH_PROCESSING_FAILED"));
        assertThat(ticks(runId, "population")).as("the sound plugin's rows").containsExactly(0L, 10L, 20L, 30L, 40L);
        assertThat(ticks(runId, "wrong")).as("the failed plugin's table is not written").isEmpty();
        assertThat(batchesProcessed(indexer)).as("the batch is not acknowledged").isZero();
        assertThat(indexer.getErrors()).anySatisfy(error -> {
            assertThat(error.errorType()).isEqualTo("PLUGIN_EXTRACT_ERROR");
            assertThat(error.details()).contains("wrong");
        });
    }

    @Test
    @ExpectLog(level = LogLevel.WARN, messagePattern = "Failed to write the rows of plugin counted: Table 'counted' has a "
        + "summed column and two rows of the tick 0.*")
    @ExpectLog(level = LogLevel.WARN, messagePattern = "Batch .* could not be processed and is tried again; until then it is missing in the index: .*Analytics commit failed for 1 of 2 tables")
    void theStoresRefusalOfSeveralRowsForOneRecordedTickInATableWithSummedColumnsIsTheFailureOfItsPlugin()
            throws Exception {
        String runId = newRun(STEP);
        StoragePath chunk = writeBatch(chunk(runId, 0, 5, STEP));
        AnalyticsIndexer<?> indexer = start(runId, 1, POPULATION_PLUGIN + "," + counted("rowsPerRecording = 2"),
            store.getWrappedResource(binding()).orElseThrow());

        announce(runId, chunk);

        await().atMost(10, TimeUnit.SECONDS).until(() -> hasError(indexer, "BATCH_PROCESSING_FAILED"));
        assertThat(ticks(runId, "population")).as("the sound plugin's rows").hasSize(5);
        assertThat(ticks(runId, "counted")).as("the failed plugin's table is not written").isEmpty();
        assertThat(batchesProcessed(indexer)).as("the batch is not acknowledged").isZero();
        assertThat(indexer.getErrors()).anySatisfy(error -> {
            assertThat(error.errorType()).isEqualTo("ANALYTICS_IO_ERROR");
            assertThat(error.details()).contains("counted");
        });
    }

    @Test
    @ExpectLog(level = LogLevel.WARN, messagePattern = "Failed to write the rows of plugin counted: .*")
    @ExpectLog(level = LogLevel.WARN, messagePattern = "Batch .* could not be processed and is tried again; until then it is missing in the index: .*Analytics commit failed for 1 of 1 tables")
    void aChunkDeliveredAgainWhilePluginNowFailsKeepsTheRowsWrittenTheFirstTime() throws Exception {
        String runId = newRun(STEP);
        StoragePath chunk = writeBatch(chunk(runId, 0, 5, STEP));
        AnalyticsIndexer<?> first = start(runId, 1, counted(""), store.getWrappedResource(binding()).orElseThrow());
        announce(runId, chunk);
        await().atMost(10, TimeUnit.SECONDS).until(() -> ticks(runId, "counted").size() == 5);
        stop(first);

        // A build whose plugin now fails for these recorded ticks indexes the chunk again
        AnalyticsIndexer<?> second = start(runId, 1, counted("rowsPerRecording = 2"), store.getWrappedResource(binding()).orElseThrow());
        announce(runId, chunk);
        await().atMost(10, TimeUnit.SECONDS).until(() -> hasError(second, "BATCH_PROCESSING_FAILED"));

        assertThat(ticks(runId, "counted")).containsExactly(0L, 10L, 20L, 30L, 40L);
    }

    @Test
    @ExpectLog(level = LogLevel.WARN, messagePattern = "Failed to write the rows of plugin counted: .*")
    @ExpectLog(level = LogLevel.WARN, messagePattern = "Batch .* could not be processed and is tried again; until then it is missing in the index: .*Analytics commit failed for 1 of 2 tables")
    void aFailedCommitOfSeveralBatchesLeavesEveryOneOfThemUnacknowledged() throws Exception {
        String runId = newRun(STEP);
        StoragePath firstBatch = writeBatch(chunk(runId, 0, 5, STEP));
        StoragePath secondBatch = writeBatch(chunk(runId, 5L * STEP, 5, STEP));
        // Two chunks per commit, and a plugin that fails for every recorded tick, those of the
        // first batch among them, beside a sound one
        AnalyticsIndexer<?> indexer = indexer(runId, 2, POPULATION_PLUGIN + "," + counted("rowsPerRecording = 2"),
            store.getWrappedResource(binding()).orElseThrow(), FLUSH_TIMEOUT_MS);
        indexer.start();
        await().atMost(5, TimeUnit.SECONDS).until(() -> indexer.getCurrentState() == IService.State.RUNNING);

        announce(runId, firstBatch);
        announce(runId, secondBatch);

        await().atMost(10, TimeUnit.SECONDS).until(() -> hasError(indexer, "BATCH_PROCESSING_FAILED"));
        // Long past the flush timeout, a commit of what was pending then would have acknowledged
        // the first batch
        await().during(10 * FLUSH_TIMEOUT_MS, TimeUnit.MILLISECONDS).atMost(20 * FLUSH_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .until(() -> batchesProcessed(indexer) == 0);
        assertThat(ticks(runId, "population")).as("the sound plugin's rows of both chunks")
            .containsExactlyElementsOf(LongStream.range(0, 10).map(i -> i * STEP).boxed().toList());
    }

    // ---------------------------------------------------------------- batches

    @Test
    void aBatchWithoutARelevantTickIsAcknowledgedWithoutBeingRead() throws Exception {
        // A run recording every tick, and a plugin taking every hundredth recorded tick
        String runId = newRun(1);
        StoragePath batch = writeBatch(chunk(runId, 1, 10, 1));
        AnalyticsIndexer<?> indexer = start(runId, 1, population(100), store.getWrappedResource(binding()).orElseThrow());

        announce(runId, batch);

        await().atMost(10, TimeUnit.SECONDS).until(() -> indexer.getMetrics().get("batches_skipped").intValue() == 1);
        assertThat(batchesProcessed(indexer)).as("a skipped batch is acknowledged").isEqualTo(1);
        assertThat(indexer.getMetrics().get("ticks_processed").intValue()).as("no tick read").isZero();
        assertThat(ticks(runId, "population")).isEmpty();
    }

    @Test
    void aBatchWithARelevantTickIsProcessed() throws Exception {
        String runId = newRun(1);
        StoragePath batch = writeBatch(chunk(runId, 0, 10, 1));
        AnalyticsIndexer<?> indexer = start(runId, 1, population(100), store.getWrappedResource(binding()).orElseThrow());

        announce(runId, batch);

        await().atMost(10, TimeUnit.SECONDS).until(() -> ticks(runId, "population").size() == 1);
        assertThat(indexer.getMetrics().get("batches_skipped").intValue()).isZero();
        assertThat(ticks(runId, "population")).containsExactly(0L);
    }

    /**
     * A batch whose rows cannot be written must not count as processed: acknowledging it would
     * drop its ticks for good, since the topic never hands it out again.
     */
    @Test
    @AllowLog(level = LogLevel.WARN, messagePattern = "Failed to write the rows of plugin population: store refuses writes in this test")
    @AllowLog(level = LogLevel.WARN, messagePattern = ".*Analytics commit failed for 1 of 1 tables.*")
    void aFailedWriteLeavesTheBatchUnacknowledgedAndIsRecorded() throws Exception {
        String runId = newRun(STEP);
        StoragePath batch = writeBatch(chunk(runId, 0, 5, STEP));
        IAnalyticsDataWriter refusing = new RefusingWriter(store);
        AnalyticsIndexer<?> indexer = start(runId, 1, POPULATION_PLUGIN, refusing);

        announce(runId, batch);

        await().atMost(10, TimeUnit.SECONDS).until(() -> hasError(indexer, "ANALYTICS_IO_ERROR")
            && hasError(indexer, "BATCH_PROCESSING_FAILED"));
        assertThat(batchesProcessed(indexer)).as("an unwritten batch is not acknowledged").isZero();
        assertThat(indexer.getCurrentState()).isEqualTo(IService.State.RUNNING);
    }

    // ---------------------------------------------------------------- memory

    @Test
    void theRowsHeldUntilACommitGrowWithTheRowsPerRecordedTickAndTheChunksPerCommit() {
        SimulationParameters params = new SimulationParameters(new int[] {100, 100}, 1, 5, 10, 1,
                new EstimateAssumptions(0.1, 1.0, 0.1, 2, 8, 2, 1, 10_000, 20_000), ObjectLayout.COMPRESSED_REFERENCES, 0);
        String genomes = """
            population {
                class-name = "org.evochora.datapipeline.services.analytics.plugins.GenomePopulationPlugin"
                settings {
                    analysis-interval = 1
                    lineage-metric-id = "genome_lineage"
                    mutation-summary-metric-id = "mutation_summary"
                }
            }""";

        long oneRowOneChunk = heldRows(indexer(newRunId(), 1, POPULATION_PLUGIN, store), params);
        long oneRowFourChunks = heldRows(indexer(newRunId(), 4, POPULATION_PLUGIN, store), params);
        long manyRowsOneChunk = heldRows(indexer(newRunId(), 1, genomes, store), params);

        assertThat(oneRowFourChunks).isEqualTo(4 * oneRowOneChunk);
        assertThat(manyRowsOneChunk).isGreaterThan(100 * oneRowOneChunk);
    }

    @Test
    void theRowsOfEventsHeldUntilACommitCountOnePopulationForEveryGenerationTheCommitCovers() {
        String births = """
            births {
                class-name = "org.evochora.datapipeline.services.analytics.plugins.BirthsPlugin"
                settings { }
            }""";
        AnalyticsIndexer<?> oneChunk = indexer(newRunId(), 1, births, store);
        AnalyticsIndexer<?> threeChunks = indexer(newRunId(), 3, births, store);

        // A chunk covers 50 ticks: 5 × 10 recorded ticks, one tick apart
        assertThat(withGenerationTicks(100).simulationTicksPerChunk()).isEqualTo(50);
        // 1 chunk, a generation of 100 ticks: one population at most
        long onePopulation = heldRows(oneChunk, withGenerationTicks(100));
        // 3 chunks, a generation of 50 ticks: three populations
        assertThat(heldRows(threeChunks, withGenerationTicks(50))).isEqualTo(3 * onePopulation);
        // 3 chunks within one generation: more chunks hold no more births
        assertThat(heldRows(threeChunks, withGenerationTicks(1000))).isEqualTo(onePopulation);
        assertThat(heldRowsEstimate(threeChunks, withGenerationTicks(50)).explanation())
            .contains("a commit of 3 chunks (150 ticks)").contains("the bounds the 1 plugins state");
    }

    /** The parameters of a world of 100 × 100 cells and 1000 organisms that replace themselves in the given ticks. */
    private static SimulationParameters withGenerationTicks(long generationTicks) {
        return new SimulationParameters(new int[] {100, 100}, 1, 5, 10, 1,
            new EstimateAssumptions(0.1, 1.0, 0.1, 2, 8, 2, 1, generationTicks, 20_000), ObjectLayout.COMPRESSED_REFERENCES, 0);
    }

    private static long heldRows(AnalyticsIndexer<?> indexer, SimulationParameters params) {
        return heldRowsEstimate(indexer, params).estimatedBytes();
    }

    private static MemoryEstimate heldRowsEstimate(AnalyticsIndexer<?> indexer, SimulationParameters params) {
        return indexer.estimateWorstCaseMemory(params).stream()
            .filter(estimate -> estimate.componentName().endsWith("(rows)"))
            .findFirst()
            .orElseThrow();
    }

    // ---------------------------------------------------------------- helpers

    private static String counted(String settings) {
        return """
            counted {
                class-name = "org.evochora.datapipeline.services.analytics.SummedCountsTestPlugin"
                settings { analysis-interval = 1, %s }
            }""".formatted(settings);
    }

    private static String population(int analysisInterval) {
        return """
            population {
                class-name = "org.evochora.datapipeline.services.analytics.plugins.PopulationMetricsPlugin"
                settings { analysis-interval = %d }
            }""".formatted(analysisInterval);
    }

    private static ResourceContext binding() {
        return new ResourceContext("indexer", "analytics-output", IAnalyticsDataWriter.class, "analytics-store", ConfigFactory.empty());
    }

    private static String newRunId() {
        return "20251201-120000-" + UUID.randomUUID();
    }

    /** Creates a run whose recorded ticks lie the given number of ticks apart and indexes its metadata. */
    private String newRun(int samplingInterval) throws Exception {
        String runId = newRunId();
        SimulationMetadata metadata = SimulationMetadata.newBuilder()
            .setSimulationRunId(runId)
            .setResolvedConfigJson(TestMetadataHelper.builder()
                .shape(100, 100).toroidal(false).samplingInterval(samplingInterval).build())
            .setInitialSeed(12345L)
            .setStartTimeMs(System.currentTimeMillis())
            .build();
        testStorage.writeMetadata(metadata);
        IResource wrapped = testDatabase.getWrappedResource(
            new ResourceContext("test-indexer", "database", IResourceSchemaAwareMetadataWriter.class, "test-db", ConfigFactory.empty())).orElseThrow();
        var writer = (org.evochora.datapipeline.api.resources.database.IMetadataWriter) wrapped;
        ((IResourceSchemaAwareMetadataWriter) writer).setSimulationRun(runId);
        writer.insertMetadata(metadata);
        writer.close();
        return runId;
    }

    /**
     * A chunk of recorded ticks the given number of ticks apart: a snapshot and a delta for each
     * further tick, every tick with a few organisms.
     */
    private static TickDataChunk chunk(String runId, long firstTick, int ticks, int samplingInterval) {
        TickDataChunk.Builder chunk = TickDataChunk.newBuilder()
            .setSimulationRunId(runId)
            .setFirstTick(firstTick)
            .setLastTick(firstTick + (long) (ticks - 1) * samplingInterval)
            .setTickCount(ticks)
            .setSamplingInterval(samplingInterval)
            .setSnapshot(TickData.newBuilder()
                .setSimulationRunId(runId)
                .setTickNumber(firstTick)
                .addAllOrganisms(organisms(0)));
        List<TickDelta> deltas = new ArrayList<>();
        for (int i = 1; i < ticks; i++) {
            deltas.add(TickDelta.newBuilder()
                .setTickNumber(firstTick + (long) i * samplingInterval)
                .setDeltaType(DeltaType.INCREMENTAL)
                .addAllOrganisms(organisms(i))
                .build());
        }
        for (TickDelta delta : deltas) {
            chunk.addDeltaTicks(delta.getTickNumber());
            chunk.addDeltaTypes(delta.getDeltaType());
        }
        chunk.addAllDeltas(deltas);
        return chunk.build();
    }

    private static List<OrganismState> organisms(int index) {
        List<OrganismState> organisms = new ArrayList<>();
        for (int j = 0; j < 5 + index % 3; j++) {
            organisms.add(OrganismState.newBuilder().setOrganismId(j).setEnergy(100 + j * 10 + index).build());
        }
        return organisms;
    }

    /** Writes one chunk as a batch of its own. */
    private StoragePath writeBatch(TickDataChunk chunk) throws Exception {
        return testStorage.writeChunkBatchStreaming(List.of(chunk).iterator()).path();
    }

    private void announce(String runId, StoragePath batch) throws Exception {
        @SuppressWarnings("unchecked")
        ITopicWriter<BatchInfo> writer = (ITopicWriter<BatchInfo>) testBatchTopic.getWrappedResource(
            new ResourceContext("test-sender", "topic", ITopicWriter.class, "batch-topic", ConfigFactory.empty())).orElseThrow();
        writer.setSimulationRun(runId);
        long[] range = batchRange(batch);
        writer.send(BatchInfo.newBuilder()
            .setSimulationRunId(runId)
            .setStoragePath(batch.asString())
            .setTickStart(range[0])
            .setTickEnd(range[1])
            .setWrittenAtMs(System.currentTimeMillis())
            .build());
    }

    /** Reads the first and the last tick of a batch from its file name. */
    private static long[] batchRange(StoragePath batch) {
        String name = batch.asString().substring(batch.asString().lastIndexOf('/') + 1);
        String[] parts = name.split("[_.]");
        return new long[] {Long.parseLong(parts[1]), Long.parseLong(parts[2])};
    }

    private AnalyticsIndexer<?> indexer(String runId, int insertBatchSize, String plugins, IResource analyticsOutput) {
        return indexer(runId, insertBatchSize, plugins, analyticsOutput, 30_000);
    }

    private AnalyticsIndexer<?> indexer(String runId, int insertBatchSize, String plugins, IResource analyticsOutput,
                                        long flushTimeoutMs) {
        Config config = ConfigFactory.parseString("""
            run-id = "%s"
            metadata-poll-interval-ms = 100
            metadata-max-poll-duration-ms = 10000
            insert-batch-size = %d
            flush-timeout-ms = %d
            poll-interval-ms = 1000
            max-poll-duration-ms = 300000
            shutdown-timeout = 5
            plugins { %s }
            """.formatted(runId, insertBatchSize, flushTimeoutMs, plugins));
        String name = "indexer-" + UUID.randomUUID();
        IResource metadata = testDatabase.getWrappedResource(
            new ResourceContext(name, "metadata", IResourceSchemaAwareMetadataReader.class, "test-db", ConfigFactory.empty())).orElseThrow();
        IResource topic = testBatchTopic.getWrappedResource(new ResourceContext(name, "topic", IResourceTopicReader.class,
            "batch-topic", ConfigFactory.parseMap(Map.of("consumer-group", "test-analytics-" + UUID.randomUUID())))).orElseThrow();
        AnalyticsIndexer<?> indexer = new AnalyticsIndexer<>(name, config, TestBindings.of(Map.of(
            "storage", testStorage,
            "metadata", metadata,
            "topic", topic,
            "analytics-output", analyticsOutput)));
        indexers.add(indexer);
        return indexer;
    }

    private AnalyticsIndexer<?> start(String runId, int insertBatchSize, String plugins, IResource analyticsOutput) {
        AnalyticsIndexer<?> indexer = indexer(runId, insertBatchSize, plugins, analyticsOutput);
        indexer.start();
        await().atMost(5, TimeUnit.SECONDS).until(() -> indexer.getCurrentState() == IService.State.RUNNING);
        return indexer;
    }

    private static int batchesProcessed(AnalyticsIndexer<?> indexer) {
        return indexer.getMetrics().get("batches_processed").intValue();
    }

    private static boolean hasError(AnalyticsIndexer<?> indexer, String errorType) {
        return indexer.getErrors().stream().anyMatch(e -> e.errorType().equals(errorType));
    }

    /** The rows of a table as the store answers them, ordered by tick; none before it is described. */
    private List<List<Object>> rows(String runId, String table) throws Exception {
        if (store.readCatalog(runId).tables().stream().noneMatch(t -> t.id().equals(table))) {
            return List.of();
        }
        Path file = Files.createTempFile(tempStorageDir, "answer-", ".parquet");
        try (AnalyticsParquet answer = store.readParquet(runId, table, null, null, null)) {
            Files.copy(answer.content(), file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        List<List<Object>> rows = new ArrayList<>();
        try (Connection connection = DriverManager.getConnection("jdbc:duckdb:");
             Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("SELECT * FROM read_parquet('"
                 + file.toAbsolutePath().toString().replace("\\", "/") + "') ORDER BY tick")) {
            int columns = result.getMetaData().getColumnCount();
            while (result.next()) {
                List<Object> row = new ArrayList<>(columns);
                for (int c = 1; c <= columns; c++) {
                    row.add(result.getObject(c));
                }
                rows.add(row);
            }
        }
        Files.delete(file);
        return rows;
    }

    private List<Long> ticks(String runId, String table) throws Exception {
        return rows(runId, table).stream().map(row -> (Long) row.get(0)).toList();
    }

    /** A writer that describes tables in the store and refuses every write of rows. */
    private static final class RefusingWriter implements IAnalyticsDataWriter {
        private final DuckDbAnalyticsResource store;

        RefusingWriter(DuckDbAnalyticsResource store) {
            this.store = store;
        }

        @Override
        public void describeTable(String runId, TableDescription table, List<ManifestEntry> cards) throws IOException {
            store.describeTable(runId, table, cards);
        }

        @Override
        public void replaceRows(String runId, String tableId, List<TickRange> tickRanges, List<Object[]> rows)
                throws IOException {
            throw new IOException("store refuses writes in this test");
        }

        @Override
        public UsageState getUsageState() {
            return UsageState.ACTIVE;
        }

        @Override
        public String getResourceName() {
            return "refusing-store";
        }
    }
}
