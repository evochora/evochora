package org.evochora.runtime.worldgen;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.function.IntPredicate;

import org.evochora.runtime.isa.Instruction;
import org.evochora.util.ConfigReader;

import com.typesafe.config.ConfigUtil;

import it.unimi.dsi.fastutil.ints.Int2DoubleOpenHashMap;

/**
 * A set of opcodes a mutation draws from, each with a weight above zero, drawn in proportion to
 * its weight. The weights come from the {@link Settings}, the block {@code instruction-weights} of a
 * mutation plugin.
 * <p>
 * Built once when a plugin is configured and read on every draw; the draw allocates nothing.
 */
final class WeightedOpcodes {

    /**
     * How strongly a mutation plugin prefers each opcode when it draws one, read from the block
     * {@code instruction-weights} of its settings.
     * <p>
     * The weight of an opcode is the weight of its family, the instruction class that registers it,
     * times its own weight. An entry of {@code families} is named after the class of a family and carries
     * its {@code weight} and a {@code default} for its opcodes that are not named under its
     * {@code opcodes}; a family without an entry weighs the top-level {@code default}, and each of its
     * opcodes one. A weight of zero leaves an opcode out. With a top-level {@code default} of one the
     * families name what is left out; with zero they name what is drawn, and an instruction added later
     * is not. Every setting but {@code families} and {@code opcodes} is required; a
     * block that is missing has no entries.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    static final class Settings {

        /** The keys of the block, with which the settings of a plugin take its reader. */
        static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
        private static final String DEFAULT = KEYS.add("default");
        private static final String FAMILIES = KEYS.add("families");

        /** The weight of every registered opcode, at least 0. */
        private final Int2DoubleOpenHashMap weightByOpcode = new Int2DoubleOpenHashMap();

        /**
         * Reads the settings.
         *
         * @param reader the reader of the block
         * @throws org.evochora.util.InvalidConfigurationException
         *         if a setting is missing, unknown, of the wrong type or a negative weight, if an entry of
         *         {@code families} names no class that registers instructions, or if {@code opcodes} names
         *         no instruction, one of another family or one twice; the message names the setting
         */
        Settings(ConfigReader reader) {
            double familyDefault = reader.requiredDouble(DEFAULT, 0);
            Map<String, Family> families = readFamilies(reader);
            for (Instruction.InstructionInfo info : Instruction.getInstructionSetInfo()) {
                Family family = families.get(info.family().getName());
                weightByOpcode.put(info.opcodeId(), family == null ? familyDefault : family.weightOf(info.opcodeId()));
            }
        }

        private static Map<String, Family> readFamilies(ConfigReader reader) {
            Map<String, Family> families = new HashMap<>();
            for (String className : reader.optionalEntryNames(FAMILIES).orElse(List.of())) {
                String key = ConfigUtil.joinPath(FAMILIES, className);
                if (Instruction.getInstructionSetInfo().stream().noneMatch(info -> info.family().getName().equals(className))) {
                    throw reader.invalid(key, "names no class that registers instructions");
                }
                families.put(className, new Family(reader.block(key, Family.KEYS), className));
            }
            return families;
        }

        /**
         * Returns the weight of an opcode.
         *
         * @param opcodeId the opcode ID
         * @return its weight, zero for an opcode that is not registered
         */
        private double weightOf(int opcodeId) {
            return weightByOpcode.get(opcodeId);
        }

        /** The weights of one family: an entry of the block {@code families}. */
        private static final class Family {

            private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
            private static final String WEIGHT = KEYS.add("weight");
            private static final String DEFAULT = KEYS.add("default");
            private static final String OPCODES = KEYS.add("opcodes");

            private final double weight;
            private final double opcodeDefault;

            /** The weights of the opcodes named one by one. */
            private final Int2DoubleOpenHashMap weightByOpcode = new Int2DoubleOpenHashMap();

