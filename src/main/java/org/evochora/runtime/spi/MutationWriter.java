package org.evochora.runtime.spi;

import org.evochora.runtime.model.Environment;
import org.evochora.runtime.model.Molecule;
import org.evochora.runtime.model.MutationRecord;
import org.evochora.runtime.model.Organism;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.LongArrayList;

/**
 * What a birth handler writes to the environment with, passed to
 * {@link IBirthHandler#onBirth(Organism, Environment, MutationWriter)}.
 * <p>
 * A cell changes when its molecule or its owner changes. The writer writes such a cell at once, so
 * that the handler reads what it wrote, and notes it with the molecule before and after. A cell that
 * holds the molecule and has the owner it is to get is neither written nor noted.
 * <p>
 * After the call the simulation turns the noted cells into the {@link MutationRecord} of the
 * newborn, under the name of the plugin. A handler that changed no cell leaves no record.
 * <p>
 * The simulation reuses one writer for every birth, so a handler must not keep it beyond the call.
 * <p>
 * <strong>Thread Safety:</strong> Not thread-safe. Birth handlers run in the sequential post-Execute
 * phase of a tick, one at a time.
 *
 * @see IBirthHandler
 */
public final class MutationWriter {

    private final Environment environment;
    private final IntArrayList cells = new IntArrayList();
    private final IntArrayList oldValues = new IntArrayList();
    private final IntArrayList newValues = new IntArrayList();
    private final LongArrayList params = new LongArrayList();

    /**
     * Creates a writer that has noted nothing.
     *
     * @param environment the environment the birth handlers write to
     */
    public MutationWriter(Environment environment) {
        this.environment = environment;
    }

    /**
     * Writes a molecule and an owner into a cell and notes the change, or does nothing if the cell
     * holds both already.
     *
     * @param coord the coordinate of the cell, which lies within the world
     * @param molecule the molecule the cell is to hold
     * @param ownerId the organism the cell is to belong to, {@code 0} for none
     * @throws IllegalArgumentException if a component of the coordinate lies outside the world
     */
    public void setMoleculeAt(int[] coord, Molecule molecule, int ownerId) {
        int oldValue = environment.getMoleculeIntAt(coord);
        int newValue = molecule.toInt();
        if (oldValue == newValue && environment.getOwnerIdAt(coord) == ownerId) {
            return;
        }
        environment.setMoleculeAt(coord, molecule, ownerId);
        cells.add(environment.properties.toFlatIndex(coord));
        oldValues.add(oldValue);
        newValues.add(newValue);
    }

    /**
     * Appends a number that the written cells do not show, such as where a copied block was read
     * from. The plugin documents what its parameters mean and in which order it gives them.
     *
     * @param value the parameter
     */
    public void addParam(long value) {
        params.add(value);
    }

    /**
     * Adds what was noted since the last call to the newborn's mutations, if a cell was changed, and
     * begins anew.
     * <p>
     * <b>Internal use only:</b> Called by the simulation after each birth handler.
     *
     * @param plugin the name of the plugin that wrote
     * @param newborn the organism the plugin was called for
     */
    public void recordAt(String plugin, Organism newborn) {
        if (!cells.isEmpty()) {
            newborn.recordBirthMutation(new MutationRecord(plugin, cells.toIntArray(), oldValues.toIntArray(),
                newValues.toIntArray(), params.toLongArray(), newborn.getDv()));
        }
        cells.clear();
        oldValues.clear();
        newValues.clear();
        params.clear();
    }
}
