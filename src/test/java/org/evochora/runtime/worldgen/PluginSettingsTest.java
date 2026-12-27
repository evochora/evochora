package org.evochora.runtime.worldgen;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiFunction;
import java.util.stream.Stream;

import org.evochora.runtime.internal.services.SeededRandomProvider;
import org.evochora.runtime.isa.Instruction;
import org.evochora.runtime.isa.RegisterBank;
import org.evochora.runtime.model.ValueBounds;
import org.evochora.runtime.spi.IRandomProvider;
import org.evochora.runtime.spi.ISimulationPlugin;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that every plugin of this package accepts its complete settings, takes no setting for granted,
 * rejects one it does not know, and accepts the bounds of a value and rejects what lies beyond them, with
 * a message that names the setting.
 */
@Tag("unit")
class PluginSettingsTest {

    private static final int MIN = ValueBounds.MIN_VALUE;
    private static final int MAX = ValueBounds.MAX_VALUE;

    private static final String INSERTION = """
        insertion-rate = 0.5
        instruction-weights { default = 1, families {} }
        args {
          register { range = [0, 7] }, location-register { range = [0, 3] }, data { range = [0, 255] }
          label-ref = "existing", vector = "unit"
        }
        """;

    /** A plugin with settings that are complete, and the paths of those it requires. */
    private enum Plugin {
        SEED(SeedEnergyCreator::new, "fraction = 0.5, energy-amount = 100, energy-amount-variance = 0.2",
            "fraction", "energy-amount", "energy-amount-variance"),
        SOLAR(SolarRadiationCreator::new, "fraction = 0.5, energy-amount = 100, safety-radius = 1",
            "fraction", "energy-amount", "safety-radius"),
        GEYSER(GeyserCreator::new, "fraction = 0.5, interval = 5, energy-amount = 100, safety-radius = 1",
            "fraction", "interval", "energy-amount", "safety-radius"),
        VAULT(EnergyVaultCreator::new, """
            fraction = 0.5, core-radius = 0, wall-thickness = 1, energy-amount = 100, structure-value = 1
            structure-owner = -1, interval = 5, safety-radius = 0
            """, "fraction", "core-radius", "wall-thickness", "energy-amount", "structure-value", "structure-owner",
            "interval", "safety-radius"),
        DECAY(DecayOnDeath::new, "replacement = \"CODE:0\"", "replacement"),
        DUPLICATION(GeneDuplicationPlugin::new, "duplication-rate = 0.5, min-nop-size = 8", "duplication-rate", "min-nop-size"),
        DELETION(GeneDeletionPlugin::new, "deletion-rate = 0.5, count-exponent = 2.0, min-label-count = 2",
            "deletion-rate", "count-exponent", "min-label-count"),
        INSTRUCTION_INSERTION(GeneInstructionInsertionPlugin::new, INSERTION,
            "insertion-rate", "instruction-weights", "instruction-weights.default", "args", "args.data.range"),
        LABEL_INSERTION(GeneLabelInsertionPlugin::new, INSERTION,
            "insertion-rate", "instruction-weights", "instruction-weights.default", "args", "args.data.range"),
        SUBSTITUTION(GeneSubstitutionPlugin::new, """
            substitution-rate = 0.5
            instruction-weights { default = 1, families {} }
            types {
              CODE { weight = 1.0, operation-flip-weight = 0.7, family-flip-weight = 0.2, variant-flip-weight = 0.1 }
              REGISTER { weight = 0.2 }, DATA { weight = 2.0, exponent = 0.9 }
              LABEL { weight = 1.0, bitflips = 1 }, LABELREF { weight = 1.0, bitflips = 1 }
            }
            operands { scalar = 2.0, vector = 1.0 }
            """, "substitution-rate", "instruction-weights", "instruction-weights.default", "types", "types.CODE.weight",
            "types.CODE.operation-flip-weight", "types.CODE.family-flip-weight", "types.CODE.variant-flip-weight",
            "types.REGISTER.weight", "types.DATA.weight", "types.DATA.exponent", "types.LABEL.weight",
            "types.LABEL.bitflips", "types.LABELREF.bitflips", "operands", "operands.scalar", "operands.vector");

        private final BiFunction<IRandomProvider, Config, ISimulationPlugin> constructor;
        private final Config complete;
        private final List<String> required;

        Plugin(BiFunction<IRandomProvider, Config, ISimulationPlugin> constructor, String complete, String... required) {
            this.constructor = constructor;
            this.complete = ConfigFactory.parseString(complete);
            this.required = List.of(required);
        }

