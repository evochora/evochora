package org.evochora.datapipeline.api.services;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import java.util.Set;

import org.evochora.datapipeline.api.contracts.BatchInfo;
import org.evochora.datapipeline.api.resources.IContextualResource;
import org.evochora.datapipeline.api.resources.IResource;
import org.evochora.datapipeline.api.resources.IWrappedResource;
import org.evochora.datapipeline.api.resources.RecordingResource;
import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.api.resources.queues.IInputQueueResource;
import org.evochora.datapipeline.api.resources.queues.IOutputQueueResource;
import org.evochora.datapipeline.api.resources.topics.IResourceTopicReader;
import org.evochora.datapipeline.api.services.Ports.Port;
import org.evochora.datapipeline.api.services.ServiceBindings.BoundPorts;
import org.evochora.datapipeline.resources.queues.NullQueue;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.ConfigFactory;

/**
 * Tests how the bindings of a service are read and bound to its ports, and what each fault of them is
 * reported as. No message names the service: whoever has it built does.
 */
@Tag("unit")
class ServiceBindingsTest {

    private static final Ports BASE_PORTS = new Ports();
    private static final Port<IInputQueueResource<String>> INPUT = BASE_PORTS.add("input", IInputQueueResource.class);

    private static final Ports PORTS = new Ports(BASE_PORTS);
    private static final Port<IOutputQueueResource<String>> OUTPUT = PORTS.add("output", IOutputQueueResource.class);
    private static final Port<RecordingResource> TRACKER = PORTS.add("tracker", RecordingResource.class);
    private static final Port<IResourceTopicReader<BatchInfo, ?>> TOPIC = PORTS.add("topic", IResourceTopicReader.class);

    private final NullQueue<String> queue = new NullQueue<>("queue", ConfigFactory.parseString("metrics-window-seconds = 30"));
    private final RecordingResource tracker = new RecordingResource("tracker", ConfigFactory.empty());

    private ServiceBindings bindings(String block) {
        return new ServiceBindings("service", ConfigFactory.parseString(block), Map.of("queue", queue, "tracker", tracker), Set.of("excluded"));
    }

    @Test
    void aPortIsBoundToTheObjectTheResourceBuildsForItsInterface() {
        ServiceBindings bindings = bindings("input { resource = queue }, output { resource = queue }");

        BoundPorts ports = bindings.bind(PORTS);

        assertThat((Object) ports.required(INPUT)).isInstanceOf(IInputQueueResource.class).isInstanceOf(IWrappedResource.class)
            .isNotSameAs(ports.required(OUTPUT));
        assertThat(ports.optional(TRACKER)).isEmpty();
        assertThat(ports.objects()).containsExactly((IResource) ports.required(INPUT), (IResource) ports.required(OUTPUT));
        assertThat(bindings.bound()).extracting(bound -> bound.context().portName()).containsExactly("input", "output");
        assertThat(bindings.bound()).allSatisfy(bound -> {
            assertThat(bound.context().serviceName()).isEqualTo("service");
            assertThat(bound.context().resourceName()).isEqualTo("queue");
        });
    }

    @Test
    void aResourceWithoutAnObjectForABindingIsHandedOverAsItIs() {
        BoundPorts ports = bindings("tracker { resource = tracker, settings {} }").bind(PORTS);

        assertThat(ports.required(TRACKER)).isSameAs(tracker);
    }

    @Test
    void whatIsReleasedIsNotBoundAnyMoreAndThePortsCanBeBoundAgain() {
        ServiceBindings bindings = bindings("tracker { resource = tracker }");
        bindings.bind(PORTS);

        assertThat(bindings.release()).hasSize(1);
        assertThat(bindings.bound()).isEmpty();
        assertThat(bindings.release()).isEmpty();

        bindings.bind(PORTS);
        assertThat(bindings.bound()).hasSize(1);
    }

