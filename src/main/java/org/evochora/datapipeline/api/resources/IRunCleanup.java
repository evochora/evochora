package org.evochora.datapipeline.api.resources;

import java.io.IOException;
import java.util.List;

/**
 * A resource that holds data of runs and can remove what it holds of one of them.
 * <p>
 * The {@code cleanup} command works on every configured resource that offers this: it asks each
 * for the runs it holds data of and has it remove those that are to go. How the data of a run is
 * kept, and so how it is removed, is known to the resource alone.
 * <p>
 * Removing is for a run nothing works on: the command runs while no node does. A resource does
 * not guard a removal against a writer of the same run.
 * <p>
 * <strong>Thread Safety:</strong> Implementations are thread-safe.
 */
public interface IRunCleanup extends IResource {

    /**
     * Tells where the resource keeps its data, in the form its user knows it by: a path, or the
     * address of a connection. The {@code cleanup} command prints it over what it does there.
     *
     * @return The place of the data
     */
    String getLocation();

    /**
     * Lists the runs the resource holds data of.
     *
     * @return The run ids, in no particular order
     * @throws IOException if the resource cannot be read
     */
    List<String> listRunIds() throws IOException;

    /**
     * Removes everything the resource holds of a run. Afterwards the run is not listed, and the
     * resource answers for it as for a run it never held; the data of other runs is untouched. A
     * run the resource holds nothing of is left as it is, so removing a run twice does no harm.
     *
     * @param runId The run to remove
     * @throws IllegalArgumentException if the run id is none the resource takes
     * @throws IOException              if the data cannot be removed
     */
    void deleteRun(String runId) throws IOException;
}
