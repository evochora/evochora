package org.evochora.datapipeline.resources.storage.wrappers;

import java.io.IOException;

import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.api.resources.storage.IBatchStorageRun;
import org.evochora.datapipeline.api.resources.storage.IResourceBatchStorageRead;

/**
 * Monitored wrapper for the binding of a storage that assigns the run of a name.
 * <p>
 * It is the reader of {@link MonitoredBatchStorageReader}, with its reads counted as for a reader,
 * and passes on the operations of {@link IBatchStorageRun} that enter the run id of a name and tell
 * the identifier of the storage. One object serves the binding.
 * <p>
 * <strong>Thread Safety:</strong> Thread-safe; it holds nothing but the metrics of its reads and
 * delegates to thread-safe storage.
 */
public class MonitoredBatchStorageRun extends MonitoredBatchStorageReader implements IBatchStorageRun {

    private final IBatchStorageRun runDelegate;

    /**
     * Wraps a storage for one service binding that assigns the run of a name.
     * <p>
     * The wrapper counts and times the reads it forwards; it holds no I/O resources and never
     * closes the delegate.
     *
     * @param delegate      the storage every call is forwarded to
     * @param context       the binding, whose settings may name the window of the metrics
     * @param windowSeconds the seconds over which the sliding metric windows average where the
     *                      binding names none
     * @param <S>           the type of the storage, which reads and assigns runs
     * @throws org.evochora.util.InvalidConfigurationException if the settings of the binding are rejected
     */
    public <S extends IResourceBatchStorageRead & IBatchStorageRun> MonitoredBatchStorageRun(S delegate,
            ResourceContext context, int windowSeconds) {
        super(delegate, context, windowSeconds);
        this.runDelegate = delegate;
    }

    @Override
    public String enterRunId(String name, String runId) throws IOException {
        return runDelegate.enterRunId(name, runId);
    }

    @Override
    public String identifier() throws IOException {
        return runDelegate.identifier();
    }
}
