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

import io.javalin.config.RoutesConfig;

/**
 * Tests that {@link ControllerDefinition} builds a controller with what the server hands its
 * controllers and with its settings, and how a class that cannot be used and a constructor that fails
 * are reported.
 */
@Tag("unit")
class ControllerDefinitionTest {

    /** A controller that keeps what it was built with. */
    public static class RecordingController implements IController {
        final ControllerDependencies dependencies;
        final Config settings;

        public RecordingController(ControllerDependencies dependencies, Config settings) {
            this.dependencies = dependencies;
            this.settings = settings;
        }

        @Override
        public void registerRoutes(RoutesConfig routes, String basePath) {
            throw new UnsupportedOperationException("the definition does not register routes");
        }
    }

    /** A controller whose construction fails with the {@link Throwable} among its dependencies. */
    public static class ConstructionFailingController extends RecordingController {
        public ConstructionFailingController(ControllerDependencies dependencies, Config settings) throws Throwable {
            super(dependencies, settings);
            throw dependencies.get(Throwable.class);
        }
    }

    /** A controller without the constructor {@code (ControllerDependencies, Config)}. */
    public static class ControllerWithoutConstructor extends RecordingController {
        public ControllerWithoutConstructor() {
            super(new ControllerDependencies(Map.of()), ConfigFactory.empty());
        }
    }

    private static ControllerDefinition definition(String className) {
        ConfigReader reader = ConfigReader.namedWithoutKeyCheck("Server", ConfigFactory.parseString("""
            controllers.runs { class-name = "%s", path = "/api/runs", settings { size = 3 } }
            """.formatted(className)));
        return new ControllerDefinition("runs", ControllerDefinition.Settings.readAll(reader, "controllers").get("runs"));
    }

    @Test
    void givesItsNameItsPathAndItsClass() {
        ControllerDefinition definition = definition(RecordingController.class.getName());

        assertThat(definition.name()).isEqualTo("runs");
        assertThat(definition.path()).isEqualTo("/api/runs");
        assertThat(definition.type()).isEqualTo(RecordingController.class);
    }

    @Test
    void buildsTheControllerWithTheDependenciesAndItsSettings() {
        ControllerDependencies dependencies = new ControllerDependencies(Map.of());

        IController controller = definition(RecordingController.class.getName()).build(dependencies);

        assertThat(controller).isInstanceOfSatisfying(RecordingController.class, built -> {
            assertThat(built.dependencies).isSameAs(dependencies);
            assertThat(built.settings.getInt("size")).isEqualTo(3);
        });
    }

    @Test
    void aClassThatCannotBeUsedIsAFaultOfTheClassName() {
        assertClassNameRejected("org.example.Missing",
            "controller 'runs': setting 'class-name' names 'org.example.Missing', which is not found");
        assertClassNameRejected("java.lang.String",
            "controller 'runs': setting 'class-name' names 'java.lang.String', which does not implement "
                + IController.class.getName());
    }

    private static void assertClassNameRejected(String className, String message) {
        ControllerDefinition definition = definition(className);
        assertThatThrownBy(definition::type)
            .isInstanceOfSatisfying(ProcessStartException.class, e -> assertThat(e.namesEntry()).isTrue())
            .hasMessage(message);
        assertThatThrownBy(() -> definition.build(new ControllerDependencies(Map.of())))
            .isInstanceOfSatisfying(ProcessStartException.class, e -> assertThat(e.namesEntry()).isTrue())
            .hasMessage(message);
    }

    @Test
    void aClassWithoutTheConstructorOfAControllerIsADefectOfTheClassAndNoFaultOfTheEntry() {
        assertThatThrownBy(() -> definition(ControllerWithoutConstructor.class.getName())
                .build(new ControllerDependencies(Map.of())))
            .isExactlyInstanceOf(IllegalStateException.class)
            .hasMessage("Cannot construct the controller class " + ControllerWithoutConstructor.class.getName())
            .hasCauseInstanceOf(NoSuchMethodException.class);
    }

    @Test
    void aFaultOfTheSettingsTheConstructorReadsIsAKnownCauseThatDoesNotNameTheController() {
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
                .hasMessage("Cannot construct the controller class " + ConstructionFailingController.class.getName())
                .cause().isSameAs(thrown);
        }
    }

    private static void buildFailingWith(Throwable thrown) {
        definition(ConstructionFailingController.class.getName())
            .build(new ControllerDependencies(Map.of(Throwable.class, thrown)));
    }
}
