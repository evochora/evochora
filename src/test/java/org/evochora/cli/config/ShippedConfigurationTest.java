package org.evochora.cli.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import java.io.File;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.evochora.datapipeline.api.analytics.AnalyticsPluginEntry;

import org.evochora.runtime.internal.services.SeededRandomProvider;
import org.evochora.runtime.isa.Instruction;
import org.evochora.runtime.thermodynamics.ThermodynamicPolicyManager;
import org.evochora.runtime.worldgen.GeneInsertionPlugin;
import org.evochora.runtime.worldgen.GeneSubstitutionPlugin;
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
     * Builds every thermodynamic policy the shipped configuration names. A policy rejects an
     * option key it cannot place, so a stale or misspelled key fails here rather than when
     * somebody starts a node.
     */
    @Test
    void theShippedConfigurationBuildsItsThermodynamicPolicies() {
        Config runtimeConfig = shippedConfig()
                .getConfig("pipeline.services.simulation-engine.options.runtime");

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
                .getConfigList("pipeline.services.simulation-engine.options.plugins");
        int built = 0;
        for (Config plugin : plugins) {
            String className = plugin.getString("className");
            Config options = plugin.getConfig("options");
            if (className.equals(GeneInsertionPlugin.class.getName())) {
                assertThatCode(() -> new GeneInsertionPlugin(new SeededRandomProvider(1), options))
                        .doesNotThrowAnyException();
                built++;
            } else if (className.equals(GeneSubstitutionPlugin.class.getName())) {
                assertThatCode(() -> new GeneSubstitutionPlugin(new SeededRandomProvider(1), options))
                        .doesNotThrowAnyException();
                built++;
            }
        }
        assertThat(built).as("insertion and substitution are configured").isEqualTo(2);
    }

    /**
     * The database of a node started from the shipped configuration cannot be reached from other
     * computers, and the one setting that opens it reaches the H2 console and the H2 TCP server:
     * both read it with the database options they are given, and their own options follow it.
     */
    @Test
    void theShippedConfigurationKeepsTheDatabaseOnThisComputerUntilOneSettingOpensIt() {
        assertThat(h2ServerSettings(shippedConfig())).containsOnly(false);

        Config opened = ConfigLoader.resolve(new File("config/evochora.conf"),
                ConfigFactory.parseString("shared.database.reachableFromNetwork = true"), (level, message) -> { }).config();
        assertThat(h2ServerSettings(opened)).containsOnly(true);
    }

    private static List<Boolean> h2ServerSettings(Config config) {
        Config console = config.getConfig("node.processes.h2-console.options");
        Config tcpServer = config.getConfig("node.processes.h2-tcp-server.options");
        return List.of(
                console.getBoolean("database.reachableFromNetwork"), console.getBoolean("allowOthers"),
                tcpServer.getBoolean("database.reachableFromNetwork"), tcpServer.getBoolean("tcpAllowOthers"));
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
                        (level, message) -> { }).config().getConfig("pipeline.services.simulation-engine.options");
                for (String value : List.of("samplingInterval", "accumulatedDeltaInterval", "snapshotInterval", "chunkInterval")) {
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
     * The shipped plugin list reads as the analytics indexer and the HTTP server read it: every
     * entry has the keys it requires and no other, and no metric id stands twice.
     */
    @Test
    void theShippedAnalyticsPluginListReadsAsTheIndexerAndTheHttpServerReadIt() {
        List<AnalyticsPluginEntry> entries = AnalyticsPluginEntry.readAll(
                shippedConfig().getConfigList("shared.analytics.plugins"));

        assertThat(entries).isNotEmpty();
    }

    /** The shipped configuration, resolved through the loader a node uses. */
    private static Config shippedConfig() {
        return ConfigLoader.resolve(new File("config/evochora.conf"), (level, message) -> { }).config();
    }
}
