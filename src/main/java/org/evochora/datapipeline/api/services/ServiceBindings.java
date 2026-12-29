package org.evochora.datapipeline.api.services;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import org.evochora.datapipeline.api.resources.IContextualResource;
import org.evochora.datapipeline.api.resources.IResource;
import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.api.services.Ports.Port;
import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import com.typesafe.config.ConfigUtil;

/**
 * The bindings of one service: its block {@code resources}, which this class reads, and the objects
 * its ports are bound to.
 * <p>
 * The block has an entry for each bound port. An entry holds {@code resource}, the name of a resource of
 * the pipeline, and optionally {@code settings}, the settings of this one use, which belong to the object
 * the resource builds for it. A port set to {@code null} is not bound.
 * <p>
 * The object is created before the service is built and checks what does not depend on the class of the
 * service. The constructor of the service hands it the list of its ports, {@link #bind(Ports)}, and
 * works with the {@link BoundPorts} it gets. A resource that is an {@link IContextualResource} builds an
 * object for the binding; any other resource is handed over as it is.
 * <p>
 * Whoever has the service built closes what was bound, which {@link #bound()} and {@link #release()}
 * give, also when the constructor of the service fails.
 * <p>
 * A fault of the block is an {@link InvalidConfigurationException} that does not name the service:
 * whoever has the service built puts its name before the message.
 * <p>
 * <strong>Thread Safety:</strong> binding and releasing belong to the one thread that builds the
 * service; {@link #bound()} may be called from any thread.
 */
public final class ServiceBindings {

    private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
    private static final String RESOURCES = KEYS.add("resources");

    /** The entry of one port. */
    private static final class Binding {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
        private static final String RESOURCE = KEYS.add("resource");
        private static final String SETTINGS = KEYS.add("settings");

        private final ConfigReader reader;

        /** The name of the resource the port is bound to. */
        private final String resource;

        /** The settings of this use of the resource, as they stand; empty where the entry has none. */
        private final Config settings;

        private Binding(ConfigReader reader) {
            this.reader = reader;
            resource = reader.requiredString(RESOURCE);
            settings = reader.optional(SETTINGS, reader::freeBlock).orElse(ConfigFactory.empty());
        }

        /** Says that the resource the entry names cannot be bound. */
        private InvalidConfigurationException invalidResource(String reason) {
            return reader.invalid(RESOURCE, "names '" + resource + "', which " + reason);
        }
    }

    private final String serviceName;

    /** Reads the block {@code resources} from the outside, so that a message names a port by its path. */
    private final ConfigReader reader;

    private final Map<String, IResource> resources;
    private final Set<String> excludedResources;

    /** The entries of the bound ports by the name of the port, in alphabetical order. */
    private final Map<String, Binding> bindings = new LinkedHashMap<>();

    private final List<ResourceBinding> bound = new CopyOnWriteArrayList<>();

    /**
     * Reads the bindings of a service and checks that each names a resource of the pipeline.
     *
     * @param serviceName the name of the service
     * @param block the block {@code resources} of the service; may be empty
     * @param resources the resources that are built, by their names
     * @param excludedResources the names of the resources that are defined and not built
     * @throws InvalidConfigurationException if an entry is no block, lacks {@code resource}, holds an
     *                                       unknown setting or one of the wrong type, or names a
     *                                       resource that is not defined; the message names the setting
     */
    public ServiceBindings(String serviceName, Config block, Map<String, IResource> resources,
                           Set<String> excludedResources) {
        this.serviceName = serviceName;
        this.reader = ConfigReader.ofEntry(block.atKey(RESOURCES), KEYS);
        this.resources = resources;
        this.excludedResources = excludedResources;
        for (String port : reader.optionalEntryNames(RESOURCES).orElseThrow()) {
            Binding binding = new Binding(reader.block(ConfigUtil.joinPath(RESOURCES, port), Binding.KEYS));
            if (!resources.containsKey(binding.resource) && !excludedResources.contains(binding.resource)) {
                throw binding.invalidResource("is no resource of the pipeline");
            }
            bindings.put(port, binding);
        }
    }

    /**
     * Checks that every resource the service binds is built, which has to hold when the service is built.
     *
     * @throws InvalidConfigurationException if a binding names an excluded resource; the message names
     *                                       the setting and the resource
     */
    public void requireBuiltResources() {
        for (Binding binding : bindings.values()) {
            if (excludedResources.contains(binding.resource)) {
                throw binding.invalidResource("setting 'startup.excluded-resources' excludes");
            }
        }
    }

