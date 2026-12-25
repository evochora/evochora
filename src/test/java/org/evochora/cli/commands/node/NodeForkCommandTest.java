package org.evochora.cli.commands.node;

import static org.assertj.core.api.Assertions.assertThat;

import org.evochora.cli.commands.CommandRun;
import org.evochora.cli.commands.TestCommandContext;
import org.evochora.cli.config.ConfigLoader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

import picocli.CommandLine;

/**
 * Tests for {@code node fork}: the configuration layer it places above the configuration file,
 * what that layer reaches once the whole configuration is resolved, and the command lines it
 * refuses.
 */
@Tag("unit")
class NodeForkCommandTest {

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

    private static final String PARENT_RUN = "20260101-12000000-a-run";
    private static final String ENGINE_SETTINGS = "pipeline.services.simulation-engine.settings";

    @Test
    void overridesNameTheParentRunToTheEngineOnly() {
        NodeForkCommand command = CommandLine.populateCommand(
            new NodeForkCommand(), "--from", "1000", "--to", "2000");

        Config overrides = command.overrides(PARENT_RUN, "tick-storage");

        assertThat(overrides.getBoolean("pipeline.startup.auto-start")).isTrue();
        assertThat(overrides.getBoolean(ENGINE_SETTINGS + ".resume.enabled")).isTrue();
        assertThat(overrides.getString(ENGINE_SETTINGS + ".resume.run-id")).isEqualTo(PARENT_RUN);
        assertThat(overrides.getLong(ENGINE_SETTINGS + ".resume.fork.from-tick")).isEqualTo(1000L);
        assertThat(overrides.getLong(ENGINE_SETTINGS + ".resume.fork.to-tick")).isEqualTo(2000L);
        assertThat(overrides.hasPath("shared.run-id")).isFalse();
    }

    @Test
    void aParentRunIdWithHoconSpecialCharactersIsCarriedVerbatim() {
        NodeForkCommand command = CommandLine.populateCommand(new NodeForkCommand(), "--from", "10", "--to", "20");

        Config overrides = command.overrides("odd\"id # with = \\ and ${braces}", "tick-storage");

        assertThat(overrides.getString("pipeline.services.simulation-engine.settings.resume.run-id"))
            .isEqualTo("odd\"id # with = \\ and ${braces}");
    }

    @Test
    void theStorageTheParentWasLookedUpInIsTheOneTheEngineRestoresFrom() {
        NodeForkCommand command = CommandLine.populateCommand(new NodeForkCommand(), "--from", "10", "--to", "20");

        Config overrides = command.overrides("20260101-12000000-a-run", "archive");

        assertThat(overrides.getString("pipeline.services.simulation-engine.resources.resume-storage"))
            .isEqualTo("storage-read:archive");
    }

    @Test
    void indexersStayUnpinnedSoTheyFindTheNewRun() {
        NodeForkCommand command = CommandLine.populateCommand(
            new NodeForkCommand(), "--from", "0", "--to", "10");

        Config config = resolve(command.overrides(PARENT_RUN, "tick-storage"));

        assertThat(config.getString(ENGINE_SETTINGS + ".resume.run-id")).isEqualTo(PARENT_RUN);
        assertThat(config.hasPath("pipeline.services.environment-indexer-1.settings.run-id")).isFalse();
    }

    @Test
    void profileReachesTheRecordingIntervals() {
        NodeForkCommand command = CommandLine.populateCommand(
            new NodeForkCommand(), "--from", "0", "--to", "10", "--profile", "dense");

        Config config = resolveAgainstRecordingProfiles(command.overrides(PARENT_RUN, "tick-storage"));

        assertThat(config.getInt("shared.run.recording.sampling-interval")).isEqualTo(250);
        assertThat(config.getInt(ENGINE_SETTINGS + ".sampling-interval")).isEqualTo(250);
    }

    @Test
    void samplingWinsOverTheProfileItSitsOn() {
        NodeForkCommand command = CommandLine.populateCommand(
            new NodeForkCommand(), "--from", "0", "--to", "10", "--profile", "sparse", "--sampling-interval", "3");

        Config config = resolveAgainstRecordingProfiles(command.overrides(PARENT_RUN, "tick-storage"));

        assertThat(config.getInt("shared.run.recording.sampling-interval")).isEqualTo(3);
        assertThat(config.getInt(ENGINE_SETTINGS + ".sampling-interval")).isEqualTo(3);
        assertThat(config.getInt(ENGINE_SETTINGS + ".snapshot-interval")).isEqualTo(1);
    }

    @Test
    void samplingAloneWinsOverTheConfiguredProfile() {
        NodeForkCommand command = CommandLine.populateCommand(
            new NodeForkCommand(), "--from", "0", "--to", "10", "--sampling-interval", "4");

        Config config = resolveAgainstRecordingProfiles(command.overrides(PARENT_RUN, "tick-storage"));

        assertThat(config.getInt(ENGINE_SETTINGS + ".sampling-interval")).isEqualTo(4);
        assertThat(config.getInt(ENGINE_SETTINGS + ".snapshot-interval")).isEqualTo(2);
    }