    @Test
    void anEntryIsCheckedBeforeAnythingIsBound() {
        assertFault("input = \"queue-in:queue\"", "setting 'resources.input' must be a block, but was \"queue-in:queue\"");
        assertFault("input {}", "setting 'resources.input.resource' is missing");
        assertFault("input { resource = queue, usage = x }",
            "unknown setting 'resources.input.usage'. Known settings: resource, settings");
        assertFault("input { resource = queue, settings = 1 }", "setting 'resources.input.settings' must be a block, but was 1");
        assertFault("input { resource = missing }",
            "setting 'resources.input.resource' names 'missing', which is no resource of the pipeline");
    }

    private void assertFault(String block, String message) {
        assertThatThrownBy(() -> bindings(block)).isInstanceOf(InvalidConfigurationException.class).hasMessage(message);
    }

    @Test
    void anExcludedResourceIsAFaultOnlyWhenTheResourcesHaveToBeBuilt() {
        ServiceBindings bindings = bindings("input { resource = excluded }");

        assertThatThrownBy(bindings::requireBuiltResources).isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'resources.input.resource' names 'excluded', which setting 'startup.excluded-resources' excludes");
        assertThatCode(bindings("input { resource = queue }")::requireBuiltResources).doesNotThrowAnyException();
    }

    @Test
    void aPortTheServiceDoesNotHaveIsRejectedWithThePortsItHas() {
        ServiceBindings bindings = bindings("trakcer { resource = tracker }, input { resource = queue }");

        assertThatThrownBy(() -> bindings.bind(PORTS)).isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("unknown setting 'resources.trakcer'. Known settings: input, output, topic, tracker");
        assertThat(bindings.bound()).isEmpty();
    }

    @Test
    void aResourceThatDoesNotOfferTheInterfaceOfThePortIsNamedWithIt() {
        assertThatThrownBy(() -> bindings("topic { resource = queue }").bind(PORTS))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'resources.topic.resource' names 'queue', which cannot be bound as "
                + IResourceTopicReader.class.getName());
        assertThatThrownBy(() -> bindings("input { resource = tracker }").bind(PORTS))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'resources.input.resource' names 'tracker', which cannot be bound as "
                + IInputQueueResource.class.getName());
    }

    @Test
    void aFaultInTheSettingsOfAUseIsNamedWithThePort() {
        assertThatThrownBy(() -> bindings("input { resource = queue, settings { consumer-group = a } }").bind(PORTS))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("port 'input': unknown setting 'consumer-group'. Known settings: metrics-window-seconds");
        assertThatThrownBy(() -> bindings("tracker { resource = tracker, settings { metrics-window-seconds = 5 } }").bind(PORTS))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("port 'tracker': unknown setting 'metrics-window-seconds'. Known settings: none");
    }

    /** A resource whose object for a binding cannot be built, though it offers every interface. */
    private record FailingResource(RuntimeException failure) implements IContextualResource {
        @Override
        public java.util.Optional<IWrappedResource> getWrappedResource(ResourceContext context) {
            throw failure;
        }

        @Override
        public UsageState getUsageState() {
            return UsageState.FAILED;
        }

        @Override
        public String getResourceName() {
            return "failing";
        }
    }

    @Test
    void anObjectThatCannotBeBuiltForAnotherCauseIsReportedAsItsResourceReportsIt() {
        RuntimeException failure = new IllegalArgumentException("the storage is not at its location");
        ServiceBindings bindings = new ServiceBindings("service", ConfigFactory.parseString("input { resource = failing }"),
            Map.of("failing", new FailingResource(failure)), Set.of());

        assertThatThrownBy(() -> bindings.bind(PORTS)).isSameAs(failure);
    }

    @Test
    void aPortTheServiceNeedsAndTheEntryDoesNotBindIsMissing() {
        BoundPorts ports = bindings("input = null").bind(PORTS);

        assertThatThrownBy(() -> ports.required(INPUT)).isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'resources.input' is missing");
        assertThatThrownBy(() -> ports.required(INPUT, "resume.enabled")).isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'resources.input' is missing, but setting 'resume.enabled' needs it");
    }

    @Test
    void aPortIsEnteredOnce() {
        assertThatThrownBy(() -> new Ports(BASE_PORTS).add("input", IResource.class)).isInstanceOf(IllegalStateException.class);
    }
}
