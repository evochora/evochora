package org.evochora.datapipeline.services.indexers.components;

import com.typesafe.config.ConfigFactory;
import org.evochora.datapipeline.api.resources.IRetryTracker;
import org.evochora.datapipeline.resources.retry.InMemoryRetryTracker;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit tests for {@link RetryCountComponent}: the counts are kept per indexer, and a tracker that
 * fails does not stop the indexer.
 */
@Tag("unit")
@ExtendWith(LogWatchExtension.class)
class RetryCountComponentTest {

    @Test
    void indexersSharingATrackerCountApart() {
        IRetryTracker tracker = new InMemoryRetryTracker("indexer-retry", ConfigFactory.parseString("maxKeys = 100, initialCapacity = 100"));
        RetryCountComponent environment = new RetryCountComponent(tracker, "EnvironmentIndexer");
        RetryCountComponent organism = new RetryCountComponent(tracker, "OrganismIndexer");

        assertThat(environment.recordFailure("run/batch-1")).isEqualTo(1);
        assertThat(environment.recordFailure("run/batch-1")).isEqualTo(2);
        assertThat(organism.recordFailure("run/batch-1")).isEqualTo(1);

        organism.clear("run/batch-1");

        assertThat(environment.failureCount("run/batch-1")).isEqualTo(2);
        assertThat(organism.failureCount("run/batch-1")).isZero();
    }

    @Test
    void theInstancesOfOneIndexerCountTogether() {
        IRetryTracker tracker = new InMemoryRetryTracker("indexer-retry", ConfigFactory.parseString("maxKeys = 100, initialCapacity = 100"));
        RetryCountComponent first = new RetryCountComponent(tracker, "EnvironmentIndexer");
        RetryCountComponent second = new RetryCountComponent(tracker, "EnvironmentIndexer");

        first.recordFailure("run/batch-1");

        assertThat(second.recordFailure("run/batch-1")).isEqualTo(2);
    }

    @Test
    void aMovedBatchIsMarkedAtTheTracker() throws Exception {
        IRetryTracker tracker = mock(IRetryTracker.class);

        new RetryCountComponent(tracker, "EnvironmentIndexer").clearAfterMoveToDlq("run/batch-1");

        verify(tracker).markMovedToDlq("EnvironmentIndexer:run/batch-1");
    }

    @Test
    void aFailureTheTrackerCannotRecordCountsAsTheFirst() throws Exception {
        IRetryTracker tracker = mock(IRetryTracker.class);
        when(tracker.incrementAndGetRetryCount(anyString())).thenThrow(new IllegalStateException("tracker down"));

        assertThat(new RetryCountComponent(tracker, "EnvironmentIndexer").recordFailure("run/batch-1")).isEqualTo(1);
    }

    @Test
    void aCountTheTrackerCannotReadIsZero() throws Exception {
        IRetryTracker tracker = mock(IRetryTracker.class);
        when(tracker.getRetryCount(anyString())).thenThrow(new IllegalStateException("tracker down"));

        assertThat(new RetryCountComponent(tracker, "EnvironmentIndexer").failureCount("run/batch-1")).isZero();
    }

    @Test
    void aClearTheTrackerRefusesDoesNotThrow() throws Exception {
        IRetryTracker tracker = mock(IRetryTracker.class);
        doThrow(new IllegalStateException("tracker down")).when(tracker).resetRetryCount(anyString());
        doThrow(new IllegalStateException("tracker down")).when(tracker).markMovedToDlq(anyString());
        RetryCountComponent component = new RetryCountComponent(tracker, "EnvironmentIndexer");

        component.clear("run/batch-1");
        component.clearAfterMoveToDlq("run/batch-1");

        verify(tracker).resetRetryCount("EnvironmentIndexer:run/batch-1");
    }
}
