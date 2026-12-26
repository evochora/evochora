package org.evochora.datapipeline.services;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

import org.evochora.compiler.Compiler;
import org.evochora.compiler.api.CompilationException;
import org.evochora.compiler.api.CompilerOptions;
import org.evochora.compiler.api.FlagSetting;
import org.evochora.compiler.api.ProgramArtifact;
import org.evochora.compiler.api.SourceRoot;
import org.evochora.datapipeline.api.contracts.CallSiteBinding;
import org.evochora.datapipeline.api.contracts.ColumnTokenLookup;
import org.evochora.datapipeline.api.contracts.FileTokenLookup;
import org.evochora.datapipeline.api.contracts.ForkOrigin;
import org.evochora.datapipeline.api.contracts.InstructionMapping;
import org.evochora.datapipeline.api.contracts.LineTokenLookup;
import org.evochora.datapipeline.api.contracts.LinearAddressToCoord;
import org.evochora.datapipeline.api.contracts.OrganismState;
import org.evochora.datapipeline.api.contracts.PlacedMoleculeMapping;
import org.evochora.datapipeline.api.contracts.SimulationMetadata;
import org.evochora.datapipeline.api.contracts.SourceInfo;
import org.evochora.datapipeline.api.contracts.SourceMapEntry;
import org.evochora.datapipeline.api.contracts.PluginState;
import org.evochora.datapipeline.api.contracts.TickData;
import org.evochora.datapipeline.api.contracts.TickDataChunk;
import org.evochora.datapipeline.api.contracts.TokenInfo;
import org.evochora.datapipeline.api.contracts.TokenMapEntry;
import org.evochora.datapipeline.api.contracts.Vector;
import org.evochora.datapipeline.api.memory.IMemoryEstimatable;
import org.evochora.datapipeline.api.services.ISimulationSource;
import org.evochora.datapipeline.api.memory.MemoryEstimate;
import org.evochora.datapipeline.api.memory.EstimateAssumptions;
import org.evochora.datapipeline.api.memory.ObjectLayout;
import org.evochora.datapipeline.api.memory.SimulationParameters;
import org.evochora.datapipeline.api.resources.IResource;
import org.evochora.datapipeline.api.resources.queues.IOutputQueueResource;
import org.evochora.datapipeline.api.resources.storage.IBatchStorageRead;
import org.evochora.datapipeline.resume.OrganismStateSerializer;
import org.evochora.datapipeline.resume.ResumeCheckpoint;
import org.evochora.datapipeline.resume.SimulationRestorer;
import org.evochora.datapipeline.resume.SnapshotLoader;
import org.evochora.BuildInfo;
import org.evochora.datapipeline.utils.BuildRevisionCheck;
import org.evochora.datapipeline.utils.RunIds;
import org.evochora.datapipeline.utils.delta.DeltaCodec;
import org.evochora.runtime.Simulation;
import org.evochora.runtime.internal.services.SeededRandomProvider;
import org.evochora.runtime.spi.IBirthHandler;
import org.evochora.runtime.spi.IDeathHandler;
import org.evochora.runtime.spi.IInstructionInterceptor;
import org.evochora.runtime.spi.ISimulationPlugin;
import org.evochora.runtime.spi.ITickPlugin;
import org.evochora.runtime.spi.LabelMatchingStrategyDefinition;
import org.evochora.runtime.model.Environment;
import org.evochora.runtime.model.EnvironmentProperties;
import org.evochora.runtime.model.GenomeHasher;
import org.evochora.runtime.model.Organism;
import org.evochora.runtime.model.Topology;
import org.evochora.runtime.spi.IRandomProvider;
import org.evochora.runtime.thermodynamics.ThermodynamicPolicyManager;
import org.evochora.util.ConfigReader;

import com.google.protobuf.ByteString;
import com.typesafe.config.Config;
import com.typesafe.config.ConfigRenderOptions;
import com.typesafe.config.ConfigUtil;
import com.typesafe.config.ConfigValue;
import com.typesafe.config.ConfigValueFactory;

/**
 * Runs a simulation and publishes its sampled state to the data pipeline.
 * <p>
 * The service thread advances the {@link Simulation} tick by tick. Every
 * {@code sampling-interval} ticks the environment, the organism states, the tick plugin states
 * and the state of the random provider are handed to a {@link DeltaCodec.Encoder}; each time
 * the encoder completes a chunk, that chunk is put on the {@code tick-data} output queue.
 * Partial chunks are never published: data the encoder still holds when the service stops is
 * discarded and produced again when the run is resumed, which keeps chunk boundaries identical
 * across a resume.
 * <p>
 * <strong>Run modes:</strong> for a fresh run the configured programs are compiled, the initial
 * organisms are placed, a run ID is generated, and a {@link SimulationMetadata} message is
 * published once to the {@code metadata-output} queue before the tick loop starts. With
 * {@code resume.enabled} the simulation is restored from the latest checkpoint of an existing
 * run instead; the seed and the sampling, delta, snapshot and chunk intervals then come from
 * that run's metadata rather than from the current configuration, and no metadata message is
 * sent because it already exists. With {@code resume.fork} as well, the run is forked: the
 * simulation is restored from the checkpoint of the parent's chunk that holds
 * {@code resume.fork.from-tick}, but recorded as a new run with its own ID and metadata, whose
 * sampling, delta, snapshot and chunk intervals come from the current configuration. The
 * fork's chunks must divide the parent's, so that the window ends on a boundary of the parent's
 * chunks: it is rounded outwards to whole parent chunks, and the service pauses itself after the
 * last tick of the window, from where it can be continued like any paused run. The fork begins
 * its recording on the first tick of its own chunk grid at or before the requested first tick,
 * which is at most one of the fork's chunks after the checkpoint; the ticks in between are
 * simulated without being recorded. The metadata of a forked run names the parent and the window
 * it recorded.
 * <p>
 * <strong>Threading:</strong> the simulation, the chunk encoder and the organism serializer are
 * owned by the service thread and are not thread-safe. Metrics are requested from a monitoring
 * thread, which is why the tick and message counters are atomic and why the organism list is
 * copied before it is inspected for metrics.
 * <p>
 * <strong>Auto-pause:</strong> after a tick listed under {@code pause-ticks} the service puts
 * itself into the paused state, so a run can be inspected and later continued through the
 * normal service lifecycle.
 * <p>
 * <strong>Resources:</strong>
 * <ul>
 *   <li>{@code tick-data} - Required: output queue for the encoded tick data chunks</li>
 *   <li>{@code metadata-output} - Required: output queue for the run metadata</li>
 *   <li>{@code resume-storage} - Required in resume mode: storage the checkpoint is read from</li>
 * </ul>
 */
public class SimulationEngine extends AbstractService implements IMemoryEstimatable, ISimulationSource {

    /**
     * The settings of the engine, read from its block. Every setting of the engine is required, unless
     * its field says what its absence means; the shipped values stand in {@code reference.conf}.
     * <p>
     * What the runtime reads, the blocks {@code organism}, {@code label-matching} and {@code
     * thermodynamics} of {@code runtime} and the list {@code plugins}, is held unread and handed on;
     * the runtime decides what it requires there. Of them the engine reads {@code max-energy} of {@code
     * organism} alone, against which it checks the energy the organisms start with.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys(AbstractService.Settings.KEYS);
        private static final String COMPILER = KEYS.add("compiler");
        private static final String RESUME = KEYS.add("resume");
        private static final String RUNTIME = KEYS.add("runtime");
        private static final String SAMPLING_INTERVAL = KEYS.add("sampling-interval");
        private static final String ACCUMULATED_DELTA_INTERVAL = KEYS.add("accumulated-delta-interval");
        private static final String SNAPSHOT_INTERVAL = KEYS.add("snapshot-interval");
        private static final String CHUNK_INTERVAL = KEYS.add("chunk-interval");
        private static final String METRICS_WINDOW_SECONDS = KEYS.add("metrics-window-seconds");
        private static final String PAUSE_TICKS = KEYS.add("pause-ticks");
        private static final String SEED = KEYS.add("seed");
        private static final String ENVIRONMENT = KEYS.add("environment");
        private static final String MEMORY_ESTIMATE = KEYS.add(EstimateAssumptions.BLOCK);
        private static final String INSTRUCTION_WEIGHTS = KEYS.add("instructionWeights");
        private static final String PLUGINS = KEYS.add("plugins");
        private static final String ORGANISMS = KEYS.add("organisms");
        private static final String METADATA = KEYS.add("metadata");

        /** Where the programs lie. */
        final Compiler compiler;

        /** Whether the engine starts a new run or takes up an existing one, and which. */
        final Resume resume;

        /** The settings of the runtime. */
        final Runtime runtime;

        /** How the run is recorded and what the memory estimate assumes about it. */
        final Recording recording;

        /** The seconds over which the ticks per second are measured. */
        final int metricsWindowSeconds;

        /** The ticks after which the engine pauses itself; empty for none; unmodifiable. */
        final List<Long> pauseTicks;

        /** The seed of a new run; without it the seed comes from the clock. */
        final Optional<Long> seed;

        /** The environment of a new run. */
        final Environment environment;

        /**
         * The weights of the opcodes the mutation plugins draw, unread. The entries of the plugins refer
         * to this block; without it none can.
         */
        final Optional<Config> instructionWeights;

        /** The entries of the plugins, unread, in their order; unmodifiable. */
        final List<Config> plugins;

        /** The organisms a new run starts with, at least one, in their order; unmodifiable. */
        final List<Organism> organisms;

        /** What the user notes down about the experiment, unread; it is recorded with the run. */
        final Config metadata;

        /** The settings every service has. */
        final AbstractService.Settings base;

        /**
         * Reads the settings from the block of the engine.
         *
         * @param reader the reader of the block
         * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, of the wrong type or out of its
         *                                       range; if a nested block or an element of a list holds a
         *                                       setting it does not know; if no organism is configured, no
         *                                       environment can have the shape, an organism starts outside
         *                                       it or with more energy than one can hold, or a part
         *                                       refuses its settings as its description says; the message names the setting and,
         *                                       for an element of a list, its place
         */
        Settings(ConfigReader reader) {
            base = new AbstractService.Settings(reader);
            compiler = new Compiler(reader.block(COMPILER, Compiler.KEYS));
            resume = new Resume(reader.block(RESUME, Resume.KEYS));
            runtime = new Runtime(reader.block(RUNTIME, Runtime.KEYS));
            recording = new Recording(reader);
            metricsWindowSeconds = reader.requiredInt(METRICS_WINDOW_SECONDS);
            pauseTicks = reader.optional(PAUSE_TICKS, reader::requiredLongList).map(List::copyOf).orElse(List.of());
            seed = reader.optional(SEED, reader::requiredLong);
            environment = new Environment(reader.block(ENVIRONMENT, Environment.KEYS));
            instructionWeights = reader.optional(INSTRUCTION_WEIGHTS, reader::freeBlock);
            plugins = reader.freeBlocks(PLUGINS);
            organisms = reader.elements(ORGANISMS, Organism.KEYS).stream()
                .map(organism -> new Organism(organism, environment.properties, runtime.maxEnergy)).toList();
            if (organisms.isEmpty()) {
                throw reader.invalid(ORGANISMS, "must hold at least one organism, but was []");
            }
            metadata = reader.freeBlock(METADATA);
        }

        /** Where the programs lie: the block {@code compiler}. */
        static final class Compiler {

