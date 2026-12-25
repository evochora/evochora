package org.evochora.cli.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.evochora.datapipeline.api.analytics.AnalyticsPluginDefinition;

import org.evochora.datapipeline.resources.database.H2Database;
import org.evochora.runtime.internal.services.SeededRandomProvider;
import org.evochora.runtime.isa.Instruction;
import org.evochora.runtime.thermodynamics.ThermodynamicPolicyManager;
import org.evochora.runtime.worldgen.GeneInsertionPlugin;
import org.evochora.runtime.worldgen.GeneSubstitutionPlugin;
import org.evochora.util.ConfigReader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import com.typesafe.config.ConfigUtil;

/**
 * Contract test for the configuration the project ships: a node started from it must be able to
 * build what the configuration describes.
 * <p>
 * The configuration is loaded the way a node loads it - the file merged over the classpath
 * defaults and resolved as a whole - because that, and not either file on its own, is what a run
 * is governed by. A key that only {@code reference.conf} carries reaches the simulation even when
 * {@code config/evochora.conf} never mentions it, and a substitution left unresolved would hide
 * whatever it stands for.
 */
@Tag("unit")
class ShippedConfigurationTest {

    @BeforeAll
    static void initInstructions() {
        // The policy manager sizes its lookup by the registered opcodes.
        Instruction.init();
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

    /**
     * Builds every thermodynamic policy the shipped configuration names. A policy rejects a
     * setting key it cannot place, so a stale or misspelled key fails here rather than when
     * somebody starts a node.
     */
    @Test
    void theShippedConfigurationBuildsItsThermodynamicPolicies() {
        Config runtimeConfig = shippedConfig()
                .getConfig("pipeline.services.simulation-engine.settings.runtime");

        assertThatCode(() -> new ThermodynamicPolicyManager(
                runtimeConfig.hasPath("thermodynamics")
                        ? runtimeConfig.getConfig("thermodynamics")
                        : ConfigFactory.empty()))
                .doesNotThrowAnyException();
    }

    /**
     * Builds the mutation plugins the shipped configuration names, with the instruction weights
     * they refer to. A plugin rejects a key it cannot place and weights it cannot read, so a stale
     * or misspelled setting fails here rather than when somebody starts a node.
     */
    @Test
    void theShippedConfigurationBuildsItsMutationPlugins() {
        List<? extends Config> plugins = shippedConfig()
                .getConfigList("pipeline.services.simulation-engine.settings.plugins");
        int built = 0;
        for (Config plugin : plugins) {
            String className = plugin.getString("class-name");
            Config settings = plugin.getConfig("settings");
            if (className.equals(GeneInsertionPlugin.class.getName())) {
                assertThatCode(() -> new GeneInsertionPlugin(new SeededRandomProvider(1), settings))
                        .doesNotThrowAnyException();
                built++;
            } else if (className.equals(GeneSubstitutionPlugin.class.getName())) {
                assertThatCode(() -> new GeneSubstitutionPlugin(new SeededRandomProvider(1), settings))
                        .doesNotThrowAnyException();
                built++;
            }
        }
        assertThat(built).as("insertion and substitution are configured").isEqualTo(2);
    }

    /**
     * Builds the index database from the settings it is shipped with, kept in memory. The database
     * and its storage strategies require their blocks and refuse a key they do not know, so a block
     * that is missing, misspelled or in the wrong place fails here rather than when somebody starts a
     * node.
     */
    @Test
    void theShippedConfigurationBuildsItsIndexDatabase() throws Exception {
        Config settings = ConfigFactory.parseString("jdbcUrl = \"jdbc:h2:mem:shipped-" + UUID.randomUUID() + "\"")
                .withFallback(shippedConfig().getConfig("pipeline.resources.index-database.settings"));

        try (H2Database database = new H2Database("index-database", settings)) {
            assertThat(database.isHealthy()).isTrue();
        }
    }

    /**
     * The database of a node started from the shipped configuration cannot be reached from other
     * computers, and the one setting that opens it reaches the H2 console and the H2 TCP server:
     * both read it with the database settings they are given, and their own settings follow it.
     */
    @Test
    void theShippedConfigurationKeepsTheDatabaseOnThisComputerUntilOneSettingOpensIt() {
        assertThat(h2ServerSettings(shippedConfig())).containsOnly(false);

        Config opened = ConfigLoader.resolve(new File("config/evochora.conf"),
                ConfigFactory.parseString("shared.database.reachableFromNetwork = true"), (level, message) -> { }).config();
        assertThat(h2ServerSettings(opened)).containsOnly(true);
    }

    private static List<Boolean> h2ServerSettings(Config config) {
        Config console = config.getConfig("node.processes.h2-console.settings");
        Config tcpServer = config.getConfig("node.processes.h2-tcp-server.settings");
        return List.of(
                console.getBoolean("database.reachable-from-network"), console.getBoolean("allow-others"),
                tcpServer.getBoolean("database.reachable-from-network"), tcpServer.getBoolean("tcp-allow-others"));
    }

    /**
     * Every environment the configuration offers can be recorded with every recording profile: the
     * profile resolves against the environment, and the simulation engine receives four recording
     * values that are at least 1.
     */
    @Test
    void everyEnvironmentResolvesWithEveryRecordingProfile() {
        Config presets = shippedConfig().getConfig("shared.presets");
        Set<String> environments = presets.getConfig("environments").root().keySet();
        Set<String> recordings = presets.getConfig("recordings").root().keySet();
        assertThat(environments).isNotEmpty();
        assertThat(recordings).isNotEmpty();

        for (String environment : environments) {
            for (String recording : recordings) {
                Config engine = ConfigLoader.resolve(new File("config/evochora.conf"), ConfigFactory.parseString("""
                        shared.run.environment = ${shared.presets.environments.%s} { topology = "TORUS" }
                        shared.run.recording = ${shared.presets.recordings.%s}
                        """.formatted(ConfigUtil.quoteString(environment), ConfigUtil.quoteString(recording))),
                        (level, message) -> { }).config().getConfig("pipeline.services.simulation-engine.settings");
                for (String value : List.of("sampling-interval", "accumulated-delta-interval", "snapshot-interval", "chunk-interval")) {
                    assertThat(engine.getInt(value))
                            .as("%s of the environment %s with the recording %s", value, environment, recording)
                            .isPositive();
                }
            }
        }
    }

    /**
     * Every recording profile holds the same keys, and so does every environment entry: a profile
     * or an entry chosen over another one is merged with it, so a key only one of them held would
     * remain from the other.
     */
    @Test
    void everyRecordingProfileAndEveryEnvironmentEntryHoldTheSameKeys() {
        Config presets = shippedConfig().getConfig("shared.presets");

        for (String kind : List.of("recordings", "environments")) {
            Config entries = presets.getConfig(kind);
            Set<String> names = entries.root().keySet();
            assertThat(names).as(kind).hasSizeGreaterThan(1);
            Set<String> first = keysOf(entries.getConfig(ConfigUtil.quoteString(names.iterator().next())));
            for (String name : names) {
                assertThat(keysOf(entries.getConfig(ConfigUtil.quoteString(name)))).as(kind + " " + name)
                        .isEqualTo(first);
            }
        }
    }

    /** The paths of every setting of an entry. */
    private static Set<String> keysOf(Config entry) {
        return entry.entrySet().stream().map(Map.Entry::getKey).collect(Collectors.toSet());
    }

    /**
     * The shipped analytics plugins read as the analytics indexer and the HTTP server read them: every
     * entry has the settings it requires and no other, and every plugin can be built from its entry.
     */
    @Test
    void theShippedAnalyticsPluginsReadAsTheIndexerAndTheHttpServerReadThemAndCanBeBuilt() {
        Map<String, AnalyticsPluginDefinition.Settings> plugins = AnalyticsPluginDefinition.Settings.readAll(
                ConfigReader.ofEntryWithoutKeyCheck(shippedConfig().getConfig("shared.analytics")), "plugins");

        assertThat(plugins).isNotEmpty();
        plugins.forEach((name, settings) ->
                assertThat(new AnalyticsPluginDefinition(name, settings).build().getMetricId()).isEqualTo(name));
    }

    /**
     * The startup sequence of the node names only processes that are defined, each once; the
     * broker processes stand before the pipeline process, whose resources connect to them, and so
     * do the two H2 processes, which must set where H2 listens before the pipeline uses H2; every
     * process the sequence names stands after the processes it requires.
     */
    @Test
    void theStartupSequenceNamesDefinedProcessesOnceAndTheBrokersBeforeThePipeline() {
        Config node = shippedConfig().getConfig("node");
        List<String> sequence = node.getStringList("startup-sequence");
        Config processes = node.getConfig("processes");

        assertThat(sequence).doesNotHaveDuplicates();
        assertThat(processes.root().keySet()).containsAll(sequence);
        List<String> classes = sequence.stream()
            .map(name -> processes.getString(ConfigUtil.joinPath(name, "class-name"))).toList();
        int pipeline = classes.indexOf("org.evochora.node.processes.pipeline.ServiceManagerProcess");
        List<Integer> brokers = new ArrayList<>();
        for (int i = 0; i < classes.size(); i++) {
            if (classes.get(i).equals("org.evochora.node.processes.broker.EmbeddedBrokerProcess")) {
                brokers.add(i);
            }
        }
        assertThat(pipeline).as("the pipeline process is started").isNotNegative();
        assertThat(brokers).as("both brokers are started").hasSize(2).allMatch(broker -> broker < pipeline);
        assertTheH2ProcessesStandBeforeThePipeline(sequence, processes, "the shipped sequence");
        for (int i = 0; i < sequence.size(); i++) {
            Config entry = processes.getConfig(ConfigUtil.quoteString(sequence.get(i)));
            if (entry.hasPath("require")) {
                Set<String> before = Set.copyOf(sequence.subList(0, i));
                for (Map.Entry<String, Object> required : entry.getObject("require").unwrapped().entrySet()) {
                    assertThat(before).as(sequence.get(i) + " requires " + required.getValue())
                        .contains((String) required.getValue());
                }
            }
        }
    }

    /**
     * The sequence the command {@code node show} sets starts both H2 processes before the pipeline
     * process.
     */
    @Test
    void theSequenceOfShowStartsTheH2ProcessesBeforeThePipeline() {
        Config config = shippedConfig();
        List<String> sequence = config.getStringList(
            "commandline.commands.node.settings.commands.show.overrides.shared.run.processes");

        assertTheH2ProcessesStandBeforeThePipeline(sequence, config.getConfig("node.processes"), "the sequence of show");
    }

    /** Checks that both H2 processes are in the sequence and stand before the pipeline process. */
    private static void assertTheH2ProcessesStandBeforeThePipeline(List<String> sequence, Config processes, String described) {
        List<String> classes = sequence.stream()
            .map(name -> processes.getString(ConfigUtil.joinPath(name, "class-name"))).toList();
        int pipeline = classes.indexOf("org.evochora.node.processes.pipeline.ServiceManagerProcess");
        int console = classes.indexOf("org.evochora.node.processes.h2.H2ConsoleProcess");
        int tcpServer = classes.indexOf("org.evochora.node.processes.h2.H2TcpServerProcess");
        assertThat(pipeline).as(described + ": the pipeline process").isNotNegative();
        assertThat(console).as(described + ": the H2 console").isNotNegative().isLessThan(pipeline);
        assertThat(tcpServer).as(described + ": the H2 TCP server").isNotNegative().isLessThan(pipeline);
    }

    /** The shipped configuration, resolved through the loader a node uses. */
    private static Config shippedConfig() {
        return ConfigLoader.resolve(new File("config/evochora.conf"), (level, message) -> { }).config();
    }
}
