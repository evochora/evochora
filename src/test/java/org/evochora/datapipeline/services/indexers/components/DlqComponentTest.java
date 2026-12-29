package org.evochora.datapipeline.services.indexers.components;

import org.evochora.datapipeline.api.contracts.BatchInfo;
import org.evochora.datapipeline.api.contracts.SystemContracts;
import org.evochora.datapipeline.api.resources.queues.IDeadLetterQueueResource;
import org.evochora.datapipeline.api.resources.topics.TopicMessage;
import org.evochora.datapipeline.resources.retry.InMemoryRetryTracker;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;

import com.typesafe.config.ConfigFactory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Unit tests for DlqComponent: the decision on a count of failures, and the message a move puts
 * into the dead letter queue.
 */
@Tag("unit")
@ExtendWith(LogWatchExtension.class)
class DlqComponentTest {

    @SuppressWarnings("unchecked")
    private final IDeadLetterQueueResource<BatchInfo> dlq = mock(IDeadLetterQueueResource.class);

    private static TopicMessage<BatchInfo, String> message() {
        BatchInfo batchInfo = BatchInfo.newBuilder()
            .setSimulationRunId("test-run")
            .setStoragePath("batch-001")
            .setTickStart(0)
            .setTickEnd(999)
            .setWrittenAtMs(System.currentTimeMillis())
            .build();
        return new TopicMessage<>(batchInfo, System.currentTimeMillis(), "msg-001", "test-consumer", "ack-001");
    }

    @Test
    void aBatchIsNotMovedUpToMaxRetriesFailures() {
        DlqComponent<BatchInfo, String> component = new DlqComponent<>(dlq, 3, "DummyIndexer");

        assertThat(component.shouldMoveToDlq(3)).isFalse();
    }

    @Test
    void aBatchIsMovedAfterMoreThanMaxRetriesFailures() {
        DlqComponent<BatchInfo, String> component = new DlqComponent<>(dlq, 3, "DummyIndexer");

        assertThat(component.shouldMoveToDlq(4)).isTrue();
    }

    /**
     * Batches that fail in turn, fewer of them than the retry tracker has slots, each reach more
     * than {@code maxRetries} failures and are moved.
     */
    @Test
    void roundRobinFailuresOfFewerBatchesThanMaxKeysReachMaxRetries() throws Exception {
        RetryCountComponent count = new RetryCountComponent(new InMemoryRetryTracker("indexer-retry",
            ConfigFactory.parseString("max-keys = 10000, initial-capacity = 10000")), "environment");
        DlqComponent<BatchInfo, String> component = new DlqComponent<>(dlq, 5, "environment-indexer-1");
        int batches = 2001;
        boolean anyMoved = false;

        for (int round = 0; round < 6; round++) {
            for (int b = 0; b < batches; b++) {
                anyMoved |= component.shouldMoveToDlq(count.recordFailure("runs/run/batch-" + b + ".pb"));
            }
        }

        assertThat(anyMoved).describedAs("a batch reached more than maxRetries failures").isTrue();
    }

    @Test
    void testMoveToDlq_Success() throws Exception {
        DlqComponent<BatchInfo, String> component = new DlqComponent<>(dlq, 3, "DummyIndexer");

        component.moveToDlq(message(), new RuntimeException("Parse error"), 3);

        ArgumentCaptor<SystemContracts.DeadLetterMessage> captor =
            ArgumentCaptor.forClass(SystemContracts.DeadLetterMessage.class);
        verify(dlq).put(captor.capture());
        SystemContracts.DeadLetterMessage dlqMsg = captor.getValue();
        assertThat(dlqMsg.getMessageType()).contains("BatchInfo");
        assertThat(dlqMsg.getFailureReason()).contains("RuntimeException");
        assertThat(dlqMsg.getFailureReason()).contains("Parse error");
        assertThat(dlqMsg.getRetryCount()).isEqualTo(3);
        assertThat(dlqMsg.getSourceService()).isEqualTo("DummyIndexer");
    }

    @Test
    void testMoveToDlq_CapturesStackTrace() throws Exception {
        DlqComponent<BatchInfo, String> component = new DlqComponent<>(dlq, 3, "DummyIndexer");

        component.moveToDlq(message(), new RuntimeException("Test error"), 5);

        ArgumentCaptor<SystemContracts.DeadLetterMessage> captor =
            ArgumentCaptor.forClass(SystemContracts.DeadLetterMessage.class);
        verify(dlq).put(captor.capture());
        SystemContracts.DeadLetterMessage dlqMsg = captor.getValue();
        assertThat(dlqMsg.getStackTraceLinesList()).isNotEmpty();
        assertThat(dlqMsg.getStackTraceLinesList().size()).isLessThanOrEqualTo(10);
    }

    /**
     * A dead letter queue that refuses the message makes the move fail with the queue's own
     * exception, not with an interrupt.
     */
    @Test
    void aMoveTheQueueRefusesFailsWithTheQueuesException() throws Exception {
        doThrow(new IllegalStateException("queue full")).when(dlq).put(any());
        DlqComponent<BatchInfo, String> component = new DlqComponent<>(dlq, 3, "DummyIndexer");

        assertThatThrownBy(() -> component.moveToDlq(message(), new RuntimeException("Parse error"), 4))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("queue full");
    }

    @Test
    void testConstructor_NullDlq() {
        assertThatThrownBy(() -> new DlqComponent<BatchInfo, String>(null, 3, "DummyIndexer"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("DLQ must not be null");
    }

    @Test
    void testConstructor_InvalidMaxRetries() {
        assertThatThrownBy(() -> new DlqComponent<>(dlq, -1, "DummyIndexer"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("MaxRetries must not be negative");

        // Zero means no further attempt: the first failure is one too many
        DlqComponent<BatchInfo, Object> noRetry = new DlqComponent<>(dlq, 0, "DummyIndexer");
        assertThat(noRetry.shouldMoveToDlq(0)).isFalse();
        assertThat(noRetry.shouldMoveToDlq(1)).isTrue();
    }

    @Test
    void testConstructor_NullIndexerName() {
        assertThatThrownBy(() -> new DlqComponent<>(dlq, 3, null))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Indexer name must not be null or blank");
    }

    @Test
    void testConstructor_BlankIndexerName() {
        assertThatThrownBy(() -> new DlqComponent<>(dlq, 3, "   "))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Indexer name must not be null or blank");
    }
}
