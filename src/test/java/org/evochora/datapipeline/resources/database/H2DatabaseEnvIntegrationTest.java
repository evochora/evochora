package org.evochora.datapipeline.resources.database;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import org.evochora.datapipeline.CellStateTestHelper;
import org.evochora.datapipeline.api.contracts.TickData;
import org.evochora.datapipeline.api.contracts.TickDataChunk;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Integration tests for H2Database environment storage strategy loading.
 * <p>
 * Tests reflection-based strategy instantiation and error handling.
 */
@Tag("integration")
@ExtendWith(LogWatchExtension.class)
class H2DatabaseEnvIntegrationTest {
    
    @TempDir
    Path tempDir;
    
    private H2Database database;
    
    @AfterEach
    void tearDown() throws Exception {
        if (database != null) {
            database.close();
        }
    }
    
    @ParameterizedTest
    @ValueSource(strings = {"h2EnvironmentStrategy", "h2EnvironmentStrategy.settings", "h2OrganismStrategy",
        "h2OrganismStrategy.settings"})
    void testStrategyLoading_MissingBlockIsNamed(String block) {
        Config config = inMemory().withFallback(H2StrategyConfigs.strategiesWithoutChunks().withoutPath(block));

        assertThatThrownBy(() -> new H2Database("test-db", config))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Database 'test-db': setting '" + block + "' is missing");
    }

    @Test
    void testStrategyLoading_EnvironmentStrategyRefusingItsSettingsIsReportedWithItsReason() {
        Config config = inMemory().withFallback(H2StrategyConfigs.strategiesWithoutChunks()
            .withoutPath("h2EnvironmentStrategy.settings.chunk-directory"));

        assertThatThrownBy(() -> new H2Database("test-db", config))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Environment strategy: setting 'chunk-directory' is missing");
    }

    @Test
    void testStrategyLoading_OrganismStrategyRefusingItsSettingsIsReportedWithItsReason() {
        Config config = inMemory().withFallback(H2StrategyConfigs.strategiesWithoutChunks()
            .withoutPath("h2OrganismStrategy.settings.compression.enabled"));

        assertThatThrownBy(() -> new H2Database("test-db", config))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Organism strategy: setting 'compression.enabled' is missing");
    }

    private static Config inMemory() {
        return ConfigFactory.parseString("jdbcUrl = \"jdbc:h2:mem:test-strategies-" + UUID.randomUUID() + "\"");
    }

    @Test
    void testStrategyLoading_WithCustomStrategy() throws Exception {
        // Given: H2Database with explicit RowPerChunkStrategy and compression
        Config config = ConfigFactory.parseString("""
            jdbcUrl = "jdbc:h2:mem:test-custom-strategy-%s"
            h2EnvironmentStrategy.settings.compression {
                enabled = true
                codec = "zstd"
                level = 3
            }
            """.formatted(UUID.randomUUID()))
            .withFallback(H2StrategyConfigs.strategies(tempDir.resolve("env-chunks")));
        
        // When: Create database
        database = new H2Database("test-db", config);
        
        // Then: Should use RowPerChunkStrategy with compression
        assertThat(database).isNotNull();
        
        // Verify it works with compression
        TickData snapshot = TickData.newBuilder()
            .setTickNumber(1L)
            .setCellColumns(CellStateTestHelper.createColumnsFromCells(List.of(
                CellStateTestHelper.createCellStateBuilder(0, 100, 1, 50, 0).build()
            )))
            .build();
        
        byte[] rawBytes = TickDataChunk.newBuilder()
            .setFirstTick(1L).setLastTick(1L).setTickCount(1).setSamplingInterval(1)
            .setSnapshot(snapshot).build().toByteArray();

        Object conn = database.acquireDedicatedConnection();
        try {
            database.doCreateEnvironmentDataTable(conn, 2);
            database.doWriteRawEnvironmentChunk(conn, 1L, 1L, 1, 1, rawBytes);
            database.doCommitRawEnvironmentChunks(conn);
        } finally {
            if (conn instanceof java.sql.Connection) {
                ((java.sql.Connection) conn).close();
            }
        }
    }
    
    @Test
    void testStrategyLoading_InvalidClassName() {
        // Given: H2Database with non-existent strategy class
        Config config = ConfigFactory.parseString("""
            jdbcUrl = "jdbc:h2:mem:test-invalid-class"
            h2EnvironmentStrategy.className = "org.evochora.NonExistentStrategy"
            """).withFallback(H2StrategyConfigs.strategiesWithoutChunks());
        
        // When/Then: Should throw IllegalArgumentException with clear message
        assertThatThrownBy(() -> new H2Database("test-db", config))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Storage strategy class not found")
            .hasMessageContaining("NonExistentStrategy");
    }
    
    @Test
    void testStrategyLoading_NotImplementingInterface() {
        // Given: H2Database with class that doesn't implement IH2EnvStorageStrategy
        Config config = ConfigFactory.parseString("""
            jdbcUrl = "jdbc:h2:mem:test-wrong-interface"
            h2EnvironmentStrategy.className = "java.lang.String"
            """).withFallback(H2StrategyConfigs.strategiesWithoutChunks());
        
        // When/Then: Should throw IllegalArgumentException
        assertThatThrownBy(() -> new H2Database("test-db", config))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Storage strategy must have public constructor(Config)")
            .hasMessageContaining("String");
    }
    
    @Test
    void testStrategyLoading_NoValidConstructor() {
        // Given: H2Database with class that has no Config constructor
        // (This would require a custom test class, but we test the error path)
        Config config = ConfigFactory.parseString("""
            jdbcUrl = "jdbc:h2:mem:test-no-constructor"
            h2EnvironmentStrategy.className = "org.evochora.datapipeline.resources.database.H2DatabaseEnvIntegrationTest"
            """).withFallback(H2StrategyConfigs.strategiesWithoutChunks());
        
        // When/Then: Should throw IllegalArgumentException
        assertThatThrownBy(() -> new H2Database("test-db", config))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("constructor");
    }
}
