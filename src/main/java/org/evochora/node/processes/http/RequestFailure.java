package org.evochora.node.processes.http;

import org.evochora.datapipeline.api.memory.SimulationParameters;
import org.evochora.util.CauseChain;
import org.slf4j.Logger;

/**
 * Logs a request that failed for a reason no handler anticipated, the same way for every
 * controller and for the server.
 * <p>
 * A full heap is a known cause: its line names the heap and what to do, without a stack trace. Any
 * other failure has an unknown cause and is logged with its stack trace.
 * <p>
 * <strong>Thread Safety:</strong> stateless.
 */
public final class RequestFailure {

    private RequestFailure() {
    }

    /**
     * Logs the failure of a request at ERROR.
     *
     * @param log       the logger of the class that caught the failure
     * @param what      what failed, as the line starts, such as "Unhandled exception"
     * @param path      the path of the request
     * @param reference the reference the answer to the client carries, or null when it carries none
     * @param failure   what the handler threw
     */
    public static void log(final Logger log, final String what, final String path, final String reference,
                           final Throwable failure) {
        final String request = reference == null ? path : path + " [" + reference + "]";
        if (CauseChain.root(failure) instanceof OutOfMemoryError) {
            log.error("Request {} ran out of memory (heap {}): start again with a larger heap (-Xmx)", request,
                SimulationParameters.formatBytes(Runtime.getRuntime().maxMemory()));
        } else {
            log.error("{} for request {}", what, request, failure);
        }
    }
}
