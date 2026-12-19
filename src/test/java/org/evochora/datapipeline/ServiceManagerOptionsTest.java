package org.evochora.datapipeline;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link ServiceManagerOptions} reads every option of the block {@code pipeline}, takes
 * none for granted, rejects an option it does not know in the block and in {@code startup}, and
 * takes the blocks {@code resources} and {@code services} as they stand.
 */
@Tag("unit")
class ServiceManagerOptionsTest {

    private static final Config COMPLETE = ConfigFactory.parseString("""
        startup {
            auto-start = true
            sequence = ["consumer", "producer"]
        }
        resources {
            any-resource-name { className = "a.Resource" }
        }
        services {
            any-service-name { className = "a.Service" }
        }
        """);

    @Test
    void readsEveryOption() {
        ServiceManagerOptions options = ServiceManagerOptions.fromConfig(COMPLETE);

        assertThat(options.autoStart()).isTrue();
        assertThat(options.startupSequence()).containsExactly("consumer", "producer");
        assertThat(options.resources().root().keySet()).containsExactly("any-resource-name");
        assertThat(options.resources().getString("any-resource-name.className")).isEqualTo("a.Resource");
        assertThat(options.services().root().keySet()).containsExactly("any-service-name");
        assertThat(options.services().getString("any-service-name.className")).isEqualTo("a.Service");
    }

    @Test
    void anEmptySequenceAndEmptyBlocksAreValid() {
        ServiceManagerOptions options = ServiceManagerOptions.fromConfig(ConfigFactory.parseString("""
            startup { auto-start = false, sequence = [] }
            resources {}
            services {}
            """));

        assertThat(options.autoStart()).isFalse();
        assertThat(options.startupSequence()).isEmpty();
        assertThat(options.resources().isEmpty()).isTrue();
        assertThat(options.services().isEmpty()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"startup", "startup.auto-start", "startup.sequence", "resources", "services"})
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
}
