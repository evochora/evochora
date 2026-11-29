package org.evochora.datapipeline.api.resources.analytics;

import java.io.IOException;

/**
 * Says that an analytics store holds nothing under the run or the table it was asked for.
 * <p>
 * It is an {@link IOException} so that a caller who treats every failure of the store alike needs
 * no second handler, and a type of its own so that a caller who answers "not found" can tell it
 * from a store that cannot be read.
 */
public class AnalyticsNotFoundException extends IOException {

    private static final long serialVersionUID = 1L;

    /**
     * Creates the exception.
     *
     * @param message What was asked for and not found, naming the run and, where one was asked
     *                for, the table
     */
    public AnalyticsNotFoundException(String message) {
        super(message);
    }
}
