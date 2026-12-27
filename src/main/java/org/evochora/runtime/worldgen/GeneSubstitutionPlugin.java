package org.evochora.runtime.worldgen;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import org.evochora.runtime.Config;
import org.evochora.runtime.isa.Instruction;
import org.evochora.runtime.isa.RegisterBank;
import org.evochora.runtime.model.Environment;
import org.evochora.runtime.model.EnvironmentProperties;
import org.evochora.runtime.model.Molecule;
import org.evochora.runtime.model.MutationRecord;
import org.evochora.runtime.model.MoleculeTypeRegistry;
import org.evochora.runtime.model.Organism;
import org.evochora.runtime.model.ValueBounds;
import org.evochora.runtime.spi.IBirthHandler;
import org.evochora.runtime.spi.IRandomProvider;
import org.evochora.util.ConfigReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Gene substitution birth handler that mutates a single molecule in-place
 * in a newborn organism's genome.
 * <p>
 * Called once per newborn organism in the post-Execute phase of each tick. With configurable
 * probability, selects one random non-empty code-encoding molecule via weighted reservoir
 * sampling and applies the strategy that belongs to the molecule's type.
 * <p>
 * <strong>Strategies:</strong> Types whose value is an identifier have their own strategy — CODE
 * flips to a different registered opcode (operation, family or variant mode), REGISTER swaps with
 * the register operand beside it and moves ±1 within its bank boundaries where there is none (DR
 * stays DR, PDR stays PDR), LABEL and LABELREF flip N random bits of the hash. Every other
 * type carries a plain number and uses the general strategy:
 * scale-proportional perturbation of the signed value, {@code delta = max(1,
 * round(|value|^exponent))} with the type's own exponent, the result brought into the value
 * range as the instruction set brings a computed number ({@link ValueBounds#bound(long)}).
 * <p>
 * <strong>Selection:</strong> Every type registered in {@link org.evochora.runtime.model.MoleculeTypeRegistry}
 * has a selection weight, read from the block {@code types} under the type's name. A type without
 * a configuration block, and a type of a molecule the registry does not know, has weight 0 and is
 * never selected.
 * <p>
 * <strong>Where a cell stands:</strong> the type says what a molecule is, the operand slot says
 * where it stands. Before the selection pass the newborn's genome is read in the machine's reading
 * frame ({@link GenomeFrame}), and the weight of a cell is its type weight times the multiplier of
 * the slot it stands in: {@code operands.scalar} for a cell in an immediate slot, which is a
 * literal, {@code operands.vector} for one component of a vector operand, and one for every other
 * cell — opcodes, register and label slots, labels, cells outside any instruction and cells the
 * frame finds ambiguous. A multiplier of zero takes its cells out of the selection entirely.
 * <p>
 * <strong>CODE Mutation:</strong> At init time, three lookup tables are pre-computed from the
 * registered instruction set. Each table maps an opcode ID to an array of valid alternative
 * opcodes for one flip mode. What an opcode is comparable to is read from the registry alone —
 * its family, its operation and its operand sources, the list that says what the cells behind the
 * opcode are read as. An operation flip keeps family and operand sources and changes what is done
 * with the operands; a family flip keeps the operand sources and leaves the family, so the cells
 * behind the opcode keep their meaning; a variant flip keeps family and operation and takes an
 * opcode with the same number of operands, changing how they are supplied. Within its mode a flip
 * draws its target in proportion to the weights of {@code instruction-weights}
 * ({@link WeightedOpcodes.Settings}); an alternative of weight zero is never drawn, and a flip without an
 * alternative of weight above zero changes nothing and records nothing. The weights steer only
 * what a flip produces, not which cell is mutated. Every mutation result is guaranteed to be a
 * registered opcode.
 * <p>
 * <strong>REGISTER Mutation:</strong> A selected REGISTER cell looks at the two cells beside it
 * along the newborn's direction vector and asks the reading frame what they are. Where the cell
 * after it in that direction stands in a register operand slot, the two cells exchange their
 * molecules; otherwise the cell before it is taken if that one does. Two adjacent register slots
 * belong to one instruction, because an opcode cell stands between two instructions, so a swap
 * exchanges two operands of the same instruction and leaves the instruction's shape intact. A cell
 * with no register operand beside it moves ±1 within its bank instead.
 * <p>
 * <strong>Performance:</strong> Near-zero allocation after warmup. The owned cells are visited
 * through the environment's cell views in a single reservoir-sampling pass (no list collection),
 * the reservoir state and the coordinate of the chosen cell live in reusable fields, the reading
 * frame keeps its buffers between builds, and CODE mutation uses pre-computed O(1) lookup tables.
 * The only per-call allocations are the visitor lambdas of its own pass and of building the scan
 * lines, the copies of the newborn's initial position and direction vector the scan lines are built
 * from and, when a molecule actually changes, one {@link Molecule} record per written cell and the
 * {@link MutationRecord} handed to the newborn.
 * <p>
 * <strong>What it records:</strong> a write reports itself on the newborn as a
 * {@link MutationRecord} of kind {@code "substitution"} naming the changed cells, the molecule
 * before and after at each of them, and two parameters. The first is the slot code of the selected
 * cell: 0 for a cell in neither kind of operand slot, 1 for a scalar immediate slot and 2 for a
 * vector slot. The second is the action code, which names what was done: 0 for a value
 * perturbation, 1, 2 and 3 for an opcode flip of the operation, family and variant mode, 4 for a
 * register step, 5 for a register swap, 6 for a LABEL bit flip and 7 for a LABELREF bit flip.
 * Every action but the swap names one cell; the swap names two, the selected cell first. A call
 * that changes nothing - no alternative opcode, a value that came out equal, a swap of two equal
 * molecules - records nothing, so a record always stands for molecules that differ.
 * <p>
 * <strong>Thread Safety:</strong> Not thread-safe. Runs in the sequential post-Execute phase of
 * {@code Simulation.tick()}.
 *
 * @see org.evochora.runtime.spi.IBirthHandler
 * @see GeneInstructionInsertionPlugin
 * @see GeneLabelInsertionPlugin
 * @see GeneDeletionPlugin
 */
public class GeneSubstitutionPlugin implements IBirthHandler {

    private static final Logger LOG = LoggerFactory.getLogger(GeneSubstitutionPlugin.class);

    /** A label hash is a bit pattern over the whole value field of a cell. */
    private static final int LABEL_HASH_BITS = Config.VALUE_BITS;
    private static final int LABEL_HASH_MAX = Config.VALUE_MASK;

    /** The kind this plugin reports its writes under. */
    private static final String MUTATION_KIND = "substitution";

    /** Slot code of a cell standing in neither a scalar nor a vector operand slot. */
    private static final int SLOT_CODE_NONE = 0;

    /** Slot code of a cell standing in a scalar immediate slot. */
    private static final int SLOT_CODE_SCALAR = 1;

    /** Slot code of a cell holding one component of a vector operand. */
    private static final int SLOT_CODE_VECTOR = 2;

    /** Action code of the scale-proportional perturbation of a value-carrying molecule. */
    private static final int ACTION_VALUE_PERTURBATION = 0;

    /** Action code of an opcode flip that keeps family and operand sources and changes the operation. */
    private static final int ACTION_OPCODE_OPERATION_FLIP = 1;

    /** Action code of an opcode flip that keeps the operand sources and leaves the family. */
    private static final int ACTION_OPCODE_FAMILY_FLIP = 2;

    /** Action code of an opcode flip that keeps family and operation and changes the operand form. */
    private static final int ACTION_OPCODE_VARIANT_FLIP = 3;

    /** Action code of a register moved by ±1 within its bank. */
    private static final int ACTION_REGISTER_STEP = 4;

    /** Action code of a register cell exchanged with the register operand beside it. */
    private static final int ACTION_REGISTER_SWAP = 5;

    /** Action code of a bit flip in a LABEL hash. */
    private static final int ACTION_LABEL_BITFLIP = 6;

    /** Action code of a bit flip in a LABELREF hash. */
    private static final int ACTION_LABELREF_BITFLIP = 7;

    /**
     * Length of the per-type lookup arrays: one slot for every raw type index a registered type
     * can produce, so the highest registered index is still addressable.
     */
    private static final int TYPE_TABLE_SIZE = typeTableSize();

    /**
     * The settings of the plugin, read from the block {@code settings} of its entry. Every setting is
     * required but the blocks of the types.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    private static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
        private static final String SUBSTITUTION_RATE = KEYS.add("substitution-rate");
        private static final String INSTRUCTION_WEIGHTS = KEYS.add("instruction-weights");
        private static final String TYPES = KEYS.add("types");
        private static final String OPERANDS = KEYS.add("operands");

        /** The probability per newborn of a substitution, 0 to 1. */
        private final double substitutionRate;

        /** The weights of the opcodes a flip may produce. */
        private final WeightedOpcodes.Settings instructionWeights;

        /** How the molecules of each type are selected and changed. */
        private final Types types;

        /** The multipliers on the weight of a type, by the operand slot a cell stands in. */
        private final Operands operands;

        /**
         * Reads the settings.
         *
         * @param reader the reader of the block
         * @throws org.evochora.util.InvalidConfigurationException
         *         if a setting is missing, unknown, of the wrong type or out of its range, or if CODE has a weight
         *         and no kind of flip has one; the message names the setting
         */
        private Settings(ConfigReader reader) {
            substitutionRate = reader.requiredDouble(SUBSTITUTION_RATE, 0, 1);
            instructionWeights = new WeightedOpcodes.Settings(
                reader.block(INSTRUCTION_WEIGHTS, WeightedOpcodes.Settings.KEYS));
            types = new Types(reader.block(TYPES, Types.KEYS));
            operands = new Operands(reader.block(OPERANDS, Operands.KEYS));
        }

        /**
         * The block {@code types}: one block per molecule type, named after the type. A type without a
         * block has weight 0. A block holds the weight and what the strategy of its type reads.
         */
        private static final class Types {

            private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();

            static {
                for (int type : MoleculeTypeRegistry.orderedTypes()) {
                    KEYS.add(MoleculeTypeRegistry.typeToName(type));
                }
            }

            private static final ConfigReader.Keys TYPE_KEYS = new ConfigReader.Keys();
            private static final String WEIGHT = TYPE_KEYS.add("weight");

            private static final ConfigReader.Keys VALUE_KEYS = new ConfigReader.Keys(TYPE_KEYS);
            private static final String EXPONENT = VALUE_KEYS.add("exponent");

            private static final ConfigReader.Keys LABEL_KEYS = new ConfigReader.Keys(TYPE_KEYS);
            private static final String BITFLIPS = LABEL_KEYS.add("bitflips");

            private static final ConfigReader.Keys CODE_KEYS = new ConfigReader.Keys(TYPE_KEYS);
            private static final String OPERATION_FLIP_WEIGHT = CODE_KEYS.add("operation-flip-weight");
            private static final String FAMILY_FLIP_WEIGHT = CODE_KEYS.add("family-flip-weight");
            private static final String VARIANT_FLIP_WEIGHT = CODE_KEYS.add("variant-flip-weight");

            /** The selection weight of each type, at least 0, by its raw type index; 0 for a type without a block. */
            private final double[] weights = new double[TYPE_TABLE_SIZE];

            /** The perturbation exponent of each type that carries a number, 0 to 1, by its raw type index. */
            private final double[] exponents = new double[TYPE_TABLE_SIZE];

            /** The weight of an opcode flip that changes the operation, at least 0; 0 without a block CODE. */
            private final double operationFlipWeight;

            /** The weight of an opcode flip that leaves the family, at least 0; 0 without a block CODE. */
            private final double familyFlipWeight;

            /** The weight of an opcode flip that changes the operand form, at least 0; 0 without a block CODE. */
            private final double variantFlipWeight;

            /** The bits a flip changes in the hash of a LABEL, 0 to the bits of a value; 0 without its block. */
            private final int labelBitflips;

            /** The bits a flip changes in the hash of a LABELREF, 0 to the bits of a value; 0 without its block. */
            private final int labelrefBitflips;

            private Types(ConfigReader reader) {
                for (int type : MoleculeTypeRegistry.orderedTypes()) {
                    Optional<ConfigReader> block = block(reader, type);
                    if (block.isPresent()) {
                        weights[rawIndex(type)] = block.get().requiredDouble(WEIGHT, 0);
                        if (usesValueStrategy(type)) {
                            exponents[rawIndex(type)] = block.get().requiredDouble(EXPONENT, 0, 1);
                        }
                    }
                }
                Optional<ConfigReader> code = block(reader, Config.TYPE_CODE);
                operationFlipWeight = code.map(block -> block.requiredDouble(OPERATION_FLIP_WEIGHT, 0)).orElse(0.0);
                familyFlipWeight = code.map(block -> block.requiredDouble(FAMILY_FLIP_WEIGHT, 0)).orElse(0.0);
                variantFlipWeight = code.map(block -> block.requiredDouble(VARIANT_FLIP_WEIGHT, 0)).orElse(0.0);
                double codeWeight = weights[rawIndex(Config.TYPE_CODE)];
                if (codeWeight > 0 && operationFlipWeight + familyFlipWeight + variantFlipWeight == 0) {
                    throw reader.invalid(MoleculeTypeRegistry.typeToName(Config.TYPE_CODE),
                        "must give at least one flip weight a value above 0, but was 0 for all three");
                }
                labelBitflips = readBitflips(reader, Config.TYPE_LABEL);
                labelrefBitflips = readBitflips(reader, Config.TYPE_LABELREF);
            }

            private static int readBitflips(ConfigReader reader, int type) {
                return block(reader, type).map(block -> block.requiredInt(BITFLIPS, 0, LABEL_HASH_BITS)).orElse(0);
            }

            private static Optional<ConfigReader> block(ConfigReader reader, int type) {
                return reader.optional(MoleculeTypeRegistry.typeToName(type), name -> reader.block(name, keysOf(type)));
            }

            private static ConfigReader.Keys keysOf(int type) {
                return switch (type) {
                    case Config.TYPE_CODE -> CODE_KEYS;
                    case Config.TYPE_REGISTER -> TYPE_KEYS;
                    case Config.TYPE_LABEL, Config.TYPE_LABELREF -> LABEL_KEYS;
                    default -> VALUE_KEYS;
                };
            }
        }

        /** The multipliers on the weight of a type, by the operand slot a cell stands in: the block {@code operands}. */
        private static final class Operands {

            private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
            private static final String SCALAR = KEYS.add("scalar");
            private static final String VECTOR = KEYS.add("vector");

            /** The multiplier of a cell in a scalar immediate slot, at least 0. */
            private final double scalar;

            /** The multiplier of a cell that holds one component of a vector operand, at least 0. */
            private final double vector;

            private Operands(ConfigReader reader) {
                scalar = reader.requiredDouble(SCALAR, 0);
                vector = reader.requiredDouble(VECTOR, 0);
            }
        }
    }

    // --- Immutable config ---
    private final Random random;
    private final double substitutionRate;
    private final double operationFlipWeight;
    private final double familyFlipWeight;
    private final double variantFlipWeight;
    private final double totalFlipWeight;
    private final int labelBitflips;
    private final int labelrefBitflips;

    /** Multiplier on the type weight of a cell standing in a scalar immediate slot. */
    private final double operandsScalar;

    /** Multiplier on the type weight of a cell holding one component of a vector operand. */
    private final double operandsVector;

    /** Selection weight per type, indexed by raw type index. Length {@link #TYPE_TABLE_SIZE}. */
    private final double[] typeWeights;

    /**
     * Perturbation exponent per type, indexed by raw type index. Only the slots of types that use
     * the general value strategy are ever read. Length {@link #TYPE_TABLE_SIZE}.
     */
    private final double[] typeExponents;

    // --- Pre-computed opcode alternative tables (computed once at init) ---
    private final Int2ObjectOpenHashMap<WeightedOpcodes> operationFlipAlternatives;
    private final Int2ObjectOpenHashMap<WeightedOpcodes> familyFlipAlternatives;
    private final Int2ObjectOpenHashMap<WeightedOpcodes> variantFlipAlternatives;

    // --- Reservoir state, reused across births ---
    /** Whether the reservoir holds a candidate cell. */
    private boolean cellChosen;
    /** Type bits (unshifted, as in the packed molecule int) of the candidate cell. */
    private int chosenType;
    /** Raw value pattern of the candidate cell, the value bits as they are stored. */
    private int chosenRawValue;
    /** Marker of the candidate cell. */
    private int chosenMarker;
    /** Packed molecule of the candidate cell, kept for the record of what stood there before. */
    private int chosenMoleculeInt;
    /** Sum of the weights seen so far during the weighted reservoir walk. */
    private double weightSum;
    /** Coordinate of the candidate cell; sized from the world's dimension count on first use. */
    private int[] chosen;
    /** Slot code of the candidate cell: 0 for neither kind of slot, 1 for scalar, 2 for vector. */
    private int chosenSlotCode;
    /** Action code of the flip mode the last CODE mutation drew. */
    private int codeFlipAction;
    /** Coordinate of the cell a register swap exchanges with; sized like {@link #chosen}. */
    private int[] swapPartner;
    /** Collects the record of a write; reused so that a birth allocates only the record itself. */
    private final MutationRecord.Builder recordBuilder = new MutationRecord.Builder();
    /** The newborn's genome in the machine's reading frame; rebuilt for every substitution. */
    private final GenomeFrame frame = new GenomeFrame();
    /** The scan lines of the newborn's genome, which the reading frame is built on. */
    private final GenomeScanLines scanLines = new GenomeScanLines();

    /**
     * Creates a gene substitution plugin from configuration.
     *
     * @param randomProvider Source of randomness.
     * @param config The settings of the plugin, as {@link Settings} reads them.
     * @throws org.evochora.util.InvalidConfigurationException
     *         if a setting is missing, unknown, of the wrong type or out of its range; the message names the
     *         setting
     */
    public GeneSubstitutionPlugin(IRandomProvider randomProvider, com.typesafe.config.Config config) {
        Settings settings = new Settings(ConfigReader.ofEntry(config, Settings.KEYS));
        this.random = randomProvider.asJavaRandom();
        this.substitutionRate = settings.substitutionRate;
        this.operandsScalar = settings.operands.scalar;
        this.operandsVector = settings.operands.vector;
        this.typeWeights = settings.types.weights;
        this.typeExponents = settings.types.exponents;
        this.operationFlipWeight = settings.types.operationFlipWeight;
        this.familyFlipWeight = settings.types.familyFlipWeight;
        this.variantFlipWeight = settings.types.variantFlipWeight;
        this.totalFlipWeight = operationFlipWeight + familyFlipWeight + variantFlipWeight;
        this.labelBitflips = settings.types.labelBitflips;
        this.labelrefBitflips = settings.types.labelrefBitflips;

        this.operationFlipAlternatives = new Int2ObjectOpenHashMap<>();
        this.familyFlipAlternatives = new Int2ObjectOpenHashMap<>();
        this.variantFlipAlternatives = new Int2ObjectOpenHashMap<>();
        buildCodeAlternatives(settings.instructionWeights);
    }

    /** {@inheritDoc} */
    @Override
    public void onBirth(Organism child, Environment environment) {
        if (random.nextDouble() >= substitutionRate) {
            return;
        }
        substitute(child, environment);
    }

    /**
     * Performs gene substitution for a single newborn organism.
     * <p>
     * Reads the child's genome in the machine's reading frame, iterates its owned cells via
     * weighted reservoir sampling to select one random non-empty code-encoding molecule — each
     * cell weighted by its type and by the operand slot it stands in — then applies a type-specific
     * mutation and writes the result back: one cell, which a flip to NOP leaves empty and
     * unowned, or the two cells a register swap exchanges.
     *
     * @param child The newborn organism.
     * @param env The simulation environment.
     */
    void substitute(Organism child, Environment env) {
        int childId = child.getId();
        if (env.countCellsOwnedBy(childId) == 0) {
            LOG.debug("tick={} Organism {} gene substitution: no owned cells", child.getBirthTick(), childId);
            return;
        }

        EnvironmentProperties props = env.getProperties();
        int dims = props.getDimensions();
        if (chosen == null || chosen.length != dims) {
            chosen = new int[dims];
            swapPartner = new int[dims];
        }
        cellChosen = false;
        weightSum = 0.0;
        scanLines.build(env, childId, child.getDv(), child.getInitialPosition());
        frame.build(env, scanLines);

        // Weighted reservoir sampling over the owned cells.
        // The visit runs in flat-index order: the reservoir choice below must not depend on write history
        env.visitCellsOwnedBy(childId, cell -> {
            int moleculeInt = cell.moleculeInt();
            if (moleculeInt == 0) {
                return; // empty cell
            }
            int typeIdx = (moleculeInt & Config.TYPE_MASK) >>> Config.TYPE_SHIFT;
            if (typeIdx >= TYPE_TABLE_SIZE) {
                return; // no registered type has this index, so its weight is 0
            }
            double typeWeight = typeWeights[typeIdx];
            if (typeWeight <= 0.0) {
                return; // type disabled
            }
            int slotCode = slotCode(frame.slot(props.toFlatIndex(cell.coordinate())));
            double w = typeWeight * slotMultiplier(slotCode);
            if (w <= 0.0) {
                return; // the slot this cell stands in is switched off
            }
            weightSum += w;
            if (random.nextDouble() * weightSum < w) {
                cellChosen = true;
                System.arraycopy(cell.coordinate(), 0, chosen, 0, dims);
                chosenType = moleculeInt & Config.TYPE_MASK;
                chosenRawValue = moleculeInt & Config.VALUE_MASK;
                chosenMarker = (moleculeInt & Config.MARKER_MASK) >>> Config.MARKER_SHIFT;
                chosenMoleculeInt = moleculeInt;
                chosenSlotCode = slotCode;
            }
        });

        if (!cellChosen) {
            LOG.debug("tick={} Organism {} gene substitution: no mutable molecules", child.getBirthTick(), childId);
            return;
        }

        int selectedType = chosenType;
        int selectedRawValue = chosenRawValue;

        if (selectedType == Config.TYPE_REGISTER) {
            int partnerFlatIndex = adjacentRegisterSlot(env, childId, child.getDv());
            if (partnerFlatIndex >= 0) {
                swapWithRegisterSlot(child, env, props, partnerFlatIndex);
                return;
            }
        }

        int newValue;
        int actionCode;

        if (selectedType == Config.TYPE_CODE) {
            newValue = mutateCode(selectedRawValue);
            actionCode = codeFlipAction;
        } else if (selectedType == Config.TYPE_REGISTER) {
            newValue = mutateRegister(selectedRawValue);
            actionCode = ACTION_REGISTER_STEP;
        } else if (selectedType == Config.TYPE_LABEL) {
            newValue = mutateLabelHash(selectedRawValue, labelBitflips);
            actionCode = ACTION_LABEL_BITFLIP;
        } else if (selectedType == Config.TYPE_LABELREF) {
            newValue = mutateLabelHash(selectedRawValue, labelrefBitflips);
            actionCode = ACTION_LABELREF_BITFLIP;
        } else {
            newValue = mutateValue(selectedRawValue, typeExponents[rawIndex(selectedType)]);
            actionCode = ACTION_VALUE_PERTURBATION;
        }

        if (newValue == selectedRawValue) {
            LOG.debug("tick={} Organism {} gene substitution: no-op (value unchanged)", child.getBirthTick(), childId);
            return;
        }

        // A flip to NOP writes the empty cell, which has no owner
        Molecule written = new Molecule(selectedType, newValue, chosenMarker);
        env.setMoleculeAt(chosen, written, written.isEmpty() ? 0 : childId);

        // The one changed cell, as the flat index the environment persists cells by, the slot code
        // it stood in and what was done to it. A call that decided to change nothing has already
        // returned above, so every record here names a molecule that actually differs.
        child.recordBirthMutation(recordBuilder
                .start(getClass().getName(), MUTATION_KIND, child.getDv())
                .cell(props.toFlatIndex(chosen), chosenMoleculeInt, written.toInt())
                .param(chosenSlotCode)
                .param(actionCode)
                .build());

        if (LOG.isDebugEnabled()) {
            String typeName = MoleculeTypeRegistry.typeToName(selectedType);
            LOG.debug("tick={} Organism {} gene substitution: {}:{}->{} at {}",
                    child.getBirthTick(), childId, typeName,
                    displayValueForLog(selectedType, selectedRawValue),
                    displayValueForLog(selectedType, newValue), Arrays.toString(chosen));
        }
    }

    /**
     * Finds the register operand slot a selected REGISTER cell exchanges its molecule with.
     * <p>
     * The two cells beside the selected one along the newborn's direction vector are asked of the
     * reading frame. The cell in the direction of the vector is preferred; the cell before the
     * selected one is taken when the cell after it is no register slot. A neighbour outside the
     * world exists only where the world is toroidal, and there it is the cell on the opposite edge.
     * A neighbour the newborn does not own is no partner: the reading frame walks over foreign
     * cells as the machine does, but this plugin writes only what the newborn owns.
     * <p>
     * The coordinate of the answer is left in {@link #swapPartner}.
     *
     * @param env The simulation environment, asked for the owner of a neighbour.
     * @param childId The newborn whose cells may be written.
     * @param dv The newborn's direction vector.
     * @return The flat index of the neighbouring register slot, or {@code -1} when neither
     *         neighbour stands in one that the newborn owns.
     */
    private int adjacentRegisterSlot(Environment env, int childId, int[] dv) {
        EnvironmentProperties props = env.getProperties();
        int forward = neighbourFlatIndex(props, dv, 1);
        if (forward >= 0 && frame.slot(forward) == GenomeFrame.Slot.REGISTER
                && env.getOwnerIdAt(swapPartner) == childId) {
            return forward;
        }
        int backward = neighbourFlatIndex(props, dv, -1);
        if (backward >= 0 && frame.slot(backward) == GenomeFrame.Slot.REGISTER
                && env.getOwnerIdAt(swapPartner) == childId) {
            return backward;
        }
        return -1;
    }

    /**
     * Computes the cell one step from the selected cell along the direction vector.
     *
     * @param props The properties of the world the cells lie in.
     * @param dv The newborn's direction vector.
     * @param sign {@code 1} for the cell after the selected one, {@code -1} for the cell before it.
     * @return The neighbour's flat index, or {@code -1} when the step leaves a world that does not
     *         wrap; the neighbour's coordinate is left in {@link #swapPartner}.
     */
    private int neighbourFlatIndex(EnvironmentProperties props, int[] dv, int sign) {
        for (int i = 0; i < swapPartner.length; i++) {
            int coordinate = chosen[i] + sign * dv[i];
            int size = props.getDimensionSize(i);
            if (coordinate < 0 || coordinate >= size) {
                if (!props.isToroidal()) {
                    return -1;
                }
                coordinate = Math.floorMod(coordinate, size);
            }
            swapPartner[i] = coordinate;
        }
        return props.toFlatIndex(swapPartner);
    }

    /**
     * Exchanges the molecules of the selected cell and a neighbouring register operand slot.
     * <p>
     * Each molecule keeps its marker and moves to the other cell as it stands. Two cells holding
     * the same molecule would exchange nothing, so nothing is written and nothing is recorded; the
     * record of a swap names both cells, the selected one first.
     *
     * @param child The newborn organism.
     * @param env The simulation environment.
     * @param props The properties the flat indices are computed with.
     * @param partnerFlatIndex The flat index of the cell to swap with, whose coordinate stands in
     *                         {@link #swapPartner}.
     */
    private void swapWithRegisterSlot(Organism child, Environment env, EnvironmentProperties props,
                                      int partnerFlatIndex) {
        int partnerMoleculeInt = env.getMoleculeIntAt(swapPartner);
        if (partnerMoleculeInt == chosenMoleculeInt) {
            LOG.debug("tick={} Organism {} gene substitution: no-op (equal register molecules)",
                    child.getBirthTick(), child.getId());
            return;
        }

        env.setMoleculeAt(chosen, Molecule.fromInt(partnerMoleculeInt));
        env.setMoleculeAt(swapPartner, Molecule.fromInt(chosenMoleculeInt));

        child.recordBirthMutation(recordBuilder
                .start(getClass().getName(), MUTATION_KIND, child.getDv())
                .cell(props.toFlatIndex(chosen), chosenMoleculeInt, partnerMoleculeInt)
                .cell(partnerFlatIndex, partnerMoleculeInt, chosenMoleculeInt)
                .param(chosenSlotCode)
                .param(ACTION_REGISTER_SWAP)
                .build());

        if (LOG.isDebugEnabled()) {
            LOG.debug("tick={} Organism {} gene substitution: register swap {} <-> {}",
                    child.getBirthTick(), child.getId(), Arrays.toString(chosen),
                    Arrays.toString(swapPartner));
        }
    }

    /**
     * Reports the slot code a cell of the given role is recorded and weighted under.
     *
     * @param slot The role the reading frame gives the cell.
     * @return {@link #SLOT_CODE_SCALAR} for an immediate slot, {@link #SLOT_CODE_VECTOR} for a
     *         component of a vector operand, {@link #SLOT_CODE_NONE} for every other role.
     */
    private static int slotCode(GenomeFrame.Slot slot) {
        if (slot == GenomeFrame.Slot.SCALAR) {
            return SLOT_CODE_SCALAR;
        }
        if (slot == GenomeFrame.Slot.VECTOR) {
            return SLOT_CODE_VECTOR;
        }
        return SLOT_CODE_NONE;
    }

    /**
     * Returns the factor the type weight of a cell in this slot is multiplied by.
     *
     * @param slotCode The cell's slot code.
     * @return The configured multiplier of the slot; one for a cell in neither kind of slot.
     */
    private double slotMultiplier(int slotCode) {
        if (slotCode == SLOT_CODE_SCALAR) {
            return operandsScalar;
        }
        if (slotCode == SLOT_CODE_VECTOR) {
            return operandsVector;
        }
        return 1.0;
    }

    // ---- Per-type mutation methods ----

    /**
     * Mutates a CODE molecule's opcode value by flipping to a random valid alternative.
     * <p>
     * Selects a flip mode based on configured weights, then draws an alternative from the
     * pre-computed lookup table of that mode, in proportion to the weights of the alternatives: an operation flip keeps family and operand sources,
     * a family flip keeps the operand sources and leaves the family, and a variant flip keeps
     * family and operation and takes an opcode with the same number of operands. If the selected
     * mode has no alternative of weight above zero, returns the original value unchanged.
     * <p>
     * The mode that was drawn is left in {@link #codeFlipAction}, which is the action code the
     * record of the write carries.
     *
     * @param opcodeValue The current opcode value (bare, without TYPE_CODE bits).
     * @return The mutated opcode value, or the original if no alternative exists.
     */
    private int mutateCode(int opcodeValue) {
        double r = random.nextDouble() * totalFlipWeight;
        WeightedOpcodes alternatives;
        if (r < operationFlipWeight) {
            codeFlipAction = ACTION_OPCODE_OPERATION_FLIP;
            alternatives = operationFlipAlternatives.get(opcodeValue);
        } else if (r < operationFlipWeight + familyFlipWeight) {
            codeFlipAction = ACTION_OPCODE_FAMILY_FLIP;
            alternatives = familyFlipAlternatives.get(opcodeValue);
        } else {
            codeFlipAction = ACTION_OPCODE_VARIANT_FLIP;
            alternatives = variantFlipAlternatives.get(opcodeValue);
        }

        if (alternatives == null) {
            return opcodeValue;
        }

        return alternatives.opcodeAt(alternatives.drawIndex(random));
    }

    /**
     * Mutates a REGISTER molecule's value by ±1, clamped within the register bank.
     * <p>
     * This is what a REGISTER cell with no register operand slot beside it does; a cell that has
     * one exchanges its molecule with that cell instead.
     * <p>
     * Bank detection uses {@link RegisterBank} base addresses in descending order.
     *
     * @param regValue The current register ID.
     * @return The mutated register ID, clamped to bank boundaries.
     */
    private int mutateRegister(int regValue) {
        int delta = random.nextBoolean() ? 1 : -1;
        int newValue = regValue + delta;

        RegisterBank bank = RegisterBank.forId(regValue);
        if (bank == null) {
            return regValue;
        }
        return Math.max(bank.base, Math.min(bank.base + bank.count - 1, newValue));
    }

    /**
     * Mutates the value of a value-carrying molecule using scale-proportional perturbation.
     * <p>
     * Computes delta as {@code max(1, round(|value|^exponent))}, then adds a uniform random
     * offset in {@code [-delta, +delta]}. Small values therefore change relatively strongly and
     * large values relatively weakly, producing smooth fitness landscape perturbations.
     * <p>
     * The perturbation runs on the sign-extended value, so a stored {@code -1} moves by one rather
     * than by the delta belonging to its unsigned pattern. The sum is computed at full width and
     * brought into the value range by {@link ValueBounds#bound(long)}, the rule the instruction set
     * applies to the result of arithmetic on these values, so a mutation and a computation agree on
     * what a number past an end of the range becomes.
     * <p>
     * Input and output are the raw pattern of the value field, as for every mutator in this class:
     * the caller compares the returned pattern against the sampled one to detect a no-op.
     *
     * @param rawValue The current value as the raw pattern of the value field.
     * @param exponent The exponent of the scale-proportional delta, in {@code [0.0, 1.0]}.
     * @return The mutated value as the raw pattern of the value field.
     */
    private int mutateValue(int rawValue, double exponent) {
        int value = Molecule.extractSignedValue(rawValue);
        // StrictMath gives the same result on every platform, so the delta, and with it the run,
        // does not depend on the machine.
        int delta = Math.max(1, (int) Math.round(StrictMath.pow(Math.abs(value), exponent)));
        int offset = random.nextInt(2 * delta + 1) - delta;
        return ValueBounds.bound((long) value + offset) & Config.VALUE_MASK;
    }

    /**
     * Mutates a LABEL or LABELREF molecule's hash by flipping random bits.
     *
     * @param hash The current hash value.
     * @param bitflips Number of bits to flip.
     * @return The mutated hash, within the value field.
     */
    private int mutateLabelHash(int hash, int bitflips) {
        return flipBits(hash, bitflips);
    }

    /**
     * Flips a specified number of random bits in a label hash.
     * Uses a bitmask to track selected positions (zero allocation).
     *
     * @param hash The original hash.
     * @param bitflips Number of bits to flip.
     * @return The hash with flipped bits, within the value field.
     */
    int flipBits(int hash, int bitflips) {
        int selectedBits = 0;
        for (int i = 0; i < bitflips; i++) {
            int bit;
            do {
                bit = random.nextInt(LABEL_HASH_BITS);
            } while ((selectedBits & (1 << bit)) != 0);
            selectedBits |= (1 << bit);
            hash ^= (1 << bit);
        }
        return hash & LABEL_HASH_MAX;
    }

    // ---- Pre-computation ----

    /**
     * Builds the pre-computed opcode alternative tables for the three flip modes.
     * <p>
     * Everything a flip needs to know about an opcode comes from the instruction registry: the
     * family it belongs to, the operation it implements within that family, and its operand
     * sources, the list that says what the cells behind the opcode are read as. Two opcodes have
     * the same signature when those lists are equal element by element.
     * <ul>
     *   <li><b>Operation flip:</b> same family, same signature, another opcode. The operands keep
     *       their meaning and the instruction keeps its length; only what is done with them
     *       changes.</li>
     *   <li><b>Family flip:</b> same signature, another family. The group excludes every opcode of
     *       the opcode's own family, not only the opcode itself, because an operation number
     *       carries no meaning across families.</li>
     *   <li><b>Variant flip:</b> same family, same operation, another opcode whose signature has
     *       the same number of operands. The operation stays and the way its operands are supplied
     *       changes — a register form for an immediate one, a stack form for a register one.</li>
     * </ul>
     * This is called once at construction time; the resulting tables provide O(1) lookup during
     * mutation.
     */
    private void buildCodeAlternatives(WeightedOpcodes.Settings instructionWeights) {
        Map<Integer, String> allOpcodes = Instruction.getAllInstructions();

        // Intermediate grouping maps, keyed by what the respective flip keeps unchanged.
        Map<FamilySignature, IntArrayList> opGroups = new HashMap<>();
        Map<List<Instruction.OperandSource>, IntArrayList> famGroups = new HashMap<>();
        Map<FamilyOperationArity, IntArrayList> varGroups = new HashMap<>();

        for (int opcodeId : allOpcodes.keySet()) {
            List<Instruction.OperandSource> sources = Instruction.getOperandSourcesById(opcodeId);
            int family = Instruction.getFamilyById(opcodeId);
            int operation = Instruction.getOperationById(opcodeId);

            opGroups.computeIfAbsent(new FamilySignature(family, sources), k -> new IntArrayList()).add(opcodeId);
            famGroups.computeIfAbsent(sources, k -> new IntArrayList()).add(opcodeId);
            varGroups.computeIfAbsent(new FamilyOperationArity(family, operation, sources.size()),
                    k -> new IntArrayList()).add(opcodeId);
        }

        for (int opcodeId : allOpcodes.keySet()) {
            List<Instruction.OperandSource> sources = Instruction.getOperandSourcesById(opcodeId);
            int family = Instruction.getFamilyById(opcodeId);
            int operation = Instruction.getOperationById(opcodeId);

            operationFlipAlternatives.put(opcodeId, weighted(instructionWeights,
                    filterSelf(opGroups.get(new FamilySignature(family, sources)), opcodeId)));
            familyFlipAlternatives.put(opcodeId, weighted(instructionWeights,
                    filterFamily(famGroups.get(sources), family)));
            variantFlipAlternatives.put(opcodeId, weighted(instructionWeights,
                    filterSelf(varGroups.get(new FamilyOperationArity(family, operation, sources.size())),
                            opcodeId)));
        }
    }

    /**
     * Grouping key of the operation flip: the opcodes a flip may choose between are those of one
     * family whose operands are read the same way.
     *
     * @param family the instruction family
     * @param sources the operand sources in the order they are taken
     */
    private record FamilySignature(int family, List<Instruction.OperandSource> sources) {}

    /**
     * Grouping key of the variant flip: the opcodes a flip may choose between are those of one
     * operation of one family that take the same number of operands, so the operation stays and
     * only the way its operands are supplied changes.
     *
     * @param family the instruction family
     * @param operation the operation within that family
     * @param operandCount the number of operand sources, stack operands included
     */
    private record FamilyOperationArity(int family, int operation, int operandCount) {}

    /**
     * Weights the alternatives of one flip and leaves out those of weight zero.
     *
     * @param instructionWeights The weights of the opcodes.
     * @param alternatives The alternatives, or {@code null} if there are none.
     * @return The alternatives a flip may draw, or {@code null} if none weighs more than zero.
     */
    private static WeightedOpcodes weighted(WeightedOpcodes.Settings instructionWeights, int[] alternatives) {
        if (alternatives == null) {
            return null;
        }
        WeightedOpcodes selected = new WeightedOpcodes(instructionWeights, alternatives);
        return selected.isEmpty() ? null : selected;
    }

    /**
     * Filters a group list to exclude the given opcode, returning an array of alternatives.
     *
     * @param group The group of opcodes sharing a common key.
     * @param selfId The opcode to exclude.
     * @return An array of alternative opcodes, or {@code null} if no alternatives exist.
     */
    private static int[] filterSelf(IntArrayList group, int selfId) {
        if (group == null || group.size() <= 1) {
            return null;
        }
        int[] result = new int[group.size() - 1];
        int idx = 0;
        for (int i = 0; i < group.size(); i++) {
            int id = group.getInt(i);
            if (id != selfId) {
                result[idx++] = id;
            }
        }
        if (idx == 0) {
            return null;
        }
        return idx == result.length ? result : Arrays.copyOf(result, idx);
    }

    /**
     * Filters a group list to the opcodes outside one family, returning an array of alternatives.
     *
     * @param group The group of opcodes sharing a common key.
     * @param selfFamily The family to exclude, which is the family of the opcode being flipped.
     * @return An array of alternative opcodes, or {@code null} if no alternatives exist.
     */
    private static int[] filterFamily(IntArrayList group, int selfFamily) {
        if (group == null) {
            return null;
        }
        int[] result = new int[group.size()];
        int idx = 0;
        for (int i = 0; i < group.size(); i++) {
            int id = group.getInt(i);
            if (Instruction.getFamilyById(id) != selfFamily) {
                result[idx++] = id;
            }
        }
        if (idx == 0) {
            return null;
        }
        return idx == result.length ? result : Arrays.copyOf(result, idx);
    }

    // ---- Utilities ----

    /**
     * Returns the position of a molecule type's bits within the packed molecule integer, shifted
     * down to a small index. This is the index of every per-type lookup array in this class.
     *
     * @param type The shifted type constant.
     * @return The raw type index.
     */
    private static int rawIndex(int type) {
        return (type & Config.TYPE_MASK) >>> Config.TYPE_SHIFT;
    }

    /**
     * Returns the length a per-type lookup array needs to address every registered type.
     *
     * @return One more than the highest raw type index in the registry.
     */
    private static int typeTableSize() {
        int highest = 0;
        for (int type : MoleculeTypeRegistry.orderedTypes()) {
            highest = Math.max(highest, rawIndex(type));
        }
        return highest + 1;
    }

    /**
     * Reports whether a type is mutated by the general scale-proportional value perturbation.
     * <p>
     * The types that answer {@code false} carry an identifier in their value field — an opcode, a
     * register id, a label hash — and have a strategy of their own. Every other type carries a
     * plain number.
     *
     * @param type The shifted type constant.
     * @return true if the general value strategy applies to this type.
     */
    private static boolean usesValueStrategy(int type) {
        return type != Config.TYPE_CODE
                && type != Config.TYPE_REGISTER
                && type != Config.TYPE_LABEL
                && type != Config.TYPE_LABELREF;
    }

    /**
     * Returns the value to print for debug logging.
     * <p>
     * A value-carrying molecule is shown sign-extended, matching how every other reader of the
     * cell sees it. The remaining types carry identifiers, for which the raw pattern is correct.
     *
     * @param type The shifted type constant.
     * @param value The raw value pattern, the value bits as they are stored.
     * @return The value in the representation that belongs to the type.
     */
    private static int displayValueForLog(int type, int value) {
        return usesValueStrategy(type) ? Molecule.extractSignedValue(value) : value;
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
