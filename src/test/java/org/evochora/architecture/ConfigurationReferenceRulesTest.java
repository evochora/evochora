package org.evochora.architecture;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.ConfigException;
import com.typesafe.config.ConfigFactory;
import com.typesafe.config.ConfigList;
import com.typesafe.config.ConfigObject;
import com.typesafe.config.ConfigRenderOptions;
import com.typesafe.config.ConfigUtil;
import com.typesafe.config.ConfigValue;

/**
 * Keeps every service, resource, process and command of the shipped configuration independent of
 * the settings of every other one.
 * <p>
 * An <em>entry</em> is one named service, resource, process or command:
 * {@code pipeline.services.<name>}, {@code pipeline.resources.<name>},
 * {@code node.processes.<name>} or {@code commandline.commands.<name>}. A substitution
 * ({@code ${path}} or {@code ${?path}}) in {@code reference.conf} is allowed when
 * <ol>
 *   <li>its target lies in the top-level block {@code shared}, which holds what several parts
 *       refer to;</li>
 *   <li>it stands inside an entry and its target lies inside the same entry;</li>
 *   <li>it is the value of an entry itself, possibly with a block merged over it, and its target is
 *       exactly another entry beside it: the entry is a copy of that one.</li>
 * </ol>
 * Everything else is forbidden: a reference from inside one entry to the inside of another, from a
 * place outside every entry into an entry, and from one top-level block into another. A reference
 * that stands in a top-level block but in no entry may point only into {@code shared}. So no
 * service, resource, process or command depends on the settings of another one, and each of them
 * can be changed or taken out without touching the others.
 * <p>
 * Two kinds of substitution are allowed besides, each named in a list of its own: a target that is
 * no path of the configuration but a system property or an environment variable, and a block
 * handed as a whole to who reads it. These are exactly three: the block {@code pipeline} as the
 * settings of the pipeline process of the node, {@code node.processes.pipeline.settings}; the
 * resources of the pipeline as the setting {@code resources} of a command,
 * {@code commandline.commands.<name>.settings.resources}; and the block {@code node} as the setting
 * {@code node} of a command, {@code commandline.commands.<name>.settings.node}.
 * <p>
 * The test reads {@code reference.conf} from the class path because its subject is the shipped
 * configuration itself. It reads the file without resolving it, since resolving replaces the
 * substitutions it checks. Where the configuration library does not let a block that is not
 * resolved be walked into, such as a block merged with a substitution, the rendering of that block
 * is checked, and its substitutions count as standing at the block's path.
 */
@Tag("integration")
class ConfigurationReferenceRulesTest {

    private static final String SHARED = "shared";

    /** The paths whose children are entries: one named service, resource, process or command each. */
    private static final Set<List<String>> ENTRY_PARENTS = Set.of(
            List.of("pipeline", "services"),
            List.of("pipeline", "resources"),
            List.of("node", "processes"),
            List.of("commandline", "commands"));

    /** The number of keys in the path of an entry. */
    private static final int ENTRY_DEPTH = 3;

    /** Targets that are no path of the configuration but a system property or an environment variable. */
    private static final Set<String> SYSTEM_PROPERTIES = Set.of("evochora.home");

    /** In the path of a block handed as a whole, the key that stands for the name of any entry. */
    private static final String ANY_ENTRY = "<name>";

    /**
     * Blocks handed as a whole to who reads them: the path the substitution stands at, with
     * {@link #ANY_ENTRY} for the name of an entry, and the block it names.
     */
    private static final List<BlockHandedAsAWhole> BLOCKS_HANDED_AS_A_WHOLE = List.of(
            new BlockHandedAsAWhole(List.of("node", "processes", "pipeline", "settings"), "pipeline"),
            new BlockHandedAsAWhole(List.of("commandline", "commands", ANY_ENTRY, "settings", "resources"), "pipeline.resources"),
            new BlockHandedAsAWhole(List.of("commandline", "commands", ANY_ENTRY, "settings", "node"), "node"));

    /** A quoted string, skipped, or a substitution with its optional marker and its path. */
    private static final Pattern SUBSTITUTION = Pattern.compile("\"(?:\\\\.|[^\"\\\\])*\"|\\$\\{(\\?)?([^}]*)}");

    @Test
    void everySubstitutionPointsIntoSharedOrStaysInsideItsEntry() {
        ConfigObject root = ConfigFactory.parseResources("reference.conf").root();
        List<String> violations = new ArrayList<>();

        for (Map.Entry<String, ConfigValue> block : root.entrySet()) {
            walk(block.getValue(), List.of(block.getKey()), violations);
        }

        assertThat(violations).as("substitutions in reference.conf that break the rule for references").isEmpty();
    }

