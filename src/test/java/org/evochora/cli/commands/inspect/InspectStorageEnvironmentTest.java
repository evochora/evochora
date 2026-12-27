package org.evochora.cli.commands.inspect;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import org.evochora.BuildInfo;
import org.evochora.cli.commands.CommandRun;
import org.evochora.cli.commands.TestCommandContext;
import org.evochora.datapipeline.TestMetadataHelper;
import org.evochora.datapipeline.api.contracts.CellDataColumns;
import org.evochora.datapipeline.api.contracts.DeltaType;
import org.evochora.datapipeline.api.contracts.SimulationMetadata;
import org.evochora.datapipeline.api.contracts.TickData;
import org.evochora.datapipeline.api.contracts.TickDataChunk;
import org.evochora.datapipeline.api.contracts.TickDelta;
import org.evochora.datapipeline.resources.storage.FileSystemStorageConfigs;
import org.evochora.datapipeline.resources.storage.FileSystemStorageResource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.typesafe.config.ConfigFactory;

/**
 * {@code inspect storage} takes the size of the environment from the metadata of the run, and says what
 * is missing where they do not hold it.
 */
@Tag("integration")
class InspectStorageEnvironmentTest {

    private static final String RUN_ID = "a-run";

    @TempDir
    Path dir;

    private String storageSettings;
    private FileSystemStorageResource storage;

    @BeforeEach
    void setUp() {
        storageSettings = FileSystemStorageConfigs.block(dir);
        storage = new FileSystemStorageResource("tick-storage", ConfigFactory.parseString(storageSettings));
    }

    @Test
    void metadataWithoutAConfigurationAreReported() throws IOException {
        writeMetadata("");

        CommandRun run = inspect();

        assertThat(run.exitCode()).isEqualTo(1);
        assertThat(run.err()).contains("Simulation metadata is missing resolved config. Cannot calculate total cells for decoder.");
    }

    @Test
    void anEmptyShapeIsReported() throws IOException {
        writeMetadata("{ \"environment\": { \"shape\": [], \"topology\": \"BOUND\" } }");

        CommandRun run = inspect();

        assertThat(run.exitCode()).isEqualTo(1);
        assertThat(run.err()).contains("Simulation metadata has empty environment shape. Cannot calculate total cells for decoder.");
    }

    /** The tick is reconstructed from a delta that changes the last cell the shape gives. */
    @Test
    void theShapeGivesTheCellsATickIsReconstructedIn() throws IOException {
        writeMetadata(TestMetadataHelper.builder().shape(10, 20).build());
        CellDataColumns lastCell = CellDataColumns.newBuilder().addFlatIndices(199).addMoleculeData(1).addOwnerIds(1).build();
        storage.writeChunkBatchStreaming(List.of(TickDataChunk.newBuilder()
            .setSimulationRunId(RUN_ID).setFirstTick(0).setLastTick(1).setTickCount(2)
            .setSnapshot(TickData.newBuilder().setSimulationRunId(RUN_ID).setTickNumber(0))
            .addDeltas(TickDelta.newBuilder().setTickNumber(1).setDeltaType(DeltaType.INCREMENTAL).setChangedCells(lastCell))
            .build()).iterator());

        CommandRun run = inspect();

        assertThat(run.exitCode()).as(run.err()).isZero();
        assertThat(run.out()).contains("Cells: 1 non-empty").contains("Index: 199");
    }

    private void writeMetadata(String resolvedConfigJson) throws IOException {
        storage.writeMetadata(SimulationMetadata.newBuilder()
            .setSimulationRunId(RUN_ID)
            .setBuildRevision(BuildInfo.revision())
            .setResolvedConfigJson(resolvedConfigJson)
            .build());
    }

    private CommandRun inspect() {
        return CommandRun.of(new InspectCommand(TestCommandContext.withSettings("inspect", """
            resources {
              tick-storage {
                class-name = "org.evochora.datapipeline.resources.storage.FileSystemStorageResource"
                settings = %s
              }
            }
            storage = "tick-storage"
            """.formatted(storageSettings))), "storage", "-r", RUN_ID, "-t", "1");
    }
}
