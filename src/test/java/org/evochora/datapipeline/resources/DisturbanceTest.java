package org.evochora.datapipeline.resources;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;

import org.evochora.junit.extensions.logging.ExpectLog;
import org.evochora.junit.extensions.logging.FailOnLog;
import org.evochora.junit.extensions.logging.LogLevel;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.LoggerFactory;

/**
 * Tests when a {@link Disturbance} announces a disturbance and its end: once each, whoever told
 * of it and however many attempts failed in between. A test fails on any further line at INFO or
 * above.
 */
@Tag("unit")
@ExtendWith(LogWatchExtension.class)
@FailOnLog(level = LogLevel.INFO)
class DisturbanceTest {

    private final List<String> recorded = new ArrayList<>();
    private final Disturbance disturbance = new Disturbance(
        LoggerFactory.getLogger(DisturbanceTest.class), "Queue 'chunks'",
        (code, message, details) -> recorded.add(code));

    @Test
    @DisplayName("One failed attempt that the next one makes good is not a disturbance")
    void oneFailedAttemptThatTheNextMakesGoodIsNotADisturbance() {
        disturbance.attemptFailed("connection reset");
        disturbance.attemptSucceeded();

        assertThat(disturbance.isOngoing()).isFalse();
        assertThat(recorded).isEmpty();
    }

    @Test
    @DisplayName("A second failed attempt in a row announces the disturbance, and the first success its end")
    @ExpectLog(level = LogLevel.WARN, messagePattern = "Queue 'chunks' is disturbed and keeps trying: connection refused")
    @ExpectLog(level = LogLevel.INFO, messagePattern = "Queue 'chunks' works again after \\d+ s")
    void aSecondFailedAttemptAnnouncesTheDisturbanceAndTheFirstSuccessItsEnd() {
        disturbance.attemptFailed("connection reset");
        disturbance.attemptFailed("connection refused");
        disturbance.attemptFailed("connection refused");
        assertThat(disturbance.isOngoing()).isTrue();

        disturbance.attemptSucceeded();
        disturbance.attemptSucceeded();

        assertThat(disturbance.isOngoing()).isFalse();
        assertThat(recorded).containsExactly("DISTURBED");
    }

    @Test
    @DisplayName("A disturbance the resource is told of is announced at once, and not again by failing attempts")
    @ExpectLog(level = LogLevel.WARN, messagePattern = "Queue 'chunks' is disturbed and keeps trying: the connection is lost")
    @ExpectLog(level = LogLevel.INFO, messagePattern = "Queue 'chunks' works again after \\d+ s")
    void aDisturbanceToldOfIsAnnouncedAtOnceAndNotAgainByFailingAttempts() {
        disturbance.began("the connection is lost");
        disturbance.began("the connection is lost");
        disturbance.attemptFailed("session is closed");
        disturbance.attemptFailed("session is closed");

        disturbance.ended();

        assertThat(recorded).containsExactly("DISTURBED");
    }

    @Test
    @DisplayName("An attempt that still fails right after the end does not announce the disturbance again")
    @ExpectLog(level = LogLevel.WARN, messagePattern = "Queue 'chunks' is disturbed and keeps trying: the connection is lost")
    @ExpectLog(level = LogLevel.INFO, messagePattern = "Queue 'chunks' works again after \\d+ s")
    void anAttemptThatStillFailsRightAfterTheEndDoesNotAnnounceAgain() {
        disturbance.began("the connection is lost");
        disturbance.attemptFailed("session is closed");
        disturbance.ended();

        disturbance.attemptFailed("session is closed");
        disturbance.attemptSucceeded();

        assertThat(recorded).containsExactly("DISTURBED");
    }
}
