package org.evochora.datapipeline.api.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Tests of {@link ObjectLayout}: the estimate takes the layout of the JVM it runs in.
 */
@Tag("unit")
class ObjectLayoutTest {

    @Test
    void theTestJvmReportsItsLayoutAndTheEstimateTakesIt() {
        // The tests run on HotSpot with a heap below the limit, which compresses references
        assertEquals(ObjectLayout.COMPRESSED_REFERENCES, ObjectLayout.reportedByRunningJvm().orElseThrow());
        assertEquals(ObjectLayout.COMPRESSED_REFERENCES, ObjectLayout.ofRunningJvm());
    }

    @Test
    void everyPieceIsLargerWithoutCompressedReferences() {
        ObjectLayout small = ObjectLayout.COMPRESSED_REFERENCES;
        ObjectLayout large = ObjectLayout.UNCOMPRESSED_REFERENCES;
        assertTrue(large.referenceBytes() > small.referenceBytes());
        assertTrue(large.scalarRegisterValueBytes() > small.scalarRegisterValueBytes());
        assertTrue(large.vectorBytes() > small.vectorBytes());
        assertTrue(large.vectorRegisterValueBytes() > small.vectorRegisterValueBytes());
        assertTrue(large.callFrameBytes() > small.callFrameBytes());
        assertTrue(large.persistentSnapshotBytes() > small.persistentSnapshotBytes());
        assertTrue(large.organismStateBytes() > small.organismStateBytes());
    }
}
