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
    @DisplayName("The first failed attempt announces the disturbance, and the first success its end")
    @ExpectLog(level = LogLevel.WARN, messagePattern = "Queue 'chunks' is disturbed and keeps trying: connection reset")
    @ExpectLog(level = LogLevel.INFO, messagePattern = "Queue 'chunks' works again after \\d+ s")
    void theFirstFailedAttemptAnnouncesTheDisturbanceAndTheFirstSuccessItsEnd() {
        disturbance.attemptFailed("connection reset");
        assertThat(disturbance.isOngoing()).isTrue();

        disturbance.attemptSucceeded();

        assertThat(disturbance.isOngoing()).isFalse();
        assertThat(recorded).containsExactly("DISTURBED");
    }

    @Test
    @DisplayName("Attempts that fail while the disturbance lasts do not announce it again")
    @ExpectLog(level = LogLevel.WARN, messagePattern = "Queue 'chunks' is disturbed and keeps trying: connection reset")
    @ExpectLog(level = LogLevel.INFO, messagePattern = "Queue 'chunks' works again after \\d+ s")
    void attemptsThatFailWhileTheDisturbanceLastsDoNotAnnounceItAgain() {
        disturbance.attemptFailed("connection reset");
        disturbance.attemptFailed("connection refused");
        disturbance.attemptFailed("connection refused");

        disturbance.attemptSucceeded();
        disturbance.attemptSucceeded();

        assertThat(recorded).containsExactly("DISTURBED");
    }

    @Test
    @DisplayName("A loss the connection reports and the attempts that fail for it are one disturbance")
    @ExpectLog(level = LogLevel.WARN, messagePattern = "Queue 'chunks' is disturbed and keeps trying: the connection is lost")
    @ExpectLog(level = LogLevel.INFO, messagePattern = "Queue 'chunks' works again after \\d+ s")
    void aLossTheConnectionReportsAndTheAttemptsThatFailForItAreOneDisturbance() {
        disturbance.began("the connection is lost");
        disturbance.began("the connection is lost");
        disturbance.attemptFailed("session is closed");
        disturbance.attemptFailed("session is closed");

        disturbance.attemptSucceeded();

        assertThat(recorded).containsExactly("DISTURBED");
    }

    @Test
    @DisplayName("A success without a disturbance says nothing")
    void aSuccessWithoutADisturbanceSaysNothing() {
        disturbance.attemptSucceeded();

        assertThat(disturbance.isOngoing()).isFalse();
        assertThat(recorded).isEmpty();
    }
}
