package org.evochora.runtime.worldgen;

import org.evochora.runtime.Config;
import org.evochora.runtime.model.Environment;
import org.evochora.runtime.model.EnvironmentProperties;
import org.evochora.runtime.model.Molecule;
import org.evochora.runtime.model.Organism;
import org.evochora.runtime.isa.Instruction;
import org.evochora.runtime.worldgen.GenomeFrame.Slot;
import org.evochora.runtime.spi.ILabelMatchingStrategy;

import it.unimi.dsi.fastutil.booleans.BooleanArrayList;
import it.unimi.dsi.fastutil.ints.IntArrayList;

/**
 * What the instruction set says about how execution moves through one organism's genome, read on
 * top of a {@link GenomeFrame}.
 * <p>
 * <strong>One direction.</strong> Everything this class answers holds for the one direction vector
 * it is built with. An organism that turns reads its cells along other scan lines, and none of
 * the answers describes that. The mutation operators build it for a newborn with the direction
 * vector it is born with and accept this limit; nothing outside them may rely on it, which is why
 * the class is not visible outside this package.
 * <p>
 * The frame knows what every cell is; it does not know control flow. An operator that writes code
 * into a genome needs three answers the frame alone cannot give:
 * <ul>
 *   <li><b>whether execution runs into an empty stretch on its own</b>
 *       ({@link #reachedByFallThrough}, {@link #entersEmptyStretch}) — code written there that leaves through a jump takes every
 *       passage through those cells with it, whatever the code is;</li>
 *   <li><b>whether a label is a jump target and nothing else</b> ({@link #collectReferences},
 *       {@link #isJumpTarget}) — a label a location instruction addresses names a place for the
 *       data pointer, and the cells behind it are no block of code;</li>
 *   <li><b>whether a stretch of code can be left at its end</b> ({@link #endsOpen}) — a copy of
 *       such a stretch lacks the code the original runs on into.</li>
 * </ul>
 * All three rest on what the instructions declare when they register —
 * {@link Instruction#neverFallsThrough(int)}, {@link Instruction#skipsNext(int)} and
 * {@link Instruction#labelIsJumpTarget(int)} — and on nothing a particular program does.
 * <p>
 * <strong>What counts as transparent.</strong> The machine reads a cell that opens no instruction —
 * an empty cell, a molecule that is not CODE, an opcode value registered nowhere — as a
 * no-operation of one cell and moves on. Every walk here passes such cells the same way, and an
 * operand cell as well, which leads back to its opcode. A registered opcode the frame gives no
 * role is passed too: every walk of the frame runs from a frame start — a label or the initial
 * position — to the end of its scan line, so such a cell stands before the first frame start of its
 * scan line, where the machine never reads, and no cell with a role can stand before it.
 * <p>
 * <strong>What it cannot see.</strong> A jump whose target is computed at run time carries no label
 * reference in the genome, so {@link #isJumpTarget} does not know of it.
 * <p>
 * <strong>Allocation.</strong> The reference lists and the coordinate buffers survive a call and are
 * reused by the next; {@link #collectReferences} allocates the visitor it hands to the environment.
 * <p>
 * <strong>Thread safety.</strong> Not thread-safe: an instance holds the buffers of the call that is
 * running, so every user keeps its own.
 */
final class GenomeFlow {

    /** The unconditional jump to a label value that a mutation puts at the end of the code it writes. */
    private static final String JUMP_INSTRUCTION = "JMPI";

    /** The values of the label references {@link #collectReferences} found. */
    private final IntArrayList referenceValues = new IntArrayList();

    /** Per reference, whether it stands in the label slot of an instruction whose label is a jump target. */
    private final BooleanArrayList referenceIsControlFlow = new BooleanArrayList();

    /** Coordinates of the cell a walk is looking at. */
    private int[] coord;

    /** Coordinates of the cell of an empty stretch that is being asked about. */
    private int[] stretchCell;

