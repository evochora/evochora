package org.evochora.datapipeline.utils;

import org.evochora.datapipeline.api.contracts.StoredMutationEvents;
import org.evochora.runtime.label.LabelRewrite;

/**
 * The label namespace a body's LABEL and LABELREF molecules stand in, read from the births of its
 * ancestry.
 * <p>
 * Every newborn's labels and label references are XOR-masked once at birth
 * ({@link LabelRewrite}), and every descendant's again at its own birth. A label value in a
 * body therefore equals the value the compiler gave it only for a founding organism; in every
 * later body it carries the masks of all births in between. XOR composes those masks exactly:
 * they are their own inverse and they commute, so one composed mask turns a value of one namespace
 * into the other and back.
 * <p>
 * A value a mutation plugin <em>recorded</em> at a birth is moved by the mask of that birth and of
 * every later one: the simulation rewrites the labels of a newborn after all its birth handlers.
 * <p>
 * <strong>Thread Safety:</strong> Stateless; all methods are static and operate only on their
 * arguments.
 */
public final class LabelNamespaceMask {

    private LabelNamespaceMask() {
        // Utility class
    }

    /**
     * Composes the mask that turns a compiled label value into the value it has in the body of an
     * organism whose ancestry is given.
     *
     * @param chain The births of an ancestry, each with the label mask it applied, in any order —
     *              XOR does not depend on it
     * @return The composed mask, zero for an ancestry that never rewrote a label
     */
    public static int ofChain(Iterable<StoredMutationEvents> chain) {
        int composed = 0;
        for (final StoredMutationEvents events : chain) {
            composed ^= events.getLabelMask();
        }
        return composed;
    }
}
