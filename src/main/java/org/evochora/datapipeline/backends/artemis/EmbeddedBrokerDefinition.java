package org.evochora.datapipeline.backends.artemis;

import com.typesafe.config.Config;

/**
 * The read and checked settings of one embedded broker, which carry them from
 * {@link EmbeddedBrokerRegistry#readSettings(String, Config)} to
 * {@link EmbeddedBrokerRegistry#ensureStarted(EmbeddedBrokerDefinition)}.
 * <p>
 * Reading and starting are two steps, so that whoever starts a broker finds a fault of its settings
 * when it reads them, before anything is started. The definition offers its holder nothing but
 * that hand-over: what the settings hold is the business of the registry.
 * <p>
 * <strong>Thread Safety:</strong> immutable.
 */
public final class EmbeddedBrokerDefinition {

    /** The settings of the broker, as they were read. */
    private final EmbeddedBrokerSettings settings;

    /**
     * Creates the definition of a broker from its read settings.
     *
     * @param settings the settings of the broker, as they were read
     */
    EmbeddedBrokerDefinition(EmbeddedBrokerSettings settings) {
        this.settings = settings;
    }

    /**
     * Returns the settings of the broker.
     *
     * @return the settings, as they were read
     */
    EmbeddedBrokerSettings settings() {
        return settings;
    }
}
