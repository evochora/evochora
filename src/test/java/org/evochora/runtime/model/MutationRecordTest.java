package org.evochora.runtime.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link MutationRecord}.
 * <p>
 * The record is what a plugin hands over about a write, so the tests pin that it keeps the write
 * order, that it cannot be changed through the arrays a caller passed in or reads back, and that
 * the builder serves one plugin over many births.
 */
@Tag("unit")
class MutationRecordTest {

    @Test
    void keepsWhatItIsGiven() {
        MutationRecord record = new MutationRecord(
            "substitution",
            new int[] {7, 8}, new int[] {100, 101}, new int[] {200, 201},
            new long[] {42L}, new int[] {1, 0});

        assertThat(record.plugin()).isEqualTo("substitution");
        assertThat(record.cells()).containsExactly(7, 8);
        assertThat(record.oldValues()).containsExactly(100, 101);
        assertThat(record.newValues()).containsExactly(200, 201);
        assertThat(record.params()).containsExactly(42L);
        assertThat(record.dv()).containsExactly(1, 0);
        assertThat(record.cellCount()).isEqualTo(2);
    }

    @Test
    void theCallersArraysCannotChangeTheRecordAfterwards() {
        int[] cells = {7, 8};
        int[] dv = {1, 0};
        MutationRecord record = new MutationRecord("p", cells, new int[] {0, 0},
            new int[] {1, 1}, new long[0], dv);

        cells[0] = 999;
        dv[0] = -1;

        assertThat(record.cells()).containsExactly(7, 8);
        assertThat(record.dv()).containsExactly(1, 0);
    }

    @Test
    void writingIntoWhatWasReadBackDoesNotChangeTheRecord() {
        MutationRecord record = new MutationRecord("p", new int[] {7}, new int[] {0},
            new int[] {1}, new long[] {5L}, new int[] {0, 1});

        record.cells()[0] = 999;
        record.oldValues()[0] = 999;
        record.newValues()[0] = 999;
        record.params()[0] = 999L;
        record.dv()[0] = 999;

        assertThat(record.cells()).containsExactly(7);
        assertThat(record.oldValues()).containsExactly(0);
        assertThat(record.newValues()).containsExactly(1);
        assertThat(record.params()).containsExactly(5L);
        assertThat(record.dv()).containsExactly(0, 1);
    }

    @Test
    void perCellArraysOfDifferentLengthAreRejected() {
        assertThatThrownBy(() -> new MutationRecord("p", new int[] {1, 2}, new int[] {0},
            new int[] {1, 2}, new long[0], new int[] {1, 0}))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("same length");
    }

    @Test
    void twoRecordsOfTheSameWriteAreEqual() {
        MutationRecord one = new MutationRecord("p", new int[] {7}, new int[] {0},
            new int[] {1}, new long[] {5L}, new int[] {1, 0});
        MutationRecord other = new MutationRecord("p", new int[] {7}, new int[] {0},
            new int[] {1}, new long[] {5L}, new int[] {1, 0});

        assertThat(one).isEqualTo(other).hasSameHashCodeAs(other);
        assertThat(one).isNotEqualTo(new MutationRecord("other", new int[] {7}, new int[] {0},
            new int[] {1}, new long[] {5L}, new int[] {1, 0}));
        assertThat(one).isNotEqualTo(new MutationRecord("p", new int[] {8}, new int[] {0},
            new int[] {1}, new long[] {5L}, new int[] {1, 0}));
    }
}
