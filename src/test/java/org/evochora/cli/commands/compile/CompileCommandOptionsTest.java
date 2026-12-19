package org.evochora.cli.commands.compile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link CompileCommandOptions} reads the environment of the command {@code compile},
 * takes none of its settings for granted, rejects a setting it does not know, and checks the shape
 * and the topology.
 */
@Tag("unit")
class CompileCommandOptionsTest {

    private static final String OWNER = "Command 'compile'";

    private static final Config COMPLETE = ConfigFactory.parseString("""
        environment { shape = [64, 32], topology = "BOUND" }
        """);

    @Test
    void readsTheEnvironment() {
        CompileCommandOptions options = CompileCommandOptions.fromConfig(OWNER, COMPLETE);

        assertThat(options.environment().getWorldShape()).containsExactly(64, 32);
        assertThat(options.environment().isToroidal()).isFalse();
    }

    @Test
    void readsTheTopologyInAnyCase() {
        CompileCommandOptions options = CompileCommandOptions.fromConfig(OWNER,
            ConfigFactory.parseString("environment.topology = torus").withFallback(COMPLETE));

        assertThat(options.environment().isToroidal()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"environment", "environment.shape", "environment.topology"})
    void aMissingSettingIsNamed(String setting) {
        assertThatThrownBy(() -> CompileCommandOptions.fromConfig(OWNER, COMPLETE.withoutPath(setting)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage(OWNER + ": setting '" + setting + "' is missing");
    }

    @Test
    void anUnknownSettingIsNamedByItsPath() {
        assertThatThrownBy(() -> CompileCommandOptions.fromConfig(OWNER,
                ConfigFactory.parseString("environment.size = 3").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith(OWNER + ": unknown setting 'environment.size' (");
        assertThatThrownBy(() -> CompileCommandOptions.fromConfig(OWNER,
                ConfigFactory.parseString("resources {}").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith(OWNER + ": unknown setting 'resources' (");
    }

    @ParameterizedTest
    @ValueSource(strings = {"[]", "[64, 0]", "[-32, 32]"})
    void aShapeWithoutCellsIsRejected(String shape) {
        assertThatThrownBy(() -> CompileCommandOptions.fromConfig(OWNER,
                ConfigFactory.parseString("environment.shape = " + shape).withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith(OWNER + ": setting 'environment.shape' must name at least one dimension");
    }

    @Test
    void aTopologyThatIsNoneIsRejected() {
        assertThatThrownBy(() -> CompileCommandOptions.fromConfig(OWNER,
                ConfigFactory.parseString("environment.topology = ring").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage(OWNER + ": setting 'environment.topology': 'ring' is no topology; torus or bound");
    }
}
