package org.evochora.datapipeline.resume;

import static org.assertj.core.api.Assertions.assertThat;
import static org.evochora.util.TestKeys.keys;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import org.evochora.datapipeline.api.contracts.OrganismState;
import org.evochora.datapipeline.api.contracts.PluginState;
import org.evochora.datapipeline.api.contracts.SimulationMetadata;
import org.evochora.datapipeline.api.contracts.TickData;
import org.evochora.datapipeline.api.contracts.TickDataChunk;
import org.evochora.datapipeline.utils.delta.DeltaCodec;
import org.evochora.runtime.Simulation;
import org.evochora.runtime.internal.services.SeededRandomProvider;
import org.evochora.runtime.model.Environment;
import org.evochora.runtime.model.EnvironmentProperties;
import org.evochora.runtime.model.Organism;
import org.evochora.runtime.spi.IBirthHandler;
import org.evochora.runtime.spi.MutationWriter;
import org.evochora.runtime.spi.IRandomProvider;
import org.evochora.runtime.spi.LabelMatchingStrategyDefinition;
import org.evochora.runtime.spi.SimulationPluginDefinition;
import org.evochora.runtime.thermodynamics.ThermodynamicPolicyManager;
import org.evochora.runtime.worldgen.MutationTestWorld;
import org.evochora.util.ConfigReader;

import com.google.protobuf.ByteString;
import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * What every resume neutrality scenario shares: building a simulation from a resolved configuration,
 * serializing it the way the engine does, rebuilding it with the restorer, and comparing the whole
 * state tick by tick.
 * <p>
 * The scenarios themselves — which organisms exist and what they do — belong to the individual tests.
 * Keeping the machinery here means a second scenario cannot quietly compare less than the first.
 */
final class ResumeNeutralityHarness {

    private static final long SEED = 42L;

    /** Scan lines of the body {@link #processLargeNewborn} hands to the birth handlers. */
    private static final int LARGE_BODY_ROWS = 400;

    /** Side of the world that holds that body. */
    private static final int LARGE_BODY_WORLD_SIDE = 512;

    private ResumeNeutralityHarness() {}

    /**
     * Every plugin a neutrality run configures. {@link PluginCoverageTest} keeps this complete by
     * looking at the code, so that a new plugin cannot slip past unnoticed.
     * <p>
     * The mutation rate is a parameter because the scenarios need different ones: a run without
     * reproduction leaves the birth handlers idle at any rate, while a run that forks needs them to
     * fire reliably instead of once in forty births.
     *
     * @param mutationRate probability each birth handler applies its mutation
     * @return the settings {@code plugins} and {@code plugin-order} as JSON
     */
    static String pluginsJson(double mutationRate) {
        return """
            "plugins": {
              "seed-energy": {
                "class-name": "org.evochora.runtime.worldgen.SeedEnergyCreator",
                "settings": { "fraction": 0.001, "energy-amount": 5000, "energy-amount-variance": 0.2 } },
              "geyser-energy": {
                "class-name": "org.evochora.runtime.worldgen.GeyserCreator",
                "settings": { "fraction": 0.001, "interval": 5, "energy-amount": 5000, "safety-radius": 3 } },
              "solar-energy": {
                "class-name": "org.evochora.runtime.worldgen.SolarRadiationCreator",
                "settings": { "fraction": 5e-6, "energy-amount": 5000, "safety-radius": 1 } },
              "vault-energy": {
                "class-name": "org.evochora.runtime.worldgen.EnergyVaultCreator",
                "settings": { "fraction": 0.001, "core-radius": 1, "wall-thickness": 1, "energy-amount": 5000,
                             "structure-value": 500, "structure-owner": -1, "interval": 5, "safety-radius": 3 } },
              "death-decay": {
                "class-name": "org.evochora.runtime.worldgen.DecayOnDeath",
                "settings": { "replacement": "CODE:0" } },
              "duplication": {
                "class-name": "org.evochora.runtime.worldgen.GeneDuplicationPlugin",
                "settings": { "duplication-rate": %1$s, "min-nop-size": 8 } },
              "deletion": {
                "class-name": "org.evochora.runtime.worldgen.GeneDeletionPlugin",
                "settings": { "deletion-rate": %1$s, "count-exponent": 2.0, "min-label-count": 1 } },
              "instruction-insertion": {
                "class-name": "org.evochora.runtime.worldgen.GeneInstructionInsertionPlugin",
                "settings": { "insertion-rate": %1$s, "instruction-weights": { "default": 1, "families": {} },
                             "args": { "register": { "range": [0, 7] }, "location-register": { "range": [0, 3] },
                                         "data": { "range": [0, 255] }, "label-ref": "existing", "vector": "unit" } } },
              "label-insertion": {
                "class-name": "org.evochora.runtime.worldgen.GeneLabelInsertionPlugin",
                "settings": { "insertion-rate": %1$s, "instruction-weights": { "default": 1, "families": {} },
                             "args": { "register": { "range": [0, 7] }, "location-register": { "range": [0, 3] },
                                         "data": { "range": [0, 255] }, "label-ref": "existing", "vector": "unit" } } },
              "substitution": {
                "class-name": "org.evochora.runtime.worldgen.GeneSubstitutionPlugin",
                "settings": { "substitution-rate": %1$s,
                             "types": {
                               "CODE": { "weight": 1.0, "operation-flip-weight": 0.7,
                                         "family-flip-weight": 0.2, "variant-flip-weight": 0.1 },
                               "REGISTER": { "weight": 1.0 },
                               "DATA": { "weight": 1.0, "exponent": 0.7 },
                               "LABEL": { "weight": 1.0, "bitflips": 1 },
                               "LABELREF": { "weight": 1.0, "bitflips": 1 } },
                             "operands": { "scalar": 1.0, "vector": 1.0 },
                             "instruction-weights": { "default": 1, "families": {} } } }
            },
            "plugin-order": ["seed-energy", "geyser-energy", "solar-energy", "vault-energy", "death-decay",
              "duplication", "deletion", "instruction-insertion", "label-insertion", "substitution"]
            """.formatted(mutationRate);
    }

