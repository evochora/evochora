package org.evochora.datapipeline.resources.monitoring;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * Tests the window over the garbage collectors' pause time with a clock and pause totals the test
 * sets itself, and which collector reports count as pauses.
 */
@Tag("unit")
class GcPauseShareTest {

    private static final long WINDOW = TimeUnit.SECONDS.toNanos(10);
    private static final long START = 1_000_000_000L;

    @Test
    void reportsNothingBeforeAWholeWindowHasPassed() {
        GcPauseShare share = new GcPauseShare(WINDOW, 0.10, START, 0);

        assertThat(share.sample(START + WINDOW - 1, 9_000)).isEmpty();
    }

    @Test
    void reportsTheShareOfTheFirstWholeWindowAboveTheThreshold() {
        GcPauseShare share = new GcPauseShare(WINDOW, 0.10, START, 500);

        assertThat(share.sample(START + WINDOW, 500 + 3_100).orElseThrow()).isCloseTo(0.31, within(1e-9));
    }

    @Test
    void measuresTheWindowOverTheTimeThatReallyPassed() {
        GcPauseShare share = new GcPauseShare(WINDOW, 0.10, START, 0);

        assertThat(share.sample(START + 2 * WINDOW, 3_000).orElseThrow()).isCloseTo(0.15, within(1e-9));
    }

    @Test
    void aShareAtTheThresholdIsNotReported() {
        GcPauseShare share = new GcPauseShare(WINDOW, 0.25, START, 0);

        assertThat(share.sample(START + WINDOW, 2_500)).isEmpty();
    }

    @Test
    void eachWindowCountsOnlyItsOwnPauses() {
        GcPauseShare share = new GcPauseShare(WINDOW, 0.10, START, 0);

        assertThat(share.sample(START + WINDOW, 900)).isEmpty();
        assertThat(share.sample(START + WINDOW + WINDOW / 2, 1_500)).isEmpty();
        assertThat(share.sample(START + 2 * WINDOW, 1_800)).isEmpty();
        assertThat(share.sample(START + 3 * WINDOW, 1_800 + 1_200).orElseThrow()).isCloseTo(0.12, within(1e-9));
    }

    @Test
    void reportsOnlyTheFirstWindowAboveTheThreshold() {
        GcPauseShare share = new GcPauseShare(WINDOW, 0.10, START, 0);

        assertThat(share.sample(START + WINDOW, 5_000)).isPresent();
        assertThat(share.sample(START + 2 * WINDOW, 10_000)).isEmpty();
        assertThat(share.sample(START + 3 * WINDOW, 15_000)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"G1 Young Generation", "G1 Old Generation", "G1 Concurrent GC", "Copy",
        "MarkSweepCompact", "PS Scavenge", "PS MarkSweep", "ZGC Minor Pauses", "ZGC Major Pauses",
        "Shenandoah Pauses"})
    void countsTheCollectorReportsOfPauses(String collectorName) {
        assertThat(GcPauseShare.reportsPauses(collectorName)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"ZGC Minor Cycles", "ZGC Major Cycles", "Shenandoah Cycles"})
    void leavesOutTheCollectorReportsOfConcurrentCycles(String collectorName) {
        assertThat(GcPauseShare.reportsPauses(collectorName)).isFalse();
    }
}
