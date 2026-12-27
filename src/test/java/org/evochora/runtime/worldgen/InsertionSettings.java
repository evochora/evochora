package org.evochora.runtime.worldgen;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.evochora.runtime.isa.Instruction;

/**
 * Writes the settings the two insertion plugins share, for a test that names the opcodes that may be
 * inserted.
 */
final class InsertionSettings {

    private InsertionSettings() {
    }

    /**
     * Returns settings that let a plugin draw the named opcodes, each alike, and nothing else.
     *
     * @param rate the probability per newborn
     * @param args what the block {@code args} holds
     * @param opcodes the names of the opcodes
     * @return the settings as configuration text
     */
    static String of(double rate, String args, String... opcodes) {
        Map<String, List<String>> weightsByFamily = new LinkedHashMap<>();
        for (String name : opcodes) {
            Integer id = Instruction.getInstructionIdByName(name);
            assertThat(id).as("opcode %s", name).isNotNull();
            weightsByFamily.computeIfAbsent(Instruction.getInstructionClassById(id).getName(), k -> new ArrayList<>())
                    .add(name + " = 1");
        }
        StringBuilder families = new StringBuilder();
        weightsByFamily.forEach((family, weights) -> families.append('"').append(family)
                .append("\" { weight = 1, default = 0, opcodes { ").append(String.join(", ", weights)).append(" } }\n"));
        return "insertion-rate = " + rate + "\ninstruction-weights { default = 0, families {\n" + families + "} }\nargs { "
                + args + " }";
    }
}
