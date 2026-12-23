package org.evochora.datapipeline.resources.storage;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.evochora.datapipeline.api.contracts.CellDataColumns;
import org.evochora.datapipeline.api.contracts.DeltaType;
import org.evochora.datapipeline.api.contracts.SimulationMetadata;
import org.evochora.datapipeline.api.contracts.TickData;
import org.evochora.datapipeline.api.contracts.TickDataChunk;
import org.evochora.datapipeline.api.contracts.TickDelta;
import org.evochora.datapipeline.api.resources.storage.StoragePath;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

@Tag("integration")
@DisplayName("FileSystemStorageResource Compression Integration Tests")
@ExtendWith(LogWatchExtension.class)
class FileSystemStorageResourceCompressionTest {

    @TempDir
    Path tempDir;

    // Helper to create the metadata of a run, told apart by its seed
    private static SimulationMetadata metadata(String runId, long seed) {
        return SimulationMetadata.newBuilder()
                .setSimulationRunId(runId)
                .setInitialSeed(seed)
                .build();
    }

    // Helper to create TickDataChunk for chunk batch testing
    private TickDataChunk createChunk(long firstTick, long lastTick, int tickCount) {
        TickData snapshot = TickData.newBuilder()
                .setTickNumber(firstTick)
                .setSimulationRunId("test-sim")
                .setCaptureTimeMs(System.currentTimeMillis())
                .setCellColumns(CellDataColumns.newBuilder()
                        .addFlatIndices(0)
                        .addMoleculeData(100)
                        .addOwnerIds(1)
                        .build())
                .build();

        TickDataChunk.Builder chunkBuilder = TickDataChunk.newBuilder()
                .setSimulationRunId("test-sim")
                .setFirstTick(firstTick)
                .setLastTick(lastTick)
                .setTickCount(tickCount)
                .setSnapshot(snapshot);

        // Add deltas if tickCount > 1
        for (long tick = firstTick + 1; tick <= lastTick; tick++) {
            TickDelta delta = TickDelta.newBuilder()
                    .setTickNumber(tick)
                    .setCaptureTimeMs(System.currentTimeMillis())
                    .setDeltaType(DeltaType.INCREMENTAL)
                    .setChangedCells(CellDataColumns.newBuilder()
                            .addFlatIndices((int) tick)
                            .addMoleculeData((int) (100 + tick))
                            .addOwnerIds(1)
                            .build())
                    .build();
            chunkBuilder.addDeltas(delta);
        }

        return chunkBuilder.build();
    }

    @Nested
    @DisplayName("Compression Enabled Tests")
    class CompressionEnabled {

        private FileSystemStorageResource storage;
        private String compressionExtension; // Dynamically determined from config

        @BeforeEach
        void setUp() {
            Config config = ConfigFactory.parseString(String.format("""
                root-directory = "%s"
                compression {
                  enabled = true
                  codec = "zstd"
                  level = 3
                }
                """, tempDir.toString().replace("\\", "\\\\")))
                .withFallback(FileSystemStorageConfigs.settingsWithoutRootDirectory());
            storage = new FileSystemStorageResource("test-storage", config);
            
            // Determine compression extension dynamically from config (future-proof for gzip, lz4, etc.)
            compressionExtension = org.evochora.datapipeline.utils.compression.CompressionCodecFactory
                .read(org.evochora.util.ConfigReader.namedWithoutKeyCheck("Storage", config), "compression").getFileExtension();
        }

        @Test
        @DisplayName("Writing creates compressed files")
        void writingCreatesCompressedFiles() throws IOException {
            // Act: Write metadata using interface method
            storage.writeMetadata(metadata("test-run", 42));

            // Assert: File exists with compression extension
            Path compressedFile = tempDir.resolve("runs/test-run/metadata.pb" + compressionExtension);
            assertThat(compressedFile).exists();

            // Assert: Original key without compression extension should NOT exist
            Path uncompressedFile = tempDir.resolve("runs/test-run/metadata.pb");
            assertThat(uncompressedFile).doesNotExist();
        }

        @Test
        @DisplayName("Round-trip preserves data integrity")
        void roundTripPreservesData() throws IOException {
            // Arrange
            SimulationMetadata original = metadata("test-run", 12345);

            // Act: Write and read back
            storage.writeMetadata(original);
            SimulationMetadata read = storage.readMessage(
                StoragePath.of("runs/test-run/metadata.pb.zst"), SimulationMetadata.parser());

            // Assert: Data preserved
            assertThat(read).isEqualTo(original);
        }

