package org.evochora.datapipeline.resources.database;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import org.evochora.datapipeline.resources.database.h2.IH2EnvStorageStrategy;
import org.evochora.datapipeline.CellStateTestHelper;
import org.evochora.datapipeline.api.contracts.TickData;
import org.evochora.datapipeline.api.contracts.TickDataChunk;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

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
    @CsvSource({"environment-strategy, environment-strategy",
        "environment-strategy.class-name, environment-strategy.class-name",
        "organism-strategy, organism-strategy",
        "organism-strategy.class-name, organism-strategy.class-name"})
    void testStrategyLoading_WhatIsMissingIsNamed(String removed, String named) {
        Config config = inMemory().withFallback(H2DatabaseConfigs.settingsWithoutChunks().withoutPath(removed));

        assertThatThrownBy(() -> new H2Database("test-db", config))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting '" + named + "' is missing");
    }

    @Test
    void testStrategyLoading_EnvironmentStrategyRefusingItsSettingsIsReportedWithItsReason() {
        Config config = inMemory().withFallback(H2DatabaseConfigs.settingsWithoutChunks()
            .withoutPath("environment-strategy.settings.chunk-directory"));

        assertThatThrownBy(() -> new H2Database("test-db", config))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("environment strategy: setting 'chunk-directory' is missing");
    }

    @Test
    void testStrategyLoading_OrganismStrategyRefusingItsSettingsIsReportedWithItsReason() {
        Config config = inMemory().withFallback(H2DatabaseConfigs.settingsWithoutChunks()
            .withoutPath("organism-strategy.settings.compression.enabled"));

        assertThatThrownBy(() -> new H2Database("test-db", config))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("organism strategy: setting 'compression.enabled' is missing");
    }

    /** A strategy whose block has no settings is given none, and names the setting it needs. */
    @ParameterizedTest
    @CsvSource({"environment-strategy, environment strategy: setting 'chunk-directory' is missing",
        "organism-strategy, organism strategy: setting 'compression' is missing"})
    void testStrategyLoading_WithoutSettingsTheStrategyNamesWhatItNeeds(String strategy, String message) {
        Config config = inMemory().withFallback(H2DatabaseConfigs.settingsWithoutChunks().withoutPath(strategy + ".settings"));

        assertThatThrownBy(() -> new H2Database("test-db", config))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage(message);
    }

    private static Config inMemory() {
        return ConfigFactory.parseString("jdbc-url = \"jdbc:h2:mem:test-strategies-" + UUID.randomUUID() + "\"");
    }

    @Test
    void testStrategyLoading_WithCustomStrategy() throws Exception {
        // Given: H2Database with explicit RowPerChunkStrategy and compression
        Config config = ConfigFactory.parseString("""
            jdbc-url = "jdbc:h2:mem:test-custom-strategy-%s"
            environment-strategy.settings.compression {
                enabled = true
                codec = "zstd"
                level = 3
            }
            """.formatted(UUID.randomUUID()))
            .withFallback(H2DatabaseConfigs.settings(tempDir.resolve("env-chunks")));
        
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
            jdbc-url = "jdbc:h2:mem:test-invalid-class"
            environment-strategy.class-name = "org.evochora.NonExistentStrategy"
            """).withFallback(H2DatabaseConfigs.settingsWithoutChunks());
        
        // When/Then: Should throw InvalidConfigurationException with clear message
        assertThatThrownBy(() -> new H2Database("test-db", config))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'environment-strategy.class-name' names 'org.evochora.NonExistentStrategy', which is not found");
    }
    
    @Test
    void testStrategyLoading_NotImplementingInterface() {
        // Given: H2Database with class that doesn't implement IH2EnvStorageStrategy
        Config config = ConfigFactory.parseString("""
            jdbc-url = "jdbc:h2:mem:test-wrong-interface"
            environment-strategy.class-name = "java.lang.String"
            """).withFallback(H2DatabaseConfigs.settingsWithoutChunks());
        
        // When/Then: Should throw InvalidConfigurationException
        assertThatThrownBy(() -> new H2Database("test-db", config))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'environment-strategy.class-name' names 'java.lang.String', which does not implement "
                + IH2EnvStorageStrategy.class.getName());
    }
    
    @Test
    void testStrategyLoading_NoValidConstructor() {
        // Given: H2Database with a strategy that has no Config constructor, as the interface itself has none
        Config config = ConfigFactory.parseString("""
            jdbc-url = "jdbc:h2:mem:test-no-constructor"
            environment-strategy.class-name = "org.evochora.datapipeline.resources.database.h2.IH2EnvStorageStrategy"
            """).withFallback(H2DatabaseConfigs.settingsWithoutChunks());
        
        // When/Then: Should throw IllegalStateException, a defect of the class
        assertThatThrownBy(() -> new H2Database("test-db", config))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("environment strategy: class must have public constructor(Config): "
                + IH2EnvStorageStrategy.class.getName());
    }
}
