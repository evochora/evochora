package org.evochora.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.stream.Stream;

import org.evochora.runtime.isa.Instruction;
import org.evochora.runtime.model.Environment;
import org.evochora.runtime.model.Molecule;
import org.evochora.runtime.model.Organism;
import org.evochora.runtime.thermodynamics.ThermodynamicPolicyManager;
import org.evochora.test.utils.EnvironmentTestUtils;
import org.evochora.test.utils.SimulationTestUtils;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that a {@link Simulation} and its organisms work with every setting of the block
 * {@code organism}, and that settings it cannot use are rejected with a message that names the setting.
 */
@Tag("unit")
class SimulationSettingsTest {

    private static Environment environment;
    private static ThermodynamicPolicyManager policyManager;

    @BeforeAll
    static void init() {
        Instruction.init();
        environment = EnvironmentTestUtils.createEnvironment(new int[]{32, 32}, true);
        policyManager = SimulationTestUtils.createSimulation(environment).getPolicyManager();
    }

    private static Simulation with(String changed) {
        return simulation(ConfigFactory.parseString(changed).withFallback(SimulationTestUtils.organismConfig()));
    }

    private static Simulation simulation(Config organism) {
        return new Simulation(environment, policyManager, organism, 1);
    }

    @Test
    void readsEverySetting() {
        Simulation simulation = with("""
            max-energy = 20, max-entropy = 30, max-skips = 40, error-penalty = -50, genome-exclude = [DATA, "CODE:7"]
            """);

        assertThat(simulation.getMaxEnergy()).isEqualTo(20);
        assertThat(simulation.getMaxEntropy()).isEqualTo(30);
        assertThat(simulation.getMaxSkips()).isEqualTo(40);
        assertThat(simulation.errorPenalty).isEqualTo(-50);
        assertThat(simulation.getGenomeRule().excludes(new Molecule(org.evochora.runtime.Config.TYPE_DATA, 1).toInt())).isTrue();
        assertThat(simulation.getGenomeRule().excludes(new Molecule(org.evochora.runtime.Config.TYPE_CODE, 7).toInt())).isTrue();
        assertThat(simulation.getGenomeRule().excludes(new Molecule(org.evochora.runtime.Config.TYPE_CODE, 8).toInt())).isFalse();
    }

    @Test
    void anOrganismTakesItsLimitsFromTheSimulation() {
        Organism organism = Organism.create(with("max-energy = 20, max-entropy = 30"), new int[]{0, 0}, 100);

        assertThat(organism.getMaxEnergy()).isEqualTo(20);
        assertThat(organism.getMaxEntropy()).isEqualTo(30);
        assertThat(organism.getEr()).isEqualTo(20);
    }

    @ParameterizedTest
    @ValueSource(strings = {"max-energy", "max-entropy", "max-skips", "error-penalty", "genome-exclude"})
    void aMissingSettingIsNamed(String setting) {
        assertThatThrownBy(() -> simulation(SimulationTestUtils.organismConfig().withoutPath(setting)))
            .isExactlyInstanceOf(InvalidConfigurationException.class)
            .hasMessage("organism: setting '" + setting + "' is missing");
    }

    @ParameterizedTest
    @ValueSource(strings = {"max-energy = 1", "max-energy = 524287", "max-entropy = 0", "max-entropy = 524287", "max-skips = 0",
        "max-skips = 2147483647", "error-penalty = -524288", "error-penalty = 524287", "genome-exclude = []",
        "genome-exclude = [\"DATA:-524288\", \"DATA:524287\"]"})
    void aValueAtItsBoundIsAccepted(String changed) {
        assertThat(with(changed)).isNotNull();
    }

    /** Each case changes the complete block into one that cannot be used. */
    static Stream<Arguments> unusableSettings() {
        return Stream.of(
            Arguments.of("unknown = 1", "organism: unknown setting 'unknown'. "
                + "Known settings: error-penalty, genome-exclude, max-energy, max-entropy, max-skips"),
            Arguments.of("max-energy = 0", "organism: setting 'max-energy' must be at least 1, but was 0"),
            Arguments.of("max-energy = 524288", "organism: setting 'max-energy' must be at most 524287, but was 524288"),
            Arguments.of("max-entropy = -1", "organism: setting 'max-entropy' must be at least 0, but was -1"),
            Arguments.of("max-entropy = 524288", "organism: setting 'max-entropy' must be at most 524287, but was 524288"),
            Arguments.of("max-skips = -1", "organism: setting 'max-skips' must be at least 0, but was -1"),
            Arguments.of("error-penalty = -524289",
                "organism: setting 'error-penalty' must be at least -524288, but was -524289"),
            Arguments.of("error-penalty = 524288",
                "organism: setting 'error-penalty' must be at most 524287, but was 524288"),
            Arguments.of(excluded("FOOD"), "organism: setting 'genome-exclude' names 'FOOD', which is no molecule type"),
            Arguments.of(excluded("STRUKTUR:10"),
                "organism: setting 'genome-exclude' names 'STRUKTUR:10', whose type is no molecule type"),
            Arguments.of(excluded("STRUCTURE:abc"),
                "organism: setting 'genome-exclude' names 'STRUCTURE:abc', whose value is no integer"),
            Arguments.of(excluded("STRUCTURE:10:2"),
                "organism: setting 'genome-exclude' names 'STRUCTURE:10:2', which is not of the form TYPE:VALUE"),
            Arguments.of(excluded("STRUCTURE:1048586"), "organism: setting 'genome-exclude' names 'STRUCTURE:1048586', "
                + "whose value is not between -524288 and 524287"));
    }

    private static String excluded(String entry) {
        return "genome-exclude = [STATE, \"" + entry + "\"]";
    }

    @ParameterizedTest
    @MethodSource("unusableSettings")
    void settingsThatCannotBeUsedAreRejected(String changed, String message) {
        assertThatThrownBy(() -> with(changed)).isExactlyInstanceOf(InvalidConfigurationException.class).hasMessage(message);
    }
}