        @Test
        @DisplayName("Compression achieves size reduction")
        void compressionAchievesSizeReduction() throws IOException {
            // Arrange: Repetitive data (compresses well) - use TickDataChunk batches
            // Create many chunks with identical simulation run IDs and similar structure
            List<TickDataChunk> batch = new ArrayList<>();
            for (int i = 0; i < 100; i++) {
                batch.add(createChunk(i * 10, i * 10 + 9, 10)); // Multiple chunks
            }

            // Act: Write compressed batch
            StoragePath batchPath = storage.writeChunkBatchStreaming(batch.iterator()).path();

            // Assert: Compressed file is smaller than uncompressed would be
            // Note: writeChunkBatchStreaming() returns physical path including compression extension
            Path compressedFile = tempDir.resolve(batchPath.asString());
            long compressedSize = Files.size(compressedFile);

            // Calculate actual uncompressed size by summing message sizes
            long actualUncompressedSize = batch.stream()
                .mapToLong(chunk -> chunk.getSerializedSize() + 1) // +1 for varint delimiter
                .sum();

            // Compression should achieve measurable size reduction
            // ZSTD typically achieves 10-20% reduction on protobuf data
            double ratio = (double) actualUncompressedSize / compressedSize;
            assertThat(ratio).isGreaterThan(1.0); // At minimum, verify some compression
            assertThat(compressedSize).isLessThan(actualUncompressedSize);
        }

        @Test
        @DisplayName("readMessage works with compressed files")
        void readMessageWorksWithCompression() throws IOException {
            // Arrange: Write a single message
            SimulationMetadata original = metadata("single-run", 9999);

            storage.writeMetadata(original);

            // Act: Read using readMessage
            SimulationMetadata read = storage.readMessage(
                StoragePath.of("runs/single-run/metadata.pb.zst"), SimulationMetadata.parser());

            // Assert
            assertThat(read.getInitialSeed()).isEqualTo(original.getInitialSeed());
        }

        @Test
        @DisplayName("listKeys includes compressed files")
        void listKeysIncludesCompressedFiles() throws IOException {
            // Arrange: Write multiple compressed files
            storage.writeMetadata(metadata("run-1", 1));
            storage.writeMetadata(metadata("run-2", 2));

            // Act & Assert: Verify files exist with .zst extension by reading them back
            // (listKeys() removed in Step 1, will be replaced with paginated API in Step 2)
            // Files are written with .zst extension when compression is enabled
            SimulationMetadata read1 = storage.readMessage(
                StoragePath.of("runs/run-1/metadata.pb.zst"), SimulationMetadata.parser());
            SimulationMetadata read2 = storage.readMessage(
                StoragePath.of("runs/run-2/metadata.pb.zst"), SimulationMetadata.parser());

            assertThat(read1.getInitialSeed()).isEqualTo(1);
            assertThat(read2.getInitialSeed()).isEqualTo(2);
        }

        @Test
        @DisplayName("Metrics are tracked on write operations")
        void testMetricsTrackedOnWrite() throws IOException {
            // Get initial metrics
            var initialMetrics = storage.getMetrics();
            long initialWrites = initialMetrics.containsKey("write_operations") ?
                initialMetrics.get("write_operations").longValue() : 0L;
            long initialBytes = initialMetrics.containsKey("bytes_written") ?
                initialMetrics.get("bytes_written").longValue() : 0L;

            // Act: Write metadata
            storage.writeMetadata(metadata("write-test", 42));

            // Assert: Metrics updated
            var finalMetrics = storage.getMetrics();
            long finalWrites = finalMetrics.get("write_operations").longValue();
            long finalBytes = finalMetrics.get("bytes_written").longValue();

            assertThat(finalWrites).isEqualTo(initialWrites + 1);
            assertThat(finalBytes).isGreaterThan(initialBytes);
        }

