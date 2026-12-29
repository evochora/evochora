package org.evochora.runtime.worldgen;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.typesafe.config.ConfigFactory;
import org.evochora.runtime.isa.Instruction;
import org.evochora.runtime.isa.instructions.ConditionalJumpInstruction;
import org.evochora.runtime.isa.instructions.ConditionalSkipInstruction;
import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.Random;

/**
 * Pins how the block {@code instruction-weights} weights the opcodes a mutation draws, and which
 * blocks it rejects.
 */
@Tag("unit")
class WeightedOpcodesTest {

    private static final String DATA = "org.evochora.runtime.isa.instructions.DataInstruction";
    private static final String SKIP = "org.evochora.runtime.isa.instructions.ConditionalSkipInstruction";

    @BeforeAll
    static void init() {
        Instruction.init();
    }

    private static WeightedOpcodes.Settings weights(String block) {
        return new WeightedOpcodes.Settings(ConfigReader.ofEntry(ConfigFactory.parseString(block), WeightedOpcodes.Settings.KEYS));
    }

    /** Tells whether an opcode that is the only candidate can be drawn, which it can with a weight above zero. */
    private static boolean isDrawn(WeightedOpcodes.Settings weights, String name) {
        return !new WeightedOpcodes(weights, new int[]{Instruction.getInstructionIdByName(name)}).isEmpty();
    }

    /**
     * Asserts that an opcode weighs a multiple of what another one weighs: of the two, it takes the share
     * of the random numbers from 0 up to 1 that its weight gives it, and the other one takes the rest.
     */
    private static void assertWeighsAsMuchAs(WeightedOpcodes.Settings weights, String name, double times, String other) {
        int opcode = Instruction.getInstructionIdByName(name);
        int otherOpcode = Instruction.getInstructionIdByName(other);
        WeightedOpcodes both = new WeightedOpcodes(weights, new int[]{opcode, otherOpcode});
        double share = times / (times + 1);

        assertThat(both.opcodeAt(both.drawIndex(drawing(share - 1e-9)))).as(name).isEqualTo(opcode);
        assertThat(both.opcodeAt(both.drawIndex(drawing(share + 1e-9)))).as(name + " beyond its share").isEqualTo(otherOpcode);
    }

    private static Random drawing(double number) {
        return new Random() {
            @Override
            public double nextDouble() {
                return number;
            }
        };
    }

    /**
     * A family's weight times an opcode's weight; a family not listed weighs the top-level default
     * and each of its opcodes one; a listed family's opcodes not named weigh its default.
     */
    @Test
    void anOpcodeWeighsItsFamilyTimesItself() {
        WeightedOpcodes.Settings weights = weights("""
                default = 1
                families {
                  "%s" { weight = 0.5, default = 1, opcodes { PGTI = 2 } }
                }
                """.formatted(SKIP));

        assertWeighsAsMuchAs(weights, "IFI", 0.5, "ADDR");
        assertWeighsAsMuchAs(weights, "PGTI", 1.0, "ADDR");
    }

    /**
     * A blacklist leaves out what it names; everything else, a family added later included, is
     * drawn.
     */
    @Test
    void aBlacklistLeavesOutWhatItNames() {
        WeightedOpcodes.Settings weights = weights("""
                default = 1
                families { "%s" { weight = 0, default = 1 } }
                """.formatted(SKIP));

        for (Instruction.InstructionInfo info : Instruction.getInstructionSetInfo()) {
            if (info.family() == ConditionalSkipInstruction.class) {
                assertThat(isDrawn(weights, info.name())).as(info.name()).isFalse();
            } else {
                assertWeighsAsMuchAs(weights, info.name(), 1.0, "ADDR");
            }
        }
    }

    /**
     * A whitelist draws only what it names and stays closed: an opcode of a listed family that is
     * not named, and every family not listed, weigh zero.
     */
    @Test
    void aWhitelistDrawsOnlyWhatItNames() {
        WeightedOpcodes.Settings weights = weights("""
                default = 0
                families { "%s" { weight = 1, default = 0, opcodes { SETI = 1 } } }
                """.formatted(DATA));

        for (Instruction.InstructionInfo info : Instruction.getInstructionSetInfo()) {
            assertThat(isDrawn(weights, info.name())).as(info.name()).isEqualTo("SETI".equals(info.name()));
        }
    }

    /**
     * A family of weight zero takes its named opcodes along without complaint: the opcode weights
     * stay in the configuration for when the family is switched on again.
     */
    @Test
    void aFamilyOfWeightZeroSilencesItsNamedOpcodes() {
        WeightedOpcodes.Settings weights = weights("""
                default = 1
                families { "%s" { weight = 0, default = 1, opcodes { PGTI = 2 } } }
                """.formatted(SKIP));

        assertThat(isDrawn(weights, "PGTI")).isFalse();
    }

