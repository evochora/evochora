package org.evochora.runtime.worldgen;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import org.evochora.runtime.Config;
import org.evochora.runtime.isa.Instruction;
import org.evochora.runtime.isa.RegisterBank;
import org.evochora.runtime.model.Molecule;
import org.evochora.util.ConfigReader;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link ArgumentGenerator} appends the arguments an instruction reads, in their order and
 * with values within the configured limits, and says when one of them is not generated.
 */
@Tag("unit")
class ArgumentGeneratorTest {

    private static final int DIMENSIONS = 3;

    private final List<Molecule> chain = new ArrayList<>();

    @BeforeAll
    static void initInstructions() {
        Instruction.init();
    }

    private static ArgumentGenerator generator(String args) {
        return new ArgumentGenerator(new Random(3), new ArgumentGenerator.Settings(
                ConfigReader.ofEntry(ConfigFactory.parseString(args), ArgumentGenerator.Settings.KEYS)));
    }

    private boolean append(ArgumentGenerator generator, String instruction, int labelValue) {
        return generator.append(Instruction.getInstructionIdByName(instruction), DIMENSIONS, labelValue, chain);
    }

    /** Equal bounds give the one value there is; a register is its number added to the base of its bank. */
    @Test
    void theArgumentsFollowTheOperandsOfTheInstruction() {
        ArgumentGenerator generator = generator(
                "register { range = [5, 5] }, data { range = [-9, -9] }, location-register { range = [2, 2] }");

        assertThat(append(generator, "SETI", ArgumentGenerator.NO_LABEL)).isTrue();
        assertThat(append(generator, "DPLR", ArgumentGenerator.NO_LABEL)).isTrue();

        assertThat(chain).containsExactly(
                new Molecule(Config.TYPE_REGISTER, RegisterBank.DR.base + 5), new Molecule(Config.TYPE_DATA, -9),
                new Molecule(Config.TYPE_REGISTER, RegisterBank.LR.base + 2));
    }

    @Test
    void aLabelArgumentCarriesTheGivenValueOrADrawnOne() {
        ArgumentGenerator generator = generator("label-ref = existing");

        assertThat(append(generator, "JMPI", 77)).isTrue();
        assertThat(append(generator, "JMPI", ArgumentGenerator.NO_LABEL)).isTrue();

        assertThat(chain).hasSize(2).allMatch(molecule -> molecule.type() == Config.TYPE_LABELREF);
        assertThat(chain.get(0).value()).isEqualTo(77);
        assertThat(chain.get(1).value()).isBetween(0, Config.VALUE_MASK);
    }

    @Test
    void aVectorArgumentHasOneStepInOneDimension() {
        assertThat(append(generator("vector = unit"), "SEKI", ArgumentGenerator.NO_LABEL)).isTrue();

        assertThat(chain).hasSize(DIMENSIONS).allMatch(molecule -> molecule.type() == Config.TYPE_DATA);
        assertThat(chain.stream().mapToInt(molecule -> Math.abs(Molecule.extractSignedValue(molecule.toInt()))).sum()).isEqualTo(1);
    }

    /** An instruction without an argument needs none generated. */
    @Test
    void aKindOfArgumentThatIsNotConfiguredIsNotGenerated() {
        ArgumentGenerator generator = generator("");

        for (String instruction : List.of("ADDR", "SETI", "DPLR", "JMPI", "SEKI")) {
            assertThat(append(generator, instruction, 1)).as(instruction).isFalse();
        }
        assertThat(append(generator, "NOP", 1)).isTrue();
        assertThat(chain).isEmpty();
    }
}
