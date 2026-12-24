package org.evochora.cli;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicReference;

import org.evochora.cli.spi.CommandConfigurationException;
import org.evochora.cli.config.ConfigLoader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import com.typesafe.config.ConfigUtil;

import picocli.CommandLine;
import picocli.CommandLine.Command;

/**
 * Contract test for the commands the project ships: every entry under {@code commandline.commands}
 * of {@code reference.conf} can be built, with the settings it is shipped with, and
 * {@code help-order} names only entries; and every command of {@code node} with every choice of its
 * switches lays a layer over the configuration that resolves, and in which the services the
 * pipeline starts and the recording the engine records with are those chosen.
 * <p>
 * {@code reference.conf} is resolved as a whole, with the project directory the loader would set,
 * and its block {@code commandline} is handed to the {@link CommandLoader} as the command line
 * hands it. A command of {@code node} is carried out through PicoCLI; the layer it lays over the
 * configuration is taken where it asks for its settings again, and the call ends there, before a
 * node is built.
 */
@Tag("unit")
class ShippedCommandsTest {

    private static final String NODE_SETTINGS = "commandline.commands.node.settings";
    private static final String ENGINE_SETTINGS = "pipeline.services.simulation-engine.settings";

    /** The recording settings of the engine and the keys of a recording profile they take. */
    private static final Map<String, String> ENGINE_RECORDING = Map.of(
        "samplingInterval", "sampling-interval",
        "accumulatedDeltaInterval", "accumulated-delta-interval",
        "snapshotInterval", "snapshot-interval",
        "chunkInterval", "chunk-interval");

    /** The root command the shipped commands are registered with. */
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

    @Test
    void everyShippedCommandIsBuiltAndTheHelpOrderNamesOnlyEntries() {
        Config shipped = shipped(ConfigFactory.empty());
        Config commandline = shipped.getConfig("commandline");
        CommandLine root = new CommandLine(new Root());

        new CommandLoader(commandline, (name, settings) -> new CommandContext(name, settings,
            "commandline." + CommandLineSettings.settingsPathOf(name),
            overrides -> {
                throw new UnsupportedOperationException("no overrides are laid over the settings here");
            }, () -> true)).registerCommands(root);

        assertThat(root.getSubcommands().keySet())
            .containsAll(commandline.getStringList("help-order"))
            .containsAll(commandline.getObject("commands").keySet())
            .hasSize(commandline.getObject("commands").size() + 1);
    }

    /**
     * Every command of {@code node}, given every combination of the choices of its switches,
     * resolves, and the switches that choose the pipeline and the recording give the pipeline the
     * services and the engine the recording of the chosen entries.
     */
    @Test
    void everyCommandOfTheNodeWithEveryChoiceOfItsSwitchesResolvesToWhatIsChosen() {
        Config shipped = shipped(ConfigFactory.empty());
        Config nodeSettings = shipped.getConfig(NODE_SETTINGS);
        int calls = 0;
        for (String command : nodeSettings.getObject("commands").keySet()) {
            List<String> switches = nodeSettings.getStringList("commands." + ConfigUtil.quoteString(command) + ".switches");
            for (List<String[]> chosen : combinations(nodeSettings, switches)) {
                List<String> args = new ArrayList<>(List.of("node", command));
                chosen.forEach(choice -> args.addAll(List.of("--" + choice[0], choice[1])));
                Config call = shipped(layerOf(shipped, args));
                for (String[] choice : chosen) {
                    String sets = nodeSettings.getString("switches." + ConfigUtil.quoteString(choice[0]) + ".sets");
                    assertChosen(call, sets, choice[1], String.join(" ", args));
                }
                calls++;
            }
        }
        assertThat(calls).as("calls of the commands of the node").isPositive();
    }

    /**
     * {@code node show} starts no service of the pipeline, and the node it starts keeps its HTTP
     * server with its address; it takes no switch.
     */
    @Test
    void showStartsNoServiceButKeepsTheHttpServerAndTakesNoSwitch() {
        Config shipped = shipped(ConfigFactory.empty());

        Config call = shipped(layerOf(shipped, List.of("node", "show")));

        assertThat(call.getStringList("pipeline.startup.sequence")).isEmpty();
        assertThat(call.getString("node.processes.http.settings.network.host")).isNotBlank();
        assertThat(call.getInt("node.processes.http.settings.network.port")).isPositive();
        assertThat(shipped.getStringList(NODE_SETTINGS + ".commands.show.switches")).isEmpty();
    }

