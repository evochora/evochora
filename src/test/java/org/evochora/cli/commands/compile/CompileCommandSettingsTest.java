package org.evochora.cli.commands.compile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link CompileCommandSettings} reads the environment of the command {@code compile},
 * takes none of its settings for granted, rejects a setting it does not know, and checks the shape
 * and the topology.
 */
@Tag("unit")
class CompileCommandSettingsTest {

    private static final String OWNER = "Command 'compile'";

    private static final Config COMPLETE = ConfigFactory.parseString("""
        environment { shape = [64, 32], topology = "BOUND" }
        """);

    @Test
    void readsTheEnvironment() {
        CompileCommandSettings settings = CompileCommandSettings.fromConfig(OWNER, COMPLETE);

        assertThat(settings.environment().getWorldShape()).containsExactly(64, 32);
        assertThat(settings.environment().isToroidal()).isFalse();
    }

    @Test
    void readsTheTopologyInAnyCase() {
        CompileCommandSettings settings = CompileCommandSettings.fromConfig(OWNER,
            ConfigFactory.parseString("environment.topology = torus").withFallback(COMPLETE));

        assertThat(settings.environment().isToroidal()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"environment", "environment.shape", "environment.topology"})
    void aMissingSettingIsNamed(String setting) {
        assertThatThrownBy(() -> CompileCommandSettings.fromConfig(OWNER, COMPLETE.withoutPath(setting)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage(OWNER + ": setting '" + setting + "' is missing");
    }

    @Test
    void anUnknownSettingIsNamedByItsPath() {
        assertThatThrownBy(() -> CompileCommandSettings.fromConfig(OWNER,
                ConfigFactory.parseString("environment.size = 3").withFallback(COMPLETE)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith(OWNER + ": unknown setting 'environment.size'. Known settings: ");
        assertThatThrownBy(() -> CompileCommandSettings.fromConfig(OWNER,
                ConfigFactory.parseString("resources {}").withFallback(COMPLETE)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith(OWNER + ": unknown setting 'resources'. Known settings: ");
    }

    @ParameterizedTest
    @ValueSource(strings = {"[]", "[64, 0]", "[-32, 32]"})
    void aShapeWithoutCellsIsRejected(String shape) {
        assertThatThrownBy(() -> CompileCommandSettings.fromConfig(OWNER,
                ConfigFactory.parseString("environment.shape = " + shape).withFallback(COMPLETE)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith(OWNER + ": setting 'environment.shape' must name at least one dimension");
    }

    @Test
    void aTopologyThatIsNoneIsRejected() {
        assertThatThrownBy(() -> CompileCommandSettings.fromConfig(OWNER,
                ConfigFactory.parseString("environment.topology = ring").withFallback(COMPLETE)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage(OWNER + ": setting 'environment.topology' cannot be used: 'ring' is no topology; torus or bound");
    }
}
