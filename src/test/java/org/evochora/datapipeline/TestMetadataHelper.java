package org.evochora.datapipeline;

/**
 * Helper class for creating test metadata with resolvedConfigJson.
 * <p>
 * Since SimulationMetadata now stores most configuration in resolvedConfigJson,
 * this helper provides convenient methods to create the JSON for tests.
 */
public final class TestMetadataHelper {

    private TestMetadataHelper() {
        // Utility class
    }

    /**
     * Creates a minimal resolvedConfigJson for tests.
     *
     * @param width Environment width
     * @param height Environment height
     * @return JSON string for resolvedConfigJson
     */
    public static String createResolvedConfigJson(int width, int height) {
        return createResolvedConfigJson(width, height, true, 1);
    }

    /**
     * Creates a resolvedConfigJson for tests with sampling interval.
     *
     * @param width Environment width
     * @param height Environment height
     * @param toroidal Whether environment is toroidal
     * @param samplingInterval Sampling interval
     * @return JSON string for resolvedConfigJson
     */
    public static String createResolvedConfigJson(int width, int height, boolean toroidal, int samplingInterval) {
        String topology = toroidal ? "TORUS" : "BOUND";
        return String.format("""
            {
                "environment": {
                    "shape": [%d, %d],
                    "topology": "%s"
                },
                "sampling-interval": %d,
                "accumulated-delta-interval": 100,
                "snapshot-interval": 10,
                "chunk-interval": 1,
                "plugins": {},
                "plugin-order": [],
                "organisms": [],
                "runtime": {
                    "organism": {
                        "max-energy": 32767,
                        "max-entropy": 8191,
                        "error-penalty": 10
                    },
                    "thermodynamics": {
                        "default": {
                            "class-name": "org.evochora.runtime.thermodynamics.impl.UniversalThermodynamicPolicy",
                            "settings": {
                                "base-energy": 1,
                                "base-entropy": 1
                            }
                        },
                        "overrides": {
                            "instructions": {},
                            "families": {}
                        }
                    }
                }
            }
            """, width, height, topology, samplingInterval);
    }

    /**
     * Creates a Builder for more complex configurations.
     */
    public static Builder builder() {
        return new Builder();
    }

    public static class Builder {
        private int width = 100;
        private int height = 100;
        private boolean toroidal = true;
        private int samplingInterval = 1;
        private int accumulatedDeltaInterval = 100;
        private int snapshotInterval = 10;
        private int chunkInterval = 1;
        private String pluginsJson = "{}";
        private String pluginOrderJson = "[]";

        private Builder() {
        }

        public Builder width(int width) {
            this.width = width;
            return this;
        }

        public Builder height(int height) {
            this.height = height;
            return this;
        }

        public Builder shape(int width, int height) {
            this.width = width;
            this.height = height;
            return this;
        }

        public Builder toroidal(boolean toroidal) {
            this.toroidal = toroidal;
            return this;
        }

        public Builder samplingInterval(int samplingInterval) {
            this.samplingInterval = samplingInterval;
            return this;
        }

        public Builder accumulatedDeltaInterval(int interval) {
            this.accumulatedDeltaInterval = interval;
            return this;
        }

        public Builder snapshotInterval(int interval) {
            this.snapshotInterval = interval;
            return this;
        }

        public Builder chunkInterval(int interval) {
            this.chunkInterval = interval;
            return this;
        }

        public Builder pluginsJson(String entriesJson, String orderJson) {
            this.pluginsJson = entriesJson;
            this.pluginOrderJson = orderJson;
            return this;
        }

        public String build() {
            String topology = toroidal ? "TORUS" : "BOUND";
            return String.format("""
                {
                    "environment": {
                        "shape": [%d, %d],
                        "topology": "%s"
                    },
                    "sampling-interval": %d,
                    "accumulated-delta-interval": %d,
                    "snapshot-interval": %d,
                    "chunk-interval": %d,
                    "plugins": %s,
                    "plugin-order": %s,
                    "organisms": [],
                    "runtime": {
                        "organism": {
                            "max-energy": 32767,
                            "max-entropy": 8191,
                            "error-penalty": 10
                        },
                        "thermodynamics": {
                            "default": {
                                "class-name": "org.evochora.runtime.thermodynamics.impl.UniversalThermodynamicPolicy",
                                "settings": {
                                    "base-energy": 1,
                                    "base-entropy": 1
                                }
                            },
                            "overrides": {
                                "instructions": {},
                                "families": {}
                            }
                        }
                    }
                }
                """, width, height, topology, samplingInterval, accumulatedDeltaInterval,
                snapshotInterval, chunkInterval, pluginsJson, pluginOrderJson);
        }
    }
}
