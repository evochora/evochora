package org.evochora.datapipeline.services;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.evochora.datapipeline.TestBindings;
import org.evochora.datapipeline.api.contracts.TickDataChunk;
import org.evochora.datapipeline.api.resources.IResource;
import org.evochora.datapipeline.api.resources.storage.BatchFileListResult;
import org.evochora.datapipeline.api.resources.storage.CheckedConsumer;
import org.evochora.datapipeline.api.resources.storage.IBatchStorageRead;
import org.evochora.datapipeline.api.resources.storage.StoragePath;
import org.evochora.datapipeline.api.services.IService;
import org.evochora.junit.extensions.logging.ExpectLog;
import org.evochora.junit.extensions.logging.LogLevel;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests how the reader treats a batch file it lists but cannot read: once is a file not readable
 * yet, which it reads again in the next round without a warning; a second failure is a read error.
 * Tests as well that it reports chunks out of order only where it is told to validate them.
 */
@Tag("unit")
@ExtendWith(LogWatchExtension.class)
class DummyReaderServiceTest {

    private static final StoragePath BATCH = StoragePath.of("runs/test_run/000/000/batch_0000000000000000000_0000000000000000099.pb");

    private IBatchStorageRead storage;
    private Map<String, IResource> resources;

    @BeforeEach
    void setUp() throws IOException {
        storage = mock(IBatchStorageRead.class);
        when(storage.listBatchFiles(eq("test_run"), any(), anyInt()))
                .thenReturn(new BatchFileListResult(List.of(BATCH), null, false));
        resources = Map.of("storage", storage);
    }

    /**
     * A file that fails once and is read in the next round counts as processed, with no read error
     * and no warning.
     */
    @Test
    void aFileThatFailsOnceIsReadAgainWithoutAnError() throws Exception {
        doThrow(new IOException("not readable yet")).doNothing().when(storage).forEachChunk(eq(BATCH), any());
        DummyReaderService reader = new DummyReaderService("reader", config(1), TestBindings.of(resources));

        reader.start();
        await().atMost(5, TimeUnit.SECONDS).until(() -> reader.getCurrentState() == IService.State.STOPPED);

        assertEquals(1L, reader.getMetrics().get("files_processed").longValue());
        assertEquals(0L, reader.getMetrics().get("read_errors").longValue());
    }

    /**
     * A file that fails again in a later round is a read error and is warned about.
     */
    @Test
    @ExpectLog(level = LogLevel.WARN, loggerPattern = ".*DummyReaderService.*",
               messagePattern = "Failed to read chunk batch .*: broken")
    void aFileThatFailsAgainIsAReadError() throws Exception {
        doThrow(new IOException("broken")).when(storage).forEachChunk(eq(BATCH), any());
        DummyReaderService reader = new DummyReaderService("reader", config(1), TestBindings.of(resources));

        reader.start();
        await().atMost(5, TimeUnit.SECONDS).until(() -> reader.getMetrics().get("read_errors").longValue() >= 1);
        reader.stop();

        assertEquals(0L, reader.getMetrics().get("files_processed").longValue());
    }

    @Test
    @ExpectLog(level = LogLevel.WARN, loggerPattern = ".*DummyReaderService.*",
               messagePattern = "Chunk sequence error in .*: expected first_tick >= 20, got 5")
    void chunksOutOfOrderAreReportedWhereTheDataIsValidated() throws Exception {
        assertEquals(1L, validationErrorsOfChunksOutOfOrder(true));
    }

    @Test
    void chunksOutOfOrderAreReadWithoutAReportWhereTheDataIsNotValidated() throws Exception {
        assertEquals(0L, validationErrorsOfChunksOutOfOrder(false));
    }

    private long validationErrorsOfChunksOutOfOrder(boolean validateData) throws Exception {
        doAnswer(invocation -> {
            CheckedConsumer<TickDataChunk> consumer = invocation.getArgument(1);
            consumer.accept(chunk(10, 19));
            consumer.accept(chunk(5, 9));
            return null;
        }).when(storage).forEachChunk(eq(BATCH), any());
        DummyReaderService reader = new DummyReaderService("reader",
            ConfigFactory.parseString("validate-data = " + validateData).withFallback(config(1)), TestBindings.of(resources));

        reader.start();
        await().atMost(5, TimeUnit.SECONDS).until(() -> reader.getCurrentState() == IService.State.STOPPED);

        assertEquals(2L, reader.getMetrics().get("chunks_read").longValue());
        return reader.getMetrics().get("validation_errors").longValue();
    }

    private static TickDataChunk chunk(long firstTick, long lastTick) {
        return TickDataChunk.newBuilder().setSimulationRunId("test_run").setFirstTick(firstTick).setLastTick(lastTick).build();
    }

    private static Config config(int maxFiles) {
        return ConfigFactory.parseString("run-id-prefix = test\npoll-interval = 10ms\nvalidate-data = true\nshutdown-timeout = 5s\nmax-files = " + maxFiles);
    }
}
