package org.evochora.cli;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Callable;

import org.evochora.cli.config.ConfigLoader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

import picocli.CommandLine;
import picocli.CommandLine.Command;

/**
 * Contract test for the configuration files of the repository: with each of them, the commands of
 * the command line are built as the start builds them, so that a file that sets something a command
 * rejects fails here rather than when somebody starts Evochora with it.
 * <p>
 * Each file is loaded through the loader the start uses, and the block {@code commandline} of the
 * result is handed to the {@link CommandLoader}. A file whose include resolves inside the repository
 * is loaded where it lies. A file that includes {@code evochora.conf} from its own directory is
 * loaded as it is deployed: copied, together with the repository's {@code config/evochora.conf},
 * side by side into a temporary directory. No file of the repository is changed.
 */
@Tag("integration")
class RepositoryConfigurationsTest {

    /** The root command the commands are registered with. */
    @Command(name = "evochora")
    static class Root implements Callable<Integer> {
        @Override
        public Integer call() {
            return 0;
        }
    }

    /** The loader keeps the project directory in a system property; no test leaves it behind for the next. */
    @BeforeEach
    void setProjectDirectory() {
        System.setProperty(ConfigLoader.HOME_KEY, System.getProperty("java.io.tmpdir"));
        ConfigFactory.invalidateCaches();
    }

    @AfterEach
    void clearProjectDirectory() {
        System.clearProperty(ConfigLoader.HOME_KEY);
        ConfigFactory.invalidateCaches();
    }

    @ParameterizedTest
    @ValueSource(strings = {"config/evochora.conf", "tools/trace/trace.conf"})
    void theCommandsAreBuiltWithTheFile(String file) {
        buildTheCommands(new File(file), file);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "infrastructure/demo/config/population.conf",
        "infrastructure/demo/config/replication.conf",
        "tools/bench-server/perf_server.conf"})
    void theCommandsAreBuiltWithTheFileBesideACopyOfTheConfigurationItIncludes(String file, @TempDir Path dir)
            throws IOException {
        Path source = Path.of(file);
        Files.copy(Path.of("config/evochora.conf"), dir.resolve("evochora.conf"));
        Path copy = Files.copy(source, dir.resolve(source.getFileName()));

        buildTheCommands(copy.toFile(), file);
    }

    /** Loads a file as the start loads it and builds the commands of its block {@code commandline}. */
    private static void buildTheCommands(File configurationFile, String file) {
        Config commandline = ConfigLoader.resolve(configurationFile, (level, message) -> { }).config()
            .getConfig("commandline");
        CommandLine root = new CommandLine(new Root());

        new CommandLoader(commandline, (name, settings) -> new CommandContext(name, settings,
            "commandline." + CommandLineSettings.settingsPathOf(name),
            overrides -> {
                throw new UnsupportedOperationException("no overrides are laid over the settings here");
            }, () -> true)).registerCommands(root);

        assertThat(root.getSubcommands().keySet()).as(file)
            .containsAll(commandline.getObject("commands").keySet());
    }
}
