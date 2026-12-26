// src/main/java/org/evochora/world/Molecule.java
package org.evochora.runtime.model;

import java.math.BigInteger;
import org.evochora.runtime.Config;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Represents a molecule in the environment, with a type and a value.
 * <p>
 * <strong>{@code CODE:0} is the empty cell</strong> and carries two invariants: an empty cell has
 * <em>no marker</em> and <em>no owner</em>.
 * <p>
 * The first holds for whatever is written into the grid as a molecule: {@link #toInt()} packs
 * {@code CODE:0} as {@code 0}, with or without a marker on the record, so that the packed value
 * {@code 0} and the empty cell are one and the same. The second this record cannot see, and it
 * holds because every path that writes into the grid upholds it:
 * <ul>
 *   <li>The world-interaction instructions clear the marker when writing {@code CODE:0}, whatever the
 *       organism's marker register holds, and leave the cell they empty without an owner.</li>
 *   <li>Reading a molecule consumes it and clears the cell's ownership.</li>
 *   <li>The death handlers may leave an organism's cells empty but owned; the simulation clears that
 *       organism's ownership immediately afterwards, which is why handlers must not clear it
 *       themselves.</li>
 *   <li>{@link #fromInt(int)} repairs a marked {@code CODE:0} it finds in stored data and reports it,
 *       since such a value can only come from a path that writes packed values of its own.</li>
 * </ul>
 * Anything that gains write access to the grid has to uphold both. A marked or owned empty cell
 * is not merely untidy: ownership decides what a newborn inherits and which cells the mutation
 * operators may write into, and an empty cell that carries a marker survives in memory but not
 * through serialization — a run would then continue differently after a resume than without one.
 *
 * @param type The type of the molecule.
 * @param value The value of the molecule.
 * @param marker The marker of the molecule.
 */
public record Molecule(int type, int value, int marker) {
    
    private static final Logger LOG = LoggerFactory.getLogger(Molecule.class);

    /**
     * Convenience constructor for creating a molecule with a default marker of 0.
     * @param type The type of the molecule.
     * @param value The value of the molecule.
     */
    public Molecule(int type, int value) {
        this(type, value, 0);
    }

    /**
     * Converts the molecule to its integer representation.
     * <p>
     * {@code 0} is reserved for {@code CODE:0}, the empty cell: {@code DATA:0} or
     * {@code STRUCTURE:0} pack to their type bits, and {@code CODE:0} packs to {@code 0} whatever
     * marker the record carries, because an empty cell has none.
     *
     * @return The integer representation of the molecule.
     */
    public int toInt() {
        if (this.value() == 0 && this.type() == Config.TYPE_CODE) {
            return 0;
        }
        // Otherwise, the type is always combined with the value.
        // Marker must be shifted to its correct bit position.
        return ((this.marker() & Config.MARKER_VALUE_MASK) << Config.MARKER_SHIFT)
             | this.type()
             | (this.value() & Config.VALUE_MASK);
    }

    /**
     * Gets the scalar value of the molecule.
     * @return The scalar value.
     */
    public int toScalarValue() {
        return this.value();
    }

    /**
     * Tells whether the molecule is the empty cell, {@code CODE:0}. A marker on the record makes
     * no difference, as it makes none to {@link #toInt()}: an empty cell has no marker.
     *
     * @return {@code true} if the molecule is {@code CODE:0}
     */
    public boolean isEmpty() {
        return this.type() == Config.TYPE_CODE && this.value() == 0;
    }

    /**
     * Extracts the sign-extended value component from a packed molecule integer.
     * <p>
     * The value occupies the lowest {@link Config#VALUE_BITS} bits in two's complement. The raw bit
     * pattern on its own is unsigned, so a stored {@code -1} reads as a large positive number unless
     * it is sign-extended. This method is the single place where that conversion is implemented.
     * <p>
     * It is static and takes the packed integer rather than a {@code Molecule}, so that callers on
     * the instruction-execution path can read the value without allocating a record.
     *
     * @param moleculeInt The packed molecule integer.
     * @return The value component, sign-extended to a full {@code int}.
     */
    public static int extractSignedValue(int moleculeInt) {
        int rawValue = moleculeInt & Config.VALUE_MASK;
        if ((rawValue & (1 << (Config.VALUE_BITS - 1))) != 0) {
            rawValue |= ~((1 << Config.VALUE_BITS) - 1);
        }
        return rawValue;
    }

    /**
     * Extracts the value component of a packed molecule integer in the format its type declares.
     * <p>
     * Every molecule type is registered with a {@link MoleculeValueFormat}: a number is returned
     * sign-extended, as {@link #extractSignedValue(int)} returns it, a bit pattern as the raw value
     * bits in the range {@code 0} to {@link Config#VALUE_MASK}.
     * <p>
     * This is the value to hand to consumers outside the runtime, where a bit pattern serves as a
     * key. The instruction-execution path keeps using {@link #extractSignedValue(int)}.
     *
     * @param moleculeInt The packed molecule integer.
     * @return The value as the declared format of the molecule's type reads it.
     */
    public static int extractTypedValue(int moleculeInt) {
        return MoleculeTypeRegistry.valueFormatOf(moleculeInt).read(moleculeInt);
    }

    /**
     * Writes the value component of a packed molecule integer as text, in the format its type
     * declares — a number in decimal, a bit pattern in hexadecimal.
     * <p>
     * The text is for reading only; {@link #parse(String)} reads decimal values whatever the type.
     *
     * @param moleculeInt The packed molecule integer.
     * @return The text of the value, without the type name.
     */
    public static String formatValue(int moleculeInt) {
        return MoleculeTypeRegistry.valueFormatOf(moleculeInt).write(moleculeInt);
    }

    /**
     * Reports whether two molecule types may take part in the same scalar value operation.
     * <p>
     * Two types are value-compatible when computing with or comparing their values is meaningful
     * under strict typing. Identical types always are. Beyond that, {@link Config#TYPE_DATA} and
     * {@link Config#TYPE_STATE} are interchangeable: both hold a plain number and differ only in
     * whether the cell belongs to an organism's genome or to the memory the organism writes while
     * it runs. A value loaded from a state cell therefore computes and compares against the
     * {@code DATA} constants in the organism's own code.
     * <p>
     * The operations that ask this question are the scalar arithmetic and MIN/MAX paths of
     * {@code ArithmeticInstruction}, the two-operand and shift paths of {@code BitwiseInstruction},
     * the value comparisons of {@code AbstractConditionInstruction}, and the marker operand of the
     * {@code SMR*} and {@code CMR*} instructions in {@code StateInstruction}.
     * <p>
     * Compatibility does not make the two types equal: the result of an operation keeps the type of
     * its first operand, and type comparisons ({@code IFT*}, {@code INT*}) as well as type scans
     * ({@code SNT*}) still match exactly.
     * <p>
     * It is static and takes the type bits as they are stored in a packed molecule integer, so that
     * callers on the instruction-execution path can ask without allocating a record. Equality is
     * the fast path.
     *
     * @param typeA The first molecule type, a {@code Config.TYPE_*} constant.
     * @param typeB The second molecule type, a {@code Config.TYPE_*} constant.
     * @return true if values of the two types may be combined or compared, false otherwise.
     */
    public static boolean areValueCompatible(int typeA, int typeB) {
        if (typeA == typeB) {
            return true;
        }
        return (typeA == Config.TYPE_DATA && typeB == Config.TYPE_STATE)
                || (typeA == Config.TYPE_STATE && typeB == Config.TYPE_DATA);
    }

    /**
     * Computes the form in which a molecule an organism writes into the environment is stored.
     * <p>
     * A write carries the organism's Molecule Marker Register into the grid, and the marker
     * register also decides whether the written molecule is part of a genome or the organism's
     * own memory. This method is the single definition of that rule:
     * <ul>
     *   <li>{@code CODE:0} is the empty cell and is always stored with marker 0, whatever the
     *       marker register holds. A written {@code CODE:0} that already carries marker bits
     *       violates that invariant before it reaches the grid and is reported as such.</li>
     *   <li>{@link Config#TYPE_DATA} written while the marker register is 0 is stored as
     *       {@link Config#TYPE_STATE} with the same value: marker 0 is the ephemeral class, and
     *       what an organism writes in it is its own working memory rather than genetic material.
     *       Which molecules the genome hash leaves out is a parameter of the run; {@code STATE}
     *       is one of them unless the run configures otherwise (see {@link GenomeRule}).</li>
     *   <li>Every other molecule keeps its type; the marker register is stamped into it.</li>
     * </ul>
     * The value is carried over unchanged, so a stored molecule differs from the written one at
     * most in its type and marker bits.
     * <p>
     * Everything that has to know what a write ends up as goes through this method: the write
     * paths of the world-interaction instructions, which store the result, and the thermodynamic
     * policies, which price it, so that write costs and read costs both key on what a cell
     * actually holds.
     * <p>
     * It is static and works on packed molecule integers, so that callers on the
     * instruction-execution path need no record allocation.
     *
     * @param moleculeInt The packed molecule integer the organism writes; any marker bits it
     *                    carries are replaced by the marker register.
     * @param markerRegister The writing organism's marker register value (0-15).
     * @return The packed molecule integer as it is stored in the environment.
     */
    public static int storedFormOfWrite(int moleculeInt, int markerRegister) {
        int type = moleculeInt & Config.TYPE_MASK;
        int value = moleculeInt & Config.VALUE_MASK;
        if (type == Config.TYPE_CODE && value == 0) {
            int marker = (moleculeInt & Config.MARKER_MASK) >>> Config.MARKER_SHIFT;
            if (marker != 0) {
                LOG.error("CODE:0 molecule with marker={} - fixing to marker=0", marker,
                          new IllegalStateException("Invariant violation: CODE:0 must have marker=0"));
            }
            return 0;
        }
        int storedType = (type == Config.TYPE_DATA && markerRegister == 0) ? Config.TYPE_STATE : type;
        return ((markerRegister & Config.MARKER_VALUE_MASK) << Config.MARKER_SHIFT) | storedType | value;
    }

    /**
     * Creates a molecule from its integer representation.
     * @param fullValue The integer representation of the molecule.
     * @return The created molecule.
     */
    public static Molecule fromInt(int fullValue) {
        if (fullValue == 0) {
            return new Molecule(Config.TYPE_CODE, 0, 0);
        }
        // Extract marker and shift it back to 0-15 range
        // Use unsigned shift (>>>) to avoid sign-extension when bit 31 is set (marker >= 8)
        int marker = (fullValue & Config.MARKER_MASK) >>> Config.MARKER_SHIFT;
        int type = fullValue & Config.TYPE_MASK;
        int rawValue = extractSignedValue(fullValue);
        
        // Invariant check: CODE:0 must have marker=0
        if (type == Config.TYPE_CODE && rawValue == 0 && marker != 0) {
            LOG.error("CODE:0 molecule with marker={} - fixing to marker=0", marker,
                      new IllegalStateException("Invariant violation: CODE:0 must have marker=0"));
            marker = 0;
        }
        
        return new Molecule(type, rawValue, marker);
    }

    /**
     * Gets the owner of this molecule from the environment.
     * @param environment The environment.
     * @param coord The coordinate of the molecule.
     * @return The owner ID.
     */
    public int getOwnerFrom(Environment environment, int... coord) {
        return environment.getOwnerId(coord);
    }

    /**
     * Sets the owner of this molecule in the environment.
     * @param environment The environment.
     * @param ownerId The owner ID.
     * @param coord The coordinate of the molecule.
     */
    public void setOwnerIn(Environment environment, int ownerId, int... coord) {
        environment.setOwnerId(ownerId, coord);
    }

    /**
     * Gets the owner of the molecule at the specified coordinates.
     * @param environment The environment.
     * @param coord The coordinate of the molecule.
     * @return The owner ID.
     */
    public static int getOwner(Environment environment, int... coord) {
        return environment.getOwnerId(coord);
    }

    /**
     * Sets the owner of the molecule at the specified coordinates.
     * @param environment The environment.
     * @param ownerId The owner ID.
     * @param coord The coordinate of the molecule.
     */
    public static void setOwner(Environment environment, int ownerId, int... coord) {
        environment.setOwnerId(ownerId, coord);
    }

    /**
     * Translates a molecule type name (e.g., "ENERGY") to its integer constant (e.g., Config.TYPE_ENERGY).
     * The names it accepts are those registered in {@link MoleculeTypeRegistry}. This is the
     * tolerant form of the lookup, for callers that read type names from configuration and want
     * to report an unknown name themselves instead of failing.
     *
     * @param typeName The name of the molecule type (case-insensitive).
     * @return An Optional containing the integer constant if found, or empty if the name is null
     *         or names no registered type.
     */
    public static java.util.Optional<Integer> getTypeConstantByName(String typeName) {
        return MoleculeTypeRegistry.findType(typeName);
    }

    /**
     * Parses a molecule specification in the literal form {@code TYPE:VALUE}.
     * <p>
     * This is the syntax in which configuration names a concrete molecule, for example
     * {@code "ENERGY:100"} or {@code "CODE:0"}. The type name is case-insensitive and must be one
     * of the names registered in {@link MoleculeTypeRegistry}; the value is a decimal integer between
     * {@link ValueBounds#MIN_VALUE} and {@link ValueBounds#MAX_VALUE}. The resulting molecule carries
     * marker 0.
     *
     * @param spec The molecule specification, e.g. {@code "ENERGY:100"}.
     * @return The molecule the specification denotes.
     * @throws ParseException if the specification is not of the form {@code TYPE:VALUE}, if the value is
     *                        no integer or outside the range of a molecule's value, or if the type name
     *                        is not registered.
     */
    public static Molecule parse(String spec) {
        String[] parts = spec.split(":", -1);
        if (parts.length != 2) {
            throw new ParseException(spec, "which is not of the form TYPE:VALUE");
        }
        int type = getTypeConstantByName(parts[0].trim())
            .orElseThrow(() -> new ParseException(spec, "whose type is no molecule type"));

        BigInteger value;
        try {
            value = new BigInteger(parts[1].trim());
        } catch (NumberFormatException e) {
            throw new ParseException(spec, "whose value is no integer");
        }
        if (value.compareTo(BigInteger.valueOf(ValueBounds.MIN_VALUE)) < 0
                || value.compareTo(BigInteger.valueOf(ValueBounds.MAX_VALUE)) > 0) {
            throw new ParseException(spec, "whose value is not between " + ValueBounds.MIN_VALUE + " and "
                + ValueBounds.MAX_VALUE);
        }
        return new Molecule(type, value.intValue());
    }

    /**
     * Thrown when a text does not name a molecule, or a molecule type where one is asked for.
     * <p>
     * Kept apart from the plain {@link IllegalArgumentException} a wrong call raises, so that a caller that
     * takes the text from a configuration can report it as a fault of that text.
     */
    public static class ParseException extends IllegalArgumentException {

        private static final long serialVersionUID = 1L;

        /** The text that could not be read. */
        private final String text;

        /** What is wrong with the text, as a relative clause. */
        private final String reason;

        /**
         * Creates the exception for one text.
         *
         * @param text   the text that could not be read
         * @param reason what is wrong with it, as a relative clause, such as {@code whose value is no integer}
         */
        ParseException(String text, String reason) {
            super("Invalid molecule '" + text + "', " + reason);
            this.text = text;
            this.reason = reason;
        }

        /**
         * Returns the text that could not be read.
         *
         * @return the text as it was given
         */
        public String text() {
            return text;
        }

        /**
         * Returns what is wrong with the text.
         *
         * @return a relative clause that follows the text, such as {@code whose value is no integer}
         */
        public String reason() {
            return reason;
        }
    }

    @Override
    public String toString() {
        String typePrefix = MoleculeTypeRegistry.typeToName(this.type());
        return typePrefix + ":" + formatValue(this.toInt()) + " M:" + this.marker();
    }
}