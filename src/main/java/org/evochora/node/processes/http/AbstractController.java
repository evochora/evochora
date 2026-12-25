package org.evochora.node.processes.http;

import org.evochora.node.spi.ControllerDependencies;
import org.evochora.node.spi.IController;

/**
 * An abstract base class for {@link IController} implementations. It holds what the HTTP server hands
 * its controllers to work with. It knows no setting of any controller: each reads its own in its
 * constructor.
 */
public abstract class AbstractController implements IController {

    /**
     * What the HTTP server hands its controllers to work with. It is shared by all controllers of the
     * server, and it may be asked while requests are being served.
     */
    protected final ControllerDependencies dependencies;

    /**
     * Constructs a new AbstractController.
     *
     * @param dependencies what the HTTP server hands its controllers to work with
     */
    protected AbstractController(final ControllerDependencies dependencies) {
        this.dependencies = dependencies;
    }
}
