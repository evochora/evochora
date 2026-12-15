package org.evochora.datapipeline.api.resources.topics;

import org.evochora.datapipeline.api.resources.IResource;

/**
 * A topic, or a reader or writer of one, that works on the messages of one simulation run.
 * <p>
 * A topic keeps the messages of each run apart from those of every other run, so that a reader
 * never receives a message of another run. Whoever sends or receives therefore names the run
 * first, through {@link #setSimulationRun(String)}.
 * <p>
 * The readers and writers bound to one topic resource share its run. Naming the run on one of
 * them names it for the resource and for all the others, whether they were bound before or are
 * bound afterwards.
 */
public interface ISimulationRunAwareTopic extends IResource {
    /**
     * Names the simulation run whose messages are sent and received from here on.
     * <p>
     * Must be called before the first message is sent or received. Naming the same run again
     * finishes a setup that an earlier call did not complete, and otherwise changes nothing.
     * <p>
     * <strong>Disturbance:</strong> the call returns once the topic is set up for the run. A
     * disturbance of what lies behind the topic, such as a broker that cannot be reached, is
     * waited through. While one caller sets the topic up, the others wait for it; a caller that
     * is interrupted leaves, and the next one sets the topic up.
     *
     * @param simulationRunId the id of the run
     * @throws IllegalArgumentException if the id is null or blank
     * @throws IllegalStateException if another run has been named before; the run of a topic
     *                               resource cannot be changed
     * @throws InterruptedException if interrupted while waiting; the topic is then not set up
     *                              for the run by this call
     */
    void setSimulationRun(String simulationRunId) throws InterruptedException;
}

