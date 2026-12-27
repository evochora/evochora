package org.evochora.datapipeline.services;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.evochora.compiler.api.FlagSetting;
import org.evochora.compiler.api.SourceRoot;
import org.evochora.datapipeline.api.memory.EstimateAssumptions;
import org.evochora.runtime.spi.SimulationPluginDefinition;
import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link SimulationEngine.Settings} reads every setting of the engine, takes none for
 * granted, leaves empty what may be missing, rejects a setting it does not know in every block it
 * reads itself, and rejects a value that breaks a rule, with a message that names the setting.
 */
@Tag("unit")
class SimulationEngineSettingsTest {

    private static final Config COMPLETE = ConfigFactory.parseString("""
        compiler {
          base-directory = "/project"
          source-roots = [{ path = "ancestors" }, { path = "lib", prefix = "LIB" }]
        }
        resume { enabled = false }
        runtime {
          parallelism = 3
          parallelism-scaling = [{ organisms = 64, max-threads = 4 }, { organisms = 256, max-threads = 0 }]
          organism { max-energy = 1000, a = 1 }
          label-matching { b = 2 }
          thermodynamics { c = 3 }
        }
        sampling-interval = 2
        accumulated-delta-interval = 3
        snapshot-interval = 4
        chunk-interval = 5
        metrics-window-seconds = 6
        environment { shape = [64, 32], topology = "BOUND" }
        memory-estimate {
          organism-density-factor = 0.0001
          cell-occupancy = 0.5
          cell-changes-per-organism-tick = 0.1
          avg-call-stack-depth = 2
          avg-persistent-state-procedures = 8
          avg-data-stack-depth = 10
          avg-location-stack-depth = 1
          generation-ticks = 10000
          max-cells-per-organism = 20000
        }
        x-weights { d = 4 }
        plugins {
          first { class-name = "a.Plugin", settings { e = 5 } }
          idle { class-name = "a.Plugin", settings {} }
          second { class-name = "a.Plugin", settings {} }
        }
        plugin-order = [second, first]
        organisms = [
          { program = "one.evo", initial-energy = 100, placement { positions = [1, 2] } }
          { program = "two.evo", initial-energy = 200, placement { positions = [3, 4] } }
        ]
        metadata { experiment = "e" }
        shutdown-timeout = 7
        """);

    @Test
    void readsEverySetting() {
        SimulationEngine.Settings settings = read(COMPLETE);

        assertThat(settings.base.shutdownTimeoutSeconds).isEqualTo(7);
        assertThat(settings.compiler.baseDirectory).isEqualTo(Path.of("/project"));
        assertThat(settings.compiler.sourceRoots)
            .containsExactly(new SourceRoot("ancestors", null), new SourceRoot("lib", "LIB"));
        assertThat(settings.resume.enabled).isFalse();
        assertThat(settings.runtime.parallelism).isEqualTo(3);
        assertThat(settings.runtime.parallelismScaling).extracting(step -> step.organisms, step -> step.maxThreads)
            .containsExactly(tuple(64, 4), tuple(256, 0));
        assertThat(settings.runtime.organism).isEqualTo(ConfigFactory.parseString("max-energy = 1000, a = 1"));
        assertThat(settings.runtime.maxEnergy).isEqualTo(1000);
        assertThat(settings.runtime.labelMatching).isEqualTo(ConfigFactory.parseString("b = 2"));
        assertThat(settings.runtime.thermodynamics).isEqualTo(ConfigFactory.parseString("c = 3"));
        assertThat(settings.recording.samplingInterval).isEqualTo(2);
        assertThat(settings.recording.accumulatedDeltaInterval).isEqualTo(3);
        assertThat(settings.recording.snapshotInterval).isEqualTo(4);
        assertThat(settings.recording.chunkInterval).isEqualTo(5);
        assertThat(settings.recording.assumptions)
            .isEqualTo(new EstimateAssumptions(0.0001, 0.5, 0.1, 2, 8, 10, 1, 10_000, 20_000));
        assertThat(settings.metricsWindowSeconds).isEqualTo(6);
        assertThat(settings.environment.properties.getWorldShape()).containsExactly(64, 32);
        assertThat(settings.environment.properties.isToroidal()).isFalse();
        assertThat(settings.plugins).extracting(SimulationPluginDefinition::name).containsExactly("second", "first");
        assertThat(settings.metadata).isEqualTo(COMPLETE.getConfig("metadata"));
        assertThat(settings.organisms).extracting(organism -> organism.program).containsExactly("one.evo", "two.evo");
        assertThat(settings.organisms.get(1).initialEnergy).isEqualTo(200);
        assertThat(settings.organisms.get(1).position).containsExactly(3, 4);
    }

