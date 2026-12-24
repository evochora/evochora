package org.evochora.datapipeline;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import org.evochora.datapipeline.api.resources.IResourceInitializer;
import org.evochora.datapipeline.api.resources.RecordingResource;
import org.evochora.datapipeline.api.resources.ResourceDefinition;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link ServiceManagerSettings} reads every setting of the block {@code pipeline},
 * takes none for granted, rejects a setting it does not know in the block and in {@code startup}
 * and a service the startup sequence names twice, and reads every entry of the blocks
 * {@code resources} and {@code services} with every key an entry has, required and unknown.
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
                init { class-name = "org.evochora.datapipeline.ServiceManagerSettingsTest$RecordingInitializer", settings { directory = "any" } }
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

    /**
     * An initializer that records the setting {@code directory} it ran with. It runs once in the
     * process, for the one test that builds a resource with it.
     */
    public static class RecordingInitializer implements IResourceInitializer {
        static final List<String> directories = new CopyOnWriteArrayList<>();

        @Override
        public void initialize(Config settings) {
            directories.add(settings.getString("directory"));
        }
    }

    /** Builds the resource {@code any-resource-name} from the settings read, which shows what they hold. */
    private static RecordingResource build(ServiceManagerSettings settings) {
        return new ResourceDefinition("any-resource-name", settings.resources().get("any-resource-name"))
            .build(RecordingResource.class);
    }

    @Test
    void readsEverySetting() {
        ServiceManagerSettings settings = ServiceManagerSettings.fromConfig(COMPLETE);

        assertThat(settings.autoStart()).isTrue();
        assertThat(settings.startupSequence()).containsExactly("any-service-name");
        assertThat(settings.excludedResources()).isEmpty();

        assertThat(settings.resources()).containsOnlyKeys("any-resource-name");
        assertThat(build(settings).settings().getInt("size")).isEqualTo(3);
        assertThat(RecordingInitializer.directories).containsExactly("any");

        assertThat(settings.services()).hasSize(1);
        ServiceManagerSettings.ServiceEntry service = settings.services().get(0);
        assertThat(service.name()).isEqualTo("any-service-name");
        assertThat(service.className().name()).isEqualTo("a.Service");
        assertThat(service.settings().getInt("interval")).isEqualTo(5);
        assertThat(service.bindings()).as("a binding set to null is not bound")
            .isEqualTo(Map.of("input", "queue-in:any-resource-name"));
    }

    @Test
    void anEmptySequenceAndEmptyBlocksAreValid() {
        ServiceManagerSettings settings = ServiceManagerSettings.fromConfig(ConfigFactory.parseString("""
            startup { auto-start = false, sequence = [], excluded-resources = [] }
            resources {}
            services {}
            """));

        assertThat(settings.autoStart()).isFalse();
        assertThat(settings.startupSequence()).isEmpty();
        assertThat(settings.resources()).isEmpty();
        assertThat(settings.services()).isEmpty();
    }

    @Test
    void anEntrySetToNullIsNotThere() {
        ServiceManagerSettings settings = ServiceManagerSettings.fromConfig(ConfigFactory.parseString("""
            startup.sequence = []
            resources.any-resource-name = null
            services.any-service-name = null
            """).withFallback(COMPLETE));

        assertThat(settings.resources()).isEmpty();
        assertThat(settings.services()).isEmpty();
    }

    @Test
    void aResourceEntryWithoutInitHasNoInitializer() {
        Config failing = ConfigFactory.parseString("resources.any-resource-name.init.class-name = \""
            + FailingInitializer.class.getName() + "\"").withFallback(COMPLETE);
        ServiceManagerSettings settings = ServiceManagerSettings.fromConfig(
            failing.withoutPath("resources.any-resource-name.init"));

        assertThatThrownBy(() -> build(ServiceManagerSettings.fromConfig(failing)))
            .hasMessage("Resource 'any-resource-name': initializer: test-induced initializer failure");
        assertThat(build(settings).getResourceName()).as("built, so no initializer ran").isEqualTo("any-resource-name");
    }

    @ParameterizedTest
    @ValueSource(strings = {"startup", "startup.auto-start", "startup.sequence", "startup.excluded-resources", "resources",
        "services"})
    void aMissingSettingIsNamed(String setting) {
        assertThatThrownBy(() -> ServiceManagerSettings.fromConfig(COMPLETE.withoutPath(setting)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Pipeline: setting '" + setting + "' is missing");
    }

    @Test
    void anUnknownSettingIsNamed() {
        assertThatThrownBy(() -> ServiceManagerSettings.fromConfig(
                ConfigFactory.parseString("autoStart = true").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("Pipeline: unknown setting 'autoStart'. Known settings: ");
    }

    @Test
    void anUnknownSettingOfTheStartupIsNamedByItsPath() {
        assertThatThrownBy(() -> ServiceManagerSettings.fromConfig(
                ConfigFactory.parseString("startup.startupSequence = []").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("Pipeline: unknown setting 'startup.startupSequence'. Known settings: ");
    }

    @Test
    void readsTheResourcesThatAreNotBuilt() {
        ServiceManagerSettings settings = ServiceManagerSettings.fromConfig(ConfigFactory.parseString(
            "startup.excluded-resources = [any-resource-name]").withFallback(COMPLETE));

        assertThat(settings.excludedResources()).containsExactly("any-resource-name");
        assertThat(settings.resources()).as("an excluded resource stays defined").hasSize(1);
    }

    @Test
    void anExcludedResourceNamedTwiceIsNamed() {
        assertThatThrownBy(() -> ServiceManagerSettings.fromConfig(ConfigFactory.parseString(
                "startup.excluded-resources = [any-resource-name, any-resource-name]").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Pipeline: setting 'startup.excluded-resources' names 'any-resource-name' twice");
    }

    @Test
    void anExcludedResourceWithoutAnEntryIsNamed() {
        assertThatThrownBy(() -> ServiceManagerSettings.fromConfig(ConfigFactory.parseString(
                "startup.excluded-resources = [nowhere]").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Pipeline: setting 'startup.excluded-resources' names 'nowhere', which is no entry of 'resources'");
    }

    @Test
    void aNameOfTheSequenceThatIsNoServiceIsNamed() {
        assertThatThrownBy(() -> ServiceManagerSettings.fromConfig(ConfigFactory.parseString(
                "startup.sequence = [any-service-name, missing]").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Pipeline: setting 'startup.sequence' names 'missing', which is no entry of 'services'");
    }

    @Test
    void aServiceTheSequenceNamesTwiceIsNamed() {
        assertThatThrownBy(() -> ServiceManagerSettings.fromConfig(ConfigFactory.parseString(
                "startup.sequence = [consumer, producer, consumer]").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Pipeline: setting 'startup.sequence' names 'consumer' twice");
    }

    @ParameterizedTest
    @ValueSource(strings = {"class-name", "settings", "init.class-name", "init.settings"})
    void aMissingSettingOfAResourceEntryIsNamedWithTheResource(String setting) {
        assertThatThrownBy(() -> ServiceManagerSettings.fromConfig(
                COMPLETE.withoutPath("resources.any-resource-name." + setting)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Resource 'any-resource-name': setting '" + setting + "' is missing");
    }

    @ParameterizedTest
    @ValueSource(strings = {"capacity", "init.capacity"})
    void anUnknownSettingOfAResourceEntryIsNamedWithTheResource(String setting) {
        assertThatThrownBy(() -> ServiceManagerSettings.fromConfig(ConfigFactory.parseString(
                "resources.any-resource-name." + setting + " = 1").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("Resource 'any-resource-name': unknown setting '" + setting + "'. Known settings: ");
    }

    @ParameterizedTest
    @ValueSource(strings = {"class-name", "settings", "resources"})
    void aMissingSettingOfAServiceEntryIsNamedWithTheService(String setting) {
        assertThatThrownBy(() -> ServiceManagerSettings.fromConfig(
                COMPLETE.withoutPath("services.any-service-name." + setting)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Service 'any-service-name': setting '" + setting + "' is missing");
    }

    @Test
    void anUnknownSettingOfAServiceEntryIsNamedWithTheService() {
        assertThatThrownBy(() -> ServiceManagerSettings.fromConfig(ConfigFactory.parseString(
                "services.any-service-name.init = {}").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("Service 'any-service-name': unknown setting 'init'. Known settings: ");
    }
}