    /**
     * Returns the opcode of the jump a mutation puts at the end of the code it writes.
     *
     * @return The opcode ID of {@value #JUMP_INSTRUCTION}.
     * @throws IllegalStateException if the instruction set does not carry that instruction, which
     *                               means the registry was not initialized.
     */
    static int jumpOpcodeId() {
        Integer id = Instruction.getInstructionIdByName(JUMP_INSTRUCTION);
        if (id == null) {
            throw new IllegalStateException("The instruction set carries no " + JUMP_INSTRUCTION);
        }
        return id;
    }

    /**
     * Tells whether execution that runs on from one instruction to the next reaches a cell.
     * <p>
     * The cell the organism started at is reached: its instruction pointer enters the code there
     * without a jump. Otherwise the walk goes from the cell against the direction vector, over
     * transparent cells, to whatever execution would have to come from:
     * <ul>
     *   <li>a label: a jump lands there and runs on into the cell — reached;</li>
     *   <li>the organism's initial position on a cell that opens no instruction: execution starts
     *       there and runs on into the cell — reached;</li>
     *   <li>an instruction after which execution continues with the next cell — reached;</li>
     *   <li>an instruction that {@linkplain Instruction#neverFallsThrough(int) never falls
     *       through}: reached only if the instruction before it is a conditional, which skips it
     *       when its test fails. Only that one instruction is asked, because a conditional skips
     *       the next instruction and no other; a conditional further back acts on what stands
     *       between. A label between the two does not end the search for it: the machine's skip
     *       passes every cell that is no instruction ({@link Organism#skipNopCells});</li>
     *   <li>the beginning of the organism's extent on the scan line: nothing comes from there — not
     *       reached.</li>
     * </ul>
     * A cell two walks of the frame read differently has no single role; it counts as reached.
     *
     * @param env The environment holding the cells.
     * @param frame The reading frame of the organism, built for the grid as it stands.
     * @param cell The coordinates of a cell within the organism's extent; not modified.
     * @return {@code true} if execution can run into the cell without a jump to it.
     */
    boolean reachedByFallThrough(Environment env, GenomeFrame frame, int[] cell) {
        EnvironmentProperties props = env.getProperties();
        GenomeScanLines scanLines = frame.scanLines();
        int dvDim = scanLines.dvDim();
        int dvStep = scanLines.step();
        int cellsBefore = Math.max(0, scanLines.cellsBefore(cell));
        copyToBuffer(cell);

        if (frame.isInitialPosition(props.toFlatIndex(coord))) {
            return true;
        }
        boolean behindFlowEnd = false;
        int pos = cell[dvDim];
        for (int i = 0; i < cellsBefore; i++) {
            pos = props.stepAlongAxis(pos, dvDim, -dvStep);
            coord[dvDim] = pos;
            int flatIndex = props.toFlatIndex(coord);
            int moleculeInt = env.getMoleculeIntAt(coord);
            if (moleculeInt == 0) {
                if (!behindFlowEnd && frame.isInitialPosition(flatIndex)) {
                    return true;
                }
                continue;
            }
            Slot slot = frame.slot(flatIndex);
            if (slot == Slot.AMBIGUOUS) {
                return true;
            }
            if (slot == Slot.INSTRUCTION) {
                int opcodeId = Molecule.extractSignedValue(moleculeInt);
                if (behindFlowEnd) {
                    return Instruction.skipsNext(opcodeId);
                }
                if (!Instruction.neverFallsThrough(opcodeId)) {
                    return true;
                }
                behindFlowEnd = true;
                continue;
            }
            if (!behindFlowEnd && frame.isInitialPosition(flatIndex)) {
                return true;
            }
            if (slot == Slot.NONE && !behindFlowEnd
                    && (moleculeInt & Config.TYPE_MASK) == Config.TYPE_LABEL) {
                return true;
            }
            // An operand cell leads back to its opcode; every other cell is transparent.
        }
        return false;
    }

