package org.evochora.cli.commands.node;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import org.evochora.datapipeline.api.resources.ResourceBuildException;
import org.evochora.datapipeline.api.resources.ResourceDefinition;
import org.evochora.datapipeline.api.contracts.SimulationMetadata;
import org.evochora.datapipeline.api.resources.IResourceInitializer;
import org.evochora.datapipeline.resources.storage.FileSystemStorageResource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import com.typesafe.config.ConfigUtil;

/**
 * Tests for the lookup of the newest run, which {@code node resume} and {@code node fork} use when
 * the command line names no run.
 */
@Tag("integration")
class RunLookupTest {

    private static final String OLDER_RUN = "20260101-12000000-1111aaaa";
    private static final String NEWER_RUN = "20260102-09301500-2222bbbb";

    @TempDir
    Path storageDir;

    @Test
    void theNewestOfSeveralRunsIsFound() throws Exception {
        writeMetadata(OLDER_RUN);
        writeMetadata(NEWER_RUN);

        assertThat(RunLookup.newest(storage())).isEqualTo(NEWER_RUN);
    }

    @Test
    void theOrderOfWritingDoesNotDecideWhichRunIsNewest() throws Exception {
        writeMetadata(NEWER_RUN);
        writeMetadata(OLDER_RUN);

        assertThat(RunLookup.newest(storage())).isEqualTo(NEWER_RUN);
    }

    @Test
    void aStorageWithoutRunsIsReportedAsSuch() {
        assertThatThrownBy(() -> RunLookup.newest(storage()))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("holds no simulation run")
            .hasMessageContaining("--run");
    }

    @Test
    void aNamedRunThatTheStorageHoldsIsAccepted() throws Exception {
        writeMetadata(OLDER_RUN);

        assertThat(RunLookup.existing(storage(), OLDER_RUN)).isEqualTo(OLDER_RUN);
    }

    @Test
    void aNamedRunThatTheStorageDoesNotHoldIsReportedAsSuch() throws Exception {
        writeMetadata(OLDER_RUN);

        assertThatThrownBy(() -> RunLookup.existing(storage(), "20260101-00000000-typo"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("20260101-00000000-typo")
            .hasMessageContaining("tick-storage");
    }

    @Test
    void aStorageThatCannotBeBuiltIsReportedByItsName() {
        ResourceDefinition missingClass = new ResourceDefinition("tick-storage", "org.example.NoStorage",
            ConfigFactory.empty(), Optional.empty());

        assertThatThrownBy(() -> RunLookup.newest(missingClass))
            .isInstanceOf(ResourceBuildException.class)
            .hasMessage("resource 'tick-storage' cannot be built: class org.example.NoStorage is not found");
    }

    /** An initializer that records that it ran, which a command runs before it builds the storage. */
    public static class RecordingInitializer implements IResourceInitializer {
        static volatile int runs;

        @Override
        public void initialize(Config options) {
            runs++;
        }
    }

    /** An initializer that fails when it runs. */
    public static class FailingInitializer implements IResourceInitializer {
        @Override
        public void initialize(Config options) {
            throw new IllegalStateException("test-induced initializer failure");
        }
    }

    @Test
    void theInitializerOfTheStorageRunsBeforeTheStorageIsBuilt() throws Exception {
        writeMetadata(OLDER_RUN);
        RecordingInitializer.runs = 0;

        assertThat(RunLookup.newest(storageWithInitializer(RecordingInitializer.class))).isEqualTo(OLDER_RUN);
        assertThat(RecordingInitializer.runs).isEqualTo(1);
    }

    @Test
    void aStorageWhoseInitializerFailsIsReportedByItsName() {
        assertThatThrownBy(() -> RunLookup.newest(storageWithInitializer(FailingInitializer.class)))
            .isInstanceOf(ResourceBuildException.class)
            .hasMessage("resource 'tick-storage': its initializer cannot be run: test-induced initializer failure");
    }

    /** The definition of {@link #storage()} with an initializer of the given class. */
    private ResourceDefinition storageWithInitializer(final Class<? extends IResourceInitializer> initializer) {
        ResourceDefinition storage = storage();
        return new ResourceDefinition(storage.name(), storage.className(), storage.options(),
            Optional.of(new ResourceDefinition.Initializer(initializer.getName(), ConfigFactory.empty())));
    }

    /**
     * Builds the definition of a file system storage resource pointing at the temporary directory
     * of this test.
     *
     * @return the definition a lookup builds the storage from
     */
    private ResourceDefinition storage() {
        return new ResourceDefinition("tick-storage", FileSystemStorageResource.class.getName(),
            ConfigFactory.parseString("rootDirectory = " + ConfigUtil.quoteString(storageDir.toAbsolutePath().toString())),
            Optional.empty());
    }

    /**
     * Writes the metadata file that makes a run visible in storage.
     *
     * @param runId the run to write
     * @throws IOException if the metadata cannot be written
     */
    private void writeMetadata(final String runId) throws IOException {
        Files.createDirectories(storageDir);
        FileSystemStorageResource storage = new FileSystemStorageResource("tick-storage",
            ConfigFactory.parseString("rootDirectory = " + ConfigUtil.quoteString(storageDir.toAbsolutePath().toString())));
        storage.writeMessage(runId + "/raw/metadata.pb",
            SimulationMetadata.newBuilder().setSimulationRunId(runId).build());
    }
}
