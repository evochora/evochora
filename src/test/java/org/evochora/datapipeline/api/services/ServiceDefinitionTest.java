package org.evochora.datapipeline.api.services;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;

import org.evochora.datapipeline.TestBindings;
import org.evochora.datapipeline.api.resources.RecordingResource;
import org.evochora.util.CauseChain;
import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link ServiceDefinition} builds a service with its name, its settings and the resources
 * it is given, that its class can be checked without building it, and how a class that cannot be used
 * and a constructor that fails are reported.
 */
@Tag("unit")
class ServiceDefinitionTest {

    private static final ServiceBindings NO_BINDINGS = TestBindings.of(Map.of());

    /** A service that keeps what it was built with. */
    public static class RecordingService implements IService {
        final String name;
        final Config settings;
        final ServiceBindings bindings;

        public RecordingService(String name, Config settings, ServiceBindings bindings) {
            this.name = name;
            this.settings = settings;
            this.bindings = bindings;
        }

        @Override
        public void start() {
            throw new UnsupportedOperationException("the definition does not start a service");
        }

        @Override
        public void stop() {
            // Never started
        }

        @Override
        public void pause() {
            // Never started
        }

        @Override
        public void resume() {
            // Never started
        }

        @Override
        public State getCurrentState() {
            return State.STOPPED;
        }

        @Override
        public ShutdownPhase getShutdownPhase() {
            return ShutdownPhase.WAITING;
        }
    }

    /** A service whose construction fails. */
    public static class ConstructionFailingService extends RecordingService {
        public ConstructionFailingService(String name, Config settings, ServiceBindings bindings) {
            super(name, settings, bindings);
            throw new IllegalArgumentException("test-induced failure");
        }
    }

    /** A service without the constructor {@code (String, Config, ServiceBindings)}. */
    public static class ServiceWithoutConstructor extends RecordingService {
        public ServiceWithoutConstructor(String name) {
            super(name, ConfigFactory.empty(), NO_BINDINGS);
        }
    }

    private static ServiceDefinition definition(String className) {
        ConfigReader reader = ConfigReader.namedWithoutKeyCheck("Pipeline", ConfigFactory.parseString("""
            services.engine { class-name = "%s", settings { size = 3 }, resources { output { resource = ticks } } }
            """.formatted(className)));
        return new ServiceDefinition("engine", ServiceDefinition.Settings.readAll(reader, "services").get("engine"));
    }

    @Test
    void givesItsNameAndItsBindings() {
        ServiceDefinition definition = definition(RecordingService.class.getName());

        assertThat(definition.name()).isEqualTo("engine");
        assertThat(definition.resources()).isEqualTo(ConfigFactory.parseString("output { resource = ticks }"));
    }

    @Test
    void buildsANewServiceEveryTimeWithItsNameItsSettingsAndTheBindings() {
        ServiceDefinition definition = definition(RecordingService.class.getName());
        ServiceBindings bindings = TestBindings.of(Map.of("output", new RecordingResource("ticks", ConfigFactory.empty())));

        IService service = definition.build(bindings);

        assertThat(service).isInstanceOfSatisfying(RecordingService.class, built -> {
            assertThat(built.name).isEqualTo("engine");
            assertThat(built.settings.getInt("size")).isEqualTo(3);
            assertThat(built.bindings).isSameAs(bindings);
        });
        assertThat(definition.build(bindings)).isNotSameAs(service);
    }

    @Test
    void aClassThatCannotBeUsedIsAFaultOfTheClassName() {
        ServiceDefinition missing = definition("org.example.Missing");
        ServiceDefinition noService = definition("java.lang.String");
        String notFound = "Service 'engine': setting 'class-name' names 'org.example.Missing', which is not found";
        String ofTheWrongKind = "Service 'engine': setting 'class-name' names 'java.lang.String', which does not implement "
            + IService.class.getName();

        assertThatThrownBy(missing::checkClass).isInstanceOf(InvalidConfigurationException.class).hasMessage(notFound);
        assertThatThrownBy(() -> missing.build(NO_BINDINGS)).isInstanceOf(InvalidConfigurationException.class).hasMessage(notFound);
        assertThatThrownBy(noService::checkClass).isInstanceOf(InvalidConfigurationException.class).hasMessage(ofTheWrongKind);
        assertThatThrownBy(() -> noService.build(NO_BINDINGS)).isInstanceOf(InvalidConfigurationException.class)
            .hasMessage(ofTheWrongKind);
    }

    @Test
    void aClassWithoutTheConstructorOfAServiceIsADefectOfTheClassAndNoFaultOfTheEntry() {
        ServiceDefinition definition = definition(ServiceWithoutConstructor.class.getName());
        String defect = "Cannot construct the service class " + ServiceWithoutConstructor.class.getName();

        assertThatThrownBy(definition::checkClass).isExactlyInstanceOf(IllegalStateException.class).hasMessage(defect)
            .hasCauseInstanceOf(NoSuchMethodException.class);
        assertThatThrownBy(() -> definition.build(NO_BINDINGS)).isExactlyInstanceOf(IllegalStateException.class)
            .hasMessage(defect);
    }

    @Test
    void checkingTheClassBuildsNoService() {
        ServiceDefinition definition = definition(ConstructionFailingService.class.getName());

        assertThatCode(definition::checkClass).doesNotThrowAnyException();
    }

    @Test
    void whatTheConstructorThrowsIsInTheChainOfTheCauses() {
        assertThatThrownBy(() -> definition(ConstructionFailingService.class.getName()).build(NO_BINDINGS))
            .isExactlyInstanceOf(RuntimeException.class)
            .hasMessage("Failed to create an instance of service 'engine'")
            .satisfies(e -> assertThat(CauseChain.root(e)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("test-induced failure"));
    }
}