        private ISimulationPlugin build(Config settings) {
            return constructor.apply(new SeededRandomProvider(1), settings);
        }

        private ISimulationPlugin buildWith(String changed) {
            return build(ConfigFactory.parseString(changed).withFallback(complete));
        }
    }

    @BeforeAll
    static void initInstructions() {
        Instruction.init();
    }

    @ParameterizedTest
    @EnumSource
    void completeSettingsAreAcceptedAndEachIsRequired(Plugin plugin) {
        assertThat(plugin.build(plugin.complete)).isNotNull();
        for (String setting : plugin.required) {
            assertRejected(() -> plugin.build(plugin.complete.withoutPath(setting)), "setting '" + setting + "' is missing");
        }
    }

    @ParameterizedTest
    @EnumSource
    void anUnknownSettingIsRejected(Plugin plugin) {
        assertThatThrownBy(() -> plugin.buildWith("fractoin = 1"))
            .isExactlyInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("unknown setting 'fractoin'. Known settings: ");
    }

    /** Each case is a setting with the greatest and the smallest value it may have and the values beyond. */
    private static Stream<Arguments> bounds() {
        List<Arguments> bounds = new ArrayList<>();
        for (Plugin plugin : List.of(Plugin.SEED, Plugin.SOLAR, Plugin.GEYSER, Plugin.VAULT)) {
            bounds.add(unit(plugin, "fraction"));
        }
        for (Plugin plugin : List.of(Plugin.SOLAR, Plugin.GEYSER, Plugin.VAULT)) {
            bounds.add(value(plugin, "energy-amount"));
            bounds.add(atLeast(plugin, "safety-radius", 0));
        }
        bounds.add(value(Plugin.VAULT, "structure-value"));
        bounds.add(Arguments.of(Plugin.VAULT, "structure-owner", "" + Integer.MIN_VALUE, null, "-1", "at most -1, but was 0"));
        bounds.add(atLeast(Plugin.VAULT, "core-radius", 0));
        bounds.add(atLeast(Plugin.VAULT, "wall-thickness", 1));
        bounds.add(atLeast(Plugin.VAULT, "interval", 1));
        bounds.add(atLeast(Plugin.GEYSER, "interval", 1));
        bounds.add(Arguments.of(Plugin.SEED, "energy-amount-variance", "0", "at least 0, but was -0.1", "1", null));
        bounds.add(unit(Plugin.DUPLICATION, "duplication-rate"));
        bounds.add(atLeast(Plugin.DUPLICATION, "min-nop-size", 1));
        bounds.add(unit(Plugin.DELETION, "deletion-rate"));
        bounds.add(weight(Plugin.DELETION, "count-exponent"));
        bounds.add(atLeast(Plugin.DELETION, "min-label-count", 1));
        bounds.add(unit(Plugin.INSTRUCTION_INSERTION, "insertion-rate"));
        bounds.add(unit(Plugin.LABEL_INSERTION, "insertion-rate"));
        bounds.add(unit(Plugin.SUBSTITUTION, "substitution-rate"));
        bounds.add(unit(Plugin.SUBSTITUTION, "types.DATA.exponent"));
        for (String setting : List.of("types.CODE.weight", "types.CODE.operation-flip-weight", "types.CODE.family-flip-weight",
                "types.CODE.variant-flip-weight", "types.REGISTER.weight", "types.DATA.weight", "types.LABEL.weight",
                "types.LABELREF.weight", "operands.scalar", "operands.vector")) {
            bounds.add(weight(Plugin.SUBSTITUTION, setting));
        }
        for (String setting : List.of("types.LABEL.bitflips", "types.LABELREF.bitflips")) {
            int bits = org.evochora.runtime.Config.VALUE_BITS;
            bounds.add(Arguments.of(Plugin.SUBSTITUTION, setting, "0", "at least 0, but was -1", "" + bits,
                "at most " + bits + ", but was " + (bits + 1)));
        }
        return bounds.stream();
    }

    private static Arguments unit(Plugin plugin, String setting) {
        return Arguments.of(plugin, setting, "0", "at least 0, but was -0.1", "1", "at most 1, but was 1.1");
    }

    private static Arguments weight(Plugin plugin, String setting) {
        return Arguments.of(plugin, setting, "0", "at least 0, but was -0.1", "1e6", "a finite number, but was Infinity");
    }

