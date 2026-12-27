package org.evochora.runtime.worldgen;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import org.evochora.runtime.Config;
import org.evochora.runtime.isa.Instruction;
import org.evochora.runtime.model.Environment;
import org.evochora.runtime.model.Molecule;
import org.evochora.runtime.model.MutationRecord;
import org.evochora.runtime.model.Organism;
import org.evochora.runtime.spi.IBirthHandler;
import org.evochora.runtime.spi.ILabelMatchingStrategy;
import org.evochora.runtime.spi.IRandomProvider;
import org.evochora.util.ConfigReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

/**
 * Birth handler that inserts one instruction in front of a block of code that has no room in front of
 * it.
 * <p>
 * Called once per newborn organism in the post-Execute phase of each tick. With the configured
 * probability it picks one of the newborn's labels A, gives that label a new value A' and writes
 * elsewhere, into an empty stretch: a LABEL carrying A, one instruction with type-correct arguments and a
 * {@code JMPI} to A'. Every reference to A now finds the new label, runs the instruction and arrives at
 * the block it meant, which is unchanged. The instruction is drawn and completed as
 * {@link GeneInstructionInsertionPlugin} does it. Four rules keep the insertion well-formed whatever the
 * program is:
 * <ul>
 *   <li><b>A is a jump target and nothing else</b> ({@link GenomeFlow#isJumpTarget}): a label a
 *       location instruction addresses names a place for the data pointer, and moving its value
 *       would move that place without what is kept there.</li>
 *   <li><b>A' differs from A in exactly one bit.</b> The label match prefers an exact own label,
 *       so references to A reach the new label and the closing jump reaches the block. Where the
 *       label matching strategy lets a reference address a value one bit away, one bit also keeps
 *       the block within reach of those references: should the new label mutate away, they fall
 *       back to the block instead of failing. The bit is drawn uniformly among those whose value
 *       no label of the newborn carries and which let no reference address A' that did not
 *       address A ({@link GenomeFlow#drawsNoForeignReference}); a reference that could address A
 *       already may divide its jumps between the labels differently.</li>
 *   <li><b>Execution goes on behind the inserted instruction.</b> A conditional skip is none,
 *       because a failed test would skip the closing jump, and neither is an instruction that
 *       {@linkplain Instruction#neverFallsThrough(int) never falls through}, behind which
 *       the closing jump is never reached. Both are left out whatever their weight. A conditional
 *       jump is one: its own label operand receives A' as well, so it reaches the block whether it
 *       jumps or not.</li>
 *   <li><b>The chain goes where execution does not run on into</b>
 *       ({@link GenomeFlow#reachedByFallThrough}): in an empty stretch other code passes through,
 *       the closing jump would carry that code's execution off into the block.</li>
 * </ul>
 * A newborn without such a label, without such a bit or without such a stretch receives nothing.
 * The label argument of the inserted instruction receives A', so that it never refers to the new label.
 * <p>
 * <strong>Performance:</strong> Near-zero allocation after warmup: the scan lines, the reading frame and
 * the buffers survive a birth. The per-call allocations are the copies of the newborn's direction vector
 * and initial position, the visitors of the owned-cell visits, what one {@link GenomeFrame} build costs,
 * one {@link Molecule} record per cell of the chain and one for the renamed label and, when a chain is
 * placed, the {@link MutationRecord} handed to the newborn.
 * <p>
 * <strong>What it records:</strong> a placed chain reports itself on the newborn as a
 * {@link MutationRecord} of kind {@code "label-insertion"}. It names the cells of the chain in placement
 * order, with the empty cell as the old value and the placed molecule as the new one, and then the
 * renamed label, with its old and its new molecule. It carries two parameters: the value A the new label
 * copies and the value A' the block's label received. A call that places nothing records nothing.
 * <p>
 * <strong>Thread Safety:</strong> Not thread-safe. Runs in the sequential post-Execute phase of
 * {@code Simulation.tick()}.
 *
 * @see org.evochora.runtime.spi.IBirthHandler
 * @see GeneInstructionInsertionPlugin
 * @see GeneDuplicationPlugin
 */
public class GeneLabelInsertionPlugin implements IBirthHandler {

    private static final Logger LOG = LoggerFactory.getLogger(GeneLabelInsertionPlugin.class);

    /** The kind this plugin reports its insertions under. */
    private static final String MUTATION_KIND = "label-insertion";

