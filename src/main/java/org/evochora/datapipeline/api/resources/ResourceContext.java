package org.evochora.datapipeline.api.resources;

import java.util.Map;
import java.util.OptionalInt;

/**
 * Provides context information to a resource during the dependency injection process.
 * <p>
 * This context allows a resource to understand how it is being used by a service,
 * enabling the creation of specialized wrappers or configurations. For example, a
 * resource might behave differently if it's used as an input ("queue-in") versus an
 * output ("storage-readonly"). URI parameters allow fine-tuning of the resource
 * behavior on a per-binding basis.
 * <p>
 * The usageType can be null for non-contextual resources (e.g., IdempotencyTracker)
 * that have only one usage mode and don't require wrapper selection. Contextual resources
 * (e.g., queues, storage) require a non-null usageType and will throw an exception if null.
 * <p>
 * A parameter that must be a positive whole number is read through
 * {@link #positiveIntParameter(String)}, which rejects any other value of it.
 *
 * @param serviceName The name of the service requesting the resource.
 * @param portName    The logical port within the service that this resource will be connected to.
 * @param usageType    A string describing the intended use of the resource (e.g., "queue-in"), or null for non-contextual resources.
 * @param resourceName The name of the resource being connected to.
 * @param parameters   URI parameters for fine-tuning resource behavior (e.g., window=30, batch=100).
 */
public record ResourceContext(
        String serviceName,
        String portName,
        String usageType,
        String resourceName,
        Map<String, String> parameters
) {

    /**
     * Reads a parameter of the binding that must be a positive whole number.
     *
     * @param name the name of the parameter, such as {@code metricsWindowSeconds}
     * @return the value of the parameter, or an empty value if the binding does not name it
     * @throws IllegalArgumentException if the binding names the parameter with a value that is no
     *                                  positive whole number; the message names the parameter, the
     *                                  service, the resource and the value
     */
    public OptionalInt positiveIntParameter(String name) {
        String value = parameters.get(name);
        if (value == null) {
            return OptionalInt.empty();
        }
        int number;
        try {
            number = Integer.parseInt(value);
        } catch (NumberFormatException e) {
            number = 0;
        }
        if (number <= 0) {
            throw new IllegalArgumentException(String.format(
                "%s must be a positive whole number in the binding of service '%s' to resource '%s', but is '%s'.",
                name, serviceName, resourceName, value));
        }
        return OptionalInt.of(number);
    }
}