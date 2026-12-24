package org.evochora.datapipeline.api.services;

/**
 * The core interface for all services in the data pipeline.
 * <p>
 * Services are the primary components of the pipeline, responsible for
 * processing data. Each service has a well-defined lifecycle (start, stop,
 * pause, resume) and provides status information. All services must have a
 * specific constructor signature, through which {@link ServiceDefinition} builds them.
 * <p>
 * A service that cannot be built or started throws from its constructor or its {@link #start()},
 * with a message that says what is wrong and does not name the service: the ServiceManager puts
 * {@code Service '<name>': } before it.
 */
public interface IService {

    /**
     * Indicates what a service is currently doing, used by stop() to decide
     * whether an immediate interrupt is safe.
     * <p>
     * WAITING means the service is idle or blocked on a receive/poll call and
     * can be interrupted without risk. PROCESSING means the service is actively
     * writing to storage or database — an interrupt could corrupt NIO channels,
     * so the service needs a grace period to finish its current write.
     */
    enum ShutdownPhase {
        /** Service is idle or blocked on a receive/poll — safe to interrupt immediately. */
        WAITING,
        /** Service is actively writing to storage/database — needs grace period. */
        PROCESSING
    }

    /**
     * The operational state of a service.
     */
    enum State {
        /**
         * The service is not running and must be started to become active.
         */
        STOPPED,
        /**
         * The service is actively processing data.
         */
        RUNNING,
        /**
         * The service is temporarily suspended but can resume its work.
         */
        PAUSED,
        /**
         * The service has encountered a fatal error and cannot continue.
         */
        ERROR
    }

    /**
     * Starts the service, transitioning it to the RUNNING state.
     * This method should be idempotent.
     */
    void start();

    /**
     * Stops the service, transitioning it to the STOPPED state.
     * This method should be idempotent.
     */
    void stop();

    /**
     * Pauses the service, transitioning it to the PAUSED state.
     * The service should be able to resume from where it left off.
     */
    void pause();

    /**
     * Resumes a paused service, transitioning it back to the RUNNING state.
     */
    void resume();

    /**
     * Returns the current state of the service.
     *
     * @return The current {@link State}.
     */
    State getCurrentState();

    /**
     * Returns the current shutdown phase of the service.
     * <p>
     * Used by stop() to decide whether to interrupt the service thread immediately
     * (WAITING) or wait for a grace period (PROCESSING).
     *
     * @return The current {@link ShutdownPhase}.
     */
    ShutdownPhase getShutdownPhase();

}