    /**
     * The resolved configuration a scenario is built from — the same text the restorer is given, so
     * both sides of the comparison start from one description of the world.
     *
     * @param size edge length of the square world
     * @param mutationRate probability each birth handler applies its mutation
     * @return the resolved configuration as JSON
     */
    static String configJson(int size, double mutationRate) {
        return configJson(size, pluginsJson(mutationRate));
    }

    /**
     * The resolved configuration with an explicit plugin list, for scenarios that need to control
     * exactly which plugins take part.
     *
     * @param size edge length of the square world
     * @param pluginsJson the settings {@code plugins} and {@code plugin-order} as JSON
     * @return the resolved configuration as JSON
     */
    private static String configJson(int size, String pluginsJson) {
        return """
            {
              "environment": { "shape": [%d, %d], "topology": "TORUS" },
              "sampling-interval": 1,
              "accumulated-delta-interval": 1,
              "snapshot-interval": 1,
              "chunk-interval": 1,
              %s,
              "organisms": [],
              "runtime": {
                "organism": {
                  "max-energy": 32767, "max-entropy": 8191, "max-skips": 100, "error-penalty": 10,
                  "genome-exclude": ["STATE", "STRUCTURE:10"]
                },
                "thermodynamics": {
                  "default": {
                    "class-name": "org.evochora.runtime.thermodynamics.impl.UniversalThermodynamicPolicy",
                    "settings": { "base-energy": 1, "base-entropy": 1 }
                  },
                  "overrides": { "instructions": {}, "families": {} }
                },
                "label-matching": {
                  "class-name": "org.evochora.runtime.label.HammingLabelMatchingStrategy",
                  "settings": {
                    "tolerance": 2, "selection-spread": 50, "foreign-reach": 250, "foreign-reach-deduction-per-bit": 50,
                    "namespace-flip-rate": 0.05, "namespace-bits": 8
                  }
                }
              }
            }
            """.formatted(size, size, pluginsJson);
    }

    /** A simulation built from a configuration, with its provider and its plugins. */
    record Fixture(Environment env, Simulation sim, IRandomProvider provider) {}

    /**
     * Builds environment, simulation and plugins from a resolved configuration — the same way the
     * restorer builds the resumed simulation, so that a difference cannot come from the setup.
     *
     * @param configJson the resolved configuration
     * @param size edge length of the square world
     * @param parallelism thread count for the plan and execute phases
     * @return the assembled fixture, without any organisms yet
     */
    static Fixture newFixture(String configJson, int size, int parallelism) {
        return newFixture(configJson, size, parallelism, Environment.TILE_SIDE);
    }