    private static Arguments value(Plugin plugin, String setting) {
        return Arguments.of(plugin, setting, "" + MIN, "at least " + MIN + ", but was " + (MIN - 1), "" + MAX,
            "at most " + MAX + ", but was " + (MAX + 1));
    }

    private static Arguments atLeast(Plugin plugin, String setting, int min) {
        return Arguments.of(plugin, setting, "" + min, "at least " + min + ", but was " + (min - 1), "" + (min + 1), null);
    }

    /**
     * @param below what a message says of the value below the smallest one, which it ends with; null for none
     * @param above what a message says of the value above the greatest one, which it ends with; null for none
     */
    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("bounds")
    void aValueIsAcceptedAtItsBoundsAndRejectedBeyondThem(Plugin plugin, String setting, String smallest, String below,
                                                          String greatest, String above) {
        assertThat(plugin.buildWith(setting + " = " + smallest)).isNotNull();
        assertThat(plugin.buildWith(setting + " = " + greatest)).isNotNull();
        for (String fault : Stream.of(below, above).filter(text -> text != null).toList()) {
            String beyond = fault.substring(fault.lastIndexOf(' ') + 1);
            assertRejected(() -> plugin.buildWith(setting + " = " + beyond), "setting '" + setting + "' must be " + fault);
        }
    }

    /** The energy of a seeded cell fits into a molecule at both ends of its variation. */
    @Test
    void theVariedEnergyOfASeededCellHasToFitIntoAMolecule() {
        assertThat(Plugin.SEED.buildWith("energy-amount = " + MIN + ", energy-amount-variance = 0")).isNotNull();
        assertThat(Plugin.SEED.buildWith("energy-amount = " + MAX + ", energy-amount-variance = 0")).isNotNull();
        for (int amount : new int[]{MIN, MAX}) {
            assertRejected(() -> Plugin.SEED.buildWith("energy-amount = " + amount + ", energy-amount-variance = 0.1"),
                "setting 'energy-amount-variance' must keep energy-amount " + amount + " between " + MIN + " and "
                    + MAX + ", but was 0.1");
        }
        assertRejected(() -> Plugin.SEED.buildWith("energy-amount = " + (MIN - 1)),
            "setting 'energy-amount' must be at least " + MIN + ", but was " + (MIN - 1));
        assertRejected(() -> Plugin.SEED.buildWith("energy-amount = " + (MAX + 1)),
            "setting 'energy-amount' must be at most " + MAX + ", but was " + (MAX + 1));
    }

    @Test
    void aReplacementThatNamesNoMoleculeIsRejected() {
        assertRejected(() -> Plugin.DECAY.buildWith("replacement = \"CODE\""),
            "setting 'replacement' names 'CODE', which is not of the form TYPE:VALUE");
        assertRejected(() -> Plugin.DECAY.buildWith("replacement = \"NOTHING:1\""),
            "setting 'replacement' names 'NOTHING:1', whose type is no molecule type");
    }

    /** Each argument may be left out, and all of them. */
    @ParameterizedTest
    @EnumSource(names = {"INSTRUCTION_INSERTION", "LABEL_INSERTION"})
    void anArgumentMayBeLeftOut(Plugin plugin) {
        for (String setting : List.of("register", "location-register", "data", "label-ref", "vector")) {
            assertThat(plugin.build(plugin.complete.withoutPath("args." + setting))).as(setting).isNotNull();
        }
        assertThat(plugin.build(ConfigFactory.parseString("args {}").withFallback(plugin.complete.withoutPath("args")))).isNotNull();
    }

    @ParameterizedTest
    @EnumSource(names = {"INSTRUCTION_INSERTION", "LABEL_INSERTION"})
    void anArgumentThatCannotBeGeneratedIsRejected(Plugin plugin) {
        for (String range : List.of("[]", "[1]", "[1, 2, 3]", "[2, 1]")) {
            assertRejected(() -> plugin.buildWith("args.data.range = " + range),
                "setting 'args.data.range' must be two integers in ascending order, but was " + range);
        }
        assertRejected(() -> plugin.buildWith("args.label-ref = new"),
            "setting 'args.label-ref' must be \"existing\", but was \"new\"");
        assertRejected(() -> plugin.buildWith("args.vector = any"), "setting 'args.vector' must be \"unit\", but was \"any\"");
        assertRejected(() -> plugin.buildWith("args.register.bank = 1"),
            "unknown setting 'args.register.bank'. Known settings: range");
        assertRejected(() -> plugin.buildWith("args.REGISTER { range = [0, 7] }"), "unknown setting 'args.REGISTER'. "
            + "Known settings: data, label-ref, location-register, register, vector");
    }

