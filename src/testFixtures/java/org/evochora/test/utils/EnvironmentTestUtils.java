package org.evochora.test.utils;

import org.evochora.runtime.label.HammingLabelMatchingStrategy;
import org.evochora.runtime.model.Environment;
import org.evochora.runtime.model.EnvironmentProperties;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Creates the environments and the label matching strategies tests run on.
 * <p>
 * The settings of the strategy are written out here, so that a test does not depend on the shipped
 * configuration. Among several labels of an organism the nearest wins, so a lookup draws no random number.
 */
public final class EnvironmentTestUtils {

    private static final Config LABEL_MATCHING_SETTINGS = ConfigFactory.parseString("""
            tolerance = 2
            selection-spread = 0
            foreign-reach = 250
            foreign-reach-deduction-per-bit = 50
            namespace-flip-rate = 0.05
            namespace-bits = 8
            """);

    private EnvironmentTestUtils() {
        // Utility class - prevent instantiation
    }

    /**
     * Creates an empty environment.
     *
     * @param shape The size of the environment along each dimension.
     * @param toroidal Whether the environment wraps around at its edges.
     * @return A new environment.
     */
    public static Environment createEnvironment(int[] shape, boolean toroidal) {
        return createEnvironment(new EnvironmentProperties(shape, toroidal));
    }

    /**
     * Creates an empty environment.
     *
     * @param properties The shape and topology of the environment.
     * @return A new environment.
     */
    public static Environment createEnvironment(EnvironmentProperties properties) {
        return new Environment(properties, createLabelMatching());
    }

    /**
     * Creates a label matching strategy, for a test that builds its environment itself.
     *
     * @return A new strategy that holds no label.
     */
    public static HammingLabelMatchingStrategy createLabelMatching() {
        return new HammingLabelMatchingStrategy(LABEL_MATCHING_SETTINGS);
    }

    /**
     * Creates a label matching strategy with some settings of the test.
     *
     * @param changed The settings that differ, such as {@code foreign-reach = -1}.
     * @return A new strategy that holds no label.
     */
    public static HammingLabelMatchingStrategy createLabelMatching(String changed) {
        return new HammingLabelMatchingStrategy(ConfigFactory.parseString(changed).withFallback(LABEL_MATCHING_SETTINGS));
    }
}
