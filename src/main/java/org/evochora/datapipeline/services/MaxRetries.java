package org.evochora.datapipeline.services;

import java.util.Optional;
import java.util.OptionalInt;

import org.evochora.datapipeline.api.services.Ports.Port;
import org.evochora.datapipeline.api.services.ServiceBindings.BoundPorts;
import org.evochora.util.ConfigReader;

/**
 * The setting {@code max-retries} of a service that gives a message up only with a dead letter queue:
 * how often the message may fail before the service hands it to the queue.
 * <p>
 * The setting and the port {@code dlq} belong together: a service has both or neither. The setting is
 * read with the others of its block, before the ports are bound, so this object remembers where it
 * stands and checks it against the ports afterwards.
 * <p>
 * <strong>Thread Safety:</strong> immutable.
 */
public final class MaxRetries {

    private final ConfigReader reader;
    private final String key;
    private final Optional<Integer> value;

    /**
     * Reads the setting, for the settings class of the service.
     *
     * @param reader the reader of the block the setting stands in
     * @param key the key of the setting
     * @throws org.evochora.util.InvalidConfigurationException if the setting is there and is no whole number of at
     *                                       least 0; the message names the setting
     */
    public MaxRetries(ConfigReader reader, String key) {
        this.reader = reader;
        this.key = key;
        this.value = reader.optional(key, setting -> reader.requiredInt(setting, 0));
    }

    /**
     * Returns the value of the setting, after making sure that it is there exactly if the dead letter
     * queue is bound.
     *
     * @param ports the bound ports of the service
     * @param dlq the port of the dead letter queue
     * @return how often a message may fail, where 0 gives it up at its first failure; an empty value if
     *         no dead letter queue is bound
     * @throws org.evochora.util.InvalidConfigurationException if one of the two is there and the other is not; the
     *                                       message names both
     */
    public OptionalInt boundTogetherWith(BoundPorts ports, Port<?> dlq) {
        boolean bound = ports.optional(dlq).isPresent();
        if (bound && value.isEmpty()) {
            throw ports.invalid(dlq, "needs setting '" + key + "', which is missing");
        }
        if (!bound && value.isPresent()) {
            throw reader.invalid(key, "needs setting 'resources.dlq', which is missing");
        }
        return value.map(OptionalInt::of).orElseGet(OptionalInt::empty);
    }
}
