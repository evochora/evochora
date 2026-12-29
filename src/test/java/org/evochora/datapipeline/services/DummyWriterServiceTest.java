package org.evochora.datapipeline.services;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import org.evochora.datapipeline.TestBindings;
import org.evochora.datapipeline.api.contracts.TickDataChunk;
import org.evochora.datapipeline.api.resources.storage.IBatchStorageWrite;
import org.evochora.datapipeline.api.resources.storage.StoragePath;
import org.evochora.datapipeline.api.resources.storage.StreamingWriteResult;
import org.evochora.datapipeline.api.services.IService;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.ConfigFactory;

/** Tests that the writer writes as many batches, chunks and ticks as its settings say, for the run they name. */
@Tag("unit")
class DummyWriterServiceTest {

    @Test
    void writesTheBatchesTheChunksAndTheTicksOfItsSettingsForTheRunTheyName() throws Exception {
        List<List<TickDataChunk>> batches = new CopyOnWriteArrayList<>();
        IBatchStorageWrite storage = mock(IBatchStorageWrite.class);
        when(storage.writeChunkBatchStreaming(any())).thenAnswer(invocation -> {
            Iterator<TickDataChunk> chunks = invocation.getArgument(0);
            List<TickDataChunk> batch = new ArrayList<>();
            chunks.forEachRemaining(batch::add);
            batches.add(batch);
            return new StreamingWriteResult(StoragePath.of("a-batch"), "a-run", 0, 0, batch.size(), 0, 0);
        });
        DummyWriterService writer = new DummyWriterService("writer", ConfigFactory.parseString("""
            write-interval = 1ms
            chunks-per-write = 3
            ticks-per-chunk = 4
            max-writes = 2
            run-id-prefix = "any"
            shutdown-timeout = 5s
            """), TestBindings.of(Map.of("storage", storage)));

        writer.start();
        await().atMost(5, TimeUnit.SECONDS).until(() -> writer.getCurrentState() == IService.State.STOPPED);

        assertThat(batches).hasSize(2).allSatisfy(batch -> assertThat(batch).hasSize(3));
        assertThat(batches).flatExtracting(batch -> batch).allSatisfy(chunk -> {
            assertThat(chunk.getTickCount()).isEqualTo(4);
            assertThat(chunk.getSimulationRunId()).isEqualTo("any_run");
        });
        assertThat(batches).flatExtracting(batch -> batch).extracting(TickDataChunk::getFirstTick)
            .containsExactly(0L, 4L, 8L, 12L, 16L, 20L);
    }
}
