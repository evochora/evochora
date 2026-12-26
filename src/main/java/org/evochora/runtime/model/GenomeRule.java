package org.evochora.runtime.model;

import org.evochora.runtime.Config;

import java.util.ArrayList;
import java.util.List;

/**
 * Decides which of an organism's molecules the genome hash leaves out.
 * <p>
 * The genome is what the analytics treat as an organism's heritable material: the cells a child
 * receives from its parent and by which two organisms are recognised as the same strain. Not every
 * cell an organism owns belongs to it. A {@code STATE} cell holds what the organism wrote for
 * itself while running — a counter, a threshold, a slot it reads back later — and its content
 * differs between copies of one genome, so including it would make every birth look like a
 * mutation. The ancestor likewise encloses itself in a {@code STRUCTURE:10} shell: a
 * wall it builds, not code it inherits.
 * <p>
 * Which molecules are left out is a parameter of the run, configured under the key
 * {@code genome-exclude} in the {@code organism} block of the runtime configuration and recorded with
 * the run's resolved configuration. An entry is either a bare type name, which excludes every
 * molecule of that type, or a molecule specification {@code TYPE:VALUE} as
 * {@link Molecule#parse(String)} reads it, which excludes only molecules of that type carrying
 * that value. Marker bits play no part: a cell is judged by its type and value alone.
 * <p>
 * <strong>Thread Safety:</strong> instances are immutable after construction and may be consulted
 * from any number of threads.
 */
public final class GenomeRule {

    /**
     * The number of distinct raw type indices a packed molecule can carry.
     */
    private static final int RAW_TYPE_COUNT = 1 << Config.TYPE_BITS;

    /**
     * Bits of a packed molecule that identify it for this rule: type and value, never the marker.
     */
    private static final int TYPE_AND_VALUE_MASK = Config.TYPE_MASK | Config.VALUE_MASK;

    /**
     * Indexed by raw type index: whole types that are excluded regardless of their value.
     */
    private final boolean[] excludedTypes;

    /**
     * Indexed by raw type index: types for which at least one single value is excluded. It spares
     * the scan of {@link #excludedTypeValues} for every molecule of any other type.
     */
    private final boolean[] hasExcludedValues;

    /**
     * The excluded type-and-value combinations, as packed molecule integers without marker bits.
     */
    private final int[] excludedTypeValues;

    /**
     * Builds the rule from the configured entries.
     *
     * @param entries The molecules to leave out of the genome hash. Each entry is a molecule type
     *                name, which excludes every molecule of that type, or a {@code TYPE:VALUE}
     *                specification, which excludes molecules of that type with that value. An empty
     *                list excludes nothing.
     * @throws Molecule.ParseException if an entry names no registered molecule type or carries a
     *                                 value that cannot be read; it holds the offending entry.
     * @throws NullPointerException if {@code entries} or one of its elements is null.
     */
    public GenomeRule(List<String> entries) {
        this.excludedTypes = new boolean[RAW_TYPE_COUNT];
        this.hasExcludedValues = new boolean[RAW_TYPE_COUNT];
        List<Integer> typedValues = new ArrayList<>();

        for (String rawEntry : entries) {
            String entry = rawEntry.trim();
            if (entry.indexOf(':') >= 0) {
                Molecule molecule = Molecule.parse(entry);
                int rawType = rawTypeIndex(molecule.type());
                hasExcludedValues[rawType] = true;
                typedValues.add(molecule.toInt() & TYPE_AND_VALUE_MASK);
            } else {
                int type = Molecule.getTypeConstantByName(entry)
                    .orElseThrow(() -> new Molecule.ParseException(entry, "which is no molecule type"));
                excludedTypes[rawTypeIndex(type)] = true;
            }
        }

        this.excludedTypeValues = new int[typedValues.size()];
        for (int i = 0; i < typedValues.size(); i++) {
            this.excludedTypeValues[i] = typedValues.get(i);
        }
    }

    /**
     * Reports whether the genome hash leaves the given molecule out.
     *
     * @param moleculeInt The packed molecule integer; its marker bits are ignored.
     * @return true if the molecule is excluded from the genome, false if it is part of it.
     */
    public boolean excludes(int moleculeInt) {
        int rawType = (moleculeInt & Config.TYPE_MASK) >>> Config.TYPE_SHIFT;
        if (excludedTypes[rawType]) {
            return true;
        }
        if (!hasExcludedValues[rawType]) {
            return false;
        }
        int typeAndValue = moleculeInt & TYPE_AND_VALUE_MASK;
        for (int excluded : excludedTypeValues) {
            if (excluded == typeAndValue) {
                return true;
            }
        }
        return false;
    }

    /**
     * Converts a molecule type constant into the dense index its type bits form.
     *
     * @param type The molecule type constant.
     * @return The raw type index, between 0 and {@link #RAW_TYPE_COUNT} - 1.
     */
    private static int rawTypeIndex(int type) {
        return (type & Config.TYPE_MASK) >>> Config.TYPE_SHIFT;
    }
}
