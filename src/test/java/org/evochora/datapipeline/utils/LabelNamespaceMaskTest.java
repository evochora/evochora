package org.evochora.datapipeline.utils;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.evochora.datapipeline.api.contracts.StoredMutationEvent;
import org.evochora.datapipeline.api.contracts.StoredMutationEvents;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.evochora.runtime.Config;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Unit tests for {@link LabelNamespaceMask}.
 * <p>
 * The subject is how the masks of the births of an ancestry are composed, and that the mutations
 * recorded at those births take no part in it.
 */
@Tag("unit")
@ExtendWith(LogWatchExtension.class)
class LabelNamespaceMaskTest {

    private static StoredMutationEvents birth(int labelMask) {
        return StoredMutationEvents.newBuilder().setLabelMask(labelMask).build();
    }

    private static StoredMutationEvents birthWithMutation(int labelMask) {
        return StoredMutationEvents.newBuilder()
                .addEvents(StoredMutationEvent.newBuilder()
                        .setPluginClass("org.evochora.runtime.worldgen.GeneSubstitutionPlugin")
                        .setKind("substitution")
                        .addParams(0xFFFFFL))
                .setLabelMask(labelMask)
                .build();
    }

    @Test
    void composesTheMasksOfEveryBirthOfAnAncestry() {
        final int composed = LabelNamespaceMask.ofChain(List.of(
                birth(0x0000F), birthWithMutation(0x000F0), birth(0x00F00)));

        assertThat(composed).isEqualTo(0x00FFF);
    }

    @Test
    void reportsNoMaskForAnAncestryThatRewroteNoLabel() {
        assertThat(LabelNamespaceMask.ofChain(List.of(
                birthWithMutation(0), StoredMutationEvents.getDefaultInstance()))).isZero();
    }

    @Test
    void cancelsAMaskThatAnAncestryAppliedTwice() {
        // XOR is its own inverse, which is what lets one composed mask carry a value both ways
        assertThat(LabelNamespaceMask.ofChain(List.of(birth(0x2AAAA), birth(0x2AAAA)))).isZero();
    }

    @Test
    void keepsTheTopBitOfTheValueFieldInAMask() {
        final int topBit = 1 << (Config.VALUE_BITS - 1);

        assertThat(LabelNamespaceMask.ofChain(List.of(birth(topBit | 0x0F), birth(0x0F))))
                .isEqualTo(topBit);
    }
}
