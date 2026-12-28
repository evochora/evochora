package org.evochora.runtime.worldgen;

import org.evochora.runtime.Config;
import org.evochora.runtime.model.Environment;
import org.evochora.runtime.model.Molecule;
import org.evochora.runtime.model.MutationRecord;
import org.evochora.runtime.model.Organism;
import org.evochora.runtime.spi.IBirthHandler;
import org.evochora.runtime.spi.IRandomProvider;
import org.evochora.runtime.spi.MutationWriter;
import org.evochora.util.ConfigReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

/**
 * Birth handler that inserts one syntactically correct instruction into an empty stretch of a
 * newborn's body, where it stands.
 * <p>
 * Called once per newborn organism in the post-Execute phase of each tick. With the configured
 * probability it draws an opcode by its weight ({@link WeightedOpcodes}), generates type-correct
 * arguments for it ({@link ArgumentGenerator}) and writes both into an empty stretch that is long
 * enough ({@link InsertionSite}). This ensures inserted code is syntactically valid, making most
 * mutations neutral or functional rather than immediately lethal. Such an instruction takes effect only
 * where execution passes the empty stretch it lands in; {@link GeneLabelInsertionPlugin} inserts one that
 * runs in front of a block.
 * <p>
 * A label argument refers to a label of the newborn, drawn uniformly among its LABEL cells, or carries a
 * random value where it has none.
 * <p>
 * <strong>Performance:</strong> Near-zero allocation after warmup. The owned cells are grouped
 * into scan lines by {@link GenomeScanLines}, whose tables survive a birth. The only per-call
 * allocations are the copies of the newborn's direction vector and initial position, the visitors of the
 * scan lines' owned-cell visits, one {@link Molecule} record per cell of the instruction and, when it is
 * placed, the {@link MutationRecord} of the newborn.
 * <p>
 * <strong>What it records:</strong> a placed instruction leaves a {@link MutationRecord} without
 * parameters at the newborn, naming its cells in placement order, with the empty cell as the old value and
 * the placed molecule as the new one. A NOP is the empty cell, so placing one changes nothing: a chain
 * that holds nothing else leaves no record, nor does a call that finds no empty stretch long enough.
 * <p>
 * <strong>Thread Safety:</strong> Not thread-safe. Runs in the sequential post-Execute phase of
 * {@code Simulation.tick()}.
 *
 * @see org.evochora.runtime.spi.IBirthHandler
 * @see GeneLabelInsertionPlugin
 */
public class GeneInstructionInsertionPlugin implements IBirthHandler {

