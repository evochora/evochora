package org.evochora.datapipeline.services.indexers.components;

import org.evochora.datapipeline.api.contracts.BatchInfo;
import org.evochora.datapipeline.api.contracts.SystemContracts;
import org.evochora.datapipeline.api.resources.IRetryTracker;
import org.evochora.datapipeline.api.resources.queues.IDeadLetterQueueResource;
import org.evochora.datapipeline.api.resources.topics.TopicMessage;
import org.evochora.junit.extensions.logging.ExpectLog;
import org.evochora.junit.extensions.logging.LogLevel;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * Unit tests for DlqComponent.
 * <p>
 * The component is given a real {@link RetryCountComponent} over a mocked tracker, so that the
 * keys it reaches the tracker with are those the indexer forms: the indexer class and the batch.
 */
@Tag("unit")
@ExtendWith(LogWatchExtension.class)
class DlqComponentTest {

    private static final String SCOPED_KEY = "DummyIndexer:batch-001";

    private final IRetryTracker tracker = mock(IRetryTracker.class);
    private final RetryCountComponent retryCount = new RetryCountComponent(tracker, "DummyIndexer");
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
        DlqComponent<BatchInfo, String> component = new DlqComponent<>(retryCount, dlq, 3, "DummyIndexer");

        assertThat(component.shouldMoveToDlq(3)).isFalse();
    }

    @Test
    void aBatchIsMovedAfterMoreThanMaxRetriesFailures() {
        DlqComponent<BatchInfo, String> component = new DlqComponent<>(retryCount, dlq, 3, "DummyIndexer");

        assertThat(component.shouldMoveToDlq(4)).isTrue();
    }

    @Test
    @ExpectLog(level = LogLevel.WARN, messagePattern = "Moved message to DLQ after 3 retries: 0-999")
    void testMoveToDlq_Success() throws Exception {
        when(tracker.getRetryCount(SCOPED_KEY)).thenReturn(3);
        DlqComponent<BatchInfo, String> component = new DlqComponent<>(retryCount, dlq, 3, "DummyIndexer");

        component.moveToDlq(message(), new RuntimeException("Parse error"), "batch-001", "0-999");

        ArgumentCaptor<SystemContracts.DeadLetterMessage> captor =
            ArgumentCaptor.forClass(SystemContracts.DeadLetterMessage.class);
        verify(dlq).put(captor.capture());
        SystemContracts.DeadLetterMessage dlqMsg = captor.getValue();
        assertThat(dlqMsg.getMessageType()).contains("BatchInfo");
        assertThat(dlqMsg.getFailureReason()).contains("RuntimeException");
        assertThat(dlqMsg.getFailureReason()).contains("Parse error");
        assertThat(dlqMsg.getRetryCount()).isEqualTo(3);
        assertThat(dlqMsg.getSourceService()).isEqualTo("DummyIndexer");
        verify(tracker).markMovedToDlq(SCOPED_KEY);
    }

    @Test
    @ExpectLog(level = LogLevel.WARN, messagePattern = "Moved message to DLQ after .* retries: .*")
    void testMoveToDlq_CapturesStackTrace() throws Exception {
        when(tracker.getRetryCount(SCOPED_KEY)).thenReturn(5);
        DlqComponent<BatchInfo, String> component = new DlqComponent<>(retryCount, dlq, 3, "DummyIndexer");

        component.moveToDlq(message(), new RuntimeException("Test error"), "batch-001", "0-999");

        ArgumentCaptor<SystemContracts.DeadLetterMessage> captor =
            ArgumentCaptor.forClass(SystemContracts.DeadLetterMessage.class);
        verify(dlq).put(captor.capture());
        SystemContracts.DeadLetterMessage dlqMsg = captor.getValue();
        assertThat(dlqMsg.getStackTraceLinesList()).isNotEmpty();
        assertThat(dlqMsg.getStackTraceLinesList().size()).isLessThanOrEqualTo(10);
    }

    /**
     * A dead letter queue that refuses the message makes the move fail with the queue's own
     * exception, not with an interrupt, and the count of the batch stays.
     */
    @Test
    void aMoveTheQueueRefusesFailsWithTheQueuesException() throws Exception {
        doThrow(new IllegalStateException("queue full")).when(dlq).put(any());
        DlqComponent<BatchInfo, String> component = new DlqComponent<>(retryCount, dlq, 3, "DummyIndexer");

        assertThatThrownBy(() -> component.moveToDlq(message(), new RuntimeException("Parse error"), "batch-001", "0-999"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("queue full");
        verify(tracker, never()).markMovedToDlq(anyString());
    }

    @Test
    void testConstructor_NullRetryCount() {
        assertThatThrownBy(() -> new DlqComponent<>(null, dlq, 3, "DummyIndexer"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("RetryCountComponent must not be null");
    }

    @Test
    void testConstructor_NullDlq() {
        assertThatThrownBy(() -> new DlqComponent<BatchInfo, String>(retryCount, null, 3, "DummyIndexer"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("DLQ must not be null");
    }

    @Test
    void testConstructor_InvalidMaxRetries() {
        assertThatThrownBy(() -> new DlqComponent<>(retryCount, dlq, 0, "DummyIndexer"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("MaxRetries must be positive");

        assertThatThrownBy(() -> new DlqComponent<>(retryCount, dlq, -1, "DummyIndexer"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("MaxRetries must be positive");
    }

    @Test
    void testConstructor_NullIndexerName() {
        assertThatThrownBy(() -> new DlqComponent<>(retryCount, dlq, 3, null))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Indexer name must not be null or blank");
    }

    @Test
    void testConstructor_BlankIndexerName() {
        assertThatThrownBy(() -> new DlqComponent<>(retryCount, dlq, 3, "   "))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Indexer name must not be null or blank");
    }
}