    /**
     * A draw takes opcodes in proportion to their weights and never one of weight zero.
     */
    @Test
    void aDrawFollowsTheWeights() {
        int ifi = Instruction.getInstructionIdByName("IFI");
        int ini = Instruction.getInstructionIdByName("INI");
        int jfi = Instruction.getInstructionIdByName("JFI");
        WeightedOpcodes.Settings weights = weights("""
                default = 0
                families {
                  "%s" { weight = 1, default = 0, opcodes { IFI = 3, INI = 1 } }
                }
                """.formatted(SKIP));
        WeightedOpcodes drawable = new WeightedOpcodes(weights, new int[]{ifi, ini, jfi});

        assertThat(drawable.size()).as("JFI weighs zero").isEqualTo(2);
        Random random = new Random(7);
        int ifiDraws = 0;
        int draws = 40_000;
        for (int i = 0; i < draws; i++) {
            int opcode = drawable.opcodeAt(drawable.drawIndex(random));
            assertThat(opcode).isNotEqualTo(jfi);
            if (opcode == ifi) {
                ifiDraws++;
            }
        }
        assertThat(ifiDraws / (double) draws).isCloseTo(0.75, org.assertj.core.data.Offset.offset(0.01));
    }

    /** The name of an opcode is read without regard to its case. */
    @Test
    void anOpcodeMayBeNamedInLowerCase() {
        assertWeighsAsMuchAs(weights("default = 1, families { \"" + SKIP + "\" { weight = 1, default = 1, opcodes { pgti = 2 } } }"),
                "PGTI", 2.0, "ADDR");
    }

    @Test
    void ofRegisteredTakesTheAcceptedOpcodesInAscendingOrder() {
        int ifi = Instruction.getInstructionIdByName("IFI");
        int ini = Instruction.getInstructionIdByName("INI");

        WeightedOpcodes opcodes = WeightedOpcodes.ofRegistered(weights("default = 1, families {}"), id -> id == ifi || id == ini);

        assertThat(opcodes.size()).isEqualTo(2);
        assertThat(opcodes.opcodeAt(0)).isEqualTo(Math.min(ifi, ini));
        assertThat(opcodes.opcodeAt(1)).isEqualTo(Math.max(ifi, ini));
    }

    @Test
    void aMissingSettingIsNamed() {
        assertRejected("families {}", "setting 'default' is missing");
        assertRejected(family("weight = 1"), "setting " + FAMILY + ".default' is missing");
        assertRejected(family("default = 1"), "setting " + FAMILY + ".weight' is missing");
    }

    @Test
    void withoutFamiliesEveryInstructionHasTheDefaultWeight() {
        WeightedOpcodes opcodes = WeightedOpcodes.ofRegistered(weights("default = 1"), id -> true);

        assertThat(opcodes.size()).isEqualTo(Instruction.getInstructionSetInfo().size());
        assertRejected("default = 1, families = 5", "setting 'families' must be a block of named entries, but was 5");
    }

    @Test
    void anUnknownSettingIsRejected() {
        assertRejected("default = 1, families {}, defualt = 0",
                "unknown setting 'defualt'. Known settings: default, families");
        assertRejected(family("weight = 1, default = 1, opcode { IFI = 1 }"),
                "unknown setting " + FAMILY + ".opcode'. Known settings: default, opcodes, weight");
    }

    @Test
    void aFamilyThatRegistersNoInstructionIsRejected() {
        assertRejected("default = 1, families { ConditionalSkipInstruction { weight = 1, default = 1 } }",
                "setting 'families.ConditionalSkipInstruction' names no class that registers instructions");
    }

    @Test
    void anOpcodeThatIsNoneOfTheFamilyIsRejected() {
        assertRejected(family("weight = 1, default = 1, opcodes { IFQ = 1 }"),
                "setting " + FAMILY + ".opcodes.IFQ' names no instruction");
        assertRejected(family("weight = 1, default = 1, opcodes { JFI = 1 }"),
                "setting " + FAMILY + ".opcodes.JFI' names an instruction of the family " + ConditionalJumpInstruction.class.getName());
    }

    @Test
    void anOpcodeNamedTwiceInDifferentCaseIsRejected() {
        assertRejected(family("weight = 1, default = 1, opcodes { IFI = 1, ifi = 2 }"),
                "setting " + FAMILY + ".opcodes' names 'IFI' twice");
    }

    @Test
    void aWeightBelowZeroOrNotFiniteIsRejected() {
        assertRejected("default = -1, families {}", "setting 'default' must be at least 0, but was -1.0");
        assertRejected("default = NaN, families {}", "setting 'default' must be a finite number, but was NaN");
        assertRejected(family("weight = -1, default = 1"), "setting " + FAMILY + ".weight' must be at least 0, but was -1.0");
        assertRejected(family("weight = 1, default = -1"), "setting " + FAMILY + ".default' must be at least 0, but was -1.0");
        assertRejected(family("weight = 1, default = 1, opcodes { IFI = -2 }"),
                "setting " + FAMILY + ".opcodes.IFI' must be at least 0, but was -2.0");
    }

    /** The beginning of the path of a setting of {@link #family}, as a message quotes it. */
    private static final String FAMILY = "'families.\"" + SKIP + "\"";

    /** A block with one family that holds the given settings. */
    private static String family(String settings) {
        return "default = 1, families { \"" + SKIP + "\" { " + settings + " } }";
    }

    private static void assertRejected(String block, String message) {
        assertThatThrownBy(() -> weights(block))
                .isExactlyInstanceOf(InvalidConfigurationException.class)
                .hasMessage(message);
    }
}