    private static final Logger LOG = LoggerFactory.getLogger(GeneInstructionInsertionPlugin.class);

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
         *         leave no opcode; the message names the setting
         */
        private Settings(ConfigReader reader) {
            insertionRate = reader.requiredDouble(INSERTION_RATE, 0, 1);
            opcodes = WeightedOpcodes.ofRegistered(
                new WeightedOpcodes.Settings(reader.block(INSTRUCTION_WEIGHTS, WeightedOpcodes.Settings.KEYS)),
                opcodeId -> true);
            if (opcodes.isEmpty()) {
                throw reader.invalid(INSTRUCTION_WEIGHTS, "must give at least one instruction a weight above 0, but was 0 for all");
            }
            args = new ArgumentGenerator.Settings(reader.block(ARGS, ArgumentGenerator.Settings.KEYS));
        }
    }

    private final Random random;
    private final double insertionRate;
    private final WeightedOpcodes opcodes;
    private final ArgumentGenerator arguments;
    private final InsertionSite site;

    /** The scan lines of the newborn's genome, rebuilt for every insertion. */
    private final GenomeScanLines scanLines = new GenomeScanLines();

    /** Coordinates of the cell being read or written; sized from the number of dimensions on first use. */
    private int[] coordBuffer;

    /** The molecules of the insertion, in the order they are placed. */
    private final List<Molecule> chain = new ArrayList<>();

    /**
     * Creates the plugin.
     *
     * @param randomProvider Source of randomness.
     * @param config The settings of the plugin, as {@link Settings} reads them.
     * @throws org.evochora.util.InvalidConfigurationException
     *         if a setting is missing, unknown, of the wrong type or out of its range; the message names the
     *         setting
     */
    public GeneInstructionInsertionPlugin(IRandomProvider randomProvider, com.typesafe.config.Config config) {
        Settings settings = new Settings(ConfigReader.ofEntry(config, Settings.KEYS));
        this.random = randomProvider.asJavaRandom();
        this.insertionRate = settings.insertionRate;
        this.opcodes = settings.opcodes;
        this.arguments = new ArgumentGenerator(random, settings.args);
        this.site = new InsertionSite(random);
    }

    /** {@inheritDoc} */
    @Override
    public void onBirth(Organism child, Environment environment, MutationWriter writer) {
        if (random.nextDouble() >= insertionRate) {
            return;
        }
        insert(child, environment, writer);
    }

    /**
     * Inserts an instruction into a single newborn organism.
     * <p>
     * <strong>Draw order.</strong> The label a label argument would refer to comes first, by a reservoir
     * over the newborn's LABEL cells in flat-index order; then the opcode and its arguments; the empty stretch
     * comes last, by a reservoir over the empty stretches in the order the scan lines are walked.
     *
     * @param child The newborn organism.
     * @param env The simulation environment.
     * @param writer What the genome is written with.
     */
    private void insert(Organism child, Environment env, MutationWriter writer) {
        int childId = child.getId();
        if (env.countCellsOwnedBy(childId) == 0) {
            LOG.debug("tick={} Organism {} instruction insertion: no owned cells", child.getBirthTick(), childId);
            return;
        }

        int[] dv = child.getDv();
        scanLines.build(env, childId, dv, child.getInitialPosition());
        int dvDim = scanLines.dvDim();
        if (dvDim == -1) {
            LOG.debug("tick={} Organism {} instruction insertion: degenerate DV", child.getBirthTick(), childId);
            return;
        }

        int dims = env.properties.getDimensions();
        if (coordBuffer == null || coordBuffer.length != dims) {
            coordBuffer = new int[dims];
        }

        chain.clear();
        int labelValue = drawLabelValue(env);
        int opcodeId = opcodes.opcodeAt(opcodes.drawIndex(random));
        chain.add(new Molecule(Config.TYPE_CODE, opcodeId & Config.VALUE_MASK));
        if (!arguments.append(opcodeId, dims, labelValue, chain)) {
            LOG.debug("tick={} Organism {} instruction insertion: an argument of opcode {} is not generated",
                    child.getBirthTick(), childId, opcodeId);
            return;
        }
        if (!site.choose(env, scanLines, chain.size())) {
            LOG.debug("tick={} Organism {} instruction insertion: no empty stretch of length {} found",
                    child.getBirthTick(), childId, chain.size());
            return;
        }

        site.firstCell(env, scanLines, chain.size(), coordBuffer);
        for (Molecule molecule : chain) {
            writer.setMoleculeAt(coordBuffer, molecule, molecule.isEmpty() ? 0 : childId); // an inserted NOP is the empty cell, which has no owner
            coordBuffer[dvDim] = env.properties.stepAlongAxis(coordBuffer[dvDim], dvDim, scanLines.step());
        }
        if (LOG.isDebugEnabled()) {
            site.firstCell(env, scanLines, chain.size(), coordBuffer);
            LOG.debug("tick={} Organism {} instruction insertion: placed {} molecules at {}",
                    child.getBirthTick(), childId, chain.size(), Arrays.toString(coordBuffer));
        }
    }

    /**
     * Draws the value of one of the newborn's LABEL cells.
     * <p>
     * The scan lines list the labels in flat-index order, so that the choice does not depend on the
     * order in which the genome's cells were written.
     *
     * @param env The simulation environment.
     * @return The value, or {@link ArgumentGenerator#NO_LABEL} if the newborn has no label.
     */
    private int drawLabelValue(Environment env) {
        int value = ArgumentGenerator.NO_LABEL;
        for (int i = 0; i < scanLines.labelCount(); i++) {
            if (random.nextInt(i + 1) == 0) {
                env.properties.flatIndexToCoordinates(scanLines.labelFlatIndex(i), coordBuffer);
                value = env.getMoleculeIntAt(coordBuffer) & Config.VALUE_MASK;
            }
        }
        return value;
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
