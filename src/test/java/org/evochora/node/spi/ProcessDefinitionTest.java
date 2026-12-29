package org.evochora.node.spi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.evochora.util.TestKeys.keys;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link ProcessDefinition} builds a process with its name, its dependencies and its
 * settings, and how a class that cannot be used and a constructor that fails are reported.
 */
@Tag("unit")
class ProcessDefinitionTest {

    /** A process that keeps what it was built with. */
    public static class RecordingProcess implements IProcess {
        final String name;
        final Map<String, Object> dependencies;
        final Config settings;

        public RecordingProcess(String name, Map<String, Object> dependencies, Config settings) {
            this.name = name;
            this.dependencies = dependencies;
            this.settings = settings;
        }

        @Override
        public void start() {
            throw new UnsupportedOperationException("the definition does not start a process");
        }

        @Override
        public void stop() {
            // Never started
        }
    }

    /** A process whose construction fails with what it is handed under the name {@code failure}. */
    public static class ConstructionFailingProcess extends RecordingProcess {
        public ConstructionFailingProcess(String name, Map<String, Object> dependencies, Config settings)
                throws Throwable {
            super(name, dependencies, settings);
            throw (Throwable) dependencies.get("failure");
        }
    }

    /** A process without the constructor {@code (String, Map, Config)}. */
    public static class ProcessWithoutConstructor extends RecordingProcess {
        public ProcessWithoutConstructor(String name) {
            super(name, Map.of(), ConfigFactory.empty());
        }
    }

    private static ProcessDefinition definition(String className) {
        ConfigReader reader = ConfigReader.namedWithoutKeyCheck("Node", ConfigFactory.parseString("""
            processes.http { class-name = "%s", settings { port = 3 }, require { service-manager = pipeline } }
            """.formatted(className)));
        return new ProcessDefinition("http", ProcessDefinition.Settings.readAll(reader, "processes").get("http"));
    }

    @Test
    void givesItsNameAndTheProcessesItRequires() {
        ProcessDefinition definition = definition(RecordingProcess.class.getName());

        assertThat(definition.name()).isEqualTo("http");
        assertThat(definition.requires()).isEqualTo(Map.of("service-manager", "pipeline"));
    }

    @Test
    void buildsTheProcessWithItsNameItsDependenciesAndItsSettings() {
        Map<String, Object> dependencies = Map.of("service-manager", "a service");

        IProcess process = definition(RecordingProcess.class.getName()).build(dependencies);

        assertThat(process).isInstanceOfSatisfying(RecordingProcess.class, built -> {
            assertThat(built.name).isEqualTo("http");
            assertThat(built.dependencies).isEqualTo(dependencies);
            assertThat(built.settings.getInt("port")).isEqualTo(3);
        });
    }

    @Test
    void aClassThatCannotBeUsedIsAFaultOfTheClassName() {
        assertThatThrownBy(() -> definition("org.example.Missing").build(Map.of()))
            .isInstanceOfSatisfying(ProcessStartException.class, e -> assertThat(e.namesEntry()).isTrue())
            .hasMessage("Process 'http': setting 'class-name' names 'org.example.Missing', which is not found");
        assertThatThrownBy(() -> definition("java.lang.String").build(Map.of()))
            .isInstanceOfSatisfying(ProcessStartException.class, e -> assertThat(e.namesEntry()).isTrue())
            .hasMessage("Process 'http': setting 'class-name' names 'java.lang.String', which does not implement "
                + IProcess.class.getName());
    }

    @Test
    void aClassWithoutTheConstructorOfAProcessIsADefectOfTheClassAndNoFaultOfTheEntry() {
        assertThatThrownBy(() -> definition(ProcessWithoutConstructor.class.getName()).build(Map.of()))
            .isExactlyInstanceOf(IllegalStateException.class)
            .hasMessage("Cannot construct the process class " + ProcessWithoutConstructor.class.getName())
            .hasCauseInstanceOf(NoSuchMethodException.class);
    }

    @Test
    void aFaultOfTheSettingsTheConstructorReadsIsAKnownCauseThatDoesNotNameTheProcess() {
        InvalidConfigurationException fault = ConfigReader.ofEntry(ConfigFactory.empty(), keys("size")).invalid("size", "is missing");

        assertThatThrownBy(() -> buildFailingWith(fault))
            .isInstanceOfSatisfying(ProcessStartException.class, e -> assertThat(e.namesEntry()).isFalse())
            .hasMessage("setting 'size' is missing")
            .cause().isSameAs(fault);
    }

    @Test
    void anyOtherUncheckedExceptionOfTheConstructorIsPassedOnAsItIs() {
        for (RuntimeException thrown : List.of(new ProcessStartException("test-induced known cause", null),
                new IllegalArgumentException("test-induced defect"))) {
            assertThatThrownBy(() -> buildFailingWith(thrown)).isSameAs(thrown);
        }
    }

    @Test
    void anErrorOrACheckedExceptionOfTheConstructorIsTheCause() {
        for (Throwable thrown : List.of(new LinkageError("test-induced error"), new IOException("test-induced failure"))) {
            assertThatThrownBy(() -> buildFailingWith(thrown))
                .isExactlyInstanceOf(IllegalStateException.class)
                .hasMessage("Cannot construct the process class " + ConstructionFailingProcess.class.getName())
                .cause().isSameAs(thrown);
        }
    }

    private static void buildFailingWith(Throwable thrown) {
        definition(ConstructionFailingProcess.class.getName()).build(Map.of("failure", thrown));
    }
}