    /**
     * Binds the ports of the service: obtains for every port the block names the object the service
     * works with there. Called by the constructor of the service.
     *
     * @param ports the ports of the service
     * @return the bound ports
     * @throws InvalidConfigurationException if the block names a port the service does not have, a
     *                                       resource cannot be bound as the interface of its port, or
     *                                       the settings of a use are rejected; the message names the
     *                                       setting or the port
     * @throws RuntimeException if a resource cannot build the object for another cause
     */
    public BoundPorts bind(Ports ports) {
        ConfigReader portReader = reader.block(RESOURCES, ports.names());
        Map<String, IResource> objects = new LinkedHashMap<>();
        for (Port<?> port : ports.all()) {
            Binding binding = bindings.get(port.name());
            if (binding != null) {
                objects.put(port.name(), bind(port, binding));
            }
        }
        return new BoundPorts(portReader, objects);
    }

    private IResource bind(Port<?> port, Binding binding) {
        ResourceContext context = new ResourceContext(
            serviceName, port.name(), port.requiredInterface(), binding.resource, binding.settings);
        IResource object = objectFor(context).orElseThrow(() ->
            binding.invalidResource("cannot be bound as " + port.requiredInterface().getName()));
        bound.add(new ResourceBinding(context, object));
        return object;
    }

    /** Obtains the object of a binding, or an empty value if the resource does not have the interface. */
    private Optional<? extends IResource> objectFor(ResourceContext context) {
        IResource resource = resources.get(context.resourceName());
        try {
            if (resource instanceof IContextualResource contextual) {
                return contextual.getWrappedResource(context);
            }
            if (!context.requiredInterface().isInstance(resource)) {
                return Optional.empty();
            }
            // The resource itself is bound: nothing is built for this use, so it has no settings
            ConfigReader.ofEntry(context.settings(), new ConfigReader.Keys());
            return Optional.of(resource);
        } catch (InvalidConfigurationException e) {
            throw new InvalidConfigurationException("port '" + context.portName() + "': " + e.getMessage(), e);
        }
    }

    /**
     * Returns what is bound at present.
     *
     * @return the bindings made since the last {@link #release()}, as an unmodifiable copy; empty while
     *         the service has not been built
     */
    public List<ResourceBinding> bound() {
        return List.copyOf(bound);
    }

    /**
     * Gives up what is bound: it belongs to the caller now, who closes it.
     *
     * @return the bindings made since the last call, unmodifiable; may be empty
     */
    public List<ResourceBinding> release() {
        List<ResourceBinding> released = bound();
        bound.clear();
        return released;
    }

    /**
     * The ports of a service with the objects they are bound to. Only {@link ServiceBindings#bind(Ports)}
     * creates it, so whoever holds one works with bindings that have been checked.
     * <p>
     * <strong>Thread Safety:</strong> immutable; the objects are as thread-safe as their resources make
     * them.
     */
    public static final class BoundPorts {

        private final ConfigReader reader;
        private final Map<String, IResource> objects;

        private BoundPorts(ConfigReader reader, Map<String, IResource> objects) {
            this.reader = reader;
            this.objects = objects;
        }

        /**
         * Returns the object bound to a port the service cannot work without.
         *
         * @param <T> the type the service works with at the port
         * @param port the port, one of the list that was bound
         * @return the object
         * @throws InvalidConfigurationException if the port is not bound; the message names the port
         */
        public <T> T required(Port<T> port) {
            return optional(port).orElseThrow(() -> invalid(port, "is missing"));
        }

        /**
         * Returns the object bound to a port the service cannot work without because of one of its
         * settings.
         *
         * @param <T> the type the service works with at the port
         * @param port the port, one of the list that was bound
         * @param setting the setting that needs the port, by its path in the settings of the service
         * @return the object
         * @throws InvalidConfigurationException if the port is not bound; the message names the port and
         *                                       the setting
         */
        public <T> T required(Port<T> port, String setting) {
            return optional(port).orElseThrow(() ->
                invalid(port, "is missing, but setting '" + setting + "' needs it"));
        }

        /**
         * Returns the object bound to a port the service can work without.
         *
         * @param <T> the type the service works with at the port
         * @param port the port, one of the list that was bound
         * @return the object, or an empty value if the port is not bound
         */
        @SuppressWarnings("unchecked") // The type arguments of an interface are not known at run time
        public <T> Optional<T> optional(Port<T> port) {
            return Optional.ofNullable((T) port.requiredInterface().cast(objects.get(port.name())));
        }

        /**
         * Returns the bound objects of all ports, for a service that does the same to each of them.
         *
         * @return the objects, unmodifiable; may be empty
         */
        public Collection<IResource> objects() {
            return Collections.unmodifiableCollection(objects.values());
        }

        /**
         * Returns the exception for a port whose binding breaks a rule only the service knows, such as
         * one that needs another port. The caller throws it.
         *
         * @param port the port
         * @param fault what is wrong with the binding, as the end of a sentence that begins with the
         *              port
         * @return the exception; its message names the port, followed by {@code fault} and, where the
         *         port is bound, the file and line of its entry
         */
        public InvalidConfigurationException invalid(Port<?> port, String fault) {
            return reader.invalid(port.name(), fault);
        }
    }
}