            private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
            private static final String BASE_DIRECTORY = KEYS.add("base-directory");
            private static final String SOURCE_ROOTS = KEYS.add("source-roots");

            private static final ConfigReader.Keys SOURCE_ROOT_KEYS = new ConfigReader.Keys();
            private static final String PATH = SOURCE_ROOT_KEYS.add("path");
            private static final String PREFIX = SOURCE_ROOT_KEYS.add("prefix");

            /** The directory a relative source root is resolved against. */
            final Path baseDirectory;

            /**
             * The directories the path of a program begins at, in their order, each with its prefix; a
             * root without a prefix is the one of the paths that name none; unmodifiable.
             */
            final List<SourceRoot> sourceRoots;

            private Compiler(ConfigReader reader) {
                baseDirectory = Path.of(reader.requiredString(BASE_DIRECTORY));
                sourceRoots = reader.elements(SOURCE_ROOTS, SOURCE_ROOT_KEYS).stream()
                    .map(root -> new SourceRoot(root.requiredString(PATH), root.optional(PREFIX, root::requiredString).orElse(null)))
                    .toList();
                try {
                    new CompilerOptions(sourceRoots).validate();
                } catch (IllegalArgumentException e) {
                    throw reader.invalid(SOURCE_ROOTS, "is rejected: " + e.getMessage());
                }
            }
        }

        /** Whether the engine takes up an existing run, and which: the block {@code resume}. */
        static final class Resume {

            private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
            private static final String ENABLED = KEYS.add("enabled");
            private static final String RUN_ID = KEYS.add("run-id");
            private static final String FORK = KEYS.add("fork");

            /** Whether the engine restores an existing run; otherwise it starts a new one. */
            final boolean enabled;

            /** The run to restore; there where {@code enabled} is true, and without a meaning otherwise. */
            final Optional<String> runId;

            /** The ticks to record again as a new run; without it the run is continued as it is. */
            final Optional<Fork> fork;

            private Resume(ConfigReader reader) {
                enabled = reader.requiredBoolean(ENABLED);
                runId = reader.optional(RUN_ID, reader::requiredString);
                if (enabled && runId.isEmpty()) {
                    throw reader.invalid(RUN_ID, "is missing, but '" + ENABLED + "' is true");
                }
                fork = reader.optional(FORK, key -> reader.block(key, Fork.KEYS)).map(Fork::new);
            }
        }

        /**
         * The window a fork was asked to record, the block {@code fork}: the ticks from {@code fromTick}
         * to {@code toTick} inclusive must be part of the recording.
         */
        static final class Fork {

            private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
            private static final String FROM_TICK = KEYS.add("from-tick");
            private static final String TO_TICK = KEYS.add("to-tick");

            /** The first tick that must be recorded, at least 0. */
            final long fromTick;

            /** The last tick that must be recorded, not before {@code fromTick}. */
            final long toTick;

            private Fork(ConfigReader reader) {
                fromTick = reader.requiredLong(FROM_TICK, 0);
                toTick = reader.requiredLong(TO_TICK);
                if (toTick < fromTick) {
                    throw reader.invalid(TO_TICK, "must not be smaller than '" + FROM_TICK + "', but was "
                        + toTick + " and " + fromTick);
                }
            }
        }

        /** The threads of a tick, and the blocks the runtime reads itself: the block {@code runtime}. */
        static final class Runtime {

            private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
            private static final String PARALLELISM = KEYS.add("parallelism");
            private static final String PARALLELISM_SCALING = KEYS.add("parallelism-scaling");
            private static final String ORGANISM = KEYS.add("organism");
            private static final String LABEL_MATCHING = KEYS.add("label-matching");
            private static final String THERMODYNAMICS = KEYS.add("thermodynamics");

            private static final String ORGANISM_MAX_ENERGY = ORGANISM + ".max-energy";

            /** The threads that execute a tick, at least 0; 0 takes them from the processors of the machine. */
            final int parallelism;

            /** How many threads a tick uses at most from which number of organisms on; unmodifiable. */
            final List<ParallelismScaling> parallelismScaling;

            /** The limits and costs of an organism, unread. */
            final Config organism;

            /** The most energy an organism holds, which {@link #organism} holds as well. */
            final int maxEnergy;

            /** The strategy a jump finds its label by, unread. */
            final Config labelMatching;

            /** The policies of the energy and the entropy, unread. */
            final Config thermodynamics;

            private Runtime(ConfigReader reader) {
                parallelism = reader.requiredInt(PARALLELISM, 0);
                parallelismScaling = reader.elements(PARALLELISM_SCALING, ParallelismScaling.KEYS).stream()
                    .map(ParallelismScaling::new).toList();
                organism = reader.freeBlock(ORGANISM);
                maxEnergy = reader.requiredInt(ORGANISM_MAX_ENERGY);
                labelMatching = reader.freeBlock(LABEL_MATCHING);
                thermodynamics = reader.freeBlock(THERMODYNAMICS);
            }
        }

        /**
         * The threads a tick uses at most from a number of organisms on: an element of the list {@code
         * parallelism-scaling}.
         */
        static final class ParallelismScaling {

            private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
            private static final String ORGANISMS = KEYS.add("organisms");
            private static final String MAX_THREADS = KEYS.add("max-threads");

            /** The number of organisms from which on the step holds, at least 0. */
            final int organisms;

            /** The most threads of a tick, at least 0; 0 for all the engine has. */
            final int maxThreads;

            private ParallelismScaling(ConfigReader reader) {
                organisms = reader.requiredInt(ORGANISMS, 0);
                maxThreads = reader.requiredInt(MAX_THREADS, 0);
            }
        }

        /**
         * How a run is recorded and what the memory estimate assumes about it. These settings stand
         * directly in the block of the engine, and the configuration recorded with a run holds them as
         * well: a run that is continued keeps those it was recorded with.
         */
        static final class Recording {

            /** The ticks from one recorded tick to the next, at least 1. */
            final int samplingInterval;

            /** The recorded ticks from one accumulated delta to the next, at least 1. */
            final int accumulatedDeltaInterval;

            /** The accumulated deltas from one snapshot to the next, at least 1. */
            final int snapshotInterval;

            /** The snapshots of a chunk, at least 1. */
            final int chunkInterval;

            /** What the memory estimate assumes about the run. */
            final EstimateAssumptions assumptions;

            /**
             * Reads the settings of the recording.
             *
             * @param reader the reader of the block of the engine, or of the configuration recorded with
             *               a run
             * @throws org.evochora.util.InvalidConfigurationException if one of these settings is missing, of the wrong
             *                                       type or out of its range, or if the ticks of a chunk
             *                                       are more than an int holds; the message names the
             *                                       setting
             */
            private Recording(ConfigReader reader) {
                samplingInterval = reader.requiredInt(SAMPLING_INTERVAL, 1);
                accumulatedDeltaInterval = reader.requiredInt(ACCUMULATED_DELTA_INTERVAL, 1);
                snapshotInterval = reader.requiredInt(SNAPSHOT_INTERVAL, 1);
                chunkInterval = reader.requiredInt(CHUNK_INTERVAL, 1);
                try {
                    // The ticks a chunk spans must fit an int, as SimulationParameters requires of them
                    Math.multiplyExact(Math.multiplyExact(Math.multiplyExact(samplingInterval, accumulatedDeltaInterval),
                        snapshotInterval), chunkInterval);
                } catch (ArithmeticException overflow) {
                    throw reader.invalid(CHUNK_INTERVAL, "gives a chunk of more than " + Integer.MAX_VALUE + " ticks: "
                        + samplingInterval + " x " + accumulatedDeltaInterval + " x " + snapshotInterval + " x "
                        + chunkInterval);
                }
                assumptions = EstimateAssumptions.read(reader, MEMORY_ESTIMATE);
            }

            /** Returns the ticks one chunk spans. */
            private long ticksPerChunk() {
                return (long) samplingInterval * accumulatedDeltaInterval * snapshotInterval * chunkInterval;
            }
        }

        /** The environment of a new run: the block {@code environment}. */
        static final class Environment {

            private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
            private static final String SHAPE = KEYS.add("shape");
            private static final String TOPOLOGY = KEYS.add("topology");

            /** The shape and the topology, with which an environment can be created. */
            final EnvironmentProperties properties;

            private Environment(ConfigReader reader) {
                String word = reader.requiredString(TOPOLOGY);
                Topology topology;
                try {
                    topology = Topology.parse(word);
                } catch (IllegalArgumentException e) {
                    throw reader.invalid(TOPOLOGY, "must be \"TORUS\" or \"BOUND\", but was \"" + word + "\"");
                }
                int[] shape = reader.requiredIntList(SHAPE).stream().mapToInt(Integer::intValue).toArray();
                properties = new EnvironmentProperties(shape, topology.isToroidal());
                try {
                    org.evochora.runtime.model.Environment.requireValidShape(properties);
                } catch (IllegalArgumentException e) {
                    throw reader.invalid(SHAPE, "is rejected: " + e.getMessage());
                }
            }
        }

        /** An organism a new run starts with: an element of the list {@code organisms}. */
        static final class Organism {

            private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
            private static final String PROGRAM = KEYS.add("program");
            private static final String DEFINES = KEYS.add("defines");
            private static final String VALUES = KEYS.add("values");
            private static final String INITIAL_ENERGY = KEYS.add("initial-energy");
            private static final String PLACEMENT = KEYS.add("placement");

            private static final ConfigReader.Keys PLACEMENT_KEYS = new ConfigReader.Keys();
            private static final String POSITIONS = PLACEMENT_KEYS.add("positions");

            /** The path of the program the organism runs. */
            final String program;

            /**
             * The preprocessor flags the program is compiled with, by their names as written: set without
             * a value for {@code true}, with a value for an integer, switched off for {@code false}. A flag
             * that is not named is left to the program; unmodifiable.
             */
            final Map<String, FlagSetting> defines;

            /**
             * The texts the program's {@code .REQUIRE VALUE} take in place of their defaults, by the names
             * of the values as written. A value that is not named keeps its default; unmodifiable.
             */
            final Map<String, String> values;

            /** The energy the organism starts with, at most the most an organism holds. */
            final int initialEnergy;

            /**
             * The coordinates the organism starts at, one for each dimension of the environment, and within a
             * bounded one; unmodifiable.
             */
            final List<Integer> position;

            private Organism(ConfigReader reader, EnvironmentProperties environment, int maxEnergy) {
                program = reader.requiredString(PROGRAM);
                defines = readDefines(reader);
                values = readValues(reader);
                initialEnergy = reader.requiredInt(INITIAL_ENERGY);
                if (initialEnergy > maxEnergy) {
                    throw reader.invalid(INITIAL_ENERGY, "must be at most max-energy " + maxEnergy + ", but was " + initialEnergy);
                }
                position = readPosition(reader.block(PLACEMENT, PLACEMENT_KEYS), environment);
            }

            private static List<Integer> readPosition(ConfigReader reader, EnvironmentProperties environment) {
                List<Integer> position = reader.requiredIntList(POSITIONS);
                int[] shape = environment.getWorldShape();
                if (position.size() != shape.length) {
                    throw reader.invalid(POSITIONS, "must hold " + shape.length + " coordinates, but was " + position);
                }
                if (!environment.isToroidal() && !insideShape(position.stream().mapToInt(i -> i).toArray(), shape)) {
                    throw reader.invalid(POSITIONS, "must lie within the environment " + Arrays.toString(shape)
                        + ", but was " + position);
                }
                return position;
            }

