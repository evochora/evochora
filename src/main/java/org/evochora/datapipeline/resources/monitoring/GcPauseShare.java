package org.evochora.datapipeline.resources.monitoring;

import java.util.OptionalDouble;

/**
 * The share of time in which garbage collection holds the node stopped, measured over consecutive
 * windows of fixed length, and the first window in which that share exceeds a threshold.
 * <p>
 * The share is fed from samples of the clock and of the pause time the collectors report in total.
 * A window ends with the first sample taken once its length has passed; the next window starts
 * there. Only the first window above the threshold is reported, every later one is not.
 * <p>
 * Not thread-safe: one thread takes all samples.
 */
final class GcPauseShare {

    private final long windowNanos;
    private final double threshold;
    private long windowStartNanos;
    private long windowStartPauseMillis;
    private boolean reported;

    /**
     * Starts the first window.
     *
     * @param windowNanos length of a window
     * @param threshold   share of a window above which it is reported
     * @param nowNanos    the clock at the start of the first window
     * @param pauseMillis the total pause time at the start of the first window
     */
    GcPauseShare(long windowNanos, double threshold, long nowNanos, long pauseMillis) {
        this.windowNanos = windowNanos;
        this.threshold = threshold;
        this.windowStartNanos = nowNanos;
        this.windowStartPauseMillis = pauseMillis;
    }

    /**
     * Tells whether a garbage collector reports the time the node is stopped. ZGC and Shenandoah
     * report each collection twice: once as its pauses, once as the whole cycle, which runs mostly
     * beside the program; the cycle reports carry "Cycles" in their names. Every other report is
     * pause time, G1's "G1 Concurrent GC" included: it counts the pauses of the concurrent cycle.
     *
     * @param collectorName name of the garbage collector's management bean
     * @return true if its collection time is pause time
     */
    static boolean reportsPauses(String collectorName) {
        return !collectorName.endsWith(" Cycles");
    }

    /**
     * Takes one sample.
     *
     * @param nowNanos    the clock now
     * @param pauseMillis the total pause time now
     * @return the share of the window this sample completes, if that window is the first above the
     *         threshold; empty otherwise
     */
    OptionalDouble sample(long nowNanos, long pauseMillis) {
        long elapsedNanos = nowNanos - windowStartNanos;
        if (reported || elapsedNanos < windowNanos) {
            return OptionalDouble.empty();
        }
        double share = (pauseMillis - windowStartPauseMillis) * 1_000_000.0 / elapsedNanos;
        windowStartNanos = nowNanos;
        windowStartPauseMillis = pauseMillis;
        if (share <= threshold) {
            return OptionalDouble.empty();
        }
        reported = true;
        return OptionalDouble.of(share);
    }
}
