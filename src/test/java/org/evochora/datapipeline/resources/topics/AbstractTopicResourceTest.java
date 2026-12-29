package org.evochora.datapipeline.resources.topics;

import org.evochora.datapipeline.api.contracts.TopicEnvelope;
import java.util.Map;
import java.util.List;
import java.util.ArrayList;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.evochora.datapipeline.api.contracts.BatchInfo;
import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.api.resources.queues.IInputQueueResource;
import org.evochora.datapipeline.api.resources.topics.ITopicReader;
import org.evochora.datapipeline.api.resources.topics.ITopicWriter;
import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.ConfigFactory;


/**
 * Tests what {@link AbstractTopicResource} does for every topic when it is told its run: the
 * setup a topic does for the run is done once, and done again when it failed. Tests as well the
 * metrics window a binding of the topic takes.
 */
@Tag("unit")
class AbstractTopicResourceTest {

    /** A topic whose setup for a run fails as often as it is told to, and counts its attempts. */
    private static final class TopicWithFailingSetup extends AbstractTopicResource<BatchInfo, Object> {
        private int failuresLeft;
        private int setups;
        private WriterWithFailingSetup writer;

        TopicWithFailingSetup(int failures) {
            super("topic-under-test", new Settings(ConfigReader.ofEntry(ConfigFactory.parseString("metrics-window-seconds = 30"), Settings.KEYS)));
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
            writer = new WriterWithFailingSetup(this, context);
            return writer;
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

    /** A writer whose own setup for a run fails as often as it is told to, and notes the runs it took on. */
    private static final class WriterWithFailingSetup
            extends AbstractTopicDelegateWriter<TopicWithFailingSetup, BatchInfo> {
        private int failuresLeft;
        private final List<String> runs = new ArrayList<>();

        WriterWithFailingSetup(TopicWithFailingSetup parent, ResourceContext context) {
            super(parent, context);
        }

        @Override
        protected void onSimulationRunSet(String simulationRunId) {
            if (failuresLeft > 0) {
                failuresLeft--;
                throw new IllegalStateException("the writer cannot switch to the run");
            }
            runs.add(simulationRunId);
        }

        @Override
        protected void sendEnvelope(TopicEnvelope envelope) {
            // nothing lies behind this topic
        }

        @Override
        public UsageState getUsageState() {
            return UsageState.ACTIVE;
        }

        @Override
        protected void closeDelegate() {
            // nothing to release
        }
    }

    private static WriterWithFailingSetup writerOf(TopicWithFailingSetup topic) {
        topic.getWrappedResource(new ResourceContext("service", "port", ITopicWriter.class, "topic-under-test", ConfigFactory.empty())).orElseThrow();
        return topic.writer;
    }

    @Test
    @DisplayName("A run that a writer could not take on is applied to it when the run is named again")
    void aRunAWriterCouldNotTakeOnIsAppliedWhenTheRunIsNamedAgain() throws Exception {
        TopicWithFailingSetup topic = new TopicWithFailingSetup(0);
        WriterWithFailingSetup writer = writerOf(topic);
        writer.failuresLeft = 1;

        assertThatThrownBy(() -> topic.setSimulationRun("RUN")).isInstanceOf(IllegalStateException.class);
        topic.setSimulationRun("RUN");

        assertThat(writer.runs).describedAs("the runs the writer took on").containsExactly("RUN");
        assertThat(topic.setups).describedAs("setups of the topic itself").isEqualTo(1);
    }

    @Test
    @DisplayName("A writer whose topic could not be set up for the run does not send")
    void aWriterWhoseTopicCouldNotBeSetUpDoesNotSend() throws Exception {
        TopicWithFailingSetup topic = new TopicWithFailingSetup(1);
        WriterWithFailingSetup writer = writerOf(topic);

        assertThatThrownBy(() -> writer.setSimulationRun("RUN")).isInstanceOf(IllegalStateException.class);

        assertThatThrownBy(() -> writer.send(BatchInfo.getDefaultInstance()))
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("setSimulationRun");
    }

    @Test
    @DisplayName("A setup for the run that failed is done again when the run is named again")
    void aSetupThatFailedIsDoneAgainWhenTheRunIsNamedAgain() throws Exception {
        try (TopicWithFailingSetup topic = new TopicWithFailingSetup(1)) {
            assertThatThrownBy(() -> topic.setSimulationRun("RUN")).isInstanceOf(IllegalStateException.class);
            topic.setSimulationRun("RUN");

            assertThat(topic.setups).describedAs("attempts to set the topic up for the run").isEqualTo(2);
        }
    }

    @Test
    @DisplayName("A setup for the run that succeeded is not done a second time")
    void aSetupThatSucceededIsNotDoneASecondTime() throws Exception {
        try (TopicWithFailingSetup topic = new TopicWithFailingSetup(0)) {
            topic.setSimulationRun("RUN");
            topic.setSimulationRun("RUN");

            assertThat(topic.setups).isEqualTo(1);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "soon"})
    void theMetricsWindowOfABindingHasToBeAPositiveWholeNumber(String window) throws Exception {
        try (TopicWithFailingSetup topic = new TopicWithFailingSetup(0)) {
            ResourceContext binding = new ResourceContext("test-service", "port", ITopicWriter.class, "topic-under-test",
                ConfigFactory.parseMap(Map.of("metrics-window-seconds", window)));

            assertThatThrownBy(() -> topic.getWrappedResource(binding).orElseThrow())
                .isInstanceOf(InvalidConfigurationException.class)
                .hasMessageStartingWith("setting 'metrics-window-seconds' must be ");
        }
    }

    @Test
    void aBindingAnswersWithTheNameOfTheTopicAndNoOtherUseIsOffered() throws Exception {
        try (TopicWithFailingSetup topic = new TopicWithFailingSetup(0)) {
            assertThat(writerOf(topic).getResourceName()).isEqualTo(topic.getResourceName());
            assertThat(topic.getWrappedResource(new ResourceContext("service", "port", IInputQueueResource.class,
                "topic-under-test", ConfigFactory.empty()))).isEmpty();
        }
    }

    @Test
    void aBindingTakesTheWindowItNamesOrElseTheWindowOfTheTopic() throws Exception {
        try (TopicWithFailingSetup topic = new TopicWithFailingSetup(0)) {
            topic.getWrappedResource(new ResourceContext("test-service", "port", ITopicWriter.class,
                "topic-under-test", ConfigFactory.parseString("metrics-window-seconds = 10"))).orElseThrow();
            assertThat(topic.writer.metricsWindowSeconds).isEqualTo(10);
            topic.getWrappedResource(new ResourceContext("test-service", "port", ITopicWriter.class,
                "topic-under-test", ConfigFactory.empty())).orElseThrow();
            assertThat(topic.writer.metricsWindowSeconds).isEqualTo(30);
        }
    }
}
