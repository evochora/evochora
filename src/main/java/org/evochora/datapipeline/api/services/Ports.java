package org.evochora.datapipeline.api.services;

import java.util.ArrayList;
import java.util.List;

import org.evochora.util.ConfigReader;

/**
 * The ports of a service class: the names under which the block {@code resources} of a service binds
 * resources, each with the interface the service works with there.
 * <p>
 * A service class declares one such list before the constants of its ports; each constant enters its
 * port as it is defined, and the public constructor binds the list:
 * <pre>{@code
 * private static final Ports PORTS = new Ports();
 * private static final Port<IBatchStorageWrite> STORAGE = PORTS.add("storage", IBatchStorageWrite.class);
 * }</pre>
 * The list of a class whose base class has ports begins with those of the base class. A service
 * without ports binds an empty list, so that every binding of its block is rejected.
 * <p>
 * The list does not say whether a port has to be bound: that stands where the service asks for it, with
 * {@link ServiceBindings.BoundPorts#required(Port)} or {@link ServiceBindings.BoundPorts#optional(Port)}.
 * <p>
 * <strong>Thread Safety:</strong> not thread-safe while ports are entered. A list that is filled during
 * the static initialisation of the class that declares it, and only read afterwards, may be read by any
 * thread.
 */
public final class Ports {

    /** The names of the ports, as the keys the block {@code resources} knows. */
    private final ConfigReader.Keys names;

    private final List<Port<?>> ports;

    /**
     * Creates a list without ports.
     */
    public Ports() {
        names = new ConfigReader.Keys();
        ports = new ArrayList<>();
    }

    /**
     * Creates a list that begins with the ports of another one, which stays as it is.
     *
     * @param base the list to begin with; must not be null
     */
    public Ports(Ports base) {
        names = new ConfigReader.Keys(base.names);
        ports = new ArrayList<>(base.ports);
    }

    /**
     * Enters a port of the service.
     *
     * @param <T> the type the service works with at the port, the interface with its type arguments
     *            where it has any
     * @param name the name of the port, its key in the block {@code resources}
     * @param requiredInterface the interface that is asked of the resource bound to the port
     * @return the port, so that the constant that names it can be defined by this call
     * @throws IllegalStateException if a port of that name was entered before
     */
    public <T> Port<T> add(String name, Class<? super T> requiredInterface) {
        Port<T> port = new Port<>(names.add(name), requiredInterface);
        ports.add(port);
        return port;
    }

    /**
     * Returns the names of the ports.
     *
     * @return the names, as the keys the block {@code resources} knows
     */
    ConfigReader.Keys names() {
        return names;
    }

    /**
     * Returns the ports in the order they were entered in, those of a base class first.
     *
     * @return the ports; not to be changed
     */
    List<Port<?>> all() {
        return ports;
    }

    /**
     * A port of a service: its name and the interface the service works with there.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     *
     * @param <T> the type the service works with at the port
     */
    public static final class Port<T> {

        private final String name;
        private final Class<? super T> requiredInterface;

        private Port(String name, Class<? super T> requiredInterface) {
            this.name = name;
            this.requiredInterface = requiredInterface;
        }

        /**
         * Returns the name of the port.
         *
         * @return the key of the port in the block {@code resources}
         */
        String name() {
            return name;
        }

        /**
         * Returns the interface that is asked of the resource bound to the port.
         *
         * @return the interface
         */
        Class<? super T> requiredInterface() {
            return requiredInterface;
        }
    }
}