        @Test
        @DisplayName("Metrics are tracked on readMessage operations")
        void testMetricsTrackedOnReadMessage() throws IOException {
            // Arrange: Write a test file
            StoragePath physicalPath = storage.writeMetadata(metadata("read-test", 42));

            // Get initial metrics
            var initialMetrics = storage.getMetrics();
            long initialReads = initialMetrics.containsKey("read_operations") ?
                initialMetrics.get("read_operations").longValue() : 0L;
            long initialBytes = initialMetrics.containsKey("bytes_read") ?
                initialMetrics.get("bytes_read").longValue() : 0L;

            // Act: Read the message using physical path returned from write
            SimulationMetadata readMessage = storage.readMessage(physicalPath, SimulationMetadata.parser());

            // Assert: Metrics updated
            var finalMetrics = storage.getMetrics();
            long finalReads = finalMetrics.get("read_operations").longValue();
            long finalBytes = finalMetrics.get("bytes_read").longValue();

            assertThat(readMessage.getInitialSeed()).isEqualTo(42);
            assertThat(finalReads).isEqualTo(initialReads + 1);
            assertThat(finalBytes).isGreaterThan(initialBytes);
        }

        @Test
        @DisplayName("findMetadataPath finds compressed metadata files")
        void findMetadataPathFindsCompressedMetadata() throws IOException {
            // Arrange
            String runId = "test-sim-123";
            SimulationMetadata metadata = SimulationMetadata.newBuilder()
                    .setSimulationRunId(runId)
                    .setStartTimeMs(System.currentTimeMillis())
                    .setInitialSeed(42)
                    .build();
            
            // Act: Write metadata (will be compressed)
            StoragePath writtenPath = storage.writeMetadata(metadata);
            
            // Assert: File exists with compression extension
            Path compressedFile = tempDir.resolve(writtenPath.asString());
            assertThat(compressedFile).exists();
            assertThat(compressedFile.toString()).contains(compressionExtension);
            
            // Act: Find metadata path (should find compressed file)
            java.util.Optional<StoragePath> foundPath = storage.findMetadataPath(runId);
            
            // Assert: Metadata path should be found and match written path
            assertThat(foundPath).isPresent();
            assertThat(foundPath.get().asString()).isEqualTo(writtenPath.asString());
            
            // Assert: Can read metadata back from found path
            SimulationMetadata readMetadata = storage.readMessage(foundPath.get(), SimulationMetadata.parser());
            assertThat(readMetadata.getSimulationRunId()).isEqualTo(runId);
        }
    }

    @Nested
    @DisplayName("Backward Compatibility Tests")
    class BackwardCompatibility {

        @Test
        @DisplayName("Uncompressed storage can read old files")
        void uncompressedStorageCanReadOldFiles() throws IOException {
            // Arrange: Create storage WITHOUT compression and write file
            Config uncompressedConfig = ConfigFactory.parseString(String.format("""
                root-directory = "%s"
                """, tempDir.toString().replace("\\", "\\\\")))
                .withFallback(FileSystemStorageConfigs.settingsWithoutRootDirectory());
            FileSystemStorageResource uncompressedStorage =
                new FileSystemStorageResource("uncompressed", uncompressedConfig);

            String key = "runs/old-run/metadata.pb";
            SimulationMetadata original = metadata("old-run", 12345);

            uncompressedStorage.writeMetadata(original);

            // Act: Read back with same uncompressed storage
            SimulationMetadata read = uncompressedStorage.readMessage(StoragePath.of(key), SimulationMetadata.parser());

            // Assert
            assertThat(read).isEqualTo(original);

            // Verify file doesn't have .zst extension
            Path file = tempDir.resolve(key);
            assertThat(file).exists();
            assertThat(file.toString()).doesNotContain(".zst");
        }

        @Test
        @DisplayName("Compressed storage can read legacy uncompressed files")
        void compressedStorageCanReadLegacyFiles() throws IOException {
            // Arrange: Write file WITHOUT compression
            Config uncompressedConfig = ConfigFactory.parseString(String.format("""
                root-directory = "%s"
                """, tempDir.toString().replace("\\", "\\\\")))
                .withFallback(FileSystemStorageConfigs.settingsWithoutRootDirectory());
            FileSystemStorageResource uncompressedStorage =
                new FileSystemStorageResource("uncompressed", uncompressedConfig);

            String key = "runs/legacy-run/metadata.pb";
            SimulationMetadata original = metadata("legacy-run", 67890);

            uncompressedStorage.writeMetadata(original);

            // Act: Read with compressed storage (reading legacy uncompressed file)
            Config compressedConfig = ConfigFactory.parseString(String.format("""
                root-directory = "%s"
                compression {
                  enabled = true
                  codec = "zstd"
                  level = 3
                }
                """, tempDir.toString().replace("\\", "\\\\")))
                .withFallback(FileSystemStorageConfigs.settingsWithoutRootDirectory());
            FileSystemStorageResource compressedStorage =
                new FileSystemStorageResource("compressed", compressedConfig);

            SimulationMetadata read = compressedStorage.readMessage(StoragePath.of(key), SimulationMetadata.parser());

            // Assert: Can read legacy file correctly
            assertThat(read).isEqualTo(original);
        }
    }

