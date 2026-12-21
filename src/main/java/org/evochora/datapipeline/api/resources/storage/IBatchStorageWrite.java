package org.evochora.datapipeline.api.resources.storage;

import org.evochora.datapipeline.api.contracts.SimulationMetadata;
import org.evochora.datapipeline.api.contracts.TickDataChunk;
import org.evochora.datapipeline.api.resources.IResource;

import java.io.IOException;
import java.util.Iterator;

/**
 * Write-only interface for storage resources that support batch write operations
 * with automatic folder organization.
 * <p>
 * This interface provides high-level batch write operations built on top of key-based
 * storage primitives. It handles:
 * <ul>
 *   <li>Hierarchical folder organization based on tick ranges</li>
 *   <li>Atomic batch writes with compression</li>
 *   <li>The write of a run's metadata</li>
 * </ul>
 * <p>
 * Storage configuration (folder structure, compression) is transparent to callers.
 * Services only need to know about batch write operations, not the underlying organization.
 * <p>
 * <strong>Thread Safety:</strong> All write methods are thread-safe. Multiple services can write
 * concurrently as competing consumers without coordination.
 * <p>
 * <strong>Usage Pattern:</strong> This interface is injected into services via usage type
 * "storage-write:resourceName" to ensure type safety and proper metric isolation.
 */
public interface IBatchStorageWrite extends IResource {

    /**
     * Writes the metadata of the run the message names.
     * <p>
     * The run is the one {@link SimulationMetadata#getSimulationRunId()} names. The metadata is:
     * <ul>
     *   <li>Written as a length-delimited protobuf message</li>
     *   <li>Compressed according to storage configuration</li>
     *   <li>Atomically committed: a reader finds the complete message or none</li>
     *   <li>Found again by {@link IBatchStorageRead#findMetadataPath(String)} with the same run id</li>
     * </ul>
     * <p>
     * The returned {@link StoragePath} can be passed directly to
     * {@link IBatchStorageRead#readMessage(StoragePath, com.google.protobuf.Parser)} for reading.
     * <p>
     * <strong>Example usage (MetadataPersistenceService):</strong>
     * <pre>
     * StoragePath path = storage.writeMetadata(metadata);
     * log.debug("Wrote metadata of run {} to {}", metadata.getSimulationRunId(), path);
     * </pre>
     *
     * @param metadata The metadata to write; it must name its run
     * @return The path the metadata was written to, to be handed back unchanged
     * @throws IOException If write fails
     * @throws IllegalArgumentException If metadata is null, or its run id is empty or holds a
     *         {@code /}
     */
    StoragePath writeMetadata(SimulationMetadata metadata) throws IOException;

    /**
     * Writes chunks from an iterator to storage, streaming one chunk at a time.
     * <p>
     * Chunks are not required to be in memory simultaneously. The tick range and folder path
     * are derived from the chunks during iteration:
     * <ol>
     *   <li>First chunk provides {@code firstTick} and {@code simulationRunId}</li>
     *   <li>Chunks are streamed through compression to a temp file</li>
     *   <li>Last chunk provides {@code lastTick}</li>
     *   <li>Temp file is atomically renamed to final path</li>
     * </ol>
     * <p>
     * <strong>Atomicity:</strong> Data is written to a temp file during iteration.
     * The final file only appears after all chunks are written and the atomic rename succeeds.
     * On failure, the temp file is cleaned up.
     * <p>
     * <strong>Example usage (PersistenceService with streaming):</strong>
     * <pre>
     * try (StreamingBatch&lt;TickDataChunk&gt; batch = queue.receiveBatch(10, 30, SECONDS)) {
     *     StreamingWriteResult result = storage.writeChunkBatchStreaming(batch.iterator());
     *     batch.commit();
     * }
     * </pre>
     *
     * <p>
     * <strong>Thread Safety:</strong> See interface-level documentation.
     *
     * @param chunks iterator over tick data chunks (must have at least one element)
     * @return result containing storage path, tick range, chunk count, and bytes written
     * @throws IOException if the write fails (temp file is cleaned up)
     * @throws IllegalArgumentException if the iterator is null or empty, or the run id the first
     *         chunk names is empty or holds a {@code /}
     */
    StreamingWriteResult writeChunkBatchStreaming(Iterator<TickDataChunk> chunks) throws IOException;

}