    /**
     * As {@link #newFixture(String, int, int)}, with the grid laid out in tiles of the given side.
     * The layout is not part of the simulation contract, so a scenario run under two tile sides
     * must produce the same trajectory.
     */
    static Fixture newFixture(String configJson, int size, int parallelism, int tileSide) {
        Config config = ConfigFactory.parseString(configJson);
        Environment env = new Environment(new EnvironmentProperties(new int[]{size, size}, true),
                LabelMatchingStrategyDefinition.read(config.getConfig("runtime.label-matching")).build(), tileSide);
        Simulation sim = new Simulation(env,
                new ThermodynamicPolicyManager(config.getConfig("runtime.thermodynamics")),
                config.getConfig("runtime.organism"), parallelism);
        IRandomProvider provider = new SeededRandomProvider(SEED);
        sim.setRandomProvider(provider);
        addConfiguredPlugins(sim, config, provider);
        return new Fixture(env, sim, provider);
    }

    /**
     * Builds the configured plugins the way the engine and the restorer do and adds them, so the
     * reference run carries the same plugin state the resumed run will be rebuilt with.
     */
    private static void addConfiguredPlugins(Simulation sim, Config config, IRandomProvider provider) {
        ConfigReader reader = ConfigReader.ofEntry(
                config.withOnlyPath("plugins").withFallback(config.withOnlyPath("plugin-order")), keys("plugins", "plugin-order"));
        Map<String, SimulationPluginDefinition.Settings> entries =
                SimulationPluginDefinition.Settings.readAll(reader, "plugins");
        for (String name : reader.requiredEntrySelection("plugin-order", "plugins", entries.keySet())) {
            sim.addPlugin(name, new SimulationPluginDefinition(name, entries.get(name)).build(provider));
        }
    }

    /**
     * Hands one newborn with a large body - {@value #LARGE_BODY_ROWS} scan lines - to every birth
     * handler of a simulation, in a world of its own. The handlers draw from the simulation's random
     * stream and keep whatever they build for the next birth, as the operators of a long run do by
     * the time a checkpoint is taken; the scenario's own world is not touched.
     *
     * @param sim the simulation whose birth handlers run
     */
    static void processLargeNewborn(Simulation sim) {
        MutationTestWorld world = new MutationTestWorld(LARGE_BODY_ROWS, LARGE_BODY_WORLD_SIDE, 0L);
        for (Simulation.NamedPlugin named : sim.getPlugins()) {
            if (named.plugin() instanceof IBirthHandler handler) {
                handler.onBirth(world.child, world.env, new MutationWriter(world.env));
            }
        }
    }

    /**
     * Serializes the live simulation the way the engine does (serializer for organisms, encoder for
     * cells and counters, plugin state per plugin), then rebuilds it with the restorer.
     *
     * @param live the simulation to capture
     * @param liveProvider its random provider, whose state goes into the snapshot
     * @param configJson the resolved configuration the restorer rebuilds from
     * @param parallelism thread count for the resumed simulation
     * @return the restored state
     */
    static SimulationRestorer.RestoredState restore(
            Simulation live, IRandomProvider liveProvider, String configJson, int parallelism) {
        OrganismStateSerializer serializer = new OrganismStateSerializer();
        List<OrganismState> states = live.getOrganisms().stream().map(serializer::serialize).toList();

        // The engine labels the state after simulation tick T with T, while the simulation's own
        // counter already stands at T + 1 at that point; the snapshot must carry the engine's label.
        long snapshotTick = live.getCurrentTick() - 1;
        DeltaCodec.Encoder encoder = new DeltaCodec.Encoder("resume-test", 1, 1, 1, 1);
        Optional<TickDataChunk> chunk = encoder.captureTick(
                snapshotTick, live.getEnvironment(), states,
                live.getTotalOrganismsCreatedCount(), live.getTotalUniqueGenomesCount(),
                live.getGenomesInDiscoveryOrder(),
                ByteString.copyFrom(liveProvider.saveState()), pluginStates(live));
        TickData snapshot = chunk.or(encoder::flushPartialChunk).orElseThrow().getSnapshot();

        SimulationMetadata metadata = SimulationMetadata.newBuilder()
                .setSimulationRunId("resume-test")
                .setInitialSeed(SEED)
                .setResolvedConfigJson(configJson)
                .build();
        return SimulationRestorer.restore(
                new ResumeCheckpoint(metadata, snapshot), new SeededRandomProvider(SEED), parallelism);
    }