            private Family(ConfigReader reader, String className) {
                weight = reader.requiredDouble(WEIGHT, 0);
                opcodeDefault = reader.requiredDouble(DEFAULT, 0);
                for (String name : reader.optionalEntryNames(OPCODES).orElse(List.of())) {
                    String key = ConfigUtil.joinPath(OPCODES, name);
                    String instruction = name.toUpperCase(Locale.ROOT);
                    Integer opcodeId = Instruction.getInstructionIdByName(instruction);
                    if (opcodeId == null) {
                        throw reader.invalid(key, "names no instruction");
                    }
                    String family = Instruction.getInstructionClassById(opcodeId).getName();
                    if (!family.equals(className)) {
                        throw reader.invalid(key, "names an instruction of the family " + family);
                    }
                    if (weightByOpcode.containsKey(opcodeId.intValue())) {
                        throw reader.invalid(OPCODES, "names '" + instruction + "' twice");
                    }
                    weightByOpcode.put(opcodeId.intValue(), reader.requiredDouble(key, 0));
                }
            }

            private double weightOf(int opcodeId) {
                return weight * weightByOpcode.getOrDefault(opcodeId, opcodeDefault);
            }
        }
    }

    private final int[] opcodeIds;
    /** Running sums of the weights, parallel to {@link #opcodeIds}; the last one is the total. */
    private final double[] cumulative;

    /**
     * Creates the set of the opcodes among some candidates that weigh more than zero.
     *
     * @param settings the weights of the opcodes
     * @param candidates the opcodes that may be drawn at all
     */
    WeightedOpcodes(Settings settings, int[] candidates) {
        int[] ids = new int[candidates.length];
        double[] sums = new double[candidates.length];
        int n = 0;
        double sum = 0.0;
        for (int candidate : candidates) {
            double weight = settings.weightOf(candidate);
            if (weight > 0.0) {
                sum += weight;
                ids[n] = candidate;
                sums[n] = sum;
                n++;
            }
        }
        this.opcodeIds = Arrays.copyOf(ids, n);
        this.cumulative = Arrays.copyOf(sums, n);
    }

    /**
     * Creates the set of every registered opcode a predicate accepts and that weighs more than zero.
     *
     * @param settings the weights of the opcodes
     * @param candidate which opcodes may be drawn at all
     * @return the set, with the opcodes in ascending order of their IDs
     */
    static WeightedOpcodes ofRegistered(Settings settings, IntPredicate candidate) {
        return new WeightedOpcodes(settings, Instruction.getAllInstructions().keySet().stream()
                .mapToInt(Integer::intValue)
                .filter(candidate)
                .sorted()
                .toArray());
    }

    /**
     * Tells whether the set holds no opcode.
     *
     * @return {@code true} if nothing can be drawn
     */
    boolean isEmpty() {
        return opcodeIds.length == 0;
    }

    /**
     * Returns the number of opcodes in the set.
     *
     * @return the number of opcodes that can be drawn
     */
    int size() {
        return opcodeIds.length;
    }

    /**
     * Returns the opcode at a position of the set.
     *
     * @param index the position, below {@link #size()}
     * @return the opcode
     */
    int opcodeAt(int index) {
        return opcodeIds[index];
    }

    /**
     * Draws a position of the set, each with a probability proportional to its opcode's weight.
     *
     * @param random the random source, of which one number is taken
     * @return the position of the drawn opcode
     * @throws IllegalStateException if the set is empty
     */
    int drawIndex(Random random) {
        if (opcodeIds.length == 0) {
            throw new IllegalStateException("No opcode to draw from");
        }
        double r = random.nextDouble() * cumulative[cumulative.length - 1];
        int index = Arrays.binarySearch(cumulative, r);
        // An exact hit on a running sum belongs to the next opcode, since the draw is below it
        index = index >= 0 ? index + 1 : -index - 1;
        return Math.min(index, opcodeIds.length - 1);
    }
}
