package org.evochora.datapipeline.services.analytics.plugins;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.evochora.datapipeline.api.contracts.MutationEvent;
import org.evochora.datapipeline.api.contracts.OrganismState;
import org.evochora.datapipeline.api.contracts.SimulationMetadata;
import org.evochora.datapipeline.api.contracts.SimulationPlugin;
import org.evochora.runtime.spi.IBirthHandler;

/**
 * Sorts a birth by what made the newborn's genome what it is.
 * <p>
 * <strong>The classes:</strong>
 * <ul>
 *   <li>{@code unchanged} - genome equal to the parent's, copied without a difference</li>
 *   <li>{@code bodiless} - newborn without a genome at all</li>
 *   <li>{@code no_event} - genome differs and no plugin changed it: a defective copy, or cells
 *       another organism overwrote</li>
 *   <li>{@code multiple} - two or more plugins changed this genome</li>
 *   <li>{@code plugin_<name>} - exactly this one plugin of the simulation changed this genome</li>
 * </ul>
 * A plugin's name holds no underscore, so its class never has the name of one of the other four.
 * <p>
 * <strong>How a birth is sorted.</strong> Every birth falls into exactly one class. The genome
 * decides before the mutations do: a newborn without a genome has nothing that could have varied,
 * whatever its parent carried, and one whose genome is the parent's received no variation even
 * where a plugin wrote outside the body. Only then do the plugins named at the mutations of the
 * birth decide.
 * <p>
 * This is the one place a birth is classified: the metrics that count the classes per recording and
 * the ones that name the class of a single birth read the same rule, so a class means the same
 * thing wherever it is written.
 */
final class BirthVariation {

    /** The classes every run has, in their order. */
    static final List<String> FIXED_CLASSES = List.of("unchanged", "bodiless", "no_event", "multiple");

    /**
     * What each fixed class says about a birth, as a clause that completes "a birth where ...", so
     * that a class reads the same in every table.
     */
    private static final Map<String, String> MEANINGS = Map.of(
        "unchanged", "the genome equals the parent's",
        "bodiless", "the newborn has no genome",
        "no_event", "the genome differs from the parent's and no mutation plugin changed it: "
            + "a defective copy, or cells another organism overwrote",
        "multiple", "two or more mutation plugins changed the genome");

    /** What the class of a plugin begins with; the name of the plugin follows. */
    private static final String PLUGIN_PREFIX = "plugin_";

    private BirthVariation() {
    }

    /**
     * Lists the birth handlers of a run, each of which has a class.
     *
     * @param metadata the metadata of the run
     * @return the names of the plugins, in the order they act in
     */
    static List<String> birthHandlersOf(SimulationMetadata metadata) {
        return metadata.getPluginsList().stream()
            .filter(plugin -> plugin.getInterfacesList().contains(IBirthHandler.class.getSimpleName()))
            .map(SimulationPlugin::getName)
            .toList();
    }

    /**
     * Lists the classes of a run: the fixed ones and then one per birth handler.
     *
     * @param metadata the metadata of the run
     * @return the names of the classes, in their order
     */
    static List<String> classesOf(SimulationMetadata metadata) {
        return Stream.concat(FIXED_CLASSES.stream(),
            birthHandlersOf(metadata).stream().map(BirthVariation::classOfPlugin)).toList();
    }

    /**
     * Names the class of the births only one plugin changed.
     *
     * @param plugin the name of the plugin
     * @return the name of the class
     */
    static String classOfPlugin(String plugin) {
        return PLUGIN_PREFIX + plugin;
    }

    /**
     * Says what one of the classes every run has means.
     *
     * @param fixedClass one of {@link #FIXED_CLASSES}
     * @return a clause that completes "a birth where ..."
     */
    static String meaningOf(String fixedClass) {
        return MEANINGS.get(fixedClass);
    }

    /**
     * Describes the values a column holds that names the class of a birth.
     *
     * @return one sentence per class every run has, and one for the classes of the plugins
     */
    static String describeClasses() {
        return FIXED_CLASSES.stream().map(name -> name + ": " + meaningOf(name) + ". ").collect(Collectors.joining())
            + PLUGIN_PREFIX + " followed by a name: only the mutation plugin of that name in the "
            + "configuration of the run changed the genome.";
    }

    /**
     * Finds the class one birth belongs to.
     *
     * @param org the newborn, with its genome, its parent's and the mutations of its birth
     * @return the name of the class
     */
    static String classify(OrganismState org) {
        if (org.getGenomeHash() == 0L) {
            return "bodiless";
        }
        if (org.hasParentGenomeHash() && org.getGenomeHash() == org.getParentGenomeHash()) {
            return "unchanged";
        }
        String plugin = null;
        for (MutationEvent event : org.getBirthMutationsList()) {
            if (plugin == null) {
                plugin = event.getPlugin();
            } else if (!plugin.equals(event.getPlugin())) {
                return "multiple";
            }
        }
        return plugin == null ? "no_event" : classOfPlugin(plugin);
    }

    /**
     * Builds the query the cards that follow single births read the births table with.
     * <p>
     * It selects the five columns their derivations need and leaves the genome hashes where they
     * are: a hash uses all 64 bits, which a JavaScript number cannot hold, and a query that sorts a
     * result carrying one fails in the browser's DuckDB. A derivation that needs a hash asks for it
     * as text, the way the lineage table hands its hashes over. The rows arrive in no particular
     * order, since the derivations read them as a set and not as a sequence. The founders' rows are
     * left out: the cards are about replications, and a founder was not replicated.
     * <p>
     * {@code variation} arrives as the position of the class in the list, so that the browser
     * computes over numbers, and as -1 for a class the list does not name.
     *
     * @param classes the classes of the run, in the order the card is given them
     * @return the SQL with {@code {table}} standing for the births table
     */
    static String birthsQuery(List<String> classes) {
        String names = classes.stream().map(name -> "'" + name + "'").collect(Collectors.joining(", "));
        return "SELECT birth_tick, parent_birth_tick, organism_id, parent_id, "
            + "COALESCE(list_position([" + names + "], variation), 0) - 1 AS variation "
            + "FROM {table} WHERE parent_id IS NOT NULL";
    }
}
