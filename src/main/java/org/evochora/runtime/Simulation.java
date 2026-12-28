package org.evochora.runtime;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

import org.evochora.runtime.internal.services.ExecutionContext;
import org.evochora.runtime.isa.IEnvironmentModifyingInstruction;
import org.evochora.runtime.isa.Instruction;
import org.evochora.runtime.label.LabelRewrite;
import org.evochora.runtime.model.Environment;
import org.evochora.runtime.model.Molecule;
import org.evochora.runtime.model.Organism;
import org.evochora.runtime.model.OrganismRandom;
import org.evochora.runtime.model.SplitMix64;
import org.evochora.runtime.model.ValueBounds;
import org.evochora.runtime.model.GenomeHasher;
import org.evochora.runtime.model.GenomeRule;
import org.evochora.runtime.spi.DeathContext;
import org.evochora.runtime.spi.IBirthHandler;
import org.evochora.runtime.spi.IDeathHandler;
import org.evochora.runtime.spi.IInstructionInterceptor;
import org.evochora.runtime.spi.InterceptionContext;
import org.evochora.runtime.spi.IRandomProvider;
import org.evochora.runtime.spi.ISimulationPlugin;
import org.evochora.runtime.spi.ITickPlugin;
import org.evochora.runtime.spi.MutationWriter;
import org.evochora.runtime.thermodynamics.ThermodynamicPolicyManager;
import org.evochora.util.ConfigReader;

import com.typesafe.config.Config;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongCollection;
import it.unimi.dsi.fastutil.longs.LongList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;

/**
 * Manages the core simulation loop, including organism lifecycle, instruction execution,
 * and environment interaction. It orchestrates the simulation tick by tick, handling
 * instruction planning, conflict resolution, and execution.
 * <p>
 * A tick has snapshot semantics: all organisms act simultaneously against the environment as it
 * was at the start of the tick, and environment writes take effect afterwards in organism order.
 * The number of threads used for a tick changes only its speed, never its result.
 */
public class Simulation {

    /** What the messages call the block the settings are read from. */
    private static final String OWNER = "organism";

    /**
     * The settings of the simulation, read from the block {@code organism}: the limits and costs of every
     * organism, and what counts as its genome. Every setting is required.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    private static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
        private static final String MAX_ENERGY = KEYS.add("max-energy");
        private static final String MAX_ENTROPY = KEYS.add("max-entropy");
        private static final String MAX_SKIPS = KEYS.add("max-skips");
        private static final String ERROR_PENALTY = KEYS.add("error-penalty");
        private static final String GENOME_EXCLUDE = KEYS.add("genome-exclude");

        /** The most energy an organism holds, 1 to the largest value a molecule holds. */
        private final int maxEnergy;

        /** The most entropy an organism holds and still lives, 0 to the largest value a molecule holds. */
        private final int maxEntropy;

        /** The most cells an organism skips on its way to the next instruction, at least 0. */
        private final int maxSkips;

        /** The energy a failed instruction costs, within the range of a molecule's value; negative for a gain. */
        private final int errorPenalty;

        /** Which of an organism's molecules the genome hash leaves out. */
        private final GenomeRule genomeRule;

