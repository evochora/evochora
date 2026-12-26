package org.evochora.test.utils;

import org.evochora.runtime.Simulation;
import org.evochora.runtime.internal.services.SeededRandomProvider;
import org.evochora.runtime.model.Environment;
import org.evochora.runtime.thermodynamics.ThermodynamicPolicyManager;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import com.typesafe.config.ConfigValueFactory;

/**
 * Test utilities for creating Simulation instances with standard test configuration.
 * <p>
 * This class provides factory methods that create Simulation instances with
 * default thermodynamic policies and organism limits suitable for testing.
 * Tests should use these methods instead of directly calling the Simulation constructor
 * to ensure they work with the configurable policy system. Every simulation created here has a
 * seeded random provider installed, which a simulation needs before it can tick.
 * <p>
 * The thermodynamic configuration is defined inline to ensure test isolation from
 * application configuration files (reference.conf, evochora.conf).
 */
public class SimulationTestUtils {

    /** The complete block {@code organism} for test organisms. */
    private static final Config ORGANISM_CONFIG = ConfigFactory.parseString("""
            max-energy = 32767
            max-entropy = 8191
            max-skips = 100
            error-penalty = 10
            genome-exclude = ["STATE", "STRUCTURE:10"]
            """);

    /**
     * Seed of the random provider installed on every test simulation. Tests that depend on a
     * particular seed install their own provider after creation.
     */
    private static final long DEFAULT_SEED = 42L;

    /**
     * Standard thermodynamic configuration for tests.
     * <p>
     * This configuration is intentionally inline (not loaded from files) to ensure
     * tests are isolated from application configuration changes. The values match
     * the production configuration in evochora.conf for consistency.
     */
    private static final String THERMODYNAMIC_CONFIG = """
            default {
              class-name = "org.evochora.runtime.thermodynamics.impl.UniversalThermodynamicPolicy"
              settings {
                base-energy = 1
                base-entropy = 1
              }
            }
            overrides {
              instructions {
                cell-access {
                  instructions = [PEEK, PEKI, PEKS, POKE, POKI, POKS, PPKR, PPKI, PPKS]
                  class-name = "org.evochora.runtime.thermodynamics.impl.UniversalThermodynamicPolicy"
                  settings {
                    base-energy = 0
                    base-entropy = 0
                    read-rules {
                      own:       { _default: { energy = 0, entropy = 0 }, ENERGY: { energy = 0, entropy = 0 }, STRUCTURE: { energy = 0, entropy = 0 }, CODE: { energy = 0, entropy = 0 }, DATA: { energy = 0, entropy = 0 } }
                      foreign:   { _default: { energy = 5, entropy = 5 }, ENERGY: { energy-permille = -1000, entropy = 0 }, STRUCTURE: { energy-permille = 1000, entropy-permille = 1000 }, CODE: { energy = 5, entropy = 5 }, DATA: { energy = 5, entropy = 5 } }
                      unowned:   { _default: { energy = 0, entropy = 0 }, ENERGY: { energy-permille = -1000, entropy = 0 }, STRUCTURE: { energy = 0, entropy = 0 }, CODE: { energy = 0, entropy = 0 }, DATA: { energy = 0, entropy = 0 } }
                    }
                    write-rules {
                      ENERGY {
                        energy-permille = 1000
                        entropy-permille = 1000
                      }
                      STRUCTURE {
                        energy-permille = 1000
                        entropy-permille = 1000
                      }
                      CODE {
                        energy = 6
                        entropy-permille = -1000
                      }
                      DATA {
                        energy = 6
                        entropy-permille = -1000
                      }
                      STATE {
                        energy = 6
                        entropy-permille = -1000
                      }
                    }
                  }
                }
              }
              families {}
            }
            """;

    private SimulationTestUtils() {
        // Utility class - prevent instantiation
    }

    /**
     * Returns the complete block {@code organism} the simulations created here are built from, for a test
     * that builds its simulation itself or compares with one of the values. A test that needs another value
     * puts it above this block.
     *
     * @return The block, with every setting a simulation requires.
     */
    public static Config organismConfig() {
        return ORGANISM_CONFIG;
    }

    /**
     * Creates a Simulation with standard test configuration.
     * <p>
     * Uses default values:
     * <ul>
     *   <li>The limits and costs of the organisms: {@link #organismConfig()}</li>
     *   <li>Default policy: UniversalThermodynamicPolicy with base-energy=1, base-entropy=1</li>
     * </ul>
     *
     * @param environment The environment for the simulation.
     * @return A Simulation instance configured for testing.
     */
    public static Simulation createSimulation(Environment environment) {
        return createSimulation(environment, 1);
    }

    /**
     * Creates a Simulation with custom organism configuration.
     * <p>
     * Uses the standard thermodynamic policy but allows custom organism limits.
     *
     * @param environment The environment for the simulation.
     * @param maxEnergy Maximum energy for organisms.
     * @param maxEntropy Maximum entropy for organisms.
     * @param errorPenalty Energy penalty for instruction failures.
     * @return A Simulation instance configured for testing.
     */
    public static Simulation createSimulation(Environment environment, int maxEnergy, int maxEntropy, int errorPenalty) {
        return createSimulation(environment, maxEnergy, maxEntropy, errorPenalty, 1);
    }

    /**
     * Creates a Simulation with standard test configuration and an explicit thread count.
     * <p>
     * Tests that exercise the parallel tick path use this overload; all other defaults
     * match {@link #createSimulation(Environment)}. Callers must invoke
     * {@link Simulation#shutdown()} to release the worker pool when {@code parallelism > 1}.
     *
     * @param environment The environment for the simulation.
     * @param parallelism Number of threads executing the parallel wave, the calling thread included
     *                    (1 = the calling thread alone).
     * @return A Simulation instance configured for testing.
     */
    public static Simulation createSimulation(Environment environment, int parallelism) {
        return createSimulation(environment, ORGANISM_CONFIG, parallelism);
    }

    /**
     * Creates a Simulation with custom organism configuration and an explicit thread count.
     *
     * @param environment The environment for the simulation.
     * @param maxEnergy Maximum energy for organisms.
     * @param maxEntropy Maximum entropy for organisms.
     * @param errorPenalty Energy penalty for instruction failures.
     * @param parallelism Number of threads executing the parallel wave, the calling thread included
     *                    (1 = the calling thread alone).
     * @return A Simulation instance configured for testing.
     */
    public static Simulation createSimulation(Environment environment, int maxEnergy, int maxEntropy,
                                              int errorPenalty, int parallelism) {
        return createSimulation(environment, ORGANISM_CONFIG
            .withValue("max-energy", ConfigValueFactory.fromAnyRef(maxEnergy))
            .withValue("max-entropy", ConfigValueFactory.fromAnyRef(maxEntropy))
            .withValue("error-penalty", ConfigValueFactory.fromAnyRef(errorPenalty)), parallelism);
    }

    private static Simulation createSimulation(Environment environment, Config organismConfig, int parallelism) {
        Config thermoConfig = ConfigFactory.parseString(THERMODYNAMIC_CONFIG);
        ThermodynamicPolicyManager policyManager = new ThermodynamicPolicyManager(thermoConfig);

        Simulation simulation = new Simulation(environment, policyManager, organismConfig, parallelism);
        simulation.setRandomProvider(new SeededRandomProvider(DEFAULT_SEED));
        return simulation;
    }
}
