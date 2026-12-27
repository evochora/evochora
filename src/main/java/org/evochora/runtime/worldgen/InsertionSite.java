package org.evochora.runtime.worldgen;

import java.util.Random;

import org.evochora.runtime.model.Environment;

/**
 * Chooses the place an insertion is written to: an empty stretch between the cells of a
 * newborn's genome that is long enough, drawn uniformly among all of them.
 * <p>
 * The stretches are walked in the order of the scan lines and, on each, in the direction of rising
 * coordinates. Every stretch that qualifies is offered to a reservoir, which takes one random number for
 * it. This class writes nothing.
 * <p>
 * <strong>Allocation.</strong> A choice allocates nothing.
 * <p>
 * <strong>Thread safety.</strong> Not thread-safe: an instance holds the stretch that was chosen last.
 */
final class InsertionSite {

    private final Random random;

    /** The scan line the chosen stretch lies on. */
    private int line;

    /** The first coordinate of the chosen stretch, in the direction of rising coordinates. */
    private int stretchStart;

    /**
     * Creates the chooser.
     *
     * @param random The source the choice is drawn from.
     */
    InsertionSite(Random random) {
        this.random = random;
    }

    /**
     * Chooses among all empty stretches that are long enough.
     *
     * @param env The simulation environment.
     * @param scanLines The scan lines of the newborn's genome.
     * @param minLength The fewest cells the stretch has.
     * @return {@code true} if there is such a stretch.
     */
    boolean choose(Environment env, GenomeScanLines scanLines, int minLength) {
        int candidates = 0;
        for (int i = 0; i < scanLines.scanLineCount(); i++) {
            scanLines.startEmptyStretches(i);
            while (scanLines.nextEmptyStretch(env)) {
                if (scanLines.emptyStretchLength() >= minLength) {
                    candidates++;
                    offer(i, scanLines.emptyStretchStart(), candidates);
                }
            }
        }
        return candidates > 0;
    }

    /**
     * Chooses among the empty stretches that are long enough and that execution enters only by a
     * jump.
     *
     * @param env The simulation environment.
     * @param frame The reading frame of the newborn, built on its scan lines.
     * @param flow Answers whether execution enters an empty stretch on its own.
     * @param minLength The fewest cells the stretch has.
     * @return {@code true} if there is such a stretch.
     */
    boolean chooseAwayFromExecution(Environment env, GenomeFrame frame, GenomeFlow flow, int minLength) {
        GenomeScanLines scanLines = frame.scanLines();
        int candidates = 0;
        for (int i = 0; i < scanLines.scanLineCount(); i++) {
            scanLines.startEmptyStretches(i);
            while (scanLines.nextEmptyStretch(env)) {
                int start = scanLines.emptyStretchStart();
                int length = scanLines.emptyStretchLength();
                if (length >= minLength && !flow.entersEmptyStretch(env, frame, i, start, length)) {
                    candidates++;
                    offer(i, start, candidates);
                }
            }
        }
        return candidates > 0;
    }

    /** Takes a stretch as the chosen one with a probability of one in the number of stretches seen so far. */
    private void offer(int candidateLine, int candidateStart, int candidates) {
        if (random.nextInt(candidates) == 0) {
            line = candidateLine;
            stretchStart = candidateStart;
        }
    }

    /**
     * Reports the cell an insertion at the chosen stretch begins with, so that it fills the first cells of
     * the stretch in the direction of rising coordinates, whichever way the direction vector points.
     *
     * @param env The simulation environment.
     * @param scanLines The scan lines the stretch was chosen on.
     * @param length The number of cells of the insertion.
     * @param cell Receives the coordinates of the cell.
     */
    void firstCell(Environment env, GenomeScanLines scanLines, int length, int[] cell) {
        env.getProperties().flatIndexToCoordinates(scanLines.sampleFlatIndex(line), cell);
        cell[scanLines.dvDim()] = scanLines.step() > 0
                ? stretchStart : (stretchStart + length - 1) % scanLines.axisSize();
    }
}
