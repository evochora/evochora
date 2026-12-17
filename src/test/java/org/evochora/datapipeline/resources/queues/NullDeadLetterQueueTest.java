package org.evochora.datapipeline.resources.queues;

import com.typesafe.config.ConfigFactory;
import org.evochora.datapipeline.api.contracts.SystemContracts;
import org.evochora.datapipeline.api.memory.IMemoryEstimatable;
import org.evochora.datapipeline.api.resources.IResource.UsageState;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link NullDeadLetterQueue}: it accepts every message at once, counts it and
 * keeps nothing.
 */
@Tag("unit")
@ExtendWith(LogWatchExtension.class)
class NullDeadLetterQueueTest {

    private static SystemContracts.DeadLetterMessage letter(String reason) {
        return SystemContracts.DeadLetterMessage.newBuilder().setFailureReason(reason).build();
    }

    @Test
    void everyWayOfHandingInAMessageSucceedsAndIsCounted() throws Exception {
        NullDeadLetterQueue<Object> dlq = new NullDeadLetterQueue<>("indexer-dlq", ConfigFactory.empty());

        dlq.put(letter("a"));
        assertThat(dlq.offer(letter("b"))).isTrue();
        assertThat(dlq.offer(letter("c"), 1, TimeUnit.MILLISECONDS)).isTrue();
        dlq.putAll(List.of(letter("d"), letter("e")));
        assertThat(dlq.offerAll(List.of(letter("f"), letter("g")))).isEqualTo(2);

        assertThat(dlq.getMetrics().get("total_messages_received").longValue()).isEqualTo(7);
        assertThat(dlq.getMetrics()).doesNotContainKey("dropped_messages");
    }

    @Test
    void itKeepsNothingAndIsAlwaysUsable() throws Exception {
        NullDeadLetterQueue<Object> dlq = new NullDeadLetterQueue<>("indexer-dlq", ConfigFactory.empty());

        dlq.put(letter("a"));

        assertThat(dlq).isNotInstanceOf(IMemoryEstimatable.class);
        assertThat(dlq.isHealthy()).isTrue();
        assertThat(dlq.getErrors()).isEmpty();
        assertThat(dlq.getUsageState("dlq")).isEqualTo(UsageState.ACTIVE);
    }
}