    /**
     * Tells whether execution enters an empty stretch without a jump into it: the organism starts
     * in it, or execution runs on into it.
     * <p>
     * The stretch is asked about at the cell execution would enter it by; the empty cells of the stretch
     * itself change nothing about the answer.
     *
     * @param env The environment holding the cells.
     * @param frame The reading frame of the organism, built for the grid as it stands.
     * @param line The number of the scan line the stretch lies on.
     * @param stretchStart The stretch's first coordinate, in the direction of rising coordinates.
     * @param stretchLength The number of cells of the stretch, at least one.
     * @return {@code true} if execution enters the stretch on its own.
     */
    boolean entersEmptyStretch(Environment env, GenomeFrame frame, int line, int stretchStart, int stretchLength) {
        EnvironmentProperties props = env.getProperties();
        GenomeScanLines scanLines = frame.scanLines();
        int dvDim = scanLines.dvDim();
        int axisSize = scanLines.axisSize();
        if (stretchCell == null || stretchCell.length != props.getDimensions()) {
            stretchCell = new int[props.getDimensions()];
        }
        props.flatIndexToCoordinates(scanLines.sampleFlatIndex(line), stretchCell);
        for (int i = 0; i < stretchLength; i++) {
            stretchCell[dvDim] = (stretchStart + i) % axisSize;
            if (frame.isInitialPosition(props.toFlatIndex(stretchCell))) {
                return true;
            }
        }
        stretchCell[dvDim] = scanLines.step() > 0 ? stretchStart : (stretchStart + stretchLength - 1) % axisSize;
        return reachedByFallThrough(env, frame, stretchCell);
    }

    /**
     * Reads every label reference the organism owns and notes whether it is the operand of an
     * instruction whose label is a jump target. Replaces what a previous call collected.
     * <p>
     * The visit runs in flat-index order; the answers of {@link #isJumpTarget} do not depend on it.
     *
     * @param env The environment holding the cells.
     * @param frame The reading frame of the organism, built for the grid as it stands.
     */
    void collectReferences(Environment env, GenomeFrame frame) {
        referenceValues.clear();
        referenceIsControlFlow.clear();
        EnvironmentProperties props = env.getProperties();
        GenomeScanLines scanLines = frame.scanLines();
        env.visitCellsOwnedBy(scanLines.organismId(), cell -> {
            int moleculeInt = cell.moleculeInt();
            if ((moleculeInt & Config.TYPE_MASK) != Config.TYPE_LABELREF) {
                return;
            }
            referenceValues.add(moleculeInt & Config.VALUE_MASK);
            referenceIsControlFlow.add(
                    isControlFlowOperand(env, frame, props, cell.coordinate()));
        });
    }

    /**
     * Tells whether a label value is addressed by jumps and calls and by nothing else, judged by
     * the references {@link #collectReferences} read.
     * <p>
     * A reference addresses the label if the run's label matching strategy says the two values
     * match. The label is a jump target if at least one reference addresses it and every reference that does
     * stands in the label slot of an instruction whose label is a jump target
     * ({@link Instruction#labelIsJumpTarget(int)}). One reference in a location
     * instruction, or one that stands in no label slot at all, makes the label a place for data.
     *
     * @param labelValue The label's value.
     * @param matching The run's label matching strategy.
     * @return {@code true} if the label is a jump target and nothing else.
     */
    boolean isJumpTarget(int labelValue, ILabelMatchingStrategy matching) {
        boolean addressed = false;
        for (int i = 0; i < referenceValues.size(); i++) {
            if (!matching.valuesMatch(referenceValues.getInt(i), labelValue)) {
                continue;
            }
            if (!referenceIsControlFlow.getBoolean(i)) {
                return false;
            }
            addressed = true;
        }
        return addressed;
    }

