package org.evochora.datapipeline.api.resources.storage;

import java.io.IOException;

/**
 * The binding of a storage for whoever assigns the run of a name: it reads the storage as
 * {@link IBatchStorageRead} does, fixes which run id belongs to a name, and tells which storage it
 * is.
 * <p>
 * <strong>One run per name.</strong> The run id of a name is entered once and kept: whoever enters
 * one first fixes it, and every caller that enters a run id for the same name afterwards, or at the
 * same moment, gets that first run id back. Two callers that start a run with the same new name at
 * the same moment therefore continue one run, whichever of them entered it.
 * <p>
 * <strong>Identifier.</strong> Every storage that has been handed out for writing carries an
 * identifier that stays the same for as long as the storage exists, and that tells it apart from
 * every other storage.
 * <p>
 * <strong>Thread Safety:</strong> All methods are thread-safe, among the threads of one process as
 * among processes that use the same storage.
 * <p>
 * <strong>Usage Pattern:</strong> This interface is injected into services via usage type
 * "storage-run:resourceName".
 */
public interface IBatchStorageRun extends IBatchStorageRead {

    /**
     * Enters a run id for a name, unless a run id is entered for it already, and returns the run id
     * that is entered.
     * <p>
     * The step is indivisible: of all callers that enter a run id for the same name, the first
     * fixes it, and each of them, the first included, gets that run id back. A caller learns whether
     * its own run id was entered by comparing the answer with it.
     *
     * @param name The name of the run, by the rule of
     *             {@link org.evochora.datapipeline.utils.RunIds#requireValidName(String)}
     * @param runId The run id to enter; it must be a run id that states this name
     * @return The run id entered for the name: the caller's, or the one entered before
     * @throws IOException If storage access fails, or the run id could not be entered
     * @throws IllegalArgumentException If the name breaks the rule of a name, or the run id is no
     *         run id or states another name
     */
    String enterRunId(String name, String runId) throws IOException;

    /**
     * Returns the identifier of the storage.
     *
     * @return The identifier, the same on every call and for every resource on the same storage
     * @throws IOException If the identifier cannot be read
     * @throws IllegalStateException If the storage has none
     */
    String identifier() throws IOException;
}
