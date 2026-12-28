package org.evochora.runtime.worldgen;

import org.evochora.runtime.model.Environment;
import org.evochora.runtime.model.Organism;
import org.evochora.runtime.spi.MutationWriter;

/**
 * Runs a mutation plugin on a newborn the way the simulation does: with a writer whose changes become
 * the newborn's mutation, which a test reads with {@link Organism#getBirthMutations()}.
 */
final class TestBirth {

    /** What a mutation plugin does to a newborn. */
    @FunctionalInterface
    interface Operator {
        void apply(Organism newborn, Environment environment, MutationWriter writer);
    }

    private TestBirth() {
    }

    /**
     * Runs an operator on a newborn and records what it changed.
     *
     * @param operator the method of the plugin to run
     * @param newborn the newborn
     * @param environment the environment the newborn lies in
     */
    static void run(Operator operator, Organism newborn, Environment environment) {
        MutationWriter writer = new MutationWriter(environment);
        operator.apply(newborn, environment, writer);
        writer.recordAt("plugin", newborn);
    }
}
