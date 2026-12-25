package org.evochora.datapipeline;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * The settings a test hands to a {@link org.evochora.datapipeline.services.SimulationEngine} for
 * everything it does not set itself.
 */
public final class SimulationEngineTestSettings {

    private static final Config COMPLETE = ConfigFactory.parseString("""
        compiler {
          base-directory = ""
          source-roots = [{ path = "." }]
        }
        resume { enabled = false }
        runtime {
          parallelism = 0
          parallelism-scaling = []
          thermodynamics {
            default {
              class-name = "org.evochora.runtime.thermodynamics.impl.UniversalThermodynamicPolicy"
              settings { base-energy = 1, base-entropy = 1 }
            }
            overrides { instructions {}, families {} }
          }
        }
        sampling-interval = 1
        accumulated-delta-interval = 5
        snapshot-interval = 10
        chunk-interval = 1
        metrics-window-seconds = 1
        environment { shape = [32, 32], topology = "TORUS" }
        memory-estimate {
          organism-density-factor = 0.0001
          cell-occupancy = 0.5
          cell-changes-per-organism-tick = 0.1
          avg-call-stack-depth = 2
          avg-persistent-state-procedures = 8
          avg-data-stack-depth = 2
          avg-location-stack-depth = 1
          generation-ticks = 10000
          max-cells-per-organism = 20000
        }
        plugins = []
        organisms = [{ program = "never-compiled.evo", initial-energy = 1000, placement { positions = [0, 0] } }]
        metadata {}
        shutdown-timeout = 5
        """);

    private SimulationEngineTestSettings() {
    }

    /**
     * Returns every required setting of the engine. The organism names a program that does not exist: a
     * test that starts a new run sets its own, and one that resumes a run compiles none.
     *
     * @return the settings, to be placed below those of the test
     */
    public static Config complete() {
        return COMPLETE;
    }
}