            private static Map<String, FlagSetting> readDefines(ConfigReader reader) {
                Map<String, FlagSetting> defines = readNamed(reader, DEFINES, Organism::flagSetting,
                    "true, false or an integer");
                try {
                    new CompilerOptions(List.of(), defines, Map.of());
                } catch (IllegalArgumentException e) {
                    throw reader.invalid(DEFINES, "is rejected: " + e.getMessage());
                }
                return defines;
            }

            private static Map<String, String> readValues(ConfigReader reader) {
                Map<String, String> values = readNamed(reader, VALUES,
                    value -> value.unwrapped() instanceof String text ? Optional.of(text) : Optional.empty(), "a string");
                try {
                    new CompilerOptions(List.of(), Map.of(), values);
                } catch (IllegalArgumentException e) {
                    throw reader.invalid(VALUES, "is rejected: " + e.getMessage());
                }
                return values;
            }

            /**
             * Reads an optional block whose keys are names of the program.
             *
             * @param form gives what a value of the block means, or nothing for a value of another form
             * @param formName the form a value must have, as the message names it
             * @return what the values mean by their names, in the alphabetical order of the names, empty for a
             *         missing block; unmodifiable
             */
            private static <T> Map<String, T> readNamed(ConfigReader reader, String key,
                                                        Function<ConfigValue, Optional<T>> form, String formName) {
                Map<String, T> named = new LinkedHashMap<>();
                for (String name : reader.optionalEntryNames(key).orElse(List.of())) {
                    String path = ConfigUtil.joinPath(key, name);
                    ConfigValue value = reader.optionalValue(path).orElseThrow();
                    named.put(name, form.apply(value).orElseThrow(() -> reader.invalid(path, "must be " + formName
                        + ", but was " + value.render(ConfigRenderOptions.concise()))));
                }
                return Collections.unmodifiableMap(named);
            }