    @Nested
    @DisplayName("Compression Configuration Tests")
    class CompressionConfiguration {

        @Test
        @DisplayName("Compression can be explicitly disabled")
        void compressionExplicitlyDisabled() throws IOException {
            // Arrange
            Config config = ConfigFactory.parseString(String.format("""
                root-directory = "%s"
                compression {
                  enabled = false
                }
                """, tempDir.toString().replace("\\", "\\\\")))
                .withFallback(FileSystemStorageConfigs.settingsWithoutRootDirectory());
            FileSystemStorageResource storage = new FileSystemStorageResource("test", config);

            String key = "runs/test-run/metadata.pb";

            // Act: Write
            storage.writeMetadata(metadata("test-run", 100));

            // Assert: File has NO .zst extension
            Path file = tempDir.resolve(key);
            assertThat(file).exists();
            assertThat(file.toString()).doesNotContain(".zst");
        }

        @Test
        @DisplayName("Different compression levels work correctly")
        void differentCompressionLevels() throws Exception {
            // Level 1 (fast, lower ratio)
            Config configLevel1 = ConfigFactory.parseString(String.format("""
                root-directory = "%s"
                compression {
                  enabled = true
                  codec = "zstd"
                  level = 1
                }
                """, tempDir.resolve("level1").toString().replace("\\", "\\\\")))
                .withFallback(FileSystemStorageConfigs.settingsWithoutRootDirectory());
            FileSystemStorageResource storageLevel1 = new FileSystemStorageResource("level1", configLevel1);

            // Level 9 (slower, better ratio)
            Config configLevel9 = ConfigFactory.parseString(String.format("""
                root-directory = "%s"
                compression {
                  enabled = true
                  codec = "zstd"
                  level = 9
                }
                """, tempDir.resolve("level9").toString().replace("\\", "\\\\")))
                .withFallback(FileSystemStorageConfigs.settingsWithoutRootDirectory());
            FileSystemStorageResource storageLevel9 = new FileSystemStorageResource("level9", configLevel9);

            // Arrange: 50 chunks (testing compression ratio with meaningful data volume)
            List<TickDataChunk> batch = new ArrayList<>();
            for (int i = 0; i < 50; i++) {
                batch.add(createChunk(i * 10, i * 10 + 9, 10));
            }

            // Act: Write with both levels using writeChunkBatchStreaming
            StoragePath batchPath1 = storageLevel1.writeChunkBatchStreaming(batch.iterator()).path();
            StoragePath batchPath9 = storageLevel9.writeChunkBatchStreaming(batch.iterator()).path();

            // Assert: Both create valid compressed files
            // Note: writeChunkBatchStreaming() returns physical path including compression extension
            Path file1 = tempDir.resolve("level1/" + batchPath1.asString());
            Path file9 = tempDir.resolve("level9/" + batchPath9.asString());
            assertThat(file1).exists();
            assertThat(file9).exists();

            // Level 9 should produce smaller or equal size (with tolerance for dictionary overhead)
            long size1 = Files.size(file1);
            long size9 = Files.size(file9);
            // Allow 5% tolerance - at small data sizes, Level 9 dictionary overhead can dominate
            double tolerance = size1 * 0.05;
            assertThat((double) size9).isLessThanOrEqualTo(size1 + tolerance);

            // Both should be readable - verify all 50 chunks
            List<TickDataChunk> readBatch1 = new ArrayList<>();
            storageLevel1.forEachChunk(batchPath1, readBatch1::add);
            List<TickDataChunk> readBatch9 = new ArrayList<>();
            storageLevel9.forEachChunk(batchPath9, readBatch9::add);

            assertThat(readBatch1).hasSize(50);
            assertThat(readBatch9).hasSize(50);
            assertThat(readBatch1.get(0).getFirstTick()).isEqualTo(0);
            assertThat(readBatch9.get(0).getFirstTick()).isEqualTo(0);
        }
    }
}
