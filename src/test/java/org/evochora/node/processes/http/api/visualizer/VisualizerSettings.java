package org.evochora.node.processes.http.api.visualizer;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Complete settings for the controllers of the visualizer, with caching switched off. A test puts the
 * settings it is about over them.
 */
public final class VisualizerSettings {

    /** The settings of an {@link EnvironmentController}. */
    public static final Config ENVIRONMENT = ConfigFactory.parseString("""
        chunk-cache { expire-after-access = 60s }
        http-cache {
          environment { enabled = false, max-age = 0, use-etag = false }
          ticks { enabled = false, max-age = 0, use-etag = false }
        }
        """);

    /** The settings of an {@link OrganismController}. */
    public static final Config ORGANISMS = ConfigFactory.parseString("""
        http-cache {
          organisms { enabled = false, max-age = 0, use-etag = false }
          organism-details { enabled = false, max-age = 0, use-etag = false }
          organism-mutations { enabled = false, max-age = 0, use-etag = false }
          ticks { enabled = false, max-age = 0, use-etag = false }
        }
        descent { attribution-arrays = 2, ancestry-idle-timeout = 10m }
        """);

    /** The settings of a {@link SimulationController}. */
    public static final Config SIMULATION = ConfigFactory.parseString(
        "http-cache.metadata { enabled = false, max-age = 0, use-etag = false }");

    private VisualizerSettings() {
    }
}
