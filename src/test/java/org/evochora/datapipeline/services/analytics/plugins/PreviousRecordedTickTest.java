package org.evochora.datapipeline.services.analytics.plugins;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.evochora.datapipeline.api.contracts.SimulationMetadata;
import org.evochora.datapipeline.TestMetadataHelper;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("unit")
class PreviousRecordedTickTest {

    private static PreviousRecordedTick ofRunRecordingEvery(int samplingInterval) {
        return new PreviousRecordedTick(SimulationMetadata.newBuilder()
            .setResolvedConfigJson(TestMetadataHelper.builder().samplingInterval(samplingInterval).build())
            .build());
    }

    @Test
    void thePreviousRecordedTickLiesOneSamplingIntervalOfTheSimulationBefore() {
        PreviousRecordedTick previous = ofRunRecordingEvery(10_000);

        assertThat(previous.of(50_000)).isEqualTo(40_000);
        assertThat(previous.of(10_000)).isZero();
    }

    @Test
    void theFirstRecordedTickOfARunHasItsPredecessorBeforeTheRunBegins() {
        assertThat(ofRunRecordingEvery(10_000).of(0)).isNegative();
    }

    @Test
    void aRunWhoseMetadataStatesNoSamplingIntervalIsRefused() {
        SimulationMetadata metadata = SimulationMetadata.newBuilder()
            .setSimulationRunId("run")
            .setResolvedConfigJson("{ \"environment\": {} }")
            .build();

        assertThatThrownBy(() -> new PreviousRecordedTick(metadata))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("'run'").hasMessageContaining("states no sampling-interval");
    }
}
