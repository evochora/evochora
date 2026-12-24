package org.evochora.util;

/**
 * Says that {@link ConfigReader} has rejected the configuration: a setting is missing, unknown, of the
 * wrong type or breaks a rule of the class that reads it.
 * <p>
 * The message is complete. It is one line that names the setting and, where the value comes from a
 * single line of a file, that file and line, as {@link ConfigReader} describes it. Whoever builds a
 * component from its settings catches this type to report a fault of the configuration as a known
 * cause, without a stack trace.
 * <p>
 * It is no {@link IllegalArgumentException}: such an exception may come from any wrong call, and
 * whoever handles a fault of the configuration must not take a defect of the program for one.
 * <p>
 * <strong>Thread Safety:</strong> as thread-safe as any exception; the class adds no state.
 */
public final class InvalidConfigurationException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /**
     * Creates the report of a fault of the configuration.
     *
     * @param message what is wrong, as one line that names the setting and its place
     */
    public InvalidConfigurationException(String message) {
        super(message);
    }

    /**
     * Creates the report of a fault of the configuration that another exception showed.
     *
     * @param message what is wrong, as one line that names the setting and its place
     * @param cause the exception that showed the fault
     */
    public InvalidConfigurationException(String message, Throwable cause) {
        super(message, cause);
    }
}
