package org.evochora.datapipeline.backends.artemis;

/**
 * Says that an embedded broker did not start because another broker holds its data directory: the
 * broker waited for the lock on the directory as long as its settings say, and the other broker did
 * not let go. The broker has been stopped again before this is thrown; nothing of it runs.
 * <p>
 * Whoever starts the broker knows the cause from this type and names the directory it carries.
 */
public class BrokerDataDirectoryInUseException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** The data directory the broker could not lock. */
    private final String dataDirectory;

    /**
     * Creates the report that a broker's data directory is held by another broker.
     *
     * @param dataDirectory the data directory the broker could not lock, as its settings name it
     * @param cause the failure Artemis reported when the wait ran out
     */
    BrokerDataDirectoryInUseException(String dataDirectory, Throwable cause) {
        super("The data directory " + dataDirectory + " of the embedded broker is held by another broker", cause);
        this.dataDirectory = dataDirectory;
    }

    /**
     * Returns the data directory the broker could not lock.
     *
     * @return the directory, as the broker's settings name it
     */
    public String dataDirectory() {
        return dataDirectory;
    }
}
