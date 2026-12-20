package org.evochora.datapipeline;

/**
 * The start of the pipeline that ends for a known cause: a setting of the block {@code pipeline}
 * that cannot be read, a resource whose initializer cannot be run or that cannot be built, a
 * service entry that cannot be used, a name in the startup sequence that is not defined, or a
 * service of the startup sequence that cannot start for a cause the {@link ServiceManager}
 * recognises.
 * <p>
 * The message is complete and says what cannot be read, built or started, so that it can be
 * reported as one line without a stack trace. When the {@link ServiceManager} throws it, it has
 * stopped the services it started and closed the resources it built.
 */
public class PipelineStartException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /**
     * Creates the end of a start for a known cause that reached the service manager as an
     * exception.
     *
     * @param message what cannot be read, built or started
     * @param cause the exception that reported the cause
     */
    PipelineStartException(String message, Throwable cause) {
        super(message, cause);
    }

    /**
     * Creates the end of a start for a known cause the service manager found itself.
     *
     * @param message what cannot be read, built or started
     */
    PipelineStartException(String message) {
        super(message);
    }
}
