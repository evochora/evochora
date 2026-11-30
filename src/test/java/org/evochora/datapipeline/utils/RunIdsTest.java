package org.evochora.datapipeline.utils;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("unit")
class RunIdsTest {

    @Test
    void aCreatedIdStatesTheStartOfNowAndEndsWithAUuid() {
        Instant before = Instant.now();
        String runId = RunIds.create();
        Instant after = Instant.now();

        // The start is written in hundredths of a second, so it may lie up to one before the call
        assertThat(RunIds.startTime(runId)).hasValueSatisfying(start -> assertThat(start)
            .isBetween(before.minus(Duration.ofMillis(10)), after));
        assertThat(runId).matches("\\d{8}-\\d{8}-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    }

    @Test
    void theStartIsReadInTheDefaultTimeZoneToTheHundredthOfASecond() {
        Instant expected = LocalDateTime.of(2025, 12, 1, 14, 30, 25, 550_000_000)
            .atZone(ZoneId.systemDefault()).toInstant();

        assertThat(RunIds.startTime("20251201-14302555-550e8400-e29b-41d4-a716-446655440000")).hasValue(expected);
    }

    @Test
    void anIdThatDoesNotBeginWithAStartStatesNone() {
        assertThat(RunIds.startTime("run1")).isEmpty();
        assertThat(RunIds.startTime("not-a-run-id-at-all")).isEmpty();
        assertThat(RunIds.startTime("2025120x-14302555-uuid")).isEmpty();
    }

    @Test
    void idsAreOrderedNewestFirstWithIdsWithoutAStartLast() {
        String older = "20250101-12000000-bbbb";
        String newer = "20250202-12000000-aaaa";
        String sameStartA = "20250202-12000000-cccc";
        String withoutStartA = "run-a";
        String withoutStartB = "run-b";
        List<String> runIds = new ArrayList<>(List.of(withoutStartA, older, newer, withoutStartB, sameStartA));

        runIds.sort(RunIds.NEWEST_FIRST);

        // Ids of the same start, and ids without one, stand in descending order of their text
        assertThat(runIds).containsExactly(sameStartA, newer, older, withoutStartB, withoutStartA);
    }

    @Test
    void theLabelIsTheDateTheSecondAndTheEndOfTheUuidAsTheIdWritesThem() {
        assertThat(RunIds.label("20261130-10360455-550e8400-e29b-41d4-a716-4466554427cc"))
            .isEqualTo("2026-11-30/10:36:04-27cc");
    }

    @Test
    void anIdWithoutTheFormatIsItsOwnLabel() {
        assertThat(RunIds.label("run1")).isEqualTo("run1");
        assertThat(RunIds.label("20261130-1036-uuid")).isEqualTo("20261130-1036-uuid");
    }

    @Test
    void theRunIdAtTheEndOfATopicNameIsFound() {
        String runId = "20260117-22042059-d59177fc-1eba-4ce8-85a6-36bd2032e3cb";

        assertThat(RunIds.atEndOf("batch-topic_" + runId)).hasValue(runId);
        assertThat(RunIds.atEndOf("batch-topic")).isEmpty();
        assertThat(RunIds.atEndOf(runId)).as("without an underscore before it").isEmpty();
    }
}
