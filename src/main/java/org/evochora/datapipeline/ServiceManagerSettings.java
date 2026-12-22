package org.evochora.datapipeline;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.evochora.datapipeline.api.resources.ResourceDefinition;
import org.evochora.util.ConfigReader;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigUtil;

/**
 * The settings of the {@link ServiceManager}, read from the block {@code pipeline}. Every setting is
 * required; the shipped values stand in {@code reference.conf}.
 * <p>
 * The keys of the blocks {@code resources} and {@code services} are the names the user gives the
 * resources and the services, and every entry under them is read here, so that a fault in one is
 * found before anything of the pipeline is built. An entry set to {@code null} is not there. An
 * entry of {@code resources} is read as a {@link ResourceDefinition}; an entry of {@code services}
 * holds {@code className}, {@code settings}, taken as it stands, and {@code resources}, the bindings
 * of the service's ports, and no other key.
 *
 * @param autoStart whether the service manager starts the services of the startup sequence when
 *                  it is built
 * @param startupSequence the services to start, in this order, each named once; may be empty
 * @param excludedResources the resources that are defined and not built, each an entry of
 *                          {@code resources} named once; may be empty
 * @param resources the definitions of the resources, in the alphabetical order of their names; may
 *                  be empty
 * @param services the definitions of the services, in the alphabetical order of their names; may be
 *                 empty
 */
record ServiceManagerSettings(boolean autoStart, List<String> startupSequence, Set<String> excludedResources,
                             List<ResourceDefinition> resources, List<ServiceEntry> services) {

    /** The owner the messages name. */
    static final String OWNER = "Pipeline";

    private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
    private static final String STARTUP = KEYS.add("startup");
    private static final String RESOURCES = KEYS.add("resources");
    private static final String SERVICES = KEYS.add("services");

    private static final ConfigReader.Keys STARTUP_KEYS = new ConfigReader.Keys();
    private static final String AUTO_START = STARTUP_KEYS.add("auto-start");
    private static final String SEQUENCE = STARTUP_KEYS.add("sequence");
    private static final String EXCLUDED_RESOURCES = STARTUP_KEYS.add("excluded-resources");

    /**
     * Reads the settings of the service manager.
     *
     * @param pipeline the block {@code pipeline}
     * @return the settings as read
     * @throws IllegalArgumentException if a setting is missing or unknown, {@code startup.sequence}
     *                                  names a service twice, {@code startup.excluded-resources}
     *                                  names a resource twice or one that has no entry, or an entry of
     *                                  {@code resources} or {@code services} is no block, lacks a
     *                                  setting or holds an unknown one; the message names the
     *                                  setting, and the entry where there is one
     * @throws com.typesafe.config.ConfigException.WrongType if a setting has the wrong type
     */
    static ServiceManagerSettings fromConfig(Config pipeline) {
        ConfigReader reader = new ConfigReader(OWNER, pipeline, KEYS);
        ConfigReader startup = reader.block(STARTUP, STARTUP_KEYS);
        boolean autoStart = startup.requiredBoolean(AUTO_START);
        List<String> sequence = startup.requiredStringList(SEQUENCE);
        Set<String> named = new HashSet<>();
        for (String name : sequence) {
            if (!named.add(name)) {
                throw new IllegalArgumentException(OWNER + ": setting '" + STARTUP + "." + SEQUENCE + "' names '" + name
                    + "' twice");
            }
        }
        List<String> excluded = startup.requiredStringList(EXCLUDED_RESOURCES);
        List<ResourceDefinition> resources = ResourceDefinition.readEntries(reader, OWNER, RESOURCES);
        Set<String> defined = new HashSet<>();
        resources.forEach(resource -> defined.add(resource.name()));
        Set<String> excludedResources = new LinkedHashSet<>();
        for (String name : excluded) {
            if (!excludedResources.add(name)) {
                throw new IllegalArgumentException(OWNER + ": setting '" + STARTUP + "." + EXCLUDED_RESOURCES
                    + "' names '" + name + "' twice");
            }
            if (!defined.contains(name)) {
                throw new IllegalArgumentException(OWNER + ": setting '" + STARTUP + "." + EXCLUDED_RESOURCES
                    + "' names '" + name + "', which is no entry of '" + RESOURCES + "'");
            }
        }
        List<ServiceEntry> services = new ArrayList<>();
        for (ConfigReader.Entry entry : reader.entries(SERVICES, ServiceEntry::ownerOf, ServiceEntry.KEYS)) {
            services.add(ServiceEntry.read(entry.name(), entry.reader()));
        }
        return new ServiceManagerSettings(autoStart, sequence, Collections.unmodifiableSet(excludedResources),
            List.copyOf(resources), List.copyOf(services));
    }

    /**
     * One entry of {@code services}: a service of the pipeline, built and started by the service
     * manager.
     *
     * @param name the name of the service, its key in {@code services}
     * @param className the class of the service
     * @param settings the settings handed to the constructor of the service, as they stand
     * @param bindings the bindings of the service's ports, keyed by the name of the port, in the
     *                 alphabetical order of the ports; a binding names a resource, with the usage
     *                 before it and parameters after it where it has them, such as
     *                 {@code queue-in:tick-queue}; a binding set to {@code null} is not bound and is
     *                 left out
     */
    record ServiceEntry(String name, String className, Config settings, Map<String, String> bindings) {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
        private static final String CLASS_NAME = KEYS.add("className");
        private static final String SETTINGS = KEYS.add("settings");
        private static final String BINDINGS = KEYS.add("resources");

        /** The owner the messages of a service name. */
        private static String ownerOf(String name) {
            return OWNER + ", service '" + name + "'";
        }

        /**
         * Reads one entry of {@code services}.
         *
         * @throws IllegalArgumentException if a setting is missing; the message names the service and
         *                                  the setting
         * @throws com.typesafe.config.ConfigException.WrongType if a binding is no string
         */
        private static ServiceEntry read(String name, ConfigReader entry) {
            String className = entry.requiredString(CLASS_NAME);
            Config settings = entry.freeBlock(SETTINGS);
            entry.freeBlock(BINDINGS);
            Map<String, String> bindings = new LinkedHashMap<>();
            for (String port : entry.optionalEntryNames(BINDINGS).orElseThrow()) {
                bindings.put(port, entry.requiredString(ConfigUtil.joinPath(BINDINGS, port)));
            }
            return new ServiceEntry(name, className, settings, Collections.unmodifiableMap(bindings));
        }
    }
}
