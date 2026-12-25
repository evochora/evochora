package org.evochora.cli.commands.node;

import static org.assertj.core.api.Assertions.assertThat;

import org.evochora.cli.config.ConfigLoader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

import picocli.CommandLine;

/**
 * Tests for {@code node resume}: the configuration layer it places above the configuration file,
 * and what that layer reaches once the whole configuration is resolved.
 */
@Tag("unit")
class NodeResumeCommandTest {

    /** reference.conf resolves its paths against the project directory, which the loader sets at startup. */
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

    @Test
    void overridesNameTheRunAndTurnResumeOn() {
        NodeResumeCommand command = CommandLine.populateCommand(new NodeResumeCommand());

        Config overrides = command.overrides("20260101-12000000-a-run", "tick-storage");

        assertThat(overrides.getString("shared.run-id")).isEqualTo("20260101-12000000-a-run");
        assertThat(overrides.getBoolean("pipeline.startup.auto-start")).isTrue();
        assertThat(overrides.getBoolean("pipeline.services.simulation-engine.settings.resume.enabled")).isTrue();
    }

    @Test
    void aRunIdWithHoconSpecialCharactersIsCarriedVerbatim() {
        NodeResumeCommand command = CommandLine.populateCommand(new NodeResumeCommand());

        Config overrides = command.overrides("odd\"id # with = \\ and ${braces}", "tick-storage");

        assertThat(overrides.getString("shared.run-id")).isEqualTo("odd\"id # with = \\ and ${braces}");
        assertThat(overrides.getBoolean("pipeline.startup.auto-start")).isTrue();
    }

    @Test
    void theRunReachesTheEngineAndTheIndexers() {
        NodeResumeCommand command = CommandLine.populateCommand(new NodeResumeCommand(), "--run", "20260101-12000000-a-run");

        Config config = resolve(command.overrides("20260101-12000000-a-run", "tick-storage"));

        assertThat(config.getString("pipeline.services.simulation-engine.settings.resume.run-id"))
            .isEqualTo("20260101-12000000-a-run");
        assertThat(config.getString("pipeline.services.environment-indexer-1.settings.run-id"))
            .isEqualTo("20260101-12000000-a-run");
        assertThat(config.getBoolean("pipeline.startup.auto-start")).isTrue();
        assertThat(config.getString("pipeline.services.simulation-engine.resources.resume-storage"))
            .isEqualTo("storage-read:tick-storage");
    }

    @Test
    void theStorageTheRunWasLookedUpInIsTheOneTheEngineRestoresFrom() {
        NodeResumeCommand command = CommandLine.populateCommand(new NodeResumeCommand());

        Config overrides = command.overrides("20260101-12000000-a-run", "archive");

        assertThat(overrides.getString("pipeline.services.simulation-engine.resources.resume-storage"))
            .isEqualTo("storage-read:archive");
    }

    @Test
    void theCommandOffersRunAndStorage() {
        String usage = new CommandLine(new NodeResumeCommand()).getUsageMessage(CommandLine.Help.Ansi.OFF);

        assertThat(usage.replaceAll("\\s+", " ")).contains("--run").contains("--storage")
            .contains("the setting storage of the command");
    }

    /**
     * Resolves the given override layer against the classpath defaults, the way
     * {@code ConfigLoader} does when no user configuration file takes part.
     *
     * @param overrides the unresolved override layer a command produced
     * @return the resolved configuration
     */
    private Config resolve(final Config overrides) {
        return overrides
            .withFallback(ConfigFactory.systemProperties())
            .withFallback(ConfigFactory.defaultReferenceUnresolved())
            .resolve();
    }
}
