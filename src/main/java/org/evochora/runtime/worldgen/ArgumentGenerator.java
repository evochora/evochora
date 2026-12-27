package org.evochora.runtime.worldgen;

import java.util.List;
import java.util.Optional;
import java.util.Random;

import org.evochora.runtime.Config;
import org.evochora.runtime.isa.Instruction;
import org.evochora.runtime.isa.Instruction.OperandSource;
import org.evochora.runtime.isa.RegisterBank;
import org.evochora.runtime.model.Molecule;
import org.evochora.runtime.model.ValueBounds;
import org.evochora.util.ConfigReader;

/**
 * Generates the arguments of an instruction a mutation inserts: for every operand the instruction
 * takes from the code, molecules of the type and in the number it reads there. Which values they carry
 * is drawn within the limits of the {@link Settings}, the block {@code args} of a mutation plugin.
 * <p>
 * <strong>Allocation.</strong> One {@link Molecule} per cell of the arguments.
 * <p>
 * <strong>Thread safety.</strong> Not thread-safe, as its random source is not.
 */
final class ArgumentGenerator {

    /** The label value that stands for none, for which a value is drawn. */
    static final int NO_LABEL = -1;

    /**
     * Which arguments are generated, read from the block {@code args} of the settings of a mutation
     * plugin.
     * <p>
     * Every setting may be missing: no argument of its kind is generated then, and an instruction that
     * needs one cannot be completed.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    static final class Settings {

        /** The keys of the block, with which the settings of a plugin take its reader. */
        static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
        private static final String REGISTER = KEYS.add("register");
        private static final String LOCATION_REGISTER = KEYS.add("location-register");
        private static final String DATA = KEYS.add("data");
        private static final String LABEL_REF = KEYS.add("label-ref");
        private static final String VECTOR = KEYS.add("vector");

        private static final String EXISTING = "existing";
        private static final String UNIT = "unit";

        /** The ids of the data registers an argument names. */
        private final Optional<Range> register;

        /** The ids of the location registers an argument names. */
        private final Optional<Range> locationRegister;

        /** The values of an immediate argument. */
        private final Optional<Range> data;

        /** Whether a label argument is generated; it refers to a label of the body. */
        private final boolean labelRef;

        /** Whether a vector argument is generated; it is a unit vector. */
        private final boolean vector;

        /**
         * Reads the settings.
         *
         * @param reader the reader of the block
         * @throws org.evochora.util.InvalidConfigurationException
         *         if a setting is of the wrong type, a range is not two integers in ascending order or
         *         gives a value a molecule cannot hold, or a word is not the one its setting knows; the
         *         message names the setting
         */
        Settings(ConfigReader reader) {
            register = readRange(reader, REGISTER, RegisterBank.DR.base);
            locationRegister = readRange(reader, LOCATION_REGISTER, RegisterBank.LR.base);
            data = readRange(reader, DATA, 0);
            labelRef = readWord(reader, LABEL_REF, EXISTING);
            vector = readWord(reader, VECTOR, UNIT);
        }

        private static Optional<Range> readRange(ConfigReader reader, String key, int base) {
            return reader.optional(key, block -> new Range(reader.block(block, Range.KEYS), base));
        }

        private static boolean readWord(ConfigReader reader, String key, String word) {
            Optional<String> configured = reader.optional(key, reader::requiredString);
            if (configured.isPresent() && !configured.get().equals(word)) {
                throw reader.invalid(key, "must be \"" + word + "\", but was \"" + configured.get() + "\"");
            }
            return configured.isPresent();
        }

        /** The values an argument is drawn from: a block with a {@code range}. */
        private static final class Range {

            private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
            private static final String RANGE = KEYS.add("range");

            /** The smallest value a molecule receives. */
            private final int min;

            /** The greatest value a molecule receives, not below {@link #min}. */
            private final int max;

