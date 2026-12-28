package org.evochora.datapipeline.services;

import com.typesafe.config.Config;
import org.evochora.runtime.model.Environment;
import org.evochora.runtime.model.Molecule;
import org.evochora.runtime.model.Organism;
import org.evochora.runtime.spi.IRandomProvider;
import org.evochora.runtime.spi.MutationWriter;
import org.evochora.runtime.spi.IBirthHandler;

/**
 * A birth handler that changes one cell for every newborn, so that an engine test can watch
 * where the records go without a real mutation plugin having to fire.
 * <p>
 * The engine instantiates plugins by class name through the two-argument constructor every
 * simulation plugin has; both arguments are accepted and ignored.
 */
public final class RecordingBirthHandlerTestPlugin implements IBirthHandler {

    public RecordingBirthHandlerTestPlugin(IRandomProvider randomProvider, Config config) {
        // Stateless: neither argument is needed
    }

    @Override
    public void onBirth(Organism child, Environment environment, MutationWriter writer) {
        writer.setMoleculeAt(new int[environment.getShape().length], new Molecule(org.evochora.runtime.Config.TYPE_DATA, 1), child.getId());
    }

    @Override
    public byte[] saveState() {
        return new byte[0];
    }

    @Override
    public void loadState(byte[] state) {
        // Stateless
    }
}