    /**
     * A range may give every value a molecule holds. For a register that is its number added to the base
     * of its bank, so a number below 0 or beyond the bank is accepted.
     */
    @ParameterizedTest
    @EnumSource(names = {"INSTRUCTION_INSERTION", "LABEL_INSERTION"})
    void aRangeStaysWithinTheValuesOfAMolecule(Plugin plugin) {
        assertRange(plugin, "data", 0);
        assertRange(plugin, "register", RegisterBank.DR.base);
        assertRange(plugin, "location-register", RegisterBank.LR.base);
    }

    private static void assertRange(Plugin plugin, String argument, int base) {
        int first = MIN - base;
        int last = MAX - base;
        String setting = "args." + argument + ".range";
        assertThat(plugin.buildWith(setting + " = [" + first + ", " + last + "]")).isNotNull();
        for (String range : List.of("[" + (first - 1) + ", 0]", "[0, " + (last + 1) + "]", "[0, " + Integer.MAX_VALUE + "]")) {
            assertRejected(() -> plugin.buildWith(setting + " = " + range),
                "setting '" + setting + "' must lie between " + first + " and " + last + ", but was " + range);
        }
    }

    /** A label insertion has to reach the jump behind the instruction, so a conditional skip does not count. */
    @Test
    void weightsThatLeaveNoOpcodeAreRejected() {
        assertRejected(() -> Plugin.INSTRUCTION_INSERTION.buildWith("instruction-weights.default = 0"),
            "setting 'instruction-weights' must give at least one instruction a weight above 0, but was 0 for all");
        String onlySkips = "instruction-weights { default = 0, families { "
            + "\"org.evochora.runtime.isa.instructions.ConditionalSkipInstruction\" { weight = 1, default = 1 } } }";
        assertThat(Plugin.INSTRUCTION_INSERTION.buildWith(onlySkips)).isNotNull();
        assertRejected(() -> Plugin.LABEL_INSERTION.buildWith(onlySkips),
            "setting 'instruction-weights' must give at least one instruction that can be inserted a weight above 0, but was 0 for all");
    }

    @Test
    void aFaultInTheWeightsOfAPluginNamesTheWholePath() {
        assertRejected(() -> Plugin.SUBSTITUTION.buildWith("instruction-weights.families.\"a.B\" { weight = 1, default = 1 }"),
            "setting 'instruction-weights.families.\"a.B\"' names no class that registers instructions");
    }

    /** A CODE cell that is selected has to be flipped in some way; one that never is needs none. */
    @Test
    void aWeightOfCodeNeedsAFlipWithAWeight() {
        String noFlip = "types.CODE { operation-flip-weight = 0, family-flip-weight = 0, variant-flip-weight = 0 }\n";
        assertRejected(() -> Plugin.SUBSTITUTION.buildWith(noFlip),
            "setting 'types.CODE' must give at least one flip weight a value above 0, but was 0 for all three");
        assertThat(Plugin.SUBSTITUTION.buildWith(noFlip + "types.CODE.weight = 0")).isNotNull();
    }

    /** A block of a type holds what the strategy of that type reads, and a block has to name a type. */
    @Test
    void aSettingTheTypeDoesNotReadIsRejected() {
        assertRejected(() -> Plugin.SUBSTITUTION.buildWith("types.REGISTER.exponent = 0.5"),
            "unknown setting 'types.REGISTER.exponent'. Known settings: weight");
        assertRejected(() -> Plugin.SUBSTITUTION.buildWith("types.DATA.bitflips = 1"),
            "unknown setting 'types.DATA.bitflips'. Known settings: exponent, weight");
        assertRejected(() -> Plugin.SUBSTITUTION.buildWith("operands.foo = 1"),
            "unknown setting 'operands.foo'. Known settings: scalar, vector");
        assertThatThrownBy(() -> Plugin.SUBSTITUTION.buildWith("types.DATTA { weight = 1 }"))
            .isExactlyInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("unknown setting 'types.DATTA'. Known settings: ");
    }

    private static void assertRejected(org.assertj.core.api.ThrowableAssert.ThrowingCallable build, String message) {
        assertThatThrownBy(build).isExactlyInstanceOf(InvalidConfigurationException.class).hasMessage(message);
    }
}
