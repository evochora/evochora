package org.evochora.datapipeline;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;

import org.evochora.datapipeline.api.resources.ResourceDefinition;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link ServiceManagerOptions} reads every option of the block {@code pipeline}, takes
 * none for granted, rejects an option it does not know in the block and in {@code startup} and a
 * service the startup sequence names twice, and reads every entry of the blocks {@code resources}
 * and {@code services} with every key an entry has, required and unknown.
 */
@Tag("unit")
class ServiceManagerOptionsTest {

    private static final Config COMPLETE = ConfigFactory.parseString("""
        startup {
            auto-start = true
            sequence = ["consumer", "producer"]
            excluded-resources = []
        }
        resources {
            any-resource-name {
                className = "a.Resource"
                options { size = 3 }
                init { className = "an.Initializer", options { directory = "any" } }
            }
        }
        services {
            any-service-name {
                className = "a.Service"
                options { interval = 5 }
                resources { input = "queue-in:any-resource-name", gone = null }
            }
        }
        """);

    @Test
    void readsEveryOption() {
        ServiceManagerOptions options = ServiceManagerOptions.fromConfig(COMPLETE);

        assertThat(options.autoStart()).isTrue();
        assertThat(options.startupSequence()).containsExactly("consumer", "producer");
        assertThat(options.excludedResources()).isEmpty();

        assertThat(options.resources()).hasSize(1);
        ResourceDefinition resource = options.resources().get(0);
        assertThat(resource.name()).isEqualTo("any-resource-name");
        assertThat(resource.className()).isEqualTo("a.Resource");
        assertThat(resource.options().getInt("size")).isEqualTo(3);
        assertThat(resource.initializer()).hasValueSatisfying(initializer -> {
            assertThat(initializer.className()).isEqualTo("an.Initializer");
            assertThat(initializer.options().getString("directory")).isEqualTo("any");
        });

        assertThat(options.services()).hasSize(1);
        ServiceManagerOptions.ServiceEntry service = options.services().get(0);
        assertThat(service.name()).isEqualTo("any-service-name");
        assertThat(service.className()).isEqualTo("a.Service");
        assertThat(service.options().getInt("interval")).isEqualTo(5);
        assertThat(service.bindings()).as("a binding set to null is not bound")
            .isEqualTo(Map.of("input", "queue-in:any-resource-name"));
    }

    @Test
    void anEmptySequenceAndEmptyBlocksAreValid() {
        ServiceManagerOptions options = ServiceManagerOptions.fromConfig(ConfigFactory.parseString("""
            startup { auto-start = false, sequence = [], excluded-resources = [] }
            resources {}
            services {}
            """));

        assertThat(options.autoStart()).isFalse();
        assertThat(options.startupSequence()).isEmpty();
        assertThat(options.resources()).isEmpty();
        assertThat(options.services()).isEmpty();
    }

    @Test
    void anEntrySetToNullIsNotThere() {
        ServiceManagerOptions options = ServiceManagerOptions.fromConfig(ConfigFactory.parseString("""
            resources.any-resource-name = null
            services.any-service-name = null
            """).withFallback(COMPLETE));

        assertThat(options.resources()).isEmpty();
        assertThat(options.services()).isEmpty();
    }

    @Test
    void aResourceEntryWithoutInitHasNoInitializer() {
        ServiceManagerOptions options = ServiceManagerOptions.fromConfig(
            COMPLETE.withoutPath("resources.any-resource-name.init"));

        assertThat(options.resources().get(0).initializer()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"startup", "startup.auto-start", "startup.sequence", "startup.excluded-resources", "resources",
        "services"})
    void aMissingOptionIsNamed(String option) {
        assertThatThrownBy(() -> ServiceManagerOptions.fromConfig(COMPLETE.withoutPath(option)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Pipeline: setting '" + option + "' is missing");
    }

    @Test
    void anUnknownOptionIsNamed() {
        assertThatThrownBy(() -> ServiceManagerOptions.fromConfig(
                ConfigFactory.parseString("autoStart = true").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("Pipeline: unknown setting 'autoStart' (");
    }

    @Test
    void anUnknownOptionOfTheStartupIsNamedByItsPath() {
        assertThatThrownBy(() -> ServiceManagerOptions.fromConfig(
                ConfigFactory.parseString("startup.startupSequence = []").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("Pipeline: unknown setting 'startup.startupSequence' (");
    }

    @Test
    void readsTheResourcesThatAreNotBuilt() {
        ServiceManagerOptions options = ServiceManagerOptions.fromConfig(ConfigFactory.parseString(
            "startup.excluded-resources = [any-resource-name]").withFallback(COMPLETE));

        assertThat(options.excludedResources()).containsExactly("any-resource-name");
        assertThat(options.resources()).as("an excluded resource stays defined").hasSize(1);
    }

    @Test
    void anExcludedResourceNamedTwiceIsNamed() {
        assertThatThrownBy(() -> ServiceManagerOptions.fromConfig(ConfigFactory.parseString(
                "startup.excluded-resources = [any-resource-name, any-resource-name]").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Pipeline: setting 'startup.excluded-resources' names 'any-resource-name' twice");
    }

    @Test
    void anExcludedResourceWithoutAnEntryIsNamed() {
        assertThatThrownBy(() -> ServiceManagerOptions.fromConfig(ConfigFactory.parseString(
                "startup.excluded-resources = [nowhere]").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Pipeline: setting 'startup.excluded-resources' names 'nowhere', which is no entry of 'resources'");
    }

    @Test
    void aServiceTheSequenceNamesTwiceIsNamed() {
        assertThatThrownBy(() -> ServiceManagerOptions.fromConfig(ConfigFactory.parseString(
                "startup.sequence = [consumer, producer, consumer]").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Pipeline: setting 'startup.sequence' names 'consumer' twice");
    }

    @ParameterizedTest
    @ValueSource(strings = {"className", "options", "init.className", "init.options"})
    void aMissingSettingOfAResourceEntryIsNamedWithTheResource(String setting) {
        assertThatThrownBy(() -> ServiceManagerOptions.fromConfig(
                COMPLETE.withoutPath("resources.any-resource-name." + setting)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Pipeline, resource 'any-resource-name': setting '" + setting + "' is missing");
    }

    @ParameterizedTest
    @ValueSource(strings = {"capacity", "init.capacity"})
    void anUnknownSettingOfAResourceEntryIsNamedWithTheResource(String setting) {
        assertThatThrownBy(() -> ServiceManagerOptions.fromConfig(ConfigFactory.parseString(
                "resources.any-resource-name." + setting + " = 1").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("Pipeline, resource 'any-resource-name': unknown setting '" + setting + "' (");
    }

    @ParameterizedTest
    @ValueSource(strings = {"className", "options", "resources"})
    void aMissingSettingOfAServiceEntryIsNamedWithTheService(String setting) {
        assertThatThrownBy(() -> ServiceManagerOptions.fromConfig(
                COMPLETE.withoutPath("services.any-service-name." + setting)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Pipeline, service 'any-service-name': setting '" + setting + "' is missing");
    }

    @Test
    void anUnknownSettingOfAServiceEntryIsNamedWithTheService() {
        assertThatThrownBy(() -> ServiceManagerOptions.fromConfig(ConfigFactory.parseString(
                "services.any-service-name.init = {}").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("Pipeline, service 'any-service-name': unknown setting 'init' (");
    }
}