            private static Optional<FlagSetting> flagSetting(ConfigValue value) {
                return switch (value.unwrapped()) {
                    case Boolean set -> Optional.of(set ? FlagSetting.set() : FlagSetting.off());
                    case Integer number -> Optional.of(FlagSetting.set(number));
                    case Long number -> Optional.of(FlagSetting.set(number));
                    default -> Optional.empty();
                };
            }
        }
    }

    private final IOutputQueueResource<TickDataChunk> tickDataOutput;
    private final IOutputQueueResource<SimulationMetadata> metadataOutput;
    private final int samplingInterval;
    private final int accumulatedDeltaInterval;
    private final int snapshotInterval;
    private final int chunkInterval;
    /** Last tick before this service started simulating: -1 for a new run, the restored tick otherwise. */
    private final long startTick;

    /** Share of a world's cells that are labels at most; an assumption of the memory estimate. */
    private static final double LABEL_SHARE_OF_CELLS = 0.05;

    private final int metricsWindowSeconds;

    /** Ticks after which the service pauses itself, ascending; a primitive array so the per-tick check boxes nothing. */
    private final long[] pauseTicks;
    private final String runId;
    private final DeltaCodec.Encoder chunkEncoder;
    private final Simulation simulation;
    private final IRandomProvider randomProvider;
    private final List<PluginWithConfig> tickPlugins;
    private final List<InterceptorWithConfig> instructionInterceptors;
    private final List<DeathHandlerWithConfig> deathHandlers;
    private final List<BirthHandlerWithConfig> birthHandlers;
    private final long seed;
    private final long startTimeMs;
    private final Mode mode;
    /** The configuration written into this run's metadata; null when the metadata already exists. */
    private final Config recordedConfig;
    /** Where this run was forked from; null unless the run is a fork. */
    private final ForkOrigin forkOrigin;
    /** The parent tick a fork was restored at; -1 unless the run is a fork. */
    private final long forkCheckpointTick;
    private final SimulationParameters simulationParameters;
    /** Reports the first recorded tick at which the run exceeds an assumption of the memory estimate. */
    private final EstimateAssumptionCheck estimateAssumptionCheck;
    private final AtomicLong currentTick = new AtomicLong(-1);
    private final AtomicLong messagesSent = new AtomicLong(0);
    private long lastMetricTime = System.currentTimeMillis();
    private long lastTickCount = 0;
    private double ticksPerSecond = 0.0;

    // Serializes organisms for tick data; one instance per engine (not thread-safe)
    private final OrganismStateSerializer organismStateSerializer = new OrganismStateSerializer();

    // Compiled artifacts of this run, keyed by program ID, for metadata building and memory estimation
    private final Map<String, ProgramArtifact> programArtifactsById = new HashMap<>();

    private record PluginWithConfig(ITickPlugin plugin, Config config) {}
    private record InterceptorWithConfig(IInstructionInterceptor interceptor, Config config) {}
    private record DeathHandlerWithConfig(IDeathHandler handler, Config config) {}
    private record BirthHandlerWithConfig(IBirthHandler handler, Config config) {}

    /** How the run the engine drives came to be. */
    private enum Mode {
        /** Built from the configured programs and placements, with a new run ID. */
        NEW,
        /** Restored from the latest checkpoint of an existing run and continued under its ID. */
        RESUME,
        /** Restored from a chosen checkpoint of an existing run and recorded as a new run. */
        FORK
    }

    /**
     * Holds the initialized state from either resume or new simulation mode.
     * This record allows both initialization paths to produce the same output structure.
     * Includes delta compression intervals to ensure resume uses original values from metadata.
     *
     * @param assumptions what the memory estimate assumes about the run, read from the config
     *                    that governs this run (current config or checkpoint metadata)
     * @param resumeSnapshot the recorded tick the encoder starts from, or null when the run
     *                       captures its first recorded tick from the live simulation. When
     *                       present, the encoder is initialized with this snapshot so that
     *                       subsequent ticks are treated as deltas within the same chunk. A
     *                       resume always starts from the checkpoint's snapshot; a fork does so
     *                       only when its first recorded tick is the checkpoint tick itself,
     *                       because a restored organism carries no record of the instruction it
     *                       last executed and only the parent's snapshot holds that record. A
     *                       new simulation has no such snapshot.
     * @param recordedConfig the configuration the run's metadata carries: the current settings for
     *                       a new run, the parent's configuration with the current recording
     *                       settings for a fork, null for a resume whose metadata already exists
     * @param forkOrigin the parent and window of a fork, null otherwise
     */
    private record InitializedState(
        Simulation simulation,
        IRandomProvider randomProvider,
        List<PluginWithConfig> tickPlugins,
        List<InterceptorWithConfig> instructionInterceptors,
        List<DeathHandlerWithConfig> deathHandlers,
        List<BirthHandlerWithConfig> birthHandlers,
        Map<String, ProgramArtifact> programArtifacts,
        String runId,
        long seed,
        long startTimeMs,
        long initialTick,
        int samplingInterval,
        int accumulatedDeltaInterval,
        int snapshotInterval,
        int chunkInterval,
        EstimateAssumptions assumptions,
        TickData resumeSnapshot,
        Config recordedConfig,
        ForkOrigin forkOrigin
    ) {}

    /**
     * Constructs the engine and brings the simulation into the state the run starts from.
     * <p>
     * All initialization happens here: the instruction set is initialized, the output queues are
     * resolved, and depending on {@code resume.enabled} either a new simulation is built
     * (programs compiled, environment created, plugins instantiated, initial organisms placed,
     * run ID generated) or the state of an existing run is restored from its latest checkpoint.
     * Sampling, delta, snapshot and chunk intervals are taken from the current configuration for
     * a new run and from the original run's metadata for a resume, so a resumed run keeps
     * producing the same chunk layout.
     * <p>
     * When the constructor returns the engine is fully initialized, but nothing has been
     * simulated and no message has been published; that happens once the service is started.
     *
     * @param name      The name of the service instance.
     * @param settings  The configuration for this service, as {@link Settings} reads it.
     * @param resources A map of resource ports to lists of resources; {@code tick-data} and
     *                  {@code metadata-output} are required, {@code resume-storage} additionally
     *                  in resume mode.
     * @throws IllegalStateException if a required resource port is missing or carries a resource
     *                               of the wrong type.
     * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, unknown or refused as {@link
     *                                       Settings} describes; the message names the setting
     * @throws IllegalArgumentException if the settings do not fit the programs, the environment or the run
     *                                  they are for: a program that cannot be read or compiled or whose
     *                                  cells lie outside a bounded environment or on occupied ones,
     *                                  chunks of a fork that do not divide those of its parent, or a
     *                                  checkpoint that cannot be loaded.
     */
    public SimulationEngine(String name, Config settings, Map<String, List<IResource>> resources) {
        this(name, new Settings(ConfigReader.ofEntry(settings, Settings.KEYS)), settings, resources);
    }

    /**
     * @param config the configuration the settings were read from, which the metadata of a new run records
     */
    private SimulationEngine(String name, Settings settings, Config config, Map<String, List<IResource>> resources) {
        super(name, settings.base, resources);

        // Initialize instruction set (required for both modes)
        org.evochora.runtime.isa.Instruction.init();

        // Common resource initialization
        this.tickDataOutput = initializeTickQueue();
        this.metadataOutput = initializeMetadataQueue();

        // Common configuration (intervals come from InitializedState to support resume from metadata)
        this.metricsWindowSeconds = settings.metricsWindowSeconds;

        // Mode-specific initialization
        boolean resume = settings.resume.enabled;
        InitializedState state = resume
            ? initializeFromCheckpoint(settings)
            : initializeNewSimulation(settings, config);
        this.mode = !resume ? Mode.NEW : state.forkOrigin() != null ? Mode.FORK : Mode.RESUME;
        this.recordedConfig = state.recordedConfig();
        this.forkOrigin = state.forkOrigin();
        this.forkCheckpointTick = this.forkOrigin == null ? -1 : state.initialTick();

        // A fork pauses after the last tick of its window, as if that tick were configured
        List<Long> configuredPauseTicks = settings.pauseTicks;
        long[] pauseAt = new long[configuredPauseTicks.size() + (this.forkOrigin != null ? 1 : 0)];
        for (int i = 0; i < configuredPauseTicks.size(); i++) {
            pauseAt[i] = configuredPauseTicks.get(i);
        }
        if (this.forkOrigin != null) {
            pauseAt[pauseAt.length - 1] = this.forkOrigin.getLastTick();
        }
        Arrays.sort(pauseAt);
        this.pauseTicks = pauseAt;

        // Apply initialized state
        this.simulation = state.simulation();
        this.randomProvider = state.randomProvider();
        this.tickPlugins = state.tickPlugins();
        this.instructionInterceptors = state.instructionInterceptors();
        this.deathHandlers = state.deathHandlers();
        this.birthHandlers = state.birthHandlers();
        this.runId = state.runId();
        this.seed = state.seed();
        this.startTimeMs = state.startTimeMs();
        this.currentTick.set(state.initialTick());
        this.startTick = state.initialTick();
        state.programArtifacts().forEach(programArtifactsById::put);

        // Intervals from state (config for new simulation, metadata for resume)
        this.samplingInterval = state.samplingInterval();
        this.accumulatedDeltaInterval = state.accumulatedDeltaInterval();
        this.snapshotInterval = state.snapshotInterval();
        this.chunkInterval = state.chunkInterval();

        // Build SimulationParameters from the actual runtime state (correct for both new and resume)
        this.simulationParameters = new SimulationParameters(
            this.simulation.getEnvironment().getShape(),
            this.samplingInterval, this.accumulatedDeltaInterval,
            this.snapshotInterval, this.chunkInterval,
            state.assumptions(), ObjectLayout.ofRunningJvm()
        );
        this.estimateAssumptionCheck = new EstimateAssumptionCheck(this.simulationParameters, log);

        // Common finalization - pass resume snapshot for proper encoder initialization
        this.chunkEncoder = createChunkEncoder(state.resumeSnapshot());
    }

    @SuppressWarnings("unchecked")
    private IOutputQueueResource<TickDataChunk> initializeTickQueue() {
        return (IOutputQueueResource<TickDataChunk>) getRequiredResource("tick-data", IOutputQueueResource.class);
    }

    @SuppressWarnings("unchecked")
    private IOutputQueueResource<SimulationMetadata> initializeMetadataQueue() {
        return (IOutputQueueResource<SimulationMetadata>) getRequiredResource("metadata-output", IOutputQueueResource.class);
    }

    /**
     * Hands the configured steps of the parallelism to the simulation.
     *
     * @param simulation the simulation to configure
     * @param steps the steps, in any order; without one every tick uses all threads
     */
    private static void applyParallelismScaling(Simulation simulation, List<Settings.ParallelismScaling> steps) {
        simulation.setParallelismScaling(
            steps.stream().mapToInt(step -> step.organisms).toArray(),
            steps.stream().mapToInt(step -> step.maxThreads).toArray());
    }

    private DeltaCodec.Encoder createChunkEncoder(TickData resumeSnapshot) {
        if (resumeSnapshot != null) {
            log.debug("Creating encoder with checkpoint snapshot at tick {}", resumeSnapshot.getTickNumber());
            return DeltaCodec.Encoder.forResume(
                resumeSnapshot, this.runId, this.samplingInterval,
                this.accumulatedDeltaInterval, this.snapshotInterval, this.chunkInterval);
        }
        return new DeltaCodec.Encoder(
            this.runId, this.samplingInterval,
            this.accumulatedDeltaInterval, this.snapshotInterval, this.chunkInterval);
    }

    /**
     * Initializes simulation state from a checkpoint, for a resume or a fork.
     * <p>
     * All simulation-affecting configuration is read from the metadata's resolvedConfigJson
     * to ensure deterministic continuation of the original simulation. A resume takes the
     * latest checkpoint and the recording settings of the original run; a fork takes the
     * checkpoint of the chunk that holds the requested first tick and the recording settings of
     * the current configuration, and is recorded under a new run ID.
     */
    private InitializedState initializeFromCheckpoint(Settings settings) {
        String parentRunId = settings.resume.runId.orElseThrow();
        Settings.Fork forkRequest = settings.resume.fork.orElse(null);
        log.debug("Initializing from checkpoint ({} mode)", forkRequest == null ? "resume" : "fork");

        // Get storage resource (read-only, no write needed since we don't truncate)
        IBatchStorageRead storageRead = (IBatchStorageRead) getRequiredResource("resume-storage", IBatchStorageRead.class);

        try {
            SnapshotLoader snapshotLoader = new SnapshotLoader(storageRead);
            ResumeCheckpoint checkpoint = forkRequest == null
                ? snapshotLoader.loadLatestCheckpoint(parentRunId)
                : snapshotLoader.loadCheckpointContaining(parentRunId, forkRequest.fromTick);
            log.debug("Loaded checkpoint at tick {}, will continue from tick {}",
                checkpoint.getCheckpointTick(), checkpoint.getResumeFromTick());

            // Parse original config from metadata
            SimulationMetadata metadata = checkpoint.metadata();
            BuildRevisionCheck.warnIfWrittenByAnotherBuild(metadata, log);
            Config originalConfig = com.typesafe.config.ConfigFactory.parseString(
                metadata.getResolvedConfigJson());
            // Intervals and estimation parameters must match the original simulation; read them
            // before the restore so that an invalid value fails before the state is rebuilt
            Settings.Recording parentRecording = new Settings.Recording(ConfigReader.named(
                "configuration recorded with run '" + parentRunId + "'", originalConfig, Settings.KEYS));
            Settings.Recording recording = forkRequest == null ? parentRecording : settings.recording;
            ForkOrigin forkOrigin = forkRequest == null ? null
                : forkWindow(parentRunId, forkRequest, checkpoint.getCheckpointTick(), parentRecording, recording);

            // Parallelism is deployment-specific, read from current settings (not checkpoint
            // metadata)
            int parallelism = settings.runtime.parallelism;

            // Restore state using original config
            long seed = metadata.getInitialSeed();
            IRandomProvider randomProvider = new SeededRandomProvider(seed);
            SimulationRestorer.RestoredState restored = SimulationRestorer.restore(checkpoint, randomProvider, parallelism);

            // Convert to internal format (SimulationRestorer already separates by type)
            List<PluginWithConfig> plugins = restored.tickPlugins().stream()
                .map(p -> new PluginWithConfig(p.plugin(), p.config()))
                .toList();

            List<InterceptorWithConfig> interceptors = restored.instructionInterceptors().stream()
                .map(i -> new InterceptorWithConfig(i.interceptor(), i.config()))
                .toList();

            List<DeathHandlerWithConfig> deathHandlersList = restored.deathHandlers().stream()
                .map(d -> new DeathHandlerWithConfig(d.handler(), d.config()))
                .toList();

            List<BirthHandlerWithConfig> birthHandlersList = restored.birthHandlers().stream()
                .map(b -> new BirthHandlerWithConfig(b.handler(), b.config()))
                .toList();

            log.debug("Restored {} organisms from checkpoint", restored.simulation().getOrganisms().size());

            applyParallelismScaling(restored.simulation(), settings.runtime.parallelismScaling);

            // A fork records under its own ID. Its first recorded tick is the checkpoint only
            // when its chunk grid begins there; then the parent's snapshot becomes that tick and
            // must name the fork, as the chunk around it does. Otherwise the fork simulates its
            // way to the first tick of its grid and captures it itself.
            String runId = forkOrigin == null ? parentRunId : RunIds.create();
            TickData encoderSnapshot;
            if (forkOrigin == null) {
                encoderSnapshot = checkpoint.snapshot();
            } else if (forkOrigin.getFirstTick() == checkpoint.getCheckpointTick()) {
                encoderSnapshot = checkpoint.snapshot().toBuilder().setSimulationRunId(runId).build();
            } else {
                encoderSnapshot = null;
            }

            return new InitializedState(
                restored.simulation(),
                randomProvider,
                plugins,
                interceptors,
                deathHandlersList,
                birthHandlersList,
                restored.programArtifacts(),
                runId,
                seed,
                forkOrigin == null ? metadata.getStartTimeMs() : System.currentTimeMillis(),
                checkpoint.getResumeFromTick() - 1,
                recording.samplingInterval,
                recording.accumulatedDeltaInterval,
                recording.snapshotInterval,
                recording.chunkInterval,
                recording.assumptions,
                encoderSnapshot,  // Primes the encoder
                forkOrigin == null ? null : withRecordingSettings(originalConfig, recording),
                forkOrigin
            );
        } catch (IOException e) {
            throw new IllegalArgumentException("Failed to load checkpoint: " + e.getMessage(), e);
        }
    }

    /**
     * Rounds the requested window to the chunk grids of the fork and of the parent.
     * <p>
     * The window begins on the last boundary of the fork's own chunks at or before the requested
     * first tick. That grid starts at the checkpoint, the first tick of the parent's chunk that
     * holds the requested first tick, so the window begins at most one of the fork's chunks after
     * the checkpoint and still falls on a boundary of the parent's chunks. The window ends with
     * the last tick the fork records before the next boundary of the parent's chunks at or beyond
     * the requested last tick. The fork's chunks must divide the parent's for both boundaries to
     * be boundaries of the fork's chunks as well, so a later recording can lay the fork's chunks
     * over the parent's without overlap.
     *
     * @param parentRunId the run the state is taken from
     * @param request the ticks the fork must record
     * @param checkpointTick the first tick of the parent's chunk that holds the requested first tick
     * @param parent the recording settings of the parent run
     * @param fork the recording settings of the fork
     * @return the parent and the rounded window
     * @throws IllegalArgumentException if the fork's chunk length does not divide the parent's
     * @throws IllegalStateException if the window's first tick is not one the fork samples
     */
    private static ForkOrigin forkWindow(String parentRunId, Settings.Fork request, long checkpointTick,
                                         Settings.Recording parent, Settings.Recording fork) {
        long parentTicksPerChunk = parent.ticksPerChunk();
        long forkTicksPerChunk = fork.ticksPerChunk();
        if (parentTicksPerChunk % forkTicksPerChunk != 0) {
            throw new IllegalArgumentException(String.format(
                "A fork's chunks must divide the parent's: the fork records %d ticks per chunk "
                    + "(sampling-interval %d x accumulated-delta-interval %d x snapshot-interval %d x chunk-interval %d), "
                    + "the parent run %s records %d",
                forkTicksPerChunk, fork.samplingInterval, fork.accumulatedDeltaInterval,
                fork.snapshotInterval, fork.chunkInterval, parentRunId, parentTicksPerChunk));
        }
        long firstTick = checkpointTick
            + (request.fromTick - checkpointTick) / forkTicksPerChunk * forkTicksPerChunk;
        if (firstTick % fork.samplingInterval != 0) {
            throw new IllegalStateException(String.format(
                "A fork's first recorded tick must be one it samples: tick %d is not a multiple of "
                    + "sampling-interval %d (checkpoint tick %d, %d ticks per chunk)",
                firstTick, fork.samplingInterval, checkpointTick, forkTicksPerChunk));
        }
        long parentChunks = Math.ceilDiv(request.toTick - checkpointTick + 1, parentTicksPerChunk);
        long boundary = checkpointTick + parentChunks * parentTicksPerChunk;
        return ForkOrigin.newBuilder()
            .setParentRunId(parentRunId)
            .setFirstTick(firstTick)
            .setLastTick(boundary - fork.samplingInterval)
            .build();
    }

    /**
     * Returns the parent's configuration with the recording settings and the memory estimate's
     * assumptions of the fork in place of the parent's, which is what a forked run's metadata
     * carries: the physics, organisms and plugins of the parent, and the sampling under which the
     * fork was recorded.
     */
    private static Config withRecordingSettings(Config parentConfig, Settings.Recording fork) {
        return withAssumptions(parentConfig
            .withValue(Settings.SAMPLING_INTERVAL, ConfigValueFactory.fromAnyRef(fork.samplingInterval))
            .withValue(Settings.ACCUMULATED_DELTA_INTERVAL, ConfigValueFactory.fromAnyRef(fork.accumulatedDeltaInterval))
            .withValue(Settings.SNAPSHOT_INTERVAL, ConfigValueFactory.fromAnyRef(fork.snapshotInterval))
            .withValue(Settings.CHUNK_INTERVAL, ConfigValueFactory.fromAnyRef(fork.chunkInterval)), fork.assumptions);
    }

    /**
     * Returns the given engine settings with the memory estimate's assumptions in place of theirs,
     * as {@link EstimateAssumptions#read} reads them back.
     */
    private static Config withAssumptions(Config settings, EstimateAssumptions assumptions) {
        return settings
            .withValue(EstimateAssumptions.ORGANISM_DENSITY_FACTOR, ConfigValueFactory.fromAnyRef(assumptions.organismDensityFactor()))
            .withValue(EstimateAssumptions.CELL_OCCUPANCY, ConfigValueFactory.fromAnyRef(assumptions.cellOccupancy()))
            .withValue(EstimateAssumptions.CELL_CHANGES_PER_ORGANISM_TICK,
                ConfigValueFactory.fromAnyRef(assumptions.cellChangesPerOrganismTick()))
            .withValue(EstimateAssumptions.AVG_CALL_STACK_DEPTH, ConfigValueFactory.fromAnyRef(assumptions.avgCallStackDepth()))
            .withValue(EstimateAssumptions.AVG_PERSISTENT_STATE_PROCEDURES,
                ConfigValueFactory.fromAnyRef(assumptions.avgPersistentStateProcedures()))
            .withValue(EstimateAssumptions.AVG_DATA_STACK_DEPTH, ConfigValueFactory.fromAnyRef(assumptions.avgDataStackDepth()))
            .withValue(EstimateAssumptions.AVG_LOCATION_STACK_DEPTH, ConfigValueFactory.fromAnyRef(assumptions.avgLocationStackDepth()))
            .withValue(EstimateAssumptions.GENERATION_TICKS, ConfigValueFactory.fromAnyRef(assumptions.generationTicks()))
            .withValue(EstimateAssumptions.MAX_CELLS_PER_ORGANISM, ConfigValueFactory.fromAnyRef(assumptions.maxCellsPerOrganism()));
    }

    /**
     * A program as the configuration asks for it: its path and the preprocessor flags and values
     * of the organism entry, normalised by {@link CompilerOptions}. Two entries with the same
     * variant are compiled once.
     */
    private record ProgramVariant(String programPath, Map<String, FlagSetting> defines, Map<String, String> values) {}

    /**
     * Compiles the programs of the configured organisms, once per distinct program path, flags
     * and values, and returns the artifact of every organism entry. The values bind the main
     * program's {@code .REQUIRE VALUE} of their names.
     *
     * @param organisms       The configured organisms.
     * @param sourceRoots     The source roots every program is compiled with.
     * @param baseDirectory   The directory the compiler resolves a relative source root against.
     * @param envProps        The world the programs are laid out for.
     * @return One artifact per organism entry, in the order of the entries; entries of one
     *         variant share the same artifact instance.
     * @throws IllegalArgumentException if a program cannot be read or compiled.
     */
    static List<ProgramArtifact> compileOrganismPrograms(List<Settings.Organism> organisms,
                                                         List<SourceRoot> sourceRoots,
                                                         Path baseDirectory,
                                                         EnvironmentProperties envProps) {
        Compiler compiler = new Compiler();
        Map<ProgramVariant, ProgramArtifact> artifactsByVariant = new HashMap<>();
        List<ProgramArtifact> organismArtifacts = new ArrayList<>(organisms.size());
        for (Settings.Organism organism : organisms) {
            String programPath = organism.program;
            CompilerOptions compilerOptions = new CompilerOptions(sourceRoots, organism.defines, organism.values, baseDirectory);
            ProgramVariant variant = new ProgramVariant(programPath, compilerOptions.defines(), compilerOptions.values());
            ProgramArtifact artifact = artifactsByVariant.get(variant);
            if (artifact == null) {
                try {
                    artifact = compiler.compile(programPath, envProps, compilerOptions);
                } catch (CompilationException e) {
                    throw new IllegalArgumentException("Failed to compile program: " + programPath, e);
                } catch (IOException e) {
                    throw new IllegalArgumentException("Failed to read program file: " + programPath, e);
                }
                artifactsByVariant.put(variant, artifact);
            }
            organismArtifacts.add(artifact);
        }
        return organismArtifacts;
    }

    /**
     * Initializes a new simulation from configuration.
     *
     * @param settings the settings of the engine
     * @param config the configuration they were read from, which the metadata of the run records
     */
    private InitializedState initializeNewSimulation(Settings settings, Config config) {
        long startTimeMs = System.currentTimeMillis();
        long seed = settings.seed.orElseGet(System::currentTimeMillis);
        Settings.Recording recording = settings.recording;
        EnvironmentProperties envProps = settings.environment.properties;

        List<ProgramArtifact> organismArtifacts = compileOrganismPrograms(settings.organisms,
            settings.compiler.sourceRoots, settings.compiler.baseDirectory, envProps);
        Map<String, ProgramArtifact> compiledPrograms = new HashMap<>();
        organismArtifacts.forEach(artifact -> compiledPrograms.putIfAbsent(artifact.programId(), artifact));

        // Create runtime components
        IRandomProvider randomProvider = new SeededRandomProvider(seed);

        // Initialize all plugins with automatic type detection
        List<PluginWithConfig> tickPluginsList = new ArrayList<>();
        List<InterceptorWithConfig> interceptorsList = new ArrayList<>();
        List<DeathHandlerWithConfig> deathHandlersList = new ArrayList<>();
        List<BirthHandlerWithConfig> birthHandlersList = new ArrayList<>();
        initializePlugins(settings.plugins, randomProvider, tickPluginsList, interceptorsList, deathHandlersList, birthHandlersList);

        ThermodynamicPolicyManager policyManager = new ThermodynamicPolicyManager(settings.runtime.thermodynamics);
        org.evochora.runtime.spi.ILabelMatchingStrategy labelMatchingStrategy =
            LabelMatchingStrategyDefinition.read(settings.runtime.labelMatching).build();

        Environment environment = new Environment(envProps, labelMatchingStrategy);
        Simulation simulation = new Simulation(environment, policyManager, settings.runtime.organism, settings.runtime.parallelism);

        applyParallelismScaling(simulation, settings.runtime.parallelismScaling);
        simulation.setRandomProvider(randomProvider);

        // Register tick plugins with simulation
        for (PluginWithConfig pwc : tickPluginsList) {
            simulation.addTickPlugin(pwc.plugin());
        }

        // Register instruction interceptors with simulation
        for (InterceptorWithConfig iwc : interceptorsList) {
            simulation.addInstructionInterceptor(iwc.interceptor());
        }

        // Register death handlers with simulation
        for (DeathHandlerWithConfig dhc : deathHandlersList) {
            simulation.addDeathHandler(dhc.handler());
        }

        // Register birth handlers with simulation
        for (BirthHandlerWithConfig bhc : birthHandlersList) {
            simulation.addBirthHandler(bhc.handler());
        }

        // Create and place organisms
        for (int index = 0; index < settings.organisms.size(); index++) {
            Settings.Organism configured = settings.organisms.get(index);
            ProgramArtifact artifact = organismArtifacts.get(index);
            int[] startPosition = configured.position.stream().mapToInt(i -> i).toArray();
            Organism organism = Organism.create(simulation, startPosition, configured.initialEnergy);
            organism.setProgramId(artifact.programId());
            simulation.addOrganism(organism);
            placeOrganismCodeAndObjects(simulation, organism, artifact, startPosition);

            // Compute genome hash for initial organism after code placement
            long genomeHash = GenomeHasher.computeGenomeHash(
                simulation.getEnvironment(),
                organism.getId(),
                organism.getInitialPosition(),
                simulation.getGenomeRule()
            );
            organism.setGenomeHash(genomeHash);
            simulation.registerGenomeHash(genomeHash);
        }

        return new InitializedState(
            simulation, randomProvider, tickPluginsList, interceptorsList, deathHandlersList, birthHandlersList, compiledPrograms, RunIds.create(), seed, startTimeMs, -1,
            recording.samplingInterval,
            recording.accumulatedDeltaInterval,
            recording.snapshotInterval,
            recording.chunkInterval,
            recording.assumptions,
            null,  // No resume snapshot for new simulations
            config,
            null
        );
    }

    @Override
    protected void logStarted() {
        EnvironmentProperties envProps = simulation.getEnvironment().getProperties();
        String worldDims = String.join("x", Arrays.stream(envProps.getWorldShape()).mapToObj(String::valueOf).toArray(String[]::new));
        String topology = Topology.of(envProps.isToroidal()).name();
        String pluginNames = tickPlugins.stream()
                .map(p -> p.plugin().getClass().getSimpleName())
                .collect(java.util.stream.Collectors.joining(", "));

        int ticksPerChunk = chunkEncoder.getSamplesPerChunk();
        int parallelism = simulation.getEffectiveParallelism();
        String parallelismStr = parallelism > 1 ? parallelism + " workers" : "sequential";
        if (mode == Mode.FORK) {
            log.info("Simulation forked: run={}, environment=[{}, {}], seed={}, sampling={}, parent={}, checkpointTick={}, window=[{}, {}]",
                    runId, worldDims, topology, seed, samplingInterval,
                    forkOrigin.getParentRunId(), forkCheckpointTick, forkOrigin.getFirstTick(), forkOrigin.getLastTick());
        } else if (mode == Mode.RESUME) {
            log.info("Simulation resumed: run={}, environment=[{}, {}], seed={}, sampling={}, resumeFromTick={}",
                    runId, worldDims, topology, seed, samplingInterval, currentTick.get() + 1);
        } else {
            log.info("Simulation started: run={}, environment=[{}, {}], seed={}, sampling={}",
                    runId, worldDims, topology, seed, samplingInterval);
        }
        log.debug("Simulation configuration: organisms={}, tickPlugins={} ({}), ticksPerChunk={}, parallelism={}",
                simulation.getOrganisms().size(), tickPlugins.size(), pluginNames, ticksPerChunk, parallelismStr);
    }

    @Override
    protected void run() throws InterruptedException {
        // A resume continues a run whose metadata already exists; a new run and a fork announce theirs
        if (mode != Mode.RESUME) {
            try {
                metadataOutput.put(buildMetadataMessage());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                log.debug("Interrupted while sending initial metadata during shutdown");
                throw e; // Let AbstractService handle it as normal shutdown
            }
        } else {
            log.debug("Resume mode: skipping metadata send (already exists for run {})", runId);
        }

        // Check isStopRequested() for graceful shutdown (in addition to state and interrupt)
        try {
            if (mode == Mode.FORK) {
                advanceToFirstRecordedTick();
            }

            while ((getCurrentState() == State.RUNNING || getCurrentState() == State.PAUSED)
                    && !isStopRequested() && !Thread.currentThread().isInterrupted()) {
                checkPause();

                // Per-instruction execution details are only consumed when the tick that is
                // about to run gets sampled afterwards; all other ticks skip the capture.
                simulation.setCaptureExecutionDetails((currentTick.get() + 1) % samplingInterval == 0);
                simulation.tick();
                long tick = currentTick.incrementAndGet();

                if (isStopRequested() || Thread.currentThread().isInterrupted()) break;

                if (tick % samplingInterval == 0) {
                    try {
                        captureSampledTick(tick);
                    } catch (InterruptedException e) {
                        // Shutdown signal received while sending tick data - this is expected
                        log.debug("Interrupted while sending tick data for tick {} during shutdown", tick);
                        throw e; // Re-throw to exit cleanly
                    } catch (Exception e) {
                        if (isStopRequested() || Thread.currentThread().isInterrupted()) {
                            log.debug("Failed to send tick data for tick {} during shutdown", tick);
                            break;
                        }
                        log.warn("Failed to capture or send tick data for tick {}", tick, e);
                        recordError("SEND_ERROR", "Failed to send tick data", String.format("Tick: %d", tick));
                    }
                }

                if (shouldAutoPause(tick)) {
                    boolean endOfFork = forkOrigin != null && tick == forkOrigin.getLastTick();
                    log.info("Simulation auto-paused at tick {} {}", tick,
                            endOfFork ? "at the end of the forked stretch" : "due to pause-ticks configuration");
                    pause();
                    continue;
                }
            }
        } finally {
            simulation.shutdown();
        }

        // Note: No flushPartialChunk() - partial chunks cause duplicate/shifted boundaries on resume.
        // Only complete chunks are persisted; partial data is discarded and regenerated on resume.

        log.debug("Simulation loop finished.");
    }

    /**
     * Simulates a fork from the checkpoint it was restored at up to the tick before the first one
     * it records, without recording anything.
     * <p>
     * The checkpoint lies on a boundary of the parent's chunks, which is at most one of the fork's
     * chunks before the tick the fork's own chunk grid begins on. Those ticks are simulated exactly
     * as the recording loop simulates them, only without capturing; the simulation is deterministic,
     * so the state reached is the state the parent had there. Dead organisms are pruned and birth
     * mutation records are dropped at the ticks a recording would have done so, so that what the
     * first recorded tick holds does not depend on how far back the checkpoint lies. The first
     * recorded tick itself is left to the recording loop, which simulates it with the per-instruction
     * execution details a sampled tick carries and captures it as the first chunk's snapshot.
     * <p>
     * A pause requested during this phase is honoured, and a stop request or an interrupt ends it.
     *
     * @throws InterruptedException if the thread is interrupted while the service is paused
     */
    private void advanceToFirstRecordedTick() throws InterruptedException {
        long firstRecordedTick = forkOrigin.getFirstTick();
        if (currentTick.get() < firstRecordedTick - 1) {
            log.debug("Simulating ticks {} to {} without recording, up to the fork's first recorded tick {}",
                    currentTick.get() + 1, firstRecordedTick - 1, firstRecordedTick);
        }
        while (currentTick.get() < firstRecordedTick - 1
                && (getCurrentState() == State.RUNNING || getCurrentState() == State.PAUSED)
                && !isStopRequested() && !Thread.currentThread().isInterrupted()) {
            checkPause();

            simulation.setCaptureExecutionDetails(false);
            simulation.tick();
            long tick = currentTick.incrementAndGet();

            if (tick % samplingInterval == 0) {
                simulation.pruneDeadOrganisms();
                simulation.clearBirthMutationRecords();
            }
        }
    }

    @Override
    protected void addCustomMetrics(Map<String, Number> metrics) {
        super.addCustomMetrics(metrics);
        
        long now = System.currentTimeMillis();
        long windowMs = metricsWindowSeconds * 1000L;
        if (now - lastMetricTime > windowMs) {
            ticksPerSecond = (double) (currentTick.get() - lastTickCount) * 1000.0 / (now - lastMetricTime);
            lastMetricTime = now;
            lastTickCount = currentTick.get();
        }

        // Take snapshot to avoid ConcurrentModificationException when simulation thread modifies list
        List<Organism> organismsSnapshot = new ArrayList<>(simulation.getOrganisms());

        // Add SimulationEngine-specific metrics
        metrics.put("current_tick", currentTick.get());
        metrics.put("organisms_alive", organismsSnapshot.stream().filter(o -> !o.isDead()).count());
        metrics.put("organisms_total", (long) simulation.getTotalOrganismsCreatedCount());
        metrics.put("messages_sent", messagesSent.get());
        metrics.put("sampling_interval", samplingInterval);
        metrics.put("ticks_per_second", ticksPerSecond);
        // Together with current_tick these tell how far the first chunk, and so the first data, is
        metrics.put("start_tick", startTick);
        metrics.put("ticks_per_chunk", simulationParameters.simulationTicksPerChunk());
    }

    private boolean shouldAutoPause(long tick) {
        for (long pauseTick : pauseTicks) {
            if (pauseTick == tick) {
                return true;
            }
        }
        return false;
    }

    /**
     * Captures the current simulation state for a sampled tick.
     * <p>
     * This method extracts all organism states, plugin states, and RNG state,
     * then passes them to the DeltaCodec.Encoder. If a complete chunk is produced,
     * it is sent to the tick data output queue.
     *
     * @param tick the tick number to capture
     * @return true if a complete chunk was produced and sent, false otherwise
     * @throws InterruptedException if interrupted while sending to queue
     */
    private boolean captureSampledTick(long tick) throws InterruptedException {
        List<OrganismState> organismStates = extractOrganismStates();
        List<PluginState> pluginStates = extractPluginStates();
        ByteString rngState = ByteString.copyFrom(randomProvider.saveState());

        java.util.Optional<TickDataChunk> chunk = chunkEncoder.captureTick(
                tick,
                simulation.getEnvironment(),
                organismStates,
                simulation.getTotalOrganismsCreatedCount(),
                simulation.getTotalUniqueGenomesCount(),
                simulation.getGenomesInDiscoveryOrder(),
                rngState,
                pluginStates);
        estimateAssumptionCheck.check(tick, organismStates, chunkEncoder);

        // Prune dead organisms after they have been serialized for their final appearance
        simulation.pruneDeadOrganisms();
        // The states of this recording are captured by the encoder above, so the birth mutation
        // records they carried are not needed any more. They are dropped here, per recording, and
        // not when the chunk is sent: a chunk is sent only once every few hundred recordings, and
        // records kept until then would reappear in every recording of the chunk.
        simulation.clearBirthMutationRecords();

        if (chunk.isPresent()) {
            tickDataOutput.put(chunk.get());
            messagesSent.incrementAndGet();
            return true;
        }
        return false;
    }

    /**
     * Initializes plugins from configuration with automatic type detection.
     * <p>
     * Each plugin is instantiated and then classified based on which interfaces it implements:
     * <ul>
     *   <li>ITickPlugin - added to tickPlugins list, executed each tick for environment manipulation</li>
     *   <li>IInstructionInterceptor - added to interceptors list, intercepts planned instructions</li>
     * </ul>
     * A plugin can implement multiple interfaces and will be registered in all applicable lists.
     *
     * @param configs the plugin configurations from "plugins" config key
     * @param random the random provider for deterministic plugin behavior
     * @param tickPlugins output list for ITickPlugin instances
     * @param interceptors output list for IInstructionInterceptor instances
     * @param deathHandlers output list for IDeathHandler instances
     * @param birthHandlers output list for IBirthHandler instances
     */
    private void initializePlugins(
            List<? extends Config> configs,
            IRandomProvider random,
            List<PluginWithConfig> tickPlugins,
            List<InterceptorWithConfig> interceptors,
            List<DeathHandlerWithConfig> deathHandlers,
            List<BirthHandlerWithConfig> birthHandlers) {

        for (Config config : configs) {
            try {
                String className = config.getString("class-name");
                Config pluginSettings = config.getConfig("settings");

                Object plugin = Class.forName(className)
                        .getConstructor(IRandomProvider.class, com.typesafe.config.Config.class)
                        .newInstance(random, pluginSettings);

                // A plugin can implement multiple interfaces
                if (plugin instanceof ITickPlugin tickPlugin) {
                    tickPlugins.add(new PluginWithConfig(tickPlugin, pluginSettings));
                }
                if (plugin instanceof IInstructionInterceptor interceptor) {
                    interceptors.add(new InterceptorWithConfig(interceptor, pluginSettings));
                }
                if (plugin instanceof IDeathHandler deathHandler) {
                    deathHandlers.add(new DeathHandlerWithConfig(deathHandler, pluginSettings));
                }
                if (plugin instanceof IBirthHandler birthHandler) {
                    birthHandlers.add(new BirthHandlerWithConfig(birthHandler, pluginSettings));
                }

                // Warn if plugin implements no known interface
                if (!(plugin instanceof ITickPlugin) && !(plugin instanceof IInstructionInterceptor)
                        && !(plugin instanceof IDeathHandler) && !(plugin instanceof IBirthHandler)) {
                    log.warn("Plugin {} does not implement ITickPlugin, IInstructionInterceptor, IDeathHandler, or IBirthHandler", className);
                }
            } catch (ReflectiveOperationException e) {
                throw new IllegalArgumentException(
                    "Failed to instantiate plugin: " + config.getString("class-name"), e);
            }
        }
    }

    /**
     * Builds the metadata message for a new simulation.
     * <p>
     * Only stores data that cannot be derived from config:
     * <ul>
     *   <li>runId, startTimeMs - runtime-generated identifiers</li>
     *   <li>seed - the actual seed used (important when auto-generated)</li>
     *   <li>programs - compiled artifacts with machine code</li>
     *   <li>buildRevision - the sources this build was made from</li>
     *   <li>buildVersion - the release this build was made for, empty for any other build</li>
     *   <li>fork - the parent and window, when this run is a fork</li>
     *   <li>resolvedConfigJson - all other configuration</li>
     * </ul>
     */
    private SimulationMetadata buildMetadataMessage() {
        SimulationMetadata.Builder builder = SimulationMetadata.newBuilder();
        builder.setSimulationRunId(this.runId);
        builder.setStartTimeMs(this.startTimeMs);
        builder.setInitialSeed(this.seed);
        builder.setBuildRevision(BuildInfo.revision());
        builder.setBuildVersion(BuildInfo.version().orElse(""));
        if (this.forkOrigin != null) {
            builder.setFork(this.forkOrigin);
        }

        // Add compiled programs (cannot be derived from config)
        programArtifactsById.values().forEach(artifact ->
            builder.addPrograms(convertProgramArtifact(artifact)));

        // Store complete config - all other values are read from here during resume
        builder.setResolvedConfigJson(recordedConfig.root().render(ConfigRenderOptions.concise()));

        return builder.build();
    }

    /**
     * Extracts organism states for all organisms, including dead organisms awaiting final serialization.
     * Dead organisms are included once with is_dead=true and death_tick set, then pruned from memory.
     * Used by DeltaCodec.Encoder for delta compression.
     */
    private List<OrganismState> extractOrganismStates() {
        return simulation.getOrganisms().stream()
                .map(organismStateSerializer::serialize)
                .toList();
    }
    
    /**
     * Extracts plugin states for all plugins (tick plugins, interceptors, death handlers, and birth handlers).
     * Used by DeltaCodec.Encoder for delta compression.
     * <p>
     * Each plugin instance is serialized exactly once, even if it implements
     * multiple plugin interfaces.
     */
    private List<PluginState> extractPluginStates() {
        // Collect unique plugin instances (a plugin may be in multiple lists if it implements multiple
        // interfaces) in a stable order rather than one that varies between JVM runs. The order is by
        // interface group first — tick plugins, then interceptors, death handlers, birth handlers — and
        // by configuration order within each group. It is therefore not the configuration order itself,
        // and readers must match states by plugin class, not by position.
        Set<ISimulationPlugin> uniquePlugins = new LinkedHashSet<>();
        for (PluginWithConfig p : tickPlugins) {
            uniquePlugins.add(p.plugin());
        }
        for (InterceptorWithConfig i : instructionInterceptors) {
            uniquePlugins.add(i.interceptor());
        }
        for (DeathHandlerWithConfig d : deathHandlers) {
            uniquePlugins.add(d.handler());
        }
        for (BirthHandlerWithConfig b : birthHandlers) {
            uniquePlugins.add(b.handler());
        }

        // Serialize each unique plugin exactly once
        List<PluginState> states = new ArrayList<>();
        for (ISimulationPlugin plugin : uniquePlugins) {
            states.add(PluginState.newBuilder()
                    .setPluginClass(plugin.getClass().getName())
                    .setStateBlob(ByteString.copyFrom(plugin.saveState()))
                    .build());
        }

        return states;
    }

    private static org.evochora.datapipeline.api.contracts.ProgramArtifact convertProgramArtifact(ProgramArtifact artifact) {
        org.evochora.datapipeline.api.contracts.ProgramArtifact.Builder builder =
                org.evochora.datapipeline.api.contracts.ProgramArtifact.newBuilder();

        builder.setProgramId(artifact.programId());
        artifact.sources().forEach(source -> {
            org.evochora.datapipeline.api.contracts.SourceFile.Builder sourceBuilder =
                    org.evochora.datapipeline.api.contracts.SourceFile.newBuilder()
                        .setPlacement(source.placement())
                        .setPath(source.path())
                        .setResolvedPath(source.resolvedPath())
                        .setInstance(source.instance())
                        .addAllLines(source.lines())
                        .addAllLeftOut(source.leftOut().stream().map(SimulationEngine::convertLeftOut).toList())
                        .addAllNotes(source.notes().stream().map(SimulationEngine::convertNote).toList());
            if (source.includedAt() != null) {
                sourceBuilder.setIncludedAt(convertSourceInfo(source.includedAt()));
            }
            builder.addSources(sourceBuilder);
        });
        artifact.expansions().forEach((number, expansion) -> builder.putExpansions(number,
                org.evochora.datapipeline.api.contracts.Expansion.newBuilder()
                        .setCalledAt(convertSourceInfo(expansion.calledAt()))
                        .setDefinedAt(convertSourceInfo(expansion.definedAt()))
                        .setName(expansion.name())
                        .addAllBindings(expansion.bindings().stream().map(binding ->
                                org.evochora.datapipeline.api.contracts.ExpansionBinding.newBuilder()
                                        .setParameter(binding.parameter())
                                        .setArgument(binding.argument())
                                        .build()).toList())
                        .addAllLeftOut(expansion.leftOut().stream().map(SimulationEngine::convertLeftOut).toList())
                        .addAllNotes(expansion.notes().stream().map(SimulationEngine::convertNote).toList())
                        .build()));

        artifact.machineCodeLayout().forEach((pos, instruction) ->
                builder.addMachineCodeLayout(InstructionMapping.newBuilder()
                        .setPosition(convertVector(pos))
                        .setInstruction(instruction)));

        artifact.initialWorldObjects().forEach((pos, molecule) ->
                builder.addInitialWorldObjects(PlacedMoleculeMapping.newBuilder()
                        .setPosition(convertVector(pos))
                        .setMolecule(org.evochora.datapipeline.api.contracts.PlacedMolecule.newBuilder()
                                .setType(molecule.type())
                                .setValue(molecule.value()))));

        artifact.sourceMap().forEach((address, sourceInfo) ->
                builder.addSourceMap(SourceMapEntry.newBuilder()
                        .setLinearAddress(address)
                        .setSourceInfo(convertSourceInfo(sourceInfo))));

        artifact.callSiteBindings().forEach((address, bindingsMap) ->
                builder.addCallSiteBindings(CallSiteBinding.newBuilder()
                        .setLinearAddress(address)
                        .putAllBindings(bindingsMap)));

        artifact.linearAddressToCoord().forEach((address, coord) ->
                builder.addLinearAddressToCoord(LinearAddressToCoord.newBuilder()
                        .setLinearAddress(address)
                        .setCoord(convertVector(coord))));

        builder.putAllRegisterAliasMap(artifact.registerAliasMap());
        builder.putAllConstantValues(artifact.constantValues());

        artifact.procNameToParamNames().forEach((procName, params) -> {
            org.evochora.datapipeline.api.contracts.ParameterNames.Builder paramsBuilder = 
                    org.evochora.datapipeline.api.contracts.ParameterNames.newBuilder();
            for (org.evochora.compiler.api.ParamInfo param : params) {
                // Always explicitly set type, even for default values (0 = PARAM_TYPE_REF),
                // to ensure the field is serialized in JSON output
                org.evochora.datapipeline.api.contracts.ParamInfo.Builder paramBuilder = 
                        org.evochora.datapipeline.api.contracts.ParamInfo.newBuilder()
                        .setName(param.name())
                        .setType(convertParamType(param.type()));
                paramsBuilder.addParams(paramBuilder.build());
            }
            builder.putProcNameToParamNames(procName, paramsBuilder.build());
        });

        artifact.tokenMap().forEach((sourceInfo, tokenInfo) ->
                builder.addTokenMap(TokenMapEntry.newBuilder()
                        .setSourceInfo(convertSourceInfo(sourceInfo))
                        .setTokenInfo(convertTokenInfo(tokenInfo))));

        artifact.tokenLookup().forEach((placement, fileMap) -> fileMap.forEach((fileName, lineMap) ->
                builder.addTokenLookup(FileTokenLookup.newBuilder()
                        .setPlacement(placement)
                        .setFileName(fileName)
                        .addAllLines(lineMap.entrySet().stream().map(lineEntry ->
                                LineTokenLookup.newBuilder()
                                        .setLineNumber(lineEntry.getKey())
                                        .addAllColumns(lineEntry.getValue().entrySet().stream().map(colEntry ->
                                                ColumnTokenLookup.newBuilder()
                                                        .setColumnNumber(colEntry.getKey())
                                                        .addAllTokens(colEntry.getValue().stream().map(SimulationEngine::convertTokenInfo).toList())
                                                        .build()
                                        ).toList())
                                        .build()
                        ).toList()))));

        artifact.sourceLineToInstructions().forEach((placement, fileMap) -> fileMap.forEach((fileName, expansionMap) ->
                expansionMap.forEach((expansion, lineMap) -> {
                    org.evochora.datapipeline.api.contracts.FileSourceLines.Builder fileBuilder =
                            org.evochora.datapipeline.api.contracts.FileSourceLines.newBuilder()
                                    .setPlacement(placement)
                                    .setFileName(fileName)
                                    .setExpansion(expansion);
                    lineMap.forEach((line, instructions) -> {
                        org.evochora.datapipeline.api.contracts.MachineInstructionInfoList.Builder listBuilder =
                                org.evochora.datapipeline.api.contracts.MachineInstructionInfoList.newBuilder();
                        for (org.evochora.compiler.api.MachineInstructionInfo info : instructions) {
                            listBuilder.addInstructions(org.evochora.datapipeline.api.contracts.MachineInstructionInfo.newBuilder()
                                    .setLinearAddress(info.linearAddress())
                                    .setOpcode(info.opcode())
                                    .setOperandsAsString(info.operandsAsString() != null ? info.operandsAsString() : "")
                                    .setSynthetic(info.synthetic())
                                    .build());
                        }
                        fileBuilder.putLines(line, listBuilder.build());
                    });
                    builder.addSourceLineToInstructions(fileBuilder.build());
                })));

        // Label hash value mappings for fuzzy jump display
        builder.putAllLabelValueToName(artifact.labelValueToName());
        builder.putAllLabelNameToValue(artifact.labelNameToValue());

        return builder.build();
    }

    private static org.evochora.datapipeline.api.contracts.LeftOutRegion convertLeftOut(
            org.evochora.compiler.api.SourceFile.LeftOut region) {
        return org.evochora.datapipeline.api.contracts.LeftOutRegion.newBuilder()
                .setExpansion(region.expansion())
                .setDirectiveLine(region.directiveLine())
                .setFrom(region.from())
                .setTo(region.to())
                .build();
    }

    private static org.evochora.datapipeline.api.contracts.SourceNote convertNote(
            org.evochora.compiler.api.SourceFile.Note note) {
        return org.evochora.datapipeline.api.contracts.SourceNote.newBuilder()
                .setExpansion(note.expansion())
                .setLine(note.line())
                .setColumn(note.column())
                .setText(note.text())
                .build();
    }

    private static SourceInfo convertSourceInfo(org.evochora.compiler.api.SourceInfo sourceInfo) {
        return SourceInfo.newBuilder()
                .setFileName(sourceInfo.fileName())
                .setLineNumber(sourceInfo.lineNumber())
                .setColumnNumber(sourceInfo.columnNumber())
                .setPlacement(sourceInfo.placement())
                .setExpansion(sourceInfo.expansion())
                .build();
    }

    private static TokenInfo convertTokenInfo(org.evochora.compiler.api.TokenInfo tokenInfo) {
        TokenInfo.Builder builder = TokenInfo.newBuilder()
                .setTokenText(tokenInfo.tokenText())
                .setTokenType(tokenInfo.tokenType().name())
                .setScope(tokenInfo.scope());
        if (tokenInfo.qualifiedName() != null) {
            builder.setQualifiedName(tokenInfo.qualifiedName());
        }
        return builder.build();
    }

    /**
     * Converts a compiler parameter type to its Protobuf counterpart.
     * <p>
     * The mapping lives here rather than on the compiler type: the wire format belongs to this
     * pipeline, and a language concept has no business knowing how its observer stores it.
     *
     * @param type the compiler parameter type
     * @return the corresponding Protobuf parameter type
     */
    private static org.evochora.datapipeline.api.contracts.ParamType convertParamType(
            org.evochora.compiler.api.ParamType type) {
        return switch (type) {
            case REF -> org.evochora.datapipeline.api.contracts.ParamType.PARAM_TYPE_REF;
            case VAL -> org.evochora.datapipeline.api.contracts.ParamType.PARAM_TYPE_VAL;
            case LREF -> org.evochora.datapipeline.api.contracts.ParamType.PARAM_TYPE_LREF;
            case LVAL -> org.evochora.datapipeline.api.contracts.ParamType.PARAM_TYPE_LVAL;
        };
    }

    private static Vector convertVector(int[] components) {
        Vector.Builder builder = Vector.newBuilder();
        if (components != null) Arrays.stream(components).forEach(builder::addComponents);
        return builder.build();
    }

    /**
     * Writes an initial organism's code and placed molecules into the world. A cell that would lie
     * outside a bounded world, or that already holds something other than an unowned CODE:0, is a
     * configuration error: the organism would start with part of its program missing or would
     * destroy a cell placed before it, including its own after wrapping around a toroidal world.
     */
    private void placeOrganismCodeAndObjects(Simulation sim, Organism organism, ProgramArtifact artifact, int[] startPosition) {
        // ProgramArtifact guarantees deterministic iteration order (sorted by coordinate in Emitter)
        for (Map.Entry<int[], Integer> entry : artifact.machineCodeLayout().entrySet()) {
            placeCell(sim.getEnvironment(), organism, startPosition, entry.getKey(),
                    org.evochora.runtime.model.Molecule.fromInt(entry.getValue()));
        }

        for (Map.Entry<int[], org.evochora.compiler.api.PlacedMolecule> entry : artifact.initialWorldObjects().entrySet()) {
            org.evochora.compiler.api.PlacedMolecule pm = entry.getValue();
            placeCell(sim.getEnvironment(), organism, startPosition, entry.getKey(),
                    new org.evochora.runtime.model.Molecule(pm.type(), pm.value()));
        }
    }

    private static void placeCell(Environment environment, Organism organism, int[] startPosition,
                                  int[] relativePos, org.evochora.runtime.model.Molecule molecule) {
        int[] absolutePos = new int[startPosition.length];
        for (int i = 0; i < startPosition.length; i++) {
            absolutePos[i] = startPosition[i] + relativePos[i];
        }

        EnvironmentProperties props = environment.getProperties();
        if (!props.isToroidal() && !insideShape(absolutePos, props.getWorldShape())) {
            throw new IllegalArgumentException(String.format(
                "Organism placement outside the world: organism %d at %s places a cell at %s, outside the bounded world of shape %s",
                organism.getId(), Arrays.toString(startPosition), Arrays.toString(absolutePos),
                Arrays.toString(props.getWorldShape())));
        }

        int existingOwner = environment.getOwnerId(absolutePos);
        org.evochora.runtime.model.Molecule existing = environment.getMolecule(absolutePos);
        if (!existing.isEmpty() || existingOwner != 0) {
            throw new IllegalArgumentException(String.format(
                "Organism placement overlap: organism %d at %s places a cell at %s, which already holds %s owned by organism %d",
                organism.getId(), Arrays.toString(startPosition), Arrays.toString(absolutePos),
                existing, existingOwner));
        }

        // CODE:0 always has owner 0, because it is the empty cell
        int ownerId = (molecule.type() == org.evochora.runtime.Config.TYPE_CODE && molecule.toScalarValue() == 0) ? 0 : organism.getId();
        environment.setMolecule(molecule, ownerId, absolutePos);
    }

    private static boolean insideShape(int[] coord, int[] shape) {
        for (int i = 0; i < coord.length; i++) {
            if (coord[i] < 0 || coord[i] >= shape[i]) {
                return false;
            }
        }
        return true;
    }
    
    /** Heap bytes of a living organism's object, its fields and its registers. */
    private static final int LIVING_ORGANISM_BYTES = 2_150;
    /** Heap bytes of one data stack entry, a boxed scalar. */
    private static final int LIVING_DATA_STACK_ENTRY_BYTES = 16;
    /** Heap bytes of one location stack entry, a coordinate array. */
    private static final int LIVING_LOCATION_STACK_ENTRY_BYTES = 28;
    /** Heap bytes of one call frame with the registers it saved. */
    private static final int LIVING_CALL_FRAME_BYTES = 800;
    /** Heap bytes of one procedure's persistent registers with their map entry. */
    private static final int LIVING_PERSISTENT_ENTRY_BYTES = 300;

    /**
     * Returns the heap bytes of one living organism: its object with fields and registers, the
     * arrays its stacks allocate for their full depth, and the entries, call frames and persistent
     * registers the estimate assumes on average.
     */
    private static long livingOrganismBytes(EstimateAssumptions assumptions, ObjectLayout layout) {
        // Each stack allocates its array for the most entries it may hold, and one slot more
        long stackSlots = (long) org.evochora.runtime.Config.STACK_MAX_DEPTH
            + org.evochora.runtime.Config.LOCATION_STACK_MAX_DEPTH
            + org.evochora.runtime.Config.CALL_STACK_MAX_DEPTH + 3;
        double bytes = LIVING_ORGANISM_BYTES
            + stackSlots * layout.referenceBytes()
            + assumptions.avgDataStackDepth() * LIVING_DATA_STACK_ENTRY_BYTES
            + assumptions.avgLocationStackDepth() * LIVING_LOCATION_STACK_ENTRY_BYTES
            + assumptions.avgCallStackDepth() * LIVING_CALL_FRAME_BYTES
            + assumptions.avgPersistentStateProcedures() * LIVING_PERSISTENT_ENTRY_BYTES;
        return (long) Math.ceil(bytes);
    }

    // ==================== ISimulationSource ====================

    /** {@inheritDoc} */
    @Override
    public String getRunId() {
        return runId;
    }

    /** {@inheritDoc} */
    @Override
    public SimulationParameters getMemoryEstimationParameters() {
        return simulationParameters;
    }

    // ==================== IMemoryEstimatable ====================
    
    /**
     * {@inheritDoc}
     * <p>
     * Estimates memory for the SimulationEngine which holds the entire
     * environment and all organisms in RAM, plus the Encoder state.
     * <p>
     * <strong>Major components:</strong>
     * <ul>
     *   <li>Environment cells array: totalCells × 8 bytes (int molecule + int ownerId)</li>
     *   <li>Environment tracking: three bit sets over the world, the owner index and the
     *       flat-index order keys over the occupied cells</li>
     *   <li>Organisms: maxOrganisms × the bytes of a living organism (registers, stacks with the
     *       depths the estimate assumes on average)</li>
     *   <li>Compiled programs: cached ProgramArtifacts</li>
     *   <li>Encoder: current snapshot + accumulated deltas + the column lists of a capture</li>
     * </ul>
     * <p>
     * This is typically the largest memory consumer in the pipeline.
     */
    @Override
    public List<MemoryEstimate> estimateWorstCaseMemory(SimulationParameters params) {
        List<MemoryEstimate> estimates = new ArrayList<>();
        
        // 1. Environment core arrays - grid[] + ownerGrid[] = 8 bytes per cell of the world,
        //    independent of occupancy
        long coreArrayBytes = (long) params.totalCells() * 8;
        estimates.add(new MemoryEstimate(
            serviceName + " (Environment arrays)",
            coreArrayBytes,
            String.format("%d cells x 8 bytes (grid + ownerGrid)", params.totalCells()),
            MemoryEstimate.Category.SERVICE_BATCH
        ));
        
        // 2. Environment tracking structures
        // occupiedIndices, changedSinceLastSample, changedSinceLastSnapshot: one BitSet each,
        //   totalCells / 8 bytes, independent of occupancy.
        // cellsByOwner: Int2ObjectOpenHashMap<IntOpenHashSet>, one int entry per owned cell, so
        //   bounded by the occupied cells. An open-addressing int set with load factor 0.75 and
        //   power-of-two capacity holds between 1.33 and 2.67 key slots per entry (4 bytes each);
        //   12 bytes per cell covers the worst case. Each set additionally costs a fixed object,
        //   array header and map slot (~100 bytes).
        // flat-index order: one 8-byte key and one 4-byte owner per cell handed out in flat-index
        //   order, retained at the size of the largest batch, which is every occupied cell at a
        //   snapshot. The buffers grow by doubling and never shrink, so their capacity reaches up
        //   to twice that batch: 24 bytes per occupied cell is the bound.
        // owned-cell visit: one 4-byte index and one 8-byte key per cell of the largest organism
        //   ever visited, also grown by doubling, so up to 24 bytes per cell of the largest
        //   organism the estimate assumes (the memory-estimate.max-cells-per-organism setting).
        long bitSetBytes = (params.totalCells() + 7) / 8;
        long cellsByOwnerBytes = params.occupiedCells() * 12L + (long) params.maxOrganisms() * 100;
        long flatIndexOrderBytes = params.occupiedCells() * 24L;
        int maxCellsPerOrganism = params.assumptions().maxCellsPerOrganism();
        long ownedVisitBytes = maxCellsPerOrganism * 24L;
        long trackingBytes = 3 * bitSetBytes + cellsByOwnerBytes + flatIndexOrderBytes + ownedVisitBytes;
        estimates.add(new MemoryEstimate(
            serviceName + " (Environment tracking)",
            trackingBytes,
            String.format("3 BitSets (%d cells) + cellsByOwner (%d occupied cells x 12 bytes + %d orgs x 100 bytes) + flat-index order buffers (%d occupied cells x 24 bytes, doubling capacity) + owned-cell visit buffers (%d cells per organism x 24 bytes)",
                params.totalCells(), params.occupiedCells(), params.maxOrganisms(), params.occupiedCells(), maxCellsPerOrganism),
            MemoryEstimate.Category.SERVICE_BATCH
        ));
        
        // 3. Label index. How much a label costs is the label matching strategy's knowledge; how
        //    many labels a world holds is assumed here.
        long labels = (long) Math.ceil(params.totalCells() * LABEL_SHARE_OF_CELLS);
        long labelIndexBytes = simulation.getEnvironment().getLabelIndex().getStrategy().estimateMemoryBytes(labels);
        estimates.add(new MemoryEstimate(
            serviceName + " (Label index)",
            labelIndexBytes,
            String.format("%d labels (%.0f%% of %d cells) as the label matching strategy holds them",
                labels, LABEL_SHARE_OF_CELLS * 100, params.totalCells()),
            MemoryEstimate.Category.SERVICE_BATCH
        ));

        // 4. Living organisms, with the stack depths the estimate assumes on average
        EstimateAssumptions assumptions = params.assumptions();
        long bytesPerOrganism = livingOrganismBytes(assumptions, params.objectLayout());
        long organismsBytes = (long) params.maxOrganisms() * bytesPerOrganism;
        estimates.add(new MemoryEstimate(
            serviceName + " (Organisms)",
            organismsBytes,
            String.format(Locale.ROOT, "%d max organisms x %s (registers, stack capacities, %s call frames, %s persistent entries,"
                    + " %s data and %s location stack entries on average)",
                params.maxOrganisms(), SimulationParameters.formatBytes(bytesPerOrganism),
                assumptions.avgCallStackDepth(), assumptions.avgPersistentStateProcedures(),
                assumptions.avgDataStackDepth(), assumptions.avgLocationStackDepth()),
            MemoryEstimate.Category.SERVICE_BATCH
        ));
        
        // 4b. Birth mutation records waiting for the next recording
        // A record is held from the birth that produced it until the next recording has captured
        // it. 500 bytes stands for one median duplication - about 17 cells with their flat
        // index and their molecule before and after, the two names and the list objects around
        // them - on every organism the window could hold.
        // The absolute bound is far higher and is deliberately not declared: an event may span a
        // whole scan line of the world's width, which for a 7680-wide world is about 90 KB for a
        // single organism. Declaring that would mean assuming every organism of a window duplicates
        // a full scan line, which needs an empty line of that length and a birth rate equal to the
        // population.
        long mutationRecordBytes = (long) params.maxOrganisms() * 500;
        estimates.add(new MemoryEstimate(
            serviceName + " (Birth mutation records)",
            mutationRecordBytes,
            String.format("%d max organisms x ~500 bytes (one median duplication per organism born in the window)",
                params.maxOrganisms()),
            MemoryEstimate.Category.SERVICE_BATCH
        ));

        // 5. Compiled programs cache - estimate ~100KB per unique program
        long compiledProgramsBytes = (long) programArtifactsById.size() * 100 * 1024;
        if (compiledProgramsBytes > 0) {
            estimates.add(new MemoryEstimate(
                serviceName + " (Compiled Programs)",
                compiledProgramsBytes,
                String.format("%d programs x ~100 KB", programArtifactsById.size()),
                MemoryEstimate.Category.SERVICE_BATCH
            ));
        }
        
        // 6. Encoder state for delta compression
        // - the chunk in progress: its snapshot and every delta up to the last one
        // - cell columns builder: while a snapshot is captured, three int lists with one entry
        //   per occupied cell (12 bytes per cell) exist next to the message built from them
        // Checked arithmetic throughout: a chunk long enough to overflow a long must fail the
        // estimate rather than understate it
        int maxDeltas = params.samplesPerChunk() - 1;
        long columnListBytes = params.occupiedCells() * 12L;
        long chunkBuilderBytes = Math.addExact(params.estimateBytesPerChunk(), columnListBytes);

        estimates.add(new MemoryEstimate(
            serviceName + " (Encoder)",
            chunkBuilderBytes,
            String.format("1 snapshot + %d deltas + column lists (%d occupied cells x 12 bytes), %d samples/chunk (%d ticks)",
                maxDeltas, params.occupiedCells(), params.samplesPerChunk(), params.simulationTicksPerChunk()),
            MemoryEstimate.Category.SERVICE_BATCH
        ));
        
        return estimates;
    }
}