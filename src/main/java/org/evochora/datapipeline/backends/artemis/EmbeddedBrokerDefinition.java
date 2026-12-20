package org.evochora.datapipeline.backends.artemis;

import com.typesafe.config.Config;

/**
 * The read and checked options of one embedded broker, which carry them from
 * {@link EmbeddedBrokerRegistry#readOptions(String, Config)} to
 * {@link EmbeddedBrokerRegistry#ensureStarted(EmbeddedBrokerDefinition)}.
 * <p>
 * Reading and starting are two steps, so that whoever starts a broker finds a fault of its options
 * when it reads them, before anything is started. The definition offers its holder nothing but
 * that hand-over: what the options hold is the business of the registry.
 * <p>
 * <strong>Thread Safety:</strong> immutable.
 */
public final class EmbeddedBrokerDefinition {

    /** The options of the broker, as they were read. */
    private final EmbeddedBrokerOptions options;

    /**
     * Creates the definition of a broker from its read options.
     *
     * @param options the options of the broker, as they were read
     */
    EmbeddedBrokerDefinition(EmbeddedBrokerOptions options) {
        this.options = options;
    }

    /**
     * Returns the options of the broker.
     *
     * @return the options, as they were read
     */
    EmbeddedBrokerOptions options() {
        return options;
    }
}
