package org.evochora.datapipeline.api.resources;

import com.typesafe.config.Config;

/**
 * A resource for tests that keeps the name and the settings it was built with, so that a test can
 * build a definition and see what the definition holds.
 */
public class RecordingResource implements IResource {

    private final String name;
    private final Config settings;

    /**
     * Creates the resource.
     *
     * @param name the name of the resource
     * @param settings the settings of the resource; any are accepted
     */
    public RecordingResource(String name, Config settings) {
        this.name = name;
        this.settings = settings;
    }

    /**
     * Returns the settings the resource was built with.
     *
     * @return the settings, as they were handed to the constructor
     */
    public Config settings() {
        return settings;
    }

    @Override
    public UsageState getUsageState(String usageType) {
        return UsageState.ACTIVE;
    }

    @Override
    public String getResourceName() {
        return name;
    }
}
