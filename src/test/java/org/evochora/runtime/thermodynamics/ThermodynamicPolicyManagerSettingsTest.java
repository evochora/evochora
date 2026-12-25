package org.evochora.runtime.thermodynamics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.stream.Stream;

import org.evochora.runtime.isa.Instruction;
import org.evochora.runtime.isa.instructions.NopInstruction;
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
 * Tests that the {@link ThermodynamicPolicyManager} gives an instruction the policy its settings name,
 * takes no setting for granted, and rejects an override that names nothing or something twice.
 */
@Tag("unit")
class ThermodynamicPolicyManagerSettingsTest {

    private static final Config COMPLETE = ConfigFactory.parseString("""
        default { class-name = "org.evochora.runtime.thermodynamics.impl.FixedCostPolicy", settings { energy = 1, entropy = 1 } }
        overrides { instructions {}, families {} }
        """);

    @BeforeAll
    static void initInstructions() {
        Instruction.init();
    }

    @Test
    void anInstructionHasThePolicyOfItsOverrideThenThatOfItsFamilyAndOtherwiseTheDefault() {
        ThermodynamicPolicyManager withoutFamily = new ThermodynamicPolicyManager(with(instructions("some", "peek, POKE", 7)));
        assertThat(withoutFamily.getPolicy(instruction("PEEK")).baseEnergy()).isEqualTo(7);
        assertThat(withoutFamily.getPolicy(instruction("POKE")).baseEnergy()).isEqualTo(7);
        assertThat(withoutFamily.getPolicy(instruction("NOP")).baseEnergy()).isEqualTo(1);

        ThermodynamicPolicyManager withFamily = new ThermodynamicPolicyManager(
            with(instructions("some", "PEEK", 7) + families(NopInstruction.class.getName())));
        assertThat(withFamily.getPolicy(instruction("PEEK")).baseEnergy()).isEqualTo(7);
        assertThat(withFamily.getPolicy(instruction("POKE")).baseEnergy()).isEqualTo(3);
    }

    @Test
    void anEntrySetToNullIsNotThere() {
        assertThat(new ThermodynamicPolicyManager(with("overrides.instructions.some = null"))
            .getPolicy(instruction("NOP")).baseEnergy()).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"default", "overrides", "overrides.instructions", "overrides.families"})
    void aMissingSettingIsNamed(String setting) {
        assertThatThrownBy(() -> new ThermodynamicPolicyManager(COMPLETE.withoutPath(setting)))
            .isExactlyInstanceOf(InvalidConfigurationException.class)
            .hasMessage("thermodynamics: setting '" + setting + "' is missing");
    }

    /** Each case changes the complete configuration into one that cannot be used. */
    static Stream<Arguments> unusableSettings() {
        return Stream.of(
            Arguments.of("unknown = 1", "thermodynamics: unknown setting 'unknown'. Known settings: default, overrides"),
            Arguments.of("overrides.unknown = 1",
                "thermodynamics: unknown setting 'overrides.unknown'. Known settings: families, instructions"),
            Arguments.of("default.settings = null", "thermodynamics.default: setting 'settings' is missing"),
            Arguments.of("default.settings.energy = null", "thermodynamics.default: setting 'energy' is missing"),
            Arguments.of("overrides.instructions.some { instructions = [PEEK], settings {} }",
                "thermodynamics.overrides.instructions.some: setting 'class-name' is missing"),
            Arguments.of("overrides.instructions.some { class-name = a.X, settings {} }",
                "thermodynamics.overrides.instructions.some: setting 'instructions' is missing"),
            Arguments.of(instructions("some", "", 1),
                "thermodynamics.overrides.instructions.some: setting 'instructions' must name at least one instruction, but was []"),
            Arguments.of(instructions("some", "PEEK", 1) + "overrides.instructions.some.settings.energy = null",
                "thermodynamics.overrides.instructions.some: setting 'energy' is missing"),
            Arguments.of(instructions("some", "PEEK, PKOE", 1),
                "thermodynamics.overrides.instructions.some: setting 'instructions' names 'PKOE', which is no instruction"),
            Arguments.of(instructions("some", "PEEK, peek", 1),
                "thermodynamics.overrides.instructions.some: setting 'instructions' names 'PEEK' twice"),
            Arguments.of(instructions("first", "PEEK, POKE", 1) + instructions("second", "poke", 1),
                "thermodynamics.overrides.instructions.second: setting 'instructions' names 'POKE', which the entry 'first' "
                + "names as well"),
            Arguments.of(families("org.example.Missing"),
                "thermodynamics: setting 'overrides.families.\"org.example.Missing\"' names a class that is not found"),
            Arguments.of(families("java.lang.String"),
                "thermodynamics: setting 'overrides.families.\"java.lang.String\"' names a class that is no instruction"));
    }

    @ParameterizedTest
    @MethodSource("unusableSettings")
    void settingsThatCannotBeUsedAreRejected(String changed, String message) {
        assertThatThrownBy(() -> new ThermodynamicPolicyManager(with(changed)))
            .isExactlyInstanceOf(InvalidConfigurationException.class).hasMessage(message);
    }

    private static Instruction instruction(String name) {
        return new NopInstruction(null, Instruction.getInstructionIdByName(name));
    }

    private static String instructions(String entry, String names, int energy) {
        String path = "overrides.instructions.\"" + entry + "\"";
        return path + " " + policy(energy) + path + ".instructions = [" + names + "]\n";
    }

    private static String families(String className) {
        return "overrides.families.\"" + className + "\" " + policy(3);
    }

    private static String policy(int energy) {
        return "{ class-name = \"org.evochora.runtime.thermodynamics.impl.FixedCostPolicy\", settings { energy = "
            + energy + ", entropy = 1 } }\n";
    }

    private static Config with(String changed) {
        return ConfigFactory.parseString(changed).withFallback(COMPLETE);
    }
}