    /**
     * The settings of the plugin, read from the block {@code settings} of its entry. Every setting is
     * required.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    private static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
        private static final String INSERTION_RATE = KEYS.add("insertion-rate");
        private static final String INSTRUCTION_WEIGHTS = KEYS.add("instruction-weights");
        private static final String ARGS = KEYS.add("args");

        /** The probability per newborn of an insertion, 0 to 1. */
        private final double insertionRate;

        /** The opcodes the inserted instruction is drawn from, with their weights; at least one. */
        private final WeightedOpcodes opcodes;

        /** Which arguments the inserted instruction receives. */
        private final ArgumentGenerator.Settings args;

        /**
         * Reads the settings.
         *
         * @param reader the reader of the block
         * @throws org.evochora.util.InvalidConfigurationException
         *         if a setting is missing, unknown, of the wrong type or out of its range, or if the weights
         *         leave no opcode that execution goes on behind; the message names the setting
         */
        private Settings(ConfigReader reader) {
            insertionRate = reader.requiredDouble(INSERTION_RATE, 0, 1);
            opcodes = WeightedOpcodes.ofRegistered(
                new WeightedOpcodes.Settings(reader.block(INSTRUCTION_WEIGHTS, WeightedOpcodes.Settings.KEYS)),
                GeneLabelInsertionPlugin::goesOnBehind);
            if (opcodes.isEmpty()) {
                throw reader.invalid(INSTRUCTION_WEIGHTS, 
                    "must give at least one instruction that can be inserted a weight above 0, but was 0 for all");
            }
            args = new ArgumentGenerator.Settings(reader.block(ARGS, ArgumentGenerator.Settings.KEYS));
        }
    }

    private final Random random;
    private final double insertionRate;
    private final WeightedOpcodes opcodes;
    private final ArgumentGenerator arguments;
    private final InsertionSite site;

    /** Opcode of the jump the chain ends with. */
    private final int jumpOpcodeId;

    /** The scan lines of the newborn's genome, rebuilt for every insertion. */
    private final GenomeScanLines scanLines = new GenomeScanLines();

    /** The newborn's genome in the machine's reading frame, rebuilt for every insertion. */
    private final GenomeFrame frame = new GenomeFrame();

    /** What the instruction set says about control flow in that genome. */
    private final GenomeFlow flow = new GenomeFlow();

    /** Coordinates of the cell being read or written; sized from the number of dimensions on first use. */
    private int[] coordBuffer;

    /** The value of the label the insertion copies. */
    private int copiedLabelValue;
    /** The flat index of that label, which is renamed once the chain is placed. */
    private int copiedLabelFlatIndex;
    /** The value that label is renamed to and the chain's closing jump carries. */
    private int renamedLabelValue;
    /** The values of all LABEL molecules the newborn owns; a renamed label must carry none of them. */
    private final IntArrayList ownLabelValues = new IntArrayList();

    /** The molecules of the insertion, in the order they are placed. */
    private final List<Molecule> chain = new ArrayList<>();

    /** Collects the record of an insertion; reused so that a birth allocates only the record itself. */
    private final MutationRecord.Builder recordBuilder = new MutationRecord.Builder();

    /**
     * Creates the plugin.
     *
     * @param randomProvider Source of randomness.
     * @param config The settings of the plugin, as {@link Settings} reads them.
     * @throws org.evochora.util.InvalidConfigurationException
     *         if a setting is missing, unknown, of the wrong type or out of its range; the message names the
     *         setting
     */
    public GeneLabelInsertionPlugin(IRandomProvider randomProvider, com.typesafe.config.Config config) {
        Settings settings = new Settings(ConfigReader.ofEntry(config, Settings.KEYS));
        this.random = randomProvider.asJavaRandom();
        this.jumpOpcodeId = GenomeFlow.jumpOpcodeId();
        this.insertionRate = settings.insertionRate;
        this.opcodes = settings.opcodes;
        this.arguments = new ArgumentGenerator(random, settings.args);
        this.site = new InsertionSite(random);
    }

    /**
     * Tells whether execution goes on with the cell behind an instruction whenever it runs.
     * <p>
     * It does not behind a conditional, whose failed test skips the next instruction, and not
     * behind an instruction that {@linkplain Instruction#neverFallsThrough(int) never falls
     * through}. A call is no such instruction: its return comes back to that cell.
     *
     * @param opcodeId The instruction opcode ID.
     * @return {@code true} if the instruction may be inserted.
     */
    private static boolean goesOnBehind(int opcodeId) {
        return !Instruction.skipsNext(opcodeId) && !Instruction.neverFallsThrough(opcodeId);
    }

    /** {@inheritDoc} */
    @Override
    public void onBirth(Organism child, Environment environment) {
        if (random.nextDouble() >= insertionRate) {
            return;
        }
        insert(child, environment);
    }

    /**
     * Inserts an instruction in front of a block of a single newborn organism.
     * <p>
     * <strong>Draw order.</strong> The label the insertion copies comes first, by a reservoir over the
     * newborn's jump targets in flat-index order; then the bit the renamed value differs in, the opcode
     * and its arguments; the empty stretch comes last, by a reservoir over the empty stretches execution does
     * not run on into, in the order the scan lines are walked.
     *
     * @param child The newborn organism.
     * @param env The simulation environment.
     */
    private void insert(Organism child, Environment env) {
        int childId = child.getId();
        if (env.countCellsOwnedBy(childId) == 0) {
            LOG.debug("tick={} Organism {} label insertion: no owned cells", child.getBirthTick(), childId);
            return;
        }

        int[] dv = child.getDv();
        scanLines.build(env, childId, dv, child.getInitialPosition());
        int dvDim = scanLines.dvDim();
        if (dvDim == -1) {
            LOG.debug("tick={} Organism {} label insertion: degenerate DV", child.getBirthTick(), childId);
            return;
        }

        int dims = env.properties.getDimensions();
        if (coordBuffer == null || coordBuffer.length != dims) {
            coordBuffer = new int[dims];
        }

        chain.clear();
        if (!buildChain(child, env, dims)) {
            return;
        }
        if (!site.chooseAwayFromExecution(env, frame, flow, chain.size())) {
            LOG.debug("tick={} Organism {} label insertion: no empty stretch of length {} found",
                    child.getBirthTick(), childId, chain.size());
            return;
        }

        recordBuilder.start(getClass().getName(), MUTATION_KIND, dv)
                .param(copiedLabelValue)
                .param(renamedLabelValue);
        site.firstCell(env, scanLines, chain.size(), coordBuffer);
        for (Molecule molecule : chain) {
            recordBuilder.cell(env.properties.toFlatIndex(coordBuffer),
                    env.getMoleculeIntAt(coordBuffer), molecule.toInt());
            env.setMolecule(molecule, molecule.isEmpty() ? 0 : childId, coordBuffer); // an inserted NOP is the empty cell, which has no owner
            coordBuffer[dvDim] = env.properties.stepAlongAxis(coordBuffer[dvDim], dvDim, scanLines.step());
        }
        // Only now: a chain that found no room must leave the label it copies as it is
        renameCopiedLabel(env, childId);
        child.recordBirthMutation(recordBuilder.build());
        if (LOG.isDebugEnabled()) {
            site.firstCell(env, scanLines, chain.size(), coordBuffer);
            LOG.debug("tick={} Organism {} label insertion: placed {} molecules at {}",
                    child.getBirthTick(), childId, chain.size(), Arrays.toString(coordBuffer));
        }
    }

    /**
     * Builds the chain in {@link #chain}: the value of one of the newborn's jump targets, one
     * instruction and a jump to the value that target is renamed to.
     * <p>
     * The label is chosen by {@link #selectLabelToCopy} and the renamed value by
     * {@link #chooseRenamedValue}; both are kept for the record and for {@link #renameCopiedLabel},
     * which runs once the chain is placed.
     *
     * @param child The newborn organism.
     * @param env The simulation environment.
     * @param dims Number of environment dimensions.
     * @return {@code true} if the chain was built, {@code false} if nothing is to be placed.
     */
    private boolean buildChain(Organism child, Environment env, int dims) {
        ILabelMatchingStrategy matching = env.getLabelIndex().getStrategy();

        frame.build(env, scanLines);
        flow.collectReferences(env, frame);

        if (!selectLabelToCopy(env, matching)) {
            LOG.debug("tick={} Organism {} label insertion: no label that is a jump target and nothing else",
                    child.getBirthTick(), child.getId());
            return false;
        }
        renamedLabelValue = chooseRenamedValue(matching);
        if (renamedLabelValue < 0) {
            LOG.debug("tick={} Organism {} label insertion: no value one bit from label {} is free",
                    child.getBirthTick(), child.getId(), copiedLabelValue);
            return false;
        }

        chain.add(new Molecule(Config.TYPE_LABEL, copiedLabelValue));
        int opcodeId = opcodes.opcodeAt(opcodes.drawIndex(random));
        chain.add(new Molecule(Config.TYPE_CODE, opcodeId & Config.VALUE_MASK));
        if (!arguments.append(opcodeId, dims, renamedLabelValue, chain)) {
            LOG.debug("tick={} Organism {} label insertion: an argument of opcode {} is not generated",
                    child.getBirthTick(), child.getId(), opcodeId);
            return false;
        }
        chain.add(new Molecule(Config.TYPE_CODE, jumpOpcodeId & Config.VALUE_MASK));
        chain.add(new Molecule(Config.TYPE_LABELREF, renamedLabelValue));
        return true;
    }

    /**
     * Draws the label that is copied, uniformly among the newborn's jump targets.
     * <p> One reservoir pass over the newborn's LABEL cells, which the scan lines list in
     * flat-index order, so that the draw does not depend on the order in which the genome's cells
     * were written. A candidate is a LABEL molecule that opens a block — one the reading frame
     * reads as no operand — and whose value is a jump target and nothing else ({@link
     * GenomeFlow#isJumpTarget}). The pass also collects the value of every LABEL molecule the
     * newborn owns into {@link #ownLabelValues}. Uses {@link #coordBuffer}.
     *
     * @param env The simulation environment.
     * @param matching The run's label matching strategy, which tells whether a reference addresses a label.
     * @return {@code true} if a label was drawn into {@link #copiedLabelValue} and
     *         {@link #copiedLabelFlatIndex}.
     */
    private boolean selectLabelToCopy(Environment env, ILabelMatchingStrategy matching) {
        ownLabelValues.clear();
        int jumpTargetCount = 0;
        for (int i = 0; i < scanLines.labelCount(); i++) {
            int flatIndex = scanLines.labelFlatIndex(i);
            env.properties.flatIndexToCoordinates(flatIndex, coordBuffer);
            int value = env.getMoleculeIntAt(coordBuffer) & Config.VALUE_MASK;
            ownLabelValues.add(value);
            if (frame.slot(flatIndex) != GenomeFrame.Slot.NONE || !flow.isJumpTarget(value, matching)) {
                continue;
            }
            jumpTargetCount++;
            if (random.nextInt(jumpTargetCount) == 0) {
                copiedLabelValue = value;
                copiedLabelFlatIndex = flatIndex;
            }
        }
        return jumpTargetCount > 0;
    }

    /**
     * Chooses the value the copied label is renamed to: its own value with one bit flipped.
     * <p>
     * A bit qualifies if no LABEL molecule of the newborn carries the resulting value — two labels
     * of one value would share the references to it — and if that value draws no reference away
     * from another label ({@link GenomeFlow#drawsNoForeignReference}). The qualifying bits are
     * collected first and one of them is drawn uniformly, with a single random number.
     *
     * @param matching The run's label matching strategy, which tells whether a reference addresses a label.
     * @return The chosen value, or {@code -1} if no bit qualifies.
     */
    private int chooseRenamedValue(ILabelMatchingStrategy matching) {
        int qualifyingBits = 0;
        for (int bit = 0; bit < Config.VALUE_BITS; bit++) {
            int candidate = copiedLabelValue ^ (1 << bit);
            if (!ownLabelValues.contains(candidate)
                    && flow.drawsNoForeignReference(candidate, copiedLabelValue, matching)) {
                qualifyingBits |= 1 << bit;
            }
        }
        if (qualifyingBits == 0) {
            return -1;
        }
        // The drawn number counts qualifying bits from the lowest one up
        int remaining = random.nextInt(Integer.bitCount(qualifyingBits));
        int bit = Integer.numberOfTrailingZeros(qualifyingBits);
        while (remaining > 0) {
            qualifyingBits &= qualifyingBits - 1;
            bit = Integer.numberOfTrailingZeros(qualifyingBits);
            remaining--;
        }
        return copiedLabelValue ^ (1 << bit);
    }

    /**
     * Gives the copied label its new value and appends the change to {@link #recordBuilder}.
     * <p>
     * Everything about the molecule but its value stays as it is.
     *
     * @param env The simulation environment.
     * @param childId The child organism's ID.
     */
    private void renameCopiedLabel(Environment env, int childId) {
        env.properties.flatIndexToCoordinates(copiedLabelFlatIndex, coordBuffer);
        int oldMoleculeInt = env.getMoleculeIntAt(coordBuffer);
        Molecule renamed = Molecule.fromInt((oldMoleculeInt & ~Config.VALUE_MASK) | renamedLabelValue);
        recordBuilder.cell(copiedLabelFlatIndex, oldMoleculeInt, renamed.toInt());
        env.setMolecule(renamed, childId, coordBuffer);
    }

    /** {@inheritDoc} */
    @Override
    public byte[] saveState() {
        return new byte[0];
    }

    /** {@inheritDoc} */
    @Override
    public void loadState(byte[] state) {
        // Stateless plugin - nothing to restore
    }
}