    @Test
    void whatMayBeMissingIsEmpty() {
        SimulationEngine.Settings settings = read(COMPLETE);

        assertThat(settings.pauseTicks).isEmpty();
        assertThat(settings.seed).isEmpty();
        assertThat(settings.resume.runId).isEmpty();
        assertThat(settings.resume.fork).isEmpty();
        assertThat(settings.organisms.get(0).defines).isEmpty();
        assertThat(settings.organisms.get(0).values).isEmpty();
    }

    @Test
    void readsWhatMayBeMissing() {
        SimulationEngine.Settings settings = read(with("""
            pause-ticks = [30, 10]
            seed = 42
            resume { enabled = true, run-id = "a-run", fork { from-tick = 5, to-tick = 5 } }
            plugin-order = []
            organisms = [{ program = "one.evo", initial-energy = 100, placement { positions = [1, 2] }
              defines { SET = true, OFF = false, NUMBER = 3, "dotted.name" = 4, UNSET = null }, values { STEPS = "DATA:20" } }]
            """));

        assertThat(settings.pauseTicks).containsExactly(30L, 10L);
        assertThat(settings.seed).hasValue(42L);
        assertThat(settings.resume.runId).hasValue("a-run");
        assertThat(settings.resume.fork).hasValueSatisfying(fork -> {
            assertThat(fork.fromTick).isEqualTo(5);
            assertThat(fork.toTick).isEqualTo(5);
        });
        assertThat(settings.plugins).isEmpty();
        assertThat(settings.organisms.get(0).defines).isEqualTo(Map.of("SET", FlagSetting.set(),
            "OFF", FlagSetting.off(), "NUMBER", FlagSetting.set(3), "dotted.name", FlagSetting.set(4)));
        assertThat(settings.organisms.get(0).values).isEqualTo(Map.of("STEPS", "DATA:20"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"compiler", "compiler.base-directory", "compiler.source-roots", "resume", "resume.enabled",
        "runtime", "runtime.parallelism", "runtime.parallelism-scaling", "runtime.organism", "runtime.organism.max-energy",
        "runtime.label-matching", "runtime.thermodynamics", "sampling-interval",
        "accumulated-delta-interval", "snapshot-interval", "chunk-interval", "metrics-window-seconds", "environment",
        "environment.shape", "environment.topology", "memory-estimate", "memory-estimate.cell-occupancy", "plugins", "plugin-order",
        "organisms", "metadata", "shutdown-timeout"})
    void aMissingSettingIsNamed(String setting) {
        assertThatThrownBy(() -> new SimulationEngine("test", COMPLETE.withoutPath(setting), Map.of()))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting '" + setting + "' is missing");
    }

    /** Each case lacks one setting of an element of a list, or of a block that may be missing. */
    private static Stream<Arguments> elementsThatLackASetting() {
        return Stream.of(
            Arguments.of("compiler.source-roots = [{ path = a }, { prefix = LIB }]",
                "compiler.source-roots[1]: setting 'path' is missing"),
            Arguments.of("runtime.parallelism-scaling = [{ max-threads = 4 }]",
                "runtime.parallelism-scaling[0]: setting 'organisms' is missing"),
            Arguments.of("runtime.parallelism-scaling = [{ organisms = 4 }]",
                "runtime.parallelism-scaling[0]: setting 'max-threads' is missing"),
            Arguments.of(organisms("initial-energy = 1, placement { positions = [1, 2] }"),
                "organisms[2]: setting 'program' is missing"),
            Arguments.of(organisms("program = a, placement { positions = [1, 2] }"),
                "organisms[2]: setting 'initial-energy' is missing"),
            Arguments.of(organisms("program = a, initial-energy = 1"),
                "organisms[2]: setting 'placement' is missing"),
            Arguments.of(organisms("program = a, initial-energy = 1, placement {}"),
                "organisms[2]: setting 'placement.positions' is missing"),
            Arguments.of("resume.fork { to-tick = 4 }", "setting 'resume.fork.from-tick' is missing"),
            Arguments.of("resume.fork { from-tick = 4 }", "setting 'resume.fork.to-tick' is missing"),
            Arguments.of("resume.enabled = true", "setting 'resume.run-id' is missing, but 'enabled' is true"));
    }

    @ParameterizedTest
    @MethodSource("elementsThatLackASetting")
    void aMissingSettingOfAnElementIsNamedWithItsPlace(String changed, String message) {
        assertRejected(changed, message);
    }

    /** Each case holds an unknown setting in another block the engine reads itself. */
    private static Stream<Arguments> unknownSettings() {
        return Stream.of(
            Arguments.of("samplingInterval = 1", "unknown setting 'samplingInterval'. Known settings: "
                + "accumulated-delta-interval, chunk-interval, compiler, environment, memory-estimate, "
                + "metadata, metrics-window-seconds, organisms, pause-ticks, plugin-order, plugins, resume, runtime, sampling-interval, "
                + "seed, shutdown-timeout, snapshot-interval"),
            Arguments.of("compiler.unknown = 1",
                "unknown setting 'compiler.unknown'. Known settings: base-directory, source-roots"),
            Arguments.of("compiler.source-roots = [{ path = a, unknown = 1 }]",
                "compiler.source-roots[0]: unknown setting 'unknown'. Known settings: path, prefix"),
            Arguments.of("resume.runId = a", "unknown setting 'resume.runId'. Known settings: enabled, fork, run-id"),
            Arguments.of("resume.fork { fromTick = 1 }",
                "unknown setting 'resume.fork.fromTick'. Known settings: from-tick, to-tick"),
            Arguments.of("runtime.unknown = 1", "unknown setting 'runtime.unknown'. Known settings: "
                + "label-matching, organism, parallelism, parallelism-scaling, thermodynamics"),
            Arguments.of("runtime.parallelism-scaling = [{ organisms = 1, max-threads = 1, unknown = 1 }]",
                "runtime.parallelism-scaling[0]: unknown setting 'unknown'. Known settings: max-threads, organisms"),
            Arguments.of("plugins.idle.unknown = 1",
                "plugin 'idle': unknown setting 'unknown'. Known settings: class-name, settings"),
            Arguments.of("instructionWeights {}", "unknown setting 'instructionWeights'. Known settings: "
                + "accumulated-delta-interval, chunk-interval, compiler, environment, memory-estimate, "
                + "metadata, metrics-window-seconds, organisms, pause-ticks, plugin-order, plugins, resume, runtime, "
                + "sampling-interval, seed, shutdown-timeout, snapshot-interval"),
            Arguments.of("environment.unknown = 1",
                "unknown setting 'environment.unknown'. Known settings: shape, topology"),
            Arguments.of(organisms("program = a, initialEnergy = 1"), "organisms[2]: unknown setting 'initialEnergy'. "
                + "Known settings: defines, initial-energy, placement, program, values"),
            Arguments.of(organisms("program = a, initial-energy = 1, placement { unknown = 1 }"),
                "organisms[2]: unknown setting 'placement.unknown'. Known settings: positions"));
    }

    @ParameterizedTest
    @MethodSource("unknownSettings")
    void anUnknownSettingIsNamedInEveryBlock(String changed, String message) {
        assertRejected(changed, message);
    }

    /** Each case breaks one rule of a value. */
    private static Stream<Arguments> brokenRules() {
        String organism = "program = a, initial-energy = 1, placement { positions = [1, 2] }";
        return Stream.of(
            Arguments.of("sampling-interval = 0", "setting 'sampling-interval' must be at least 1, but was 0"),
            Arguments.of("accumulated-delta-interval = 0",
                "setting 'accumulated-delta-interval' must be at least 1, but was 0"),
            Arguments.of("snapshot-interval = 0", "setting 'snapshot-interval' must be at least 1, but was 0"),
            Arguments.of("chunk-interval = 0", "setting 'chunk-interval' must be at least 1, but was 0"),
            Arguments.of("chunk-interval = 2147483647",
                "setting 'chunk-interval' gives a chunk of more than 2147483647 ticks: 2 x 3 x 4 x 2147483647"),
            Arguments.of("runtime.parallelism = -1", "setting 'runtime.parallelism' must be at least 0, but was -1"),
            Arguments.of("runtime.parallelism-scaling = [{ organisms = -1, max-threads = 1 }]",
                "runtime.parallelism-scaling[0]: setting 'organisms' must be at least 0, but was -1"),
            Arguments.of("runtime.parallelism-scaling = [{ organisms = 1, max-threads = -1 }]",
                "runtime.parallelism-scaling[0]: setting 'max-threads' must be at least 0, but was -1"),
            Arguments.of("resume.fork { from-tick = -1, to-tick = 4 }",
                "setting 'resume.fork.from-tick' must be at least 0, but was -1"),
            Arguments.of("resume.fork { from-tick = 5, to-tick = 4 }",
                "setting 'resume.fork.to-tick' must not be smaller than 'from-tick', but was 4 and 5"),
            Arguments.of("compiler.source-roots = [{ path = a }, { path = b }]",
                "setting 'compiler.source-roots' is rejected: Duplicate source root prefixes detected"),
            Arguments.of("compiler.source-roots = [{ path = a, prefix = lib }]",
                "setting 'compiler.source-roots' is rejected: Source root prefix 'lib' is invalid - prefixes must be at "
                + "least 2 uppercase characters ([A-Z][A-Z0-9_]+) to avoid collision with Windows drive letters."),
            Arguments.of("environment.topology = CUBE",
                "setting 'environment.topology' must be \"TORUS\" or \"BOUND\", but was \"CUBE\""),
            Arguments.of("environment.shape = [32, 40]", "setting 'environment.shape' is rejected: Environment dimension 1 is 40, "
                + "which is not a multiple of 32; the nearest valid sizes are 32 and 64"),
            Arguments.of("environment.shape = [32, 0]", "setting 'environment.shape' is rejected: Environment dimension 1 is 0; "
                + "every dimension must be at least 32"),
            Arguments.of("environment.shape = []", "setting 'environment.shape' is rejected: An environment has at least one "
                + "dimension, but the shape has none"),
            Arguments.of("plugin-order = [first, third]",
                "setting 'plugin-order' names 'third', which has no entry under plugins. Entries: first, idle, second"),
            Arguments.of("plugin-order = [first, first]", "setting 'plugin-order' names 'first' twice"),
            Arguments.of("plugins = [{ class-name = a.Plugin, settings {} }]",
                "setting 'plugins' must be a block, but was a list"),
            Arguments.of("organisms = []", "setting 'organisms' must hold at least one organism, but was []"),
            Arguments.of(organisms("program = a, initial-energy = 1001, placement { positions = [1, 2] }"),
                "organisms[2]: setting 'initial-energy' must be at most max-energy 1000, but was 1001"),
            Arguments.of(organisms("program = a, initial-energy = 1, placement { positions = [1, 2, 3] }"),
                "organisms[2]: setting 'placement.positions' must hold 2 coordinates, but was [1, 2, 3]"),
            Arguments.of(organisms("program = a, initial-energy = 1, placement { positions = [64, 0] }"),
                "organisms[2]: setting 'placement.positions' must lie within the environment [64, 32], but was [64, 0]"),
            Arguments.of(organisms("program = a, initial-energy = 1, placement { positions = [0, -1] }"),
                "organisms[2]: setting 'placement.positions' must lie within the environment [64, 32], but was [0, -1]"),
            Arguments.of("organisms = [5]", "organisms[0]: the element must be a block, but was 5"),
            Arguments.of(organisms(organism + ", defines { A = yes }"),
                "organisms[2]: setting 'defines.A' must be true, false or an integer, but was \"yes\""),
            Arguments.of(organisms(organism + ", values { A = 20 }"),
                "organisms[2]: setting 'values.A' must be a string, but was 20"),
            Arguments.of(organisms(organism + ", defines { A = 1, a = 2 }"), "organisms[2]: setting 'defines' is rejected: "
                + "Defines 'A' and 'a' are the same flag A; flag names are case-insensitive"),
            Arguments.of(organisms(organism + ", values { A = b, a = c }"), "organisms[2]: setting 'values' is rejected: "
                + "Values 'A' and 'a' are the same value A; value names are case-insensitive"));
    }

    @Test
    void aStartPositionBeyondTheEdgeOfAToroidalEnvironmentIsAccepted() {
        SimulationEngine.Settings settings = read(with("environment.topology = TORUS\n"
            + organisms("program = a, initial-energy = 1000, placement { positions = [64, -1] }")));

        assertThat(settings.organisms.get(2).position).containsExactly(64, -1);
    }

    @ParameterizedTest
    @MethodSource("brokenRules")
    void aValueThatBreaksARuleIsRejected(String changed, String message) {
        assertRejected(changed, message);
    }

    /** The list of organisms with two that are complete and, as the third, the given one. */
    private static String organisms(String third) {
        String complete = "{ program = a, initial-energy = 1, placement { positions = [1, 2] } }";
        return "organisms = [" + String.join(", ", List.of(complete, complete, "{ " + third + " }")) + "]";
    }

    private static Config with(String changed) {
        return ConfigFactory.parseString(changed).withFallback(COMPLETE);
    }

    private static void assertRejected(String changed, String message) {
        assertThatThrownBy(() -> new SimulationEngine("test", with(changed), Map.of()))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage(message);
    }

    private static SimulationEngine.Settings read(Config config) {
        return new SimulationEngine.Settings(ConfigReader.ofEntryWithoutKeyCheck(config));
    }
}
