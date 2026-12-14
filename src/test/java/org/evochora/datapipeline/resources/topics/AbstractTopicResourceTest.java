package org.evochora.datapipeline.resources.topics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.evochora.datapipeline.api.contracts.BatchInfo;
import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.api.resources.topics.ITopicReader;
import org.evochora.datapipeline.api.resources.topics.ITopicWriter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.ConfigFactory;

/**
 * Tests what {@link AbstractTopicResource} does for every topic when it is told its run: the
 * setup a topic does for the run is done once, and done again when it failed.
 */
@Tag("unit")
class AbstractTopicResourceTest {

    /** A topic whose setup for a run fails as often as it is told to, and counts its attempts. */
    private static final class TopicWithFailingSetup extends AbstractTopicResource<BatchInfo, Object> {
        private int failuresLeft;
        private int setups;

        TopicWithFailingSetup(int failures) {
            super("topic-under-test", ConfigFactory.empty());
            this.failuresLeft = failures;
        }

        @Override
        protected void onSimulationRunSet(String simulationRunId) {
            setups++;
            if (failuresLeft > 0) {
                failuresLeft--;
                throw new IllegalStateException("the broker does not answer");
            }
        }

        @Override
        protected ITopicReader<BatchInfo, Object> createReaderDelegate(ResourceContext context) {
            throw new UnsupportedOperationException();
        }

        @Override
        protected ITopicWriter<BatchInfo> createWriterDelegate(ResourceContext context) {
            throw new UnsupportedOperationException();
        }

        @Override
        protected UsageState getWriteUsageState() {
            return UsageState.ACTIVE;
        }

        @Override
        protected UsageState getReadUsageState() {
            return UsageState.ACTIVE;
        }
    }

    @Test
    @DisplayName("A setup for the run that failed is done again when the run is named again")
    void aSetupThatFailedIsDoneAgainWhenTheRunIsNamedAgain() throws Exception {
        TopicWithFailingSetup topic = new TopicWithFailingSetup(1);

        assertThatThrownBy(() -> topic.setSimulationRun("RUN")).isInstanceOf(IllegalStateException.class);
        topic.setSimulationRun("RUN");

        assertThat(topic.setups).describedAs("attempts to set the topic up for the run").isEqualTo(2);
    }

    @Test
    @DisplayName("A setup for the run that succeeded is not done a second time")
    void aSetupThatSucceededIsNotDoneASecondTime() throws Exception {
        TopicWithFailingSetup topic = new TopicWithFailingSetup(0);

        topic.setSimulationRun("RUN");
        topic.setSimulationRun("RUN");

        assertThat(topic.setups).isEqualTo(1);
    }
}