    /**
     * Tells whether a label's new value is addressed by no reference that did not address its old
     * value, so that the new value draws no reference to the label that could not reach it before.
     * A reference that could address the old value already is not looked at: it may divide its
     * jumps between this label and another one differently under the new value.
     *
     * @param newValue The value a label is to receive.
     * @param oldValue The value the label carries now.
     * @param matching The run's label matching strategy.
     * @return {@code true} if every collected reference that addresses {@code newValue} also
     *         addresses {@code oldValue}.
     */
    boolean drawsNoForeignReference(int newValue, int oldValue, ILabelMatchingStrategy matching) {
        for (int i = 0; i < referenceValues.size(); i++) {
            int reference = referenceValues.getInt(i);
            if (matching.valuesMatch(reference, newValue) && !matching.valuesMatch(reference, oldValue)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Tells whether execution can leave a stretch of code at its end.
     * <p>
     * The stretch is closed if its last instruction
     * {@linkplain Instruction#neverFallsThrough(int) never falls through} and the
     * instruction before it, within the stretch, is no conditional. It is open in every other case:
     * its last instruction lets execution continue, a conditional can skip the closing jump, or it
     * holds no instruction at all. A stretch that holds a cell two walks of the frame read
     * differently is open as well: what execution does there cannot be told from one reading.
     *
     * @param env The environment holding the cells.
     * @param frame The reading frame of the organism, built for the grid as it stands.
     * @param firstCell The coordinates of the stretch's first cell; not modified.
     * @param length The number of cells of the stretch along the direction vector.
     * @return {@code true} if execution can run past the last cell of the stretch.
     */
    boolean endsOpen(Environment env, GenomeFrame frame, int[] firstCell, int length) {
        EnvironmentProperties props = env.getProperties();
        GenomeScanLines scanLines = frame.scanLines();
        int dvDim = scanLines.dvDim();
        int dvStep = scanLines.step();
        copyToBuffer(firstCell);

        int lastOpcodeId = -1;
        int opcodeIdBeforeLast = -1;
        int pos = firstCell[dvDim];
        for (int i = 0; i < length; i++) {
            coord[dvDim] = pos;
            Slot slot = frame.slot(props.toFlatIndex(coord));
            if (slot == Slot.AMBIGUOUS) {
                return true;
            }
            if (slot == Slot.INSTRUCTION) {
                opcodeIdBeforeLast = lastOpcodeId;
                lastOpcodeId = Molecule.extractSignedValue(env.getMoleculeIntAt(coord));
            }
            pos = props.stepAlongAxis(pos, dvDim, dvStep);
        }
        if (lastOpcodeId == -1 || !Instruction.neverFallsThrough(lastOpcodeId)) {
            return true;
        }
        return opcodeIdBeforeLast != -1
                && Instruction.skipsNext(opcodeIdBeforeLast);
    }

    /**
     * Tells whether a label reference is the operand of an instruction whose label is a jump target.
     * <p>
     * The reference has to stand in a label slot; its opcode is the nearest instruction cell against
     * the direction vector, reached over the operand cells in between.
     *
     * @param env The environment holding the cells.
     * @param frame The reading frame of the organism.
     * @param props The properties flat indices are computed with.
     * @param referenceCell The coordinates of the reference; not modified.
     * @return {@code true} if the reference is what a jump or a call matches against.
     */
    private boolean isControlFlowOperand(Environment env, GenomeFrame frame, EnvironmentProperties props,
                                         int[] referenceCell) {
        GenomeScanLines scanLines = frame.scanLines();
        int dvDim = scanLines.dvDim();
        int axisSize = scanLines.axisSize();
        copyToBuffer(referenceCell);
        if (frame.slot(props.toFlatIndex(coord)) != Slot.LABEL) {
            return false;
        }
        int pos = referenceCell[dvDim];
        // The walk ends at the first cell that is no operand, so it is as short as an operand list.
        for (int i = 0; i < axisSize; i++) {
            pos = props.stepAlongAxis(pos, dvDim, -scanLines.step());
            coord[dvDim] = pos;
            Slot slot = frame.slot(props.toFlatIndex(coord));
            if (slot == Slot.INSTRUCTION) {
                int opcodeId = Molecule.extractSignedValue(env.getMoleculeIntAt(coord));
                return Instruction.labelIsJumpTarget(opcodeId);
            }
            if (slot == Slot.NONE || slot == Slot.AMBIGUOUS) {
                return false;
            }
        }
        return false;
    }

    /**
     * Copies coordinates into the walk buffer, sizing it for the world they come from.
     *
     * @param source The coordinates to copy.
     */
    private void copyToBuffer(int[] source) {
        if (coord == null || coord.length != source.length) {
            coord = new int[source.length];
        }
        System.arraycopy(source, 0, coord, 0, source.length);
    }
}
