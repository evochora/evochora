package org.evochora.datapipeline.services.indexers.components;

import com.typesafe.config.ConfigFactory;
import org.evochora.datapipeline.api.resources.IRetryTracker;
import org.evochora.datapipeline.resources.retry.InMemoryRetryTracker;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit tests for {@link RetryCountComponent}: the counts are kept per consumer group, and a
 * tracker that fails is not hidden behind a made-up count.
 */
@Tag("unit")
@ExtendWith(LogWatchExtension.class)
class RetryCountComponentTest {

    @Test
    void consumerGroupsSharingATrackerCountApart() throws Exception {
        IRetryTracker tracker = new InMemoryRetryTracker("indexer-retry", ConfigFactory.parseString("max-keys = 100, initial-capacity = 100"));
        RetryCountComponent environment = new RetryCountComponent(tracker, "environment");
        RetryCountComponent organism = new RetryCountComponent(tracker, "organism");

        assertThat(environment.recordFailure("run/batch-1")).isEqualTo(1);
        assertThat(environment.recordFailure("run/batch-1")).isEqualTo(2);
        assertThat(organism.recordFailure("run/batch-1")).isEqualTo(1);

        organism.clear("run/batch-1");

        assertThat(environment.failureCount("run/batch-1")).isEqualTo(2);
        assertThat(organism.failureCount("run/batch-1")).isZero();
    }

    @Test
    void theReadersOfOneConsumerGroupCountTogether() throws Exception {
        IRetryTracker tracker = new InMemoryRetryTracker("indexer-retry", ConfigFactory.parseString("max-keys = 100, initial-capacity = 100"));
        RetryCountComponent first = new RetryCountComponent(tracker, "environment");
        RetryCountComponent second = new RetryCountComponent(tracker, "environment");

        first.recordFailure("run/batch-1");

        assertThat(second.recordFailure("run/batch-1")).isEqualTo(2);
    }

    /** A batch keeps one slot of the tracker however often it fails, so its count is never lost to its own failures. */
    @Test
    void aBatchThatKeepsFailingKeepsItsCount() throws Exception {
        IRetryTracker tracker = new InMemoryRetryTracker("indexer-retry", ConfigFactory.parseString("max-keys = 3, initial-capacity = 3"));
        RetryCountComponent count = new RetryCountComponent(tracker, "environment");
        List<Integer> answers = new ArrayList<>();

        for (int i = 0; i < 6; i++) {
            answers.add(count.recordFailure("runs/run/batch-1.pb"));
        }

        assertThat(answers).containsExactly(1, 2, 3, 4, 5, 6);
    }

    @Test
    void aMovedBatchIsMarkedAtTheTracker() throws Exception {
        IRetryTracker tracker = mock(IRetryTracker.class);

        new RetryCountComponent(tracker, "environment").clearAfterMoveToDlq("run/batch-1");

        verify(tracker).markMovedToDlq("environment:run/batch-1");
    }

    @Test
    void aFailingTrackerIsLetThroughByEveryOperation() throws Exception {
        IRetryTracker tracker = mock(IRetryTracker.class);
        IllegalStateException down = new IllegalStateException("tracker down");
        when(tracker.incrementAndGetRetryCount(anyString())).thenThrow(down);
        when(tracker.getRetryCount(anyString())).thenThrow(down);
        doThrow(down).when(tracker).resetRetryCount(anyString());
        doThrow(down).when(tracker).markMovedToDlq(anyString());
        RetryCountComponent component = new RetryCountComponent(tracker, "environment");

        assertThatThrownBy(() -> component.recordFailure("run/batch-1")).isSameAs(down);
        assertThatThrownBy(() -> component.failureCount("run/batch-1")).isSameAs(down);
        assertThatThrownBy(() -> component.clear("run/batch-1")).isSameAs(down);
        assertThatThrownBy(() -> component.clearAfterMoveToDlq("run/batch-1")).isSameAs(down);
    }
}