    @Test
    void aWindowThatEndsBeforeItBeginsIsRefused() {
        NodeForkCommand command = CommandLine.populateCommand(
            new NodeForkCommand(), "--from", "2000", "--to", "1000");

        assertThat(command.rangeError()).contains("--to").contains("1000").contains("2000");
    }

    @Test
    void aNegativeFirstTickIsRefused() {
        NodeForkCommand command = CommandLine.populateCommand(
            new NodeForkCommand(), "--from=-1", "--to", "10");

        assertThat(command.rangeError()).contains("--from").contains("-1");
    }

    @Test
    void aSamplingBelowOneIsRefused() {
        NodeForkCommand command = CommandLine.populateCommand(new NodeForkCommand(),
            "--from", "10", "--to", "20", "--sampling-interval", "0");

        assertThat(command.rangeError()).contains("--sampling-interval").contains("0");
    }

    @Test
    void aWindowOfOneTickIsAccepted() {
        NodeForkCommand command = CommandLine.populateCommand(
            new NodeForkCommand(), "--from", "7", "--to", "7");

        assertThat(command.rangeError()).isNull();
    }

    @Test
    void anUnknownProfileIsRefusedWithTheNamesThatExist() {
        NodeForkCommand command = CommandLine.populateCommand(
            new NodeForkCommand(), "--from", "0", "--to", "10", "--profile", "sampled");
        Config config = ConfigFactory.parseString("sparse {}, dense {}, full {}");

        assertThat(command.profileError(config))
            .contains("Unknown recording profile 'sampled'")
            .contains("sparse")
            .contains("dense")
            .contains("full");
    }

    @Test
    void aKnownProfileIsAccepted() {
        NodeForkCommand command = CommandLine.populateCommand(
            new NodeForkCommand(), "--from", "0", "--to", "10", "--profile", "dense");
        Config config = ConfigFactory.parseString("sparse {}, dense {}");

        assertThat(command.profileError(config)).isNull();
    }

    @Test
    void theCommandLineRefusesAnInvertedWindowBeforeItTouchesTheConfiguration() {
        CommandRun run = CommandRun.of(nodeCommand(), "fork", "--run", PARENT_RUN, "--from", "2000", "--to", "1000");

        assertThat(run.exitCode()).isEqualTo(2);
        assertThat(run.err()).contains("--to").contains("--from");
    }

    @Test
    void theCommandLineRequiresBothEndsOfTheWindow() {
        CommandRun run = CommandRun.of(nodeCommand(), "fork", "--from", "10");

        assertThat(run.exitCode()).isNotEqualTo(0);
        assertThat(run.err()).contains("--to");
    }

    @Test
    void anUnknownProfileIsRefusedBeforeTheRunIsLookedUp() {
        CommandRun run = CommandRun.of(nodeCommand(), "fork", "--from", "0", "--to", "10", "--profile", "dense");

        assertThat(run.exitCode()).isEqualTo(2);
        assertThat(run.err()).contains("Unknown recording profile 'dense'").contains("sparse").contains("full");
    }

    /** The node command of these tests, with the settings of {@link NodeCommandTest#SETTINGS}. */
    private static NodeCommand nodeCommand() {
        return new NodeCommand(TestCommandContext.withSettings("node", NodeCommandTest.SETTINGS));
    }

    /**
     * The configuration the recording tests resolve the override layer against: two recording
     * profiles, one of which takes its sampling interval from the environment of the run, the
     * configured one, and the settings of the simulation engine that refer to it.
     */
    private static final String RECORDING_PROFILES = """
        shared.run.environment.recording.sparse.sampling-interval = 100
        shared.presets.recordings {
          sparse { sampling-interval = ${shared.run.environment.recording.sparse.sampling-interval}, snapshot-interval = 1 }
          dense { sampling-interval = 250, snapshot-interval = 4 }
        }
        shared.run.recording = ${shared.presets.recordings.dense} { snapshot-interval = 2 }
        pipeline.services.simulation-engine.settings {
          sampling-interval = ${shared.run.recording.sampling-interval}
          snapshot-interval = ${shared.run.recording.snapshot-interval}
        }
        """;

    /**
     * Resolves the given override layer against {@link #RECORDING_PROFILES}, the way
     * {@code ConfigLoader} places it above the configuration.
     *
     * @param overrides the unresolved override layer a command produced
     * @return the resolved configuration
     */
    private Config resolveAgainstRecordingProfiles(final Config overrides) {
        return overrides
            .withFallback(ConfigFactory.parseString(RECORDING_PROFILES))
            .resolve();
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
