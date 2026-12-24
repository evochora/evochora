package org.evochora.cli.spi;

/**
 * A fault in the configuration of a command, such as a setting that is missing, unknown or has a
 * value the command cannot use, or in the configuration the commands are built from. Its message is
 * complete: it names the command by its entry under {@code commandline.commands}, or the block at
 * fault, and says what is wrong, so that it is reported as it stands, without a stack trace.
 */
public class CommandConfigurationException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /**
     * Creates the exception.
     *
     * @param message the complete message, naming the command by its entry or the block at fault
     */
    public CommandConfigurationException(String message) {
        super(message);
    }

    /**
     * Creates the exception for a fault found as another exception.
     *
     * @param message the complete message, naming the command by its entry or the block at fault
     * @param cause the exception the fault was found as
     */
    public CommandConfigurationException(String message, Throwable cause) {
        super(message, cause);
    }
}