    /**
     * {@code node show} starts no broker process: its node keeps the pipeline process, the H2
     * console, the H2 TCP server and the HTTP server, and starts nothing else.
     */
    @Test
    void showStartsNoBrokerButThePipelineTheH2ProcessesAndTheHttpServer() {
        Config shipped = shipped(ConfigFactory.empty());

        Config call = shipped(layerOf(shipped, List.of("node", "show")));

        List<String> classes = new ArrayList<>();
        for (String name : call.getStringList("node.startup-sequence")) {
            classes.add(call.getString("node.processes." + ConfigUtil.quoteString(name) + ".class-name"));
        }
        assertThat(classes).containsExactlyInAnyOrder(
            "org.evochora.node.processes.pipeline.ServiceManagerProcess",
            "org.evochora.node.processes.h2.H2ConsoleProcess",
            "org.evochora.node.processes.h2.H2TcpServerProcess",
            "org.evochora.node.processes.http.HttpServerProcess");
    }

    /**
     * {@code node show} excludes the four resources that use the brokers it does not start, and
     * nothing its node builds or starts needs one of them: no service of its startup sequence binds
     * one, and no resource binding of the HTTP server names one.
     */
    @Test
    void showExcludesTheResourcesOfTheBrokersAndNothingItStartsBindsThem() {
        Config shipped = shipped(ConfigFactory.empty());

        Config call = shipped(layerOf(shipped, List.of("node", "show")));

        List<String> excluded = call.getStringList("pipeline.startup.excluded-resources");
        assertThat(excluded).containsExactlyInAnyOrder("batch-topic", "metadata-topic", "tick-queue", "metadata-queue");
        for (String service : call.getStringList("pipeline.startup.sequence")) {
            for (Object binding : call.getObject("pipeline.services." + ConfigUtil.quoteString(service) + ".resources")
                    .unwrapped().values()) {
                String resource = String.valueOf(binding).replaceFirst("^[^:]*:", "").replaceFirst("\\?.*$", "");
                assertThat(excluded).as(service + " binds " + binding).doesNotContain(resource);
            }
        }
        assertThat(call.getObject("node.processes.http.settings.resourceBindings").unwrapped().values())
            .as("the resource bindings of the HTTP server").doesNotContainAnyElementsOf(excluded);
    }

    /**
     * Checks that the pipeline starts the services of the chosen pipeline, or that the engine
     * records with the chosen recording profile, where the switch sets the one or the other.
     */
    private static void assertChosen(Config call, String sets, String choice, String described) {
        if (sets.equals("shared.run.pipeline")) {
            assertThat(call.getStringList("pipeline.startup.sequence")).as(described)
                .isEqualTo(call.getStringList("shared.presets.pipelines." + ConfigUtil.quoteString(choice)));
        } else if (sets.equals("shared.run.recording")) {
            ENGINE_RECORDING.forEach((engineKey, profileKey) ->
                assertThat(call.getInt(ENGINE_SETTINGS + "." + engineKey)).as(described + ": " + engineKey)
                    .isEqualTo(call.getInt("shared.presets.recordings." + ConfigUtil.quoteString(choice) + "." + profileKey)));
        }
    }

    /** Every combination of one choice per switch, each as the switch's name and the chosen name. */
    private static List<List<String[]>> combinations(Config nodeSettings, List<String> switches) {
        List<List<String[]>> combinations = new ArrayList<>();
        combinations.add(List.of());
        for (String name : switches) {
            List<List<String[]>> extended = new ArrayList<>();
            for (String choice : nodeSettings.getObject("switches." + ConfigUtil.quoteString(name) + ".choices").keySet()) {
                for (List<String[]> combination : combinations) {
                    List<String[]> longer = new ArrayList<>(combination);
                    longer.add(new String[] {name, choice});
                    extended.add(longer);
                }
            }
            combinations = extended;
        }
        return combinations;
    }

    /**
     * Carries out a call of the shipped commands through PicoCLI and returns the layer the command
     * lays over the configuration when it reads its settings again; the call ends there.
     */
    private static Config layerOf(Config shipped, List<String> args) {
        AtomicReference<Config> layer = new AtomicReference<>();
        CommandLine root = new CommandLine(new Root());
        new CommandLoader(shipped.getConfig("commandline"), (name, settings) -> new CommandContext(name, settings,
            "commandline." + CommandLineSettings.settingsPathOf(name),
            overrides -> {
                layer.set(overrides);
                throw new CommandConfigurationException("the layer of the call is taken here");
            }, () -> false)).registerCommands(root);
        StringWriter err = new StringWriter();
        root.setErr(new PrintWriter(err, true));
        root.setOut(new PrintWriter(new StringWriter(), true));

        int exitCode = root.execute(args.toArray(String[]::new));

        assertThat(exitCode).as(String.join(" ", args) + ": " + err).isEqualTo(1);
        assertThat(layer.get()).as(String.join(" ", args) + ": " + err).isNotNull();
        return layer.get();
    }

    /** {@code reference.conf} with the given layer over it, resolved, as the start resolves it. */
    private static Config shipped(Config layer) {
        return layer.withFallback(ConfigFactory.systemProperties())
            .withFallback(ConfigFactory.defaultReferenceUnresolved())
            .resolve();
    }
}