    /**
     * Checks the substitutions of a value and, where it can be walked into, of every value below it.
     *
     * @param value the value
     * @param path the keys from the root to the value
     * @param violations collects a line for each substitution that breaks the rule
     */
    private static void walk(ConfigValue value, List<String> path, List<String> violations) {
        if (value instanceof ConfigObject object) {
            Set<Map.Entry<String, ConfigValue>> entries;
            try {
                entries = object.entrySet();
            } catch (ConfigException.NotResolved unresolvedBlock) {
                checkRendering(value, path, violations);
                return;
            }
            for (Map.Entry<String, ConfigValue> entry : entries) {
                List<String> childPath = new ArrayList<>(path);
                childPath.add(entry.getKey());
                walk(entry.getValue(), childPath, violations);
            }
        } else if (value instanceof ConfigList list) {
            for (ConfigValue element : list) {
                walk(element, path, violations);
            }
        } else if (isUnresolved(value)) {
            checkRendering(value, path, violations);
        }
    }

    private static boolean isUnresolved(ConfigValue value) {
        try {
            value.valueType();
            return false;
        } catch (ConfigException.NotResolved unresolved) {
            return true;
        }
    }

    /**
     * Checks every substitution in the rendering of a value that is not resolved, as standing at
     * the value's path.
     *
     * @param value the value
     * @param path the keys from the root to the value
     * @param violations collects a line for each substitution that breaks the rule
     */
    private static void checkRendering(ConfigValue value, List<String> path, List<String> violations) {
        String location = ConfigUtil.joinPath(path);
        Matcher matcher = SUBSTITUTION.matcher(value.render(ConfigRenderOptions.concise()));
        while (matcher.find()) {
            String target = matcher.group(2);
            if (target == null) {
                continue;
            }
            String broken = brokenRule(path, target);
            if (broken != null) {
                violations.add(location + " -> ${" + (matcher.group(1) == null ? "" : "?") + target + "}: " + broken);
            }
        }
    }

    /**
     * Tells which part of the rule a substitution breaks.
     *
     * @param path the keys from the root to where the substitution stands
     * @param target the path the substitution names
     * @return the part of the rule it breaks, in a few words, or {@code null} if it is allowed
     */
    private static String brokenRule(List<String> path, String target) {
        if (SYSTEM_PROPERTIES.contains(target)
                || BLOCKS_HANDED_AS_A_WHOLE.stream().anyMatch(block -> block.allows(path, target))) {
            return null;
        }
        List<String> targetPath = ConfigUtil.splitPath(target);
        if (targetPath.get(0).equals(SHARED)) {
            return null;
        }
        List<String> entry = entryOf(path);
        List<String> targetEntry = entryOf(targetPath);
        if (entry != null && targetEntry != null) {
            if (entry.equals(targetEntry)) {
                return targetPath.size() > ENTRY_DEPTH ? null : "names its own entry as a whole";
            }
            boolean copyOfAnEntryBeside = path.size() == ENTRY_DEPTH && targetPath.size() == ENTRY_DEPTH
                    && path.subList(0, ENTRY_DEPTH - 1).equals(targetPath.subList(0, ENTRY_DEPTH - 1));
            return copyOfAnEntryBeside ? null : "from one entry into another entry";
        }
        if (!targetPath.get(0).equals(path.get(0))) {
            return "from one top-level block into another";
        }
        if (targetEntry != null) {
            return "from outside every entry into an entry";
        }
        return entry != null
                ? "from an entry to a place outside every entry, which may only be in shared"
                : "outside every entry, which may point only into shared";
    }

    /**
     * Returns the entry a path lies in.
     *
     * @param path the keys of the path
     * @return the keys of the entry, or {@code null} if the path lies in no entry
     */
    private static List<String> entryOf(List<String> path) {
        if (path.size() >= ENTRY_DEPTH && ENTRY_PARENTS.contains(path.subList(0, ENTRY_DEPTH - 1))) {
            return path.subList(0, ENTRY_DEPTH);
        }
        return null;
    }

    /**
     * A block handed as a whole to who reads it.
     *
     * @param path the keys of the path the substitution stands at, {@link #ANY_ENTRY} standing for
     *             the name of any entry
     * @param target the block the substitution names
     */
    private record BlockHandedAsAWhole(List<String> path, String target) {

        /**
         * Tells whether a substitution is this block handed as a whole.
         *
         * @param substitutionPath the keys of the path the substitution stands at
         * @param substitutionTarget the path the substitution names
         * @return whether it stands at this path and names this block
         */
        boolean allows(List<String> substitutionPath, String substitutionTarget) {
            if (!target.equals(substitutionTarget) || path.size() != substitutionPath.size()) {
                return false;
            }
            for (int i = 0; i < path.size(); i++) {
                if (!path.get(i).equals(ANY_ENTRY) && !path.get(i).equals(substitutionPath.get(i))) {
                    return false;
                }
            }
            return true;
        }
    }
}