            /**
             * @param base what is added to a number of the range to give the value of the molecule
             */
            private Range(ConfigReader reader, int base) {
                List<Integer> range = reader.requiredIntList(RANGE);
                if (range.size() != 2 || range.get(0) > range.get(1)) {
                    throw reader.invalid(RANGE, "must be two integers in ascending order, but was " + range);
                }
                int first = ValueBounds.MIN_VALUE - base;
                int last = ValueBounds.MAX_VALUE - base;
                if (range.get(0) < first || range.get(1) > last) {
                    throw reader.invalid(RANGE, "must lie between " + first + " and " + last + ", but was " + range);
                }
                min = base + range.get(0);
                max = base + range.get(1);
            }
        }
    }

    private final Random random;

    private final boolean generatesRegister;
    private final int registerMin;
    private final int registerMax;

    private final boolean generatesLocationRegister;
    private final int locationRegisterMin;
    private final int locationRegisterMax;

    private final boolean generatesData;
    private final int dataMin;
    private final int dataMax;

    private final boolean generatesLabelRef;
    private final boolean generatesVector;

    /**
     * Creates the generator.
     *
     * @param random The source the arguments are drawn from.
     * @param settings Which arguments are generated.
     */
    ArgumentGenerator(Random random, Settings settings) {
        this.random = random;
        this.generatesRegister = settings.register.isPresent();
        this.registerMin = settings.register.map(range -> range.min).orElse(0);
        this.registerMax = settings.register.map(range -> range.max).orElse(0);
        this.generatesLocationRegister = settings.locationRegister.isPresent();
        this.locationRegisterMin = settings.locationRegister.map(range -> range.min).orElse(0);
        this.locationRegisterMax = settings.locationRegister.map(range -> range.max).orElse(0);
        this.generatesData = settings.data.isPresent();
        this.dataMin = settings.data.map(range -> range.min).orElse(0);
        this.dataMax = settings.data.map(range -> range.max).orElse(0);
        this.generatesLabelRef = settings.labelRef;
        this.generatesVector = settings.vector;
    }

    /**
     * Appends the arguments of an instruction to the molecules of an insertion, in the order the
     * instruction reads them.
     *
     * @param opcodeId The opcode of the instruction.
     * @param dims The number of dimensions of the environment, which a vector has components for.
     * @param labelValue The value a label argument carries, or {@link #NO_LABEL} to draw one.
     * @param chain Receives the arguments; where the result is {@code false}, it may have received some.
     * @return {@code true} if the arguments are complete, {@code false} if the instruction needs one of a
     *         kind that is not generated.
     */
    boolean append(int opcodeId, int dims, int labelValue, List<Molecule> chain) {
        for (OperandSource source : Instruction.getOperandSourcesById(opcodeId)) {
            switch (source) {
                case REGISTER -> {
                    if (!generatesRegister) {
                        return false;
                    }
                    chain.add(new Molecule(Config.TYPE_REGISTER, randomInRange(registerMin, registerMax)));
                }
                case IMMEDIATE -> {
                    if (!generatesData) {
                        return false;
                    }
                    chain.add(new Molecule(Config.TYPE_DATA, randomInRange(dataMin, dataMax)));
                }
                case LABEL -> {
                    if (!generatesLabelRef) {
                        return false;
                    }
                    // A label value is a bit pattern over the whole value field of a cell
                    int value = labelValue == NO_LABEL ? random.nextInt(Config.VALUE_MASK + 1) : labelValue;
                    chain.add(new Molecule(Config.TYPE_LABELREF, value));
                }
                case LOCATION_REGISTER -> {
                    if (!generatesLocationRegister) {
                        return false;
                    }
                    chain.add(new Molecule(Config.TYPE_REGISTER, randomInRange(locationRegisterMin, locationRegisterMax)));
                }
                case VECTOR -> {
                    if (!generatesVector) {
                        return false;
                    }
                    appendUnitVector(dims, chain);
                }
                case STACK -> { /* no molecule in the code */ }
            }
        }
        return true;
    }

    /** Appends a vector with one component of 1 or -1 and all others 0. */
    private void appendUnitVector(int dims, List<Molecule> chain) {
        int axis = random.nextInt(dims);
        int sign = random.nextBoolean() ? 1 : -1;
        for (int d = 0; d < dims; d++) {
            int value = (d == axis) ? sign : 0;
            chain.add(new Molecule(Config.TYPE_DATA, value & Config.VALUE_MASK));
        }
    }

    /** Draws a value between two bounds, both included; equal bounds take no random number. */
    private int randomInRange(int min, int max) {
        if (min == max) {
            return min;
        }
        return min + random.nextInt(max - min + 1);
    }
}