    /** One state entry per plugin, in the order of the simulation, as the engine writes them. */
    private static List<PluginState> pluginStates(Simulation sim) {
        return sim.getPlugins().stream()
                .map(named -> PluginState.newBuilder()
                        .setName(named.name())
                        .setStateBlob(ByteString.copyFrom(named.plugin().saveState()))
                        .build())
                .toList();
    }

    /**
     * Advances the simulation and records the complete state after every tick.
     * <p>
     * Every tick is a recording here, so the dead organisms are dropped after each one, as the
     * engine drops them after a recording has written them. A run that kept them would hold the
     * dead against a resumed run, which never restores an organism its snapshot already wrote dead.
     *
     * @param sim the simulation to advance
     * @param n number of ticks
     * @param allowFailures whether organisms may fail instructions; a scenario that expects clean
     *                      execution passes {@code false} so a broken program shows up here rather
     *                      than as a puzzling state difference later
     * @return one entry per tick, each holding a line per organism plus one for the world
     */
    static List<List<String>> tick(Simulation sim, int n, boolean allowFailures) {
        List<List<String>> trajectory = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            sim.tick();
            List<Organism> organisms = sim.getOrganisms();
            if (!allowFailures) {
                for (Organism organism : organisms) {
                    assertThat(organism.isInstructionFailed())
                            .as("organism %d failed at tick %d: %s",
                                    organism.getId(), sim.getCurrentTick(), organism.getFailureReason())
                            .isFalse();
                }
            }
            List<String> state = new ArrayList<>(organisms.size() + 2);
            for (Organism organism : organisms) {
                state.add(describe(organism));
            }
            state.add(describe(sim.getEnvironment()));
            state.add(describePlugins(sim));
            trajectory.add(state);
            sim.pruneDeadOrganisms();
        }
        return trajectory;
    }

    /**
     * The state of every plugin under its name, in the order of the simulation. A plugin that resumes
     * with a fresh state changes the run from that point on — the geyser positions are the clearest
     * case — so it belongs in the comparison like any organism field.
     */
    private static String describePlugins(Simulation sim) {
        StringBuilder line = new StringBuilder(128).append("plugins=");
        for (Simulation.NamedPlugin named : sim.getPlugins()) {
            line.append(named.name()).append(':').append(Arrays.toString(named.plugin().saveState())).append(' ');
        }
        return line.toString();
    }

    /**
     * Every piece of state an organism carries, as one line. A resumed run has to reproduce all of
     * it, not just position and energy — a difference in a stack, a saved register snapshot or the
     * persistent store changes the trajectory just as surely, only later and less visibly.
     */
    static String describe(Organism o) {
        return new StringBuilder(256)
            .append("organism=").append(o.getId())
            .append(" parent=").append(o.getParentId())
            .append(" born=").append(o.getBirthTick())
            .append(" program=").append(o.getProgramId())
            .append(" genome=").append(o.getGenomeHash())
            .append(" ip=").append(Arrays.toString(o.getIp()))
            .append(" dv=").append(Arrays.toString(o.getDv()))
            .append(" start=").append(Arrays.toString(o.getInitialPosition()))
            .append(" er=").append(o.getEr())
            .append(" sr=").append(o.getSr())
            .append(" mr=").append(o.getMr())
            .append(" dead=").append(o.isDead())
            .append(" deathTick=").append(o.getDeathTick())
            .append(" failed=").append(o.isInstructionFailed())
            .append(" reason=").append(o.getFailureReason())
            .append(" proc=").append(o.getCurrentProcLabelHash())
            .append(" activeDp=").append(o.getActiveDpIndex())
            .append(" dps=").append(vectors(o.getDps()))
            .append(" registers=").append(values(Arrays.asList(o.getRegisters())))
            .append(" dataStack=").append(values(new ArrayList<>(o.getDataStack())))
            .append(" locationStack=").append(vectors(new ArrayList<>(o.getLocationStack())))
            .append(" callStack=").append(frames(o.getCallStack()))
            .append(" failureCallStack=").append(o.getFailureCallStack() == null
                    ? "none" : frames(o.getFailureCallStack()))
            .append(" stackSavedDirty=").append(o.isStackSavedDirty())
            .append(" persistentDirty=").append(o.isPersistentDirty())
            .append(" persistent=").append(persistent(o.getPersistentRegisterState()))
            .toString();
    }

    /**
     * Every occupied cell of the world, so a molecule restored to the wrong place shows up. Cells
     * are listed under their flat index, so that two environments with different memory
     * layouts describe the same world identically.
     */
    private static String describe(Environment environment) {
        StringBuilder line = new StringBuilder(256).append("world=");
        environment.forEachOccupiedCellInFlatIndexOrder((flatIndex, molecule, owner) ->
                line.append(flatIndex).append(':').append(molecule).append('/').append(owner).append(' '));
        return line.toString();
    }

    /**
     * Compares two trajectories and fails on the first tick that differs, naming the entry and the
     * part of it that changed.
     * <p>
     * A state line holds every field an organism carries, so a plain equality failure prints two
     * lines of several hundred characters and leaves the reader to spot the difference. When a
     * neutrality run does fail, the interesting question is always <em>which</em> field moved — that
     * is what points at the cause.
     *
     * @param expected the uninterrupted run
     * @param actual the interrupted and resumed run
     * @param scenario how to describe this run in the failure message
     */
    static void assertSameTrajectory(List<List<String>> expected, List<List<String>> actual, String scenario) {
        assertThat(actual).as("tick count (%s)", scenario).hasSameSizeAs(expected);
        for (int tick = 0; tick < expected.size(); tick++) {
            List<String> want = expected.get(tick);
            List<String> got = actual.get(tick);
            if (want.equals(got)) {
                continue;
            }
            assertThat(got).as("number of state entries after tick %d (%s)", tick + 1, scenario)
                    .hasSameSizeAs(want);
            for (int entry = 0; entry < want.size(); entry++) {
                assertThat(got.get(entry))
                        .as("after tick %d, entry %d differs (%s)%n  %s",
                                tick + 1, entry, scenario, firstDifference(want.get(entry), got.get(entry)))
                        .isEqualTo(want.get(entry));
            }
        }
    }

    /** Names the first field where two state lines diverge, with both values. */
    private static String firstDifference(String expected, String actual) {
        String[] expectedFields = expected.split(" (?=[a-zA-Z]+=)");
        String[] actualFields = actual.split(" (?=[a-zA-Z]+=)");
        for (int i = 0; i < Math.min(expectedFields.length, actualFields.length); i++) {
            if (!expectedFields[i].equals(actualFields[i])) {
                return "first differing field:%n    expected: %s%n    actual:   %s"
                        .formatted(abbreviate(expectedFields[i]), abbreviate(actualFields[i]));
            }
        }
        return "the lines differ in length, not in a shared field";
    }

    private static String abbreviate(String field) {
        return field.length() <= 200 ? field : field.substring(0, 200) + "…";
    }

    private static String values(List<Object> registerValues) {
        StringBuilder out = new StringBuilder("[");
        for (Object value : registerValues) {
            out.append(value instanceof int[] vector ? Arrays.toString(vector) : String.valueOf(value)).append(',');
        }
        return out.append(']').toString();
    }

    private static String vectors(List<int[]> coordinates) {
        StringBuilder out = new StringBuilder("[");
        for (int[] coordinate : coordinates) {
            out.append(Arrays.toString(coordinate)).append(',');
        }
        return out.append(']').toString();
    }

    private static String frames(Deque<Organism.ProcFrame> callStack) {
        StringBuilder out = new StringBuilder("[");
        for (Organism.ProcFrame frame : callStack) {
            out.append(frame.labelHash())
               .append('@').append(Arrays.toString(frame.absoluteReturnIp()))
               .append("<-").append(Arrays.toString(frame.absoluteCallIp()))
               .append(" saved=").append(frame.savedRegisters() == null
                       ? "none" : values(Arrays.asList(frame.savedRegisters())))
               .append(';');
        }
        return out.append(']').toString();
    }

    private static String persistent(Map<Integer, Object[]> persistentState) {
        StringBuilder out = new StringBuilder("{");
        for (Map.Entry<Integer, Object[]> entry : new TreeMap<>(persistentState).entrySet()) {
            out.append(entry.getKey()).append('=')
               .append(values(Arrays.asList(entry.getValue()))).append(';');
        }
        return out.append('}').toString();
    }
}
