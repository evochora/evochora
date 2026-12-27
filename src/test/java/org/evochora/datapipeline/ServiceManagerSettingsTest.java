package org.evochora.datapipeline;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.evochora.datapipeline.api.resources.IResourceInitializer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that the {@link ServiceManager} takes no setting of the block {@code pipeline} for granted, rejects a
 * setting it does not know in the block and in {@code startup} and a service the startup sequence
 * names twice, and reads every entry of the blocks {@code resources} and {@code services} with every
 * key an entry has, required and unknown.
 */
@Tag("unit")
class ServiceManagerSettingsTest {

    private static final Config COMPLETE = ConfigFactory.parseString("""
        startup {
            auto-start = true
            sequence = ["any-service-name"]
            excluded-resources = []
        }
        resources {
            any-resource-name {
                class-name = "org.evochora.datapipeline.api.resources.RecordingResource"
                settings { size = 3 }
                init { class-name = "an.Initializer", settings {} }
            }
        }
        services {
            any-service-name {
                class-name = "a.Service"
                settings { interval = 5 }
                resources { input = "queue-in:any-resource-name", gone = null }
            }
        }
        """);

    /** An initializer that fails when it runs. */
    public static class FailingInitializer implements IResourceInitializer {
        @Override
        public void initialize(Config settings) {
            throw new IllegalStateException("test-induced initializer failure");
        }
    }

    @Test
    void anEmptySequenceAndEmptyBlocksAreValid() {
        ServiceManager manager = new ServiceManager(ConfigFactory.parseString("""
            startup { auto-start = false, sequence = [], excluded-resources = [] }
            resources {}
            services {}
            """));

        assertThat(manager.getAllServiceStatus()).isEmpty();
    }

    @Test
    void aResourceEntryWithoutInitHasNoInitializer() {
        Config failing = ConfigFactory.parseString("""
            startup.sequence = []
            resources.any-resource-name.init.class-name = "%s"
            """.formatted(FailingInitializer.class.getName())).withFallback(COMPLETE.withoutPath("services.any-service-name"));

        assertThatThrownBy(() -> new ServiceManager(failing)).isInstanceOf(PipelineStartException.class)
            .hasMessage("Resource 'any-resource-name': initializer: test-induced initializer failure");
        assertThatCode(() -> new ServiceManager(failing.withoutPath("resources.any-resource-name.init")))
            .doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {"startup", "startup.auto-start", "startup.sequence", "startup.excluded-resources", "resources",
        "services"})
    void aMissingSettingIsNamed(String setting) {
        assertThatThrownBy(() -> new ServiceManager(COMPLETE.withoutPath(setting)))
            .isInstanceOf(PipelineStartException.class)
            .hasMessage("Pipeline: setting '" + setting + "' is missing");
    }

    @Test
    void anUnknownSettingIsNamed() {
        assertThatThrownBy(() -> new ServiceManager(
                ConfigFactory.parseString("autoStart = true").withFallback(COMPLETE)))
            .isInstanceOf(PipelineStartException.class)
            .hasMessageStartingWith("Pipeline: unknown setting 'autoStart'. Known settings: ");
    }

    @Test
    void anUnknownSettingOfTheStartupIsNamedByItsPath() {
        assertThatThrownBy(() -> new ServiceManager(
                ConfigFactory.parseString("startup.startupSequence = []").withFallback(COMPLETE)))
            .isInstanceOf(PipelineStartException.class)
            .hasMessageStartingWith("Pipeline: unknown setting 'startup.startupSequence'. Known settings: ");
    }

    @Test
    void anExcludedResourceNamedTwiceIsNamed() {
        assertThatThrownBy(() -> new ServiceManager(ConfigFactory.parseString(
                "startup.excluded-resources = [any-resource-name, any-resource-name]").withFallback(COMPLETE)))
            .isInstanceOf(PipelineStartException.class)
            .hasMessage("Pipeline: setting 'startup.excluded-resources' names 'any-resource-name' twice");
    }

    @Test
    void anExcludedResourceWithoutAnEntryIsNamed() {
        assertThatThrownBy(() -> new ServiceManager(ConfigFactory.parseString(
                "startup.excluded-resources = [nowhere]").withFallback(COMPLETE)))
            .isInstanceOf(PipelineStartException.class)
            .hasMessage("Pipeline: setting 'startup.excluded-resources' names 'nowhere', which is no entry of 'resources'");
    }

    @Test
    void aNameOfTheSequenceThatIsNoServiceIsNamed() {
        assertThatThrownBy(() -> new ServiceManager(ConfigFactory.parseString(
                "startup.sequence = [any-service-name, missing]").withFallback(COMPLETE)))
            .isInstanceOf(PipelineStartException.class)
            .hasMessage("Pipeline: setting 'startup.sequence' names 'missing', which is no entry of 'services'");
    }

    @Test
    void aServiceTheSequenceNamesTwiceIsNamed() {
        assertThatThrownBy(() -> new ServiceManager(ConfigFactory.parseString(
                "startup.sequence = [consumer, producer, consumer]").withFallback(COMPLETE)))
            .isInstanceOf(PipelineStartException.class)
            .hasMessage("Pipeline: setting 'startup.sequence' names 'consumer' twice");
    }

    @ParameterizedTest
    @ValueSource(strings = {"class-name", "settings", "init.class-name", "init.settings"})
    void aMissingSettingOfAResourceEntryIsNamedWithTheResource(String setting) {
        assertThatThrownBy(() -> new ServiceManager(
                COMPLETE.withoutPath("resources.any-resource-name." + setting)))
            .isInstanceOf(PipelineStartException.class)
            .hasMessage("Resource 'any-resource-name': setting '" + setting + "' is missing");
    }

    @ParameterizedTest
    @ValueSource(strings = {"capacity", "init.capacity"})
    void anUnknownSettingOfAResourceEntryIsNamedWithTheResource(String setting) {
        assertThatThrownBy(() -> new ServiceManager(ConfigFactory.parseString(
                "resources.any-resource-name." + setting + " = 1").withFallback(COMPLETE)))
            .isInstanceOf(PipelineStartException.class)
            .hasMessageStartingWith("Resource 'any-resource-name': unknown setting '" + setting + "'. Known settings: ");
    }

    @ParameterizedTest
    @ValueSource(strings = {"class-name", "settings", "resources"})
    void aMissingSettingOfAServiceEntryIsNamedWithTheService(String setting) {
        assertThatThrownBy(() -> new ServiceManager(
                COMPLETE.withoutPath("services.any-service-name." + setting)))
            .isInstanceOf(PipelineStartException.class)
            .hasMessage("Service 'any-service-name': setting '" + setting + "' is missing");
    }

    @Test
    void anUnknownSettingOfAServiceEntryIsNamedWithTheService() {
        assertThatThrownBy(() -> new ServiceManager(ConfigFactory.parseString(
                "services.any-service-name.init = {}").withFallback(COMPLETE)))
            .isInstanceOf(PipelineStartException.class)
            .hasMessageStartingWith("Service 'any-service-name': unknown setting 'init'. Known settings: ");
    }
}