        /**
         * Reads the settings.
         *
         * @param reader the reader of the block
         * @throws org.evochora.util.InvalidConfigurationException
         *         if a setting is missing, of the wrong type or out of its range, or if an entry of
         *         {@code genome-exclude} names neither a molecule type nor a molecule; the message names the
         *         setting
         */
        private Settings(ConfigReader reader) {
            maxEnergy = reader.requiredInt(MAX_ENERGY, 1, ValueBounds.MAX_VALUE);
            maxEntropy = reader.requiredInt(MAX_ENTROPY, 0, ValueBounds.MAX_VALUE);
            maxSkips = reader.requiredInt(MAX_SKIPS, 0);
            errorPenalty = reader.requiredInt(ERROR_PENALTY, ValueBounds.MIN_VALUE, ValueBounds.MAX_VALUE);
            List<String> excluded = reader.requiredStringList(GENOME_EXCLUDE);
            try {
                genomeRule = new GenomeRule(excluded);
            } catch (Molecule.ParseException e) {
                throw reader.invalid(GENOME_EXCLUDE, "names '" + e.text() + "', " + e.reason());
            }
        }
    }

    private final Environment environment;
    private final ThermodynamicPolicyManager policyManager;
    private final int maxEnergy;
    private final int maxEntropy;
    private final int maxSkips;
    /** The energy a failed instruction costs; the virtual machine takes it from here when it is built. */
    final int errorPenalty;
    private final GenomeRule genomeRule;
    private final VirtualMachine vm;
    private final List<Organism> organisms;
    private long currentTick = 0L;
    private final List<Organism> newOrganismsThisTick = new ArrayList<>();
    /**
     * The newborns whose birth records, mutations and label mask, have not been written out yet.
     * Holding them separately keeps {@link #clearBirthRecords()} proportional to the number of
     * these newborns rather than to the population.
     */
    private final List<Organism> newbornsWithBirthRecords = new ArrayList<>();
    /** Every plugin once, with its name, in the order the plugins were added. */
    private final List<NamedPlugin> plugins = new ArrayList<>();
    private final List<ITickPlugin> tickPlugins = new ArrayList<>();
    private final List<IInstructionInterceptor> instructionInterceptors = new ArrayList<>();
    private final List<IDeathHandler> deathHandlers = new ArrayList<>();
    private final List<NamedBirthHandler> birthHandlers = new ArrayList<>();

    /** Moves every newborn into the label namespace the label matching strategy chooses for it. */
    private final LabelRewrite labelRewrite = new LabelRewrite();
    private final InterceptionContext interceptContext = new InterceptionContext();  // Used when the calling thread runs wave 1 alone
    private final InterceptionContext[] parallelInterceptContexts;  // Used by the worker pool, one per thread

    /**
     * Execution contexts, one per thread of the parallel wave; index 0 also serves the sequential
     * wave and wave 2, both of which run on the calling thread. Reused across instructions, which
     * is safe because the virtual machine resets one before every execution - see
     * {@link ExecutionContext} for why a value surviving that boundary would break reproducibility.
     */
    private final ExecutionContext[] executionContexts;
    private final DeathContext deathContext = new DeathContext();  // Main thread only, reused across ticks
    private final MutationWriter mutationWriter;  // Main thread only, reused across births
    private final TickWorkerPool workerPool;
    private final int effectiveParallelism;
    private int[] scalingOrganisms = {};
    private int[] scalingMaxThreads = {};
    private int nextOrganismId = 1;
    private int organismsSinceYield = 0;

    /**
     * When set, the virtual machine collects each executed instruction's pre-execution
     * register values into its execution record. Only this map hangs on the flag — the
     * record itself (opcode, raw arguments, energy cost, entropy delta) is kept on every
     * tick. The map exists solely for observers of sampled ticks (state serialization
     * reads it, nothing else does); on every other tick it would cost a map of boxed
     * register values per instruction for nothing. Defaults to on, so callers that never
     * sample keep the full annotation.
     */
    private boolean captureExecutionDetails = true;
    private final LongOpenHashSet allGenomesEverSeen = new LongOpenHashSet();
    /**
     * The hashes of {@link #allGenomesEverSeen} in the order they were first seen. A snapshot writes
     * them in this order, which unlike the iteration order of the set does not depend on how the set
     * was filled, so a run resumed from the snapshot writes the same order again.
     */
    private final LongArrayList genomesInDiscoveryOrder = new LongArrayList();
    private IRandomProvider randomProvider;

    /** The run's seed, taken from the random provider when it is installed. */
    private long seed;

    /**
     * Seed of the current tick, derived from the run seed and the tick number at the start of
     * every tick. Organisms fold it with their ID into the seed of their own random stream
     * ({@link OrganismRandom#beginTick(long)}), so that every organism's randomness is a pure
     * function of seed, tick and ID.
     */
    private long tickSeed;

    /**
     * Constructs a new Simulation instance.
     *
     * @param environment The simulation environment.
     * @param policyManager The manager for thermodynamic policies.
     * @param organismConfig The block {@code organism}, with the limits and costs of every organism.
     * @param parallelism Thread parallelism for the Plan and Execute phases.
     *                    0 = auto ({@code max(1, availableProcessors - 2)}),
     *                    1 = single-threaded (sequential code path, useful for debugging),
     *                    N &gt; 1 = exactly N threads via {@link TickWorkerPool}.
     *                    Determinism is guaranteed in every mode.
     * @throws IllegalArgumentException if {@code parallelism} is negative
     * @throws org.evochora.util.InvalidConfigurationException
     *         if a setting of the organisms is missing, unknown or refused as {@link Settings}
     *         describes; the message names the setting
     */
    public Simulation(Environment environment, ThermodynamicPolicyManager policyManager, Config organismConfig, int parallelism) {
        this(environment, policyManager, new Settings(ConfigReader.named(OWNER, organismConfig, Settings.KEYS)), parallelism);
    }

    private Simulation(Environment environment, ThermodynamicPolicyManager policyManager, Settings settings, int parallelism) {
        this.environment = environment;
        this.mutationWriter = new MutationWriter(environment);
        this.policyManager = policyManager;
        this.maxEnergy = settings.maxEnergy;
        this.maxEntropy = settings.maxEntropy;
        this.maxSkips = settings.maxSkips;
        this.errorPenalty = settings.errorPenalty;
        this.genomeRule = settings.genomeRule;
        this.organisms = new ArrayList<>();
        this.vm = new VirtualMachine(this);
        this.effectiveParallelism = resolveParallelism(parallelism);
        this.workerPool = (effectiveParallelism > 1) ? new TickWorkerPool(effectiveParallelism) : null;
        this.executionContexts = new ExecutionContext[effectiveParallelism];
        for (int i = 0; i < effectiveParallelism; i++) {
            this.executionContexts[i] = new ExecutionContext(environment);
        }
        if (workerPool != null) {
            this.parallelInterceptContexts = new InterceptionContext[effectiveParallelism];
            for (int i = 0; i < effectiveParallelism; i++) {
                parallelInterceptContexts[i] = new InterceptionContext();
            }
        } else {
            this.parallelInterceptContexts = null;
        }
    }

    /**
     * Creates a Simulation instance for resuming from a previously saved checkpoint.
     * <p>
     * This factory method creates a Simulation pre-initialized with state from a checkpoint,
     * allowing the simulation to continue from where it was interrupted. Organisms must be
     * added after construction via {@link #addOrganism(Organism)}.
     * <p>
     * Note: The random provider and the plugins must be set separately after calling this method.
     *
     * @param environment Pre-populated environment with restored cell state
     * @param currentTick The tick number to resume from
     * @param totalOrganismsCreated Total number of organisms created in the original run
     *                              (used to calculate next organism ID)
     * @param genomesInDiscoveryOrder All genome hashes ever observed, in the order they were first
     *                                observed (for cumulative tracking). May be {@code null} or empty
     *                                for new simulations.
     * @param policyManager Thermodynamic policy manager (from Metadata config)
     * @param organismConfig The block {@code organism} (from Metadata config)
     * @param parallelism Thread parallelism for the Plan phase (see constructor for semantics)
     * @return Simulation ready for organism addition and resumption
     * @throws org.evochora.util.InvalidConfigurationException if the constructor refuses the block {@code organism}
     */
    public static Simulation forResume(
            Environment environment,
            long currentTick,
            long totalOrganismsCreated,
            LongCollection genomesInDiscoveryOrder,
            ThermodynamicPolicyManager policyManager,
            Config organismConfig,
            int parallelism) {

        Simulation sim = new Simulation(environment, policyManager, organismConfig, parallelism);
        sim.currentTick = currentTick;
        sim.nextOrganismId = (int) totalOrganismsCreated + 1;
        if (genomesInDiscoveryOrder != null) {
            genomesInDiscoveryOrder.forEach(sim::registerGenomeHash);
        }
        return sim;
    }

    /**
     * Returns the manager that decides the energy cost and entropy change of every executed
     * instruction. It is the instance handed to the constructor and is never replaced, so the
     * thermodynamic rules of a run are fixed when the simulation is created.
     *
     * @return the policy manager of this simulation
     */
    public ThermodynamicPolicyManager getPolicyManager() {
        return policyManager;
    }

    /**
     * Returns the most energy an organism of this simulation holds.
     *
     * @return the setting {@code max-energy}
     */
    public int getMaxEnergy() {
        return maxEnergy;
    }

    /**
     * Returns the entropy an organism of this simulation may reach but not pass.
     *
     * @return the setting {@code max-entropy}
     */
    public int getMaxEntropy() {
        return maxEntropy;
    }

    /**
     * Returns the most cells an organism of this simulation skips on its way to the next instruction.
     *
     * @return the setting {@code max-skips}
     */
    public int getMaxSkips() {
        return maxSkips;
    }

    /**
     * Returns the rule deciding which of an organism's molecules the genome hash leaves out. It is
     * built once from the {@code genome-exclude} key of the organism configuration, so that every
     * genome hash of a run — the initial organisms as well as every newborn — is taken under the
     * same rule.
     *
     * @return the genome rule of this simulation
     */
    public GenomeRule getGenomeRule() {
        return genomeRule;
    }

    /**
     * Adds a new organism to the simulation.
     * @param organism The organism to add.
     */
    public void addOrganism(Organism organism) {
        this.organisms.add(organism);
    }

    /**
     * Sets the random number provider for the simulation. The provider's seed also becomes the
     * run seed from which every organism's randomness is derived; a simulation cannot tick
     * without one.
     * @param provider The random provider to use; must not be null.
     */
    public void setRandomProvider(IRandomProvider provider) {
        this.randomProvider = Objects.requireNonNull(provider, "random provider");
        this.seed = provider.seed();
    }

    /**
     * Gets the seed of the current tick.
     * <p>
     * It is computed once at the start of {@link #tick()} and is constant while the tick runs, so
     * worker threads may read it freely during the parallel wave.
     *
     * @return The seed of the current tick.
     */
    public long getTickSeed() {
        return this.tickSeed;
    }

    /**
     * Chooses whether the next ticks collect each instruction's pre-execution register
     * values into its execution record. The record itself (opcode, raw arguments, costs)
     * is kept regardless of this flag. Samplers enable this for the tick they are about
     * to capture and disable it otherwise.
     * <p>
     * Must be called between ticks, never while a tick runs: the flag is read from
     * every thread of the parallel wave. It is deliberately not volatile — visibility
     * comes from the happens-before edge of handing the tick's work to the worker pool,
     * the same pattern the class's other plain mutable fields rely on.
     *
     * @param capture whether execution records carry pre-execution register values
     */
    public void setCaptureExecutionDetails(boolean capture) {
        this.captureExecutionDetails = capture;
    }

    /**
     * Reports whether execution records currently carry pre-execution register values.
     *
     * @return {@code true} when register values are collected
     */
    boolean isCaptureExecutionDetails() {
        return this.captureExecutionDetails;
    }

    /**
     * A plugin of a simulation with the name the simulation knows it by.
     *
     * @param name the name of the plugin; no two plugins of a simulation share one
     * @param plugin the plugin
     */
    public record NamedPlugin(String name, ISimulationPlugin plugin) {
    }

    /** A birth handler with the name of its plugin, under which its mutations are recorded. */
    private record NamedBirthHandler(String name, IBirthHandler handler) {
    }

    /**
     * Adds a plugin to the simulation, which calls it at every point of a tick whose interface it
     * implements. At each point the plugins are called in the order they were added:
     * <ul>
     *   <li>an {@link ITickPlugin} at the beginning of each tick,</li>
     *   <li>an {@link IInstructionInterceptor} during the Plan phase, after operand resolution but
     *       before conflict resolution,</li>
     *   <li>an {@link IDeathHandler} when an organism dies, before ownership is cleared,</li>
     *   <li>an {@link IBirthHandler} once per newborn organism, in the synchronous post-Execute phase
     *       before genome hash computation.</li>
     * </ul>
     *
     * @param name the name of the plugin, by which a fault names it and its state and its mutations are
     *             recorded
     * @param plugin the plugin to add
     * @throws IllegalArgumentException if the simulation has a plugin of that name
     */
    public void addPlugin(String name, ISimulationPlugin plugin) {
        for (NamedPlugin added : plugins) {
            if (added.name().equals(name)) {
                throw new IllegalArgumentException("The simulation has a plugin '" + name + "' already");
            }
        }
        plugins.add(new NamedPlugin(name, plugin));
        if (plugin instanceof ITickPlugin tickPlugin) {
            tickPlugins.add(tickPlugin);
        }
        if (plugin instanceof IInstructionInterceptor interceptor) {
            instructionInterceptors.add(interceptor);
        }
        if (plugin instanceof IDeathHandler deathHandler) {
            deathHandlers.add(deathHandler);
        }
        if (plugin instanceof IBirthHandler birthHandler) {
            birthHandlers.add(new NamedBirthHandler(name, birthHandler));
        }
    }

    /**
     * Returns the plugins of the simulation with their names.
     *
     * @return an unmodifiable view of the plugins, each once, in the order they were added
     */
    public List<NamedPlugin> getPlugins() {
        return Collections.unmodifiableList(plugins);
    }

    /** Creates the fault for a plugin that threw, whose name is looked up only here. */
    private SimulationFault faultInPlugin(ISimulationPlugin plugin, Organism organism, RuntimeException cause) {
        String name = plugins.stream().filter(added -> added.plugin() == plugin).findFirst().orElseThrow().name();
        return SimulationFault.inPlugin(currentTick, name, organism, cause);
    }

    /**
     * Drops the birth records, mutations and label mask, of every organism that still carries them.
     * <p>
     * A record is written out with the organism's state and is not needed afterwards. The
     * simulation keeps the organisms that carry one in a list of their own, so this costs the
     * number of pending records and not the size of the population.
     * <p>
     * Called by whoever recorded the states, once the recording has captured them.
     */
    public void clearBirthRecords() {
        for (Organism organism : newbornsWithBirthRecords) {
            organism.clearBirthRecords();
        }
        newbornsWithBirthRecords.clear();
    }

    /**
     * Returns the next available unique ID for an organism.
     * @return A unique organism ID.
     */
    public int getNextOrganismId() {
        return nextOrganismId++;
    }

    /**
     * Returns the total number of organisms created so far.
     * This corresponds to the highest ID assigned.
     * @return Total organisms created.
     */
    public int getTotalOrganismsCreatedCount() {
        return nextOrganismId - 1;
    }

    /**
     * Registers a genome hash as having been observed in this simulation.
     * Called from SimulationEngine (initial placement) and the post-Execute birth phase in tick().
     *
     * @param hash The genome hash to register. Zero hashes are ignored.
     */
    public void registerGenomeHash(long hash) {
        if (hash != 0L && allGenomesEverSeen.add(hash)) {
            genomesInDiscoveryOrder.add(hash);
        }
    }

    /**
     * Returns the total count of unique genomes ever observed in this simulation.
     *
     * @return The count of unique genome hashes.
     */
    public int getTotalUniqueGenomesCount() {
        return allGenomesEverSeen.size();
    }

    /**
     * Returns the set of all genome hashes ever observed.
     * Used for snapshot serialization during data pipeline capture.
     * <p>
     * Returns the internal set directly (no copy) since Simulation is single-threaded.
     *
     * @return The set of all genome hashes ever seen.
     */
    public LongOpenHashSet getAllGenomesEverSeen() {
        return allGenomesEverSeen;
    }

    /**
     * Returns the hashes of all genomes ever observed, in the order they were first observed.
     * Snapshot serialization writes them in this order and a resume restores it, so that a chunk
     * recorded again after a resume equals the one the run recorded.
     * <p>
     * Returns the internal list directly (no copy) since Simulation is single-threaded.
     *
     * @return The genome hashes in the order of their discovery.
     */
    public LongList getGenomesInDiscoveryOrder() {
        return genomesInDiscoveryOrder;
    }

    /**
     * Executes a single simulation tick: tick plugins run first, then all organisms plan and
     * execute under snapshot semantics (see {@link #planResolveExecute()}), then birth handlers
     * run for the organisms born in this tick.
     * <p>
     * If the calling thread is interrupted while the tick runs, the tick stops where it is: some
     * organisms have acted, others have not. The simulation is then in a state no complete tick
     * ever produces and must be discarded, not continued or persisted — which is what the engine
     * does, because it stops sampling as soon as a stop is requested.
     */
    public void tick() {
        if (Thread.currentThread().isInterrupted()) return;
        if (randomProvider == null) {
            throw new IllegalStateException(
                    "Simulation has no random provider; install one with setRandomProvider before ticking "
                    + "- the run seed and all organism randomness derive from it");
        }

        tickSeed = SplitMix64.mix(seed ^ SplitMix64.mix(currentTick));

        // Execute tick plugins before Plan-Resolve-Execute cycle
        // A plugin, a handler or an interceptor that throws is a defect like a throwing
        // instruction: what it left behind is no state a complete tick produces, so the tick ends
        // here and the fault names the plugin, the tick and, where there is one, the organism.
        for (ITickPlugin plugin : tickPlugins) {
            try {
                plugin.execute(this);
            } catch (RuntimeException e) {
                throw faultInPlugin(plugin, null, e);
            }
        }

        planResolveExecute();

        // Post-Execute: birth handlers + genome hash for newborns
        for (Organism newborn : newOrganismsThisTick) {
            for (NamedBirthHandler named : birthHandlers) {
                try {
                    named.handler().onBirth(newborn, environment, mutationWriter);
                } catch (RuntimeException e) {
                    throw faultInPlugin(named.handler(), newborn, e);
                }
                mutationWriter.recordAt(named.name(), newborn);
            }
            // After the mutation operators, so that what they wrote moves into the newborn's label
            // namespace together with what it inherited. Wrapped like the work on an instruction,
            // so that a defect in the rewrite or the hashing names the newborn and the tick.
            try {
                labelRewrite.apply(newborn, environment, randomProvider);
                if (newborn.hasBirthRecords()) {
                    newbornsWithBirthRecords.add(newborn);
                }
                long hash = GenomeHasher.computeGenomeHash(
                        environment, newborn.getId(), newborn.getInitialPosition(), genomeRule);
                newborn.setGenomeHash(hash);
                registerGenomeHash(hash);
            } catch (RuntimeException e) {
                throw SimulationFault.atBirth(currentTick, newborn, e);
            }
        }

        this.organisms.addAll(newOrganismsThisTick);
        newOrganismsThisTick.clear();
        this.currentTick++;
    }

    /**
     * Runs the Plan-Resolve-Execute cycle of one tick under snapshot semantics.
     * <p>
     * Every organism plans and, if its instruction is {@link Instruction#isParallelExecuteSafe
     * parallel-safe} (it changes only the organism's own state), executes it immediately against
     * the environment as it was at the start of the tick (wave 1). Environment-modifying
     * instructions are collected, pass conflict resolution and execute afterwards in organism
     * order (wave 2). Deaths are handled after both waves in organism order.
     * <p>
     * The thread count only decides who performs wave 1: with more than one active thread the
     * worker pool processes disjoint organism ranges concurrently, otherwise the calling thread
     * processes all organisms in one loop without touching the pool. Both produce the same state,
     * because wave 1 never writes to the environment and so cannot influence another organism's
     * wave 1. The active thread count is resolved per tick from the configured parallelism and the
     * {@code parallelism-scaling} thresholds.
     */
    private void planResolveExecute() {
        int size = organisms.size();
        // Holds an entry only where wave 1 left an instruction for wave 2, so that collecting them
        // reads this array alone and never an instruction wave 1 has already executed.
        Instruction[] wave2Candidates = new Instruction[size];
        boolean[] diedInWave1 = new boolean[size];

        int activeThreads = (workerPool != null && size > 1) ? resolveActiveParallelism(size) : 1;
        if (activeThreads > 1) {
            InterceptionContext[] contexts = instructionInterceptors.isEmpty() ? null : parallelInterceptContexts;
            Thread mainThread = Thread.currentThread();
            workerPool.dispatch(size, activeThreads, (from, to) -> {
                int threadIndex = TickWorkerPool.getThreadIndex();
                InterceptionContext context = contexts != null ? contexts[threadIndex] : null;
                planAndExecuteLocal(from, to, context, executionContexts[threadIndex], mainThread, wave2Candidates, diedInWave1);
            });
        } else {
            InterceptionContext context = instructionInterceptors.isEmpty() ? null : interceptContext;
            ParallelWave.enter();
            try {
                planAndExecuteLocal(0, size, context, executionContexts[0], Thread.currentThread(), wave2Candidates, diedInWave1);
            } finally {
                ParallelWave.leave();
            }
        }

        // Wave 2: environment-modifying instructions, conflict-resolved, in organism order
        List<Instruction> wave2 = new ArrayList<>();
        for (Instruction instruction : wave2Candidates) {
            if (instruction != null) {
                wave2.add(instruction);
            }
        }
        resolveConflicts(wave2);

        boolean[] diedInWave2 = new boolean[wave2.size()];
        for (int i = 0; i < wave2.size(); i++) {
            executeSingleInstruction(wave2.get(i), executionContexts[0]);
            if (wave2.get(i).getOrganism().isDead()) {
                diedInWave2[i] = true;
            }
        }

        // Death handling in organism order: wave 1 first, then wave 2
        for (int i = 0; i < size; i++) {
            if (diedInWave1[i]) handleDeath(organisms.get(i));
        }
        for (int i = 0; i < wave2.size(); i++) {
            if (diedInWave2[i]) handleDeath(wave2.get(i).getOrganism());
        }
    }

    /**
     * Wave 1 for the organisms at indices {@code [from, to)}: plans each organism's instruction,
     * runs the interceptors, executes the instruction immediately if it is parallel-safe and
     * otherwise leaves it for wave 2.
     * <p>
     * Called by the worker pool with disjoint ranges, or by the calling thread with the full range.
     * Touches only organism-local state and the per-call arrays at the organism's own index, so
     * concurrent calls on disjoint ranges do not interfere.
     *
     * @param from first organism index (inclusive)
     * @param to last organism index (exclusive)
     * @param context the interception context of the executing thread, or {@code null} when no
     *                interceptors are registered
     * @param executionContext the execution context of the executing thread
     * @param mainThread the thread that drives the simulation; an interrupt on it aborts the wave
     * @param wave2Candidates receives, at the organism's index, the instruction left for wave 2;
     *                        the entry of an organism whose instruction ran in wave 1 stays
     *                        {@code null}
     * @param diedInWave1 set at the organism's index when it dies during wave 1
     */
    private void planAndExecuteLocal(int from, int to, InterceptionContext context,
                                     ExecutionContext executionContext, Thread mainThread,
                                     Instruction[] wave2Candidates, boolean[] diedInWave1) {
        // Yield periodically so that other threads (control API, data pipeline) get scheduled
        // during long stretches of ticking. On the calling thread the counter carries over from
        // tick to tick, so small populations yield too; workers use a counter per chunk.
        boolean onMainThread = Thread.currentThread() == mainThread;
        int processed = onMainThread ? organismsSinceYield : 0;
        for (int i = from; i < to; i++) {
            if (mainThread.isInterrupted()) return;
            if ((++processed & 0xFFF) == 0) Thread.yield();
            Organism organism = organisms.get(i);
            if (organism.isDead()) continue;

            Instruction instruction;
            try {
                instruction = vm.plan(organism);
            } catch (RuntimeException e) {
                throw SimulationFault.inInstruction(currentTick, organism, null, e);
            }

            if (context != null) {
                context.reset(organism, instruction);
                for (IInstructionInterceptor interceptor : instructionInterceptors) {
                    try {
                        interceptor.intercept(context);
                    } catch (RuntimeException e) {
                        throw faultInPlugin(interceptor, organism, e);
                    }
                }
                instruction = context.getInstruction();
            }

            instruction.setConflictStatus(Instruction.ConflictResolutionStatus.NOT_APPLICABLE);
            if (Instruction.isParallelExecuteSafe(instruction.getFullOpcodeId())) {
                instruction.setProcessedInTick(true);
                executeSingleInstruction(instruction, executionContext);
                if (organism.isDead()) {
                    diedInWave1[i] = true;
                }
            } else {
                instruction.setProcessedInTick(false);
                wave2Candidates[i] = instruction;
            }
        }
        if (onMainThread) {
            organismsSinceYield = processed;
        }
    }

    /**
     * Executes a single instruction: runs {@code vm.execute()}, advances past NOP cells,
     * and applies error penalty if a post-execution failure occurred.
     *
     * @param instruction The instruction to execute
     * @param executionContext The execution context of the calling thread
     */
    private void executeSingleInstruction(Instruction instruction, ExecutionContext executionContext) {
        if (!instruction.isProcessedInTick()) return;
        Organism organism = instruction.getOrganism();

        boolean failedInExecution;
        try {
            vm.execute(instruction, executionContext);
            failedInExecution = organism.isInstructionFailed();
            organism.skipNopCells(environment);
        } catch (RuntimeException e) {
            // A defect in the runtime, never the organism's doing (see SimulationFault); it ends
            // the run with the organism and the instruction named.
            throw SimulationFault.inInstruction(currentTick, organism, instruction, e);
        }

        // Apply error penalty for post-execution failures (e.g., max-skip)
        // not already penalized inside vm.execute()
        if (!failedInExecution && organism.isInstructionFailed()) {
            organism.takeEr(errorPenalty);
            if (organism.getEr() <= 0) {
                organism.kill("Ran out of energy");
            }
        }
    }

    /**
     * Handles organism death: invokes all registered death handlers, then clears
     * the organism's ownership from the environment.
     *
     * @param organism The organism that has died
     */
    private void handleDeath(Organism organism) {
        deathContext.reset(environment, organism.getId());
        for (IDeathHandler handler : deathHandlers) {
            try {
                handler.onDeath(deathContext);
            } catch (RuntimeException e) {
                throw faultInPlugin(handler, organism, e);
            }
        }
        environment.clearOwnershipFor(organism.getId());
    }

    /**
     * Configures dynamic parallelism scaling based on organism count.
     * <p>
     * Each entry maps an organism count threshold to a maximum thread count.
     * During each tick, the highest threshold not exceeding the current organism
     * count determines the active thread count. Below the lowest threshold,
     * the simulation runs sequentially (P=1).
     * <p>
     * A {@code maxThreads} value of 0 means "use full parallelism"
     * ({@link #effectiveParallelism}). All values are capped by
     * {@link #effectiveParallelism}.
     * <p>
     * Entries are sorted by ascending organism count automatically.
     * If not set or empty, all ticks use full parallelism.
     *
     * @param organisms  array of organism count thresholds
     * @param maxThreads corresponding maximum thread counts (0 = full parallelism)
     * @throws IllegalArgumentException if arrays have different lengths
     */
    public void setParallelismScaling(int[] organisms, int[] maxThreads) {
        if (organisms.length != maxThreads.length) {
            throw new IllegalArgumentException("organisms and maxThreads arrays must have the same length");
        }
        for (int i = 0; i < organisms.length; i++) {
            if (organisms[i] < 0) throw new IllegalArgumentException("organisms[" + i + "] must be >= 0, got " + organisms[i]);
            if (maxThreads[i] < 0) throw new IllegalArgumentException("maxThreads[" + i + "] must be >= 0, got " + maxThreads[i]);
        }
        // Sort by ascending organism count
        Integer[] indices = new Integer[organisms.length];
        for (int i = 0; i < indices.length; i++) indices[i] = i;
        java.util.Arrays.sort(indices, java.util.Comparator.comparingInt(i -> organisms[i]));
        this.scalingOrganisms = new int[organisms.length];
        this.scalingMaxThreads = new int[maxThreads.length];
        for (int i = 0; i < indices.length; i++) {
            this.scalingOrganisms[i] = organisms[indices[i]];
            this.scalingMaxThreads[i] = maxThreads[indices[i]];
        }
    }

    /**
     * Resolves the active thread count for the current tick based on organism count
     * and the configured scaling thresholds.
     *
     * @param organismCount the current number of organisms
     * @return the number of active threads to use (1 = sequential, &gt; 1 = parallel)
     */
    private int resolveActiveParallelism(int organismCount) {
        if (scalingOrganisms.length == 0) {
            return effectiveParallelism;
        }
        // Find the highest threshold <= organismCount (scan from end)
        for (int i = scalingOrganisms.length - 1; i >= 0; i--) {
            if (organismCount >= scalingOrganisms[i]) {
                int maxThreads = scalingMaxThreads[i];
                return (maxThreads == 0) ? effectiveParallelism : Math.min(maxThreads, effectiveParallelism);
            }
        }
        // Below lowest threshold → sequential
        return 1;
    }

    /**
     * Resolves the configured parallelism value to an effective thread count.
     *
     * @param configured The configured value (0 = auto, 1 = sequential, N = explicit)
     * @return The effective parallelism (always &gt;= 1)
     */
    private static int resolveParallelism(int configured) {
        if (configured < 0) {
            throw new IllegalArgumentException("runtime.parallelism must be >= 0, got " + configured);
        }
        if (configured == 0) {
            return Math.max(1, Runtime.getRuntime().availableProcessors() - 2);
        }
        return configured;
    }

    /**
     * Shuts down the worker pool used for parallel planning and execution.
     * <p>
     * Must be called when the simulation is no longer needed to release thread resources.
     * Safe to call multiple times or when no pool was created (parallelism &lt;= 1).
     * Must not be called concurrently with {@link #tick()}.
     */
    public void shutdown() {
        if (workerPool != null) {
            workerPool.shutdown();
        }
    }

    /**
     * Returns the effective parallelism level for the Plan phase.
     * Thread-safe: returns an immutable value set at construction time.
     *
     * @return The number of worker threads (1 = sequential, &gt; 1 = parallel)
     */
    public int getEffectiveParallelism() {
        return effectiveParallelism;
    }

    /**
     * Resolves conflicts between organisms attempting to modify the same environment cell.
     * <p>
     * At every contested cell the contender with the smallest tick priority wins; the priority is
     * the organism's {@link OrganismRandom#tickStreamSeed()}, a pure function of seed, tick and
     * organism ID, so winners reshuffle every tick and no organism can hold a cell permanently.
     * Ties (bit-equal priorities) fall back to the lower organism ID. A loser stays marked for the
     * virtual machine, which books it as a failed instruction and keeps its instruction pointer
     * for a retry.
     * <p>
     * An instruction that failed while it was planned contends for no cell: the virtual machine
     * will not execute it, so it can neither write the cell it named nor be retried for it. It is
     * booked for its own failure, with its pointer moved on and its execution record kept, as any
     * failed instruction is.
     * <p>
     * Every environment-modifying instruction targets at most one cell. An instruction reporting
     * several target cells would need a defined all-or-nothing semantics across cells and is
     * rejected until such an instruction exists.
     *
     * @param instructions The environment-modifying instructions planned for the current tick.
     */
    private void resolveConflicts(List<Instruction> instructions) {
        Int2ObjectOpenHashMap<List<Instruction>> contendersByFlatIndex = new Int2ObjectOpenHashMap<>();

        for (Instruction instruction : instructions) {
            // Every instruction is processed by the VM; losers are booked as failures there.
            instruction.setProcessedInTick(true);
            if (instruction.getOrganism().isInstructionFailed()) {
                continue;
            }
            if (instruction instanceof IEnvironmentModifyingInstruction modInstruction) {
                int flatIndex;
                try {
                    List<int[]> targetCoords = modInstruction.getTargetCoordinates();
                    // Without a target cell (e.g. invalid arguments) the instruction runs, detects the
                    // error itself and fails gracefully.
                    if (targetCoords == null || targetCoords.isEmpty()) {
                        continue;
                    }
                    if (targetCoords.size() > 1) {
                        throw new IllegalStateException(instruction.getName()
                                + " reports " + targetCoords.size() + " target cells; conflict resolution is defined for one");
                    }
                    flatIndex = this.environment.properties.toFlatIndex(targetCoords.get(0));
                } catch (RuntimeException e) {
                    throw SimulationFault.inInstruction(currentTick, instruction.getOrganism(), instruction, e);
                }
                contendersByFlatIndex.computeIfAbsent(flatIndex, k -> new ArrayList<>()).add(instruction);
            }
        }

        for (var entry : contendersByFlatIndex.int2ObjectEntrySet()) {
            List<Instruction> contenders = entry.getValue();

            Instruction winner = contenders.get(0);
            for (int i = 1; i < contenders.size(); i++) {
                if (hasHigherPriority(contenders.get(i), winner)) {
                    winner = contenders.get(i);
                }
            }

            for (Instruction contender : contenders) {
                contender.setConflictStatus(contender == winner
                        ? Instruction.ConflictResolutionStatus.WON_EXECUTION
                        : Instruction.ConflictResolutionStatus.LOST_PRIORITY);
            }
        }
    }

    /**
     * Compares two contenders for the same cell: smaller tick priority wins, lower organism ID
     * breaks ties.
     */
    private static boolean hasHigherPriority(Instruction candidate, Instruction incumbent) {
        Organism candidateOrganism = candidate.getOrganism();
        Organism incumbentOrganism = incumbent.getOrganism();
        long candidatePriority = candidateOrganism.getRandom().tickStreamSeed();
        long incumbentPriority = incumbentOrganism.getRandom().tickStreamSeed();
        if (candidatePriority != incumbentPriority) {
            return candidatePriority < incumbentPriority;
        }
        return candidateOrganism.getId() < incumbentOrganism.getId();
    }

    /**
     * Returns the list of all organisms in the simulation.
     * @return A list of organisms.
     */
    public List<Organism> getOrganisms() { return organisms; }

    /**
     * Removes all dead organisms from the organisms list.
     * Called by SimulationEngine after dead organisms have been serialized
     * for their final appearance in the data pipeline.
     */
    public void pruneDeadOrganisms() {
        organisms.removeIf(Organism::isDead);
    }

    /**
     * Returns the simulation environment.
     * @return The environment.
     */
    public Environment getEnvironment() { return environment; }

    /**
     * Returns the virtual machine instance used by the simulation.
     * @return The virtual machine.
     */
    public VirtualMachine getVirtualMachine() { return vm; }

    /**
     * Returns the current simulation tick count.
     * @return The current tick.
     */
    public long getCurrentTick() { return currentTick; }

    /**
     * Adds a new organism that will be introduced in the next tick.
     * @param organism The new organism to add.
     */
    public void addNewOrganism(Organism organism) {
        this.newOrganismsThisTick.add(organism);
    }

}