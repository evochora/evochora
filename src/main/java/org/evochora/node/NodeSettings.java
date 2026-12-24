package org.evochora.node;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.evochora.util.ConfigReader;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigUtil;

/**
 * The settings of the {@link Node}, read from the block {@code node}. Every setting is required; the
 * shipped values stand in {@code reference.conf}.
 * <p>
 * {@code startup-sequence} names the processes the node starts, in the order it starts them. The
 * keys of the block {@code processes} are the names the user gives the processes, and every entry
 * under it is read here, those the sequence does not name included, so that a fault in one is found
 * before any process is built. An entry set to {@code null} is not there. An entry holds
 * {@code class-name}, {@code settings}, taken as it stands, and optionally {@code require}, the
 * processes whose services it is handed, and no other key.
 *
 * @param startupSequence the processes the node starts, in this order, each once; may be empty
 */
record NodeSettings(List<ProcessEntry> startupSequence) {

    /** The owner the messages name. */
    private static final String OWNER = "Node";

    private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
    private static final String STARTUP_SEQUENCE = KEYS.add("startup-sequence");
    private static final String PROCESSES = KEYS.add("processes");

    /**
     * Reads the settings of the node.
     *
     * @param node the block {@code node}
     * @return the settings as read
     * @throws IllegalArgumentException if a setting is missing, unknown or of the wrong type, an entry
     *                                  of {@code processes} is no block, lacks a setting or holds an
     *                                  unknown one, {@code startup-sequence} names a process twice or
     *                                  one that has no entry, or a process of the sequence requires a
     *                                  process that does not stand before it in the sequence; the
     *                                  message names the setting, and the process where there is one
     */
    static NodeSettings fromConfig(Config node) {
        ConfigReader reader = ConfigReader.named(OWNER, node, KEYS);
        List<String> sequence = reader.requiredStringList(STARTUP_SEQUENCE);
        Set<String> named = new HashSet<>();
        for (String name : sequence) {
            if (!named.add(name)) {
                throw reader.invalid(STARTUP_SEQUENCE, "names '" + name + "' twice");
            }
        }
        Map<String, ConfigReader> readers = new HashMap<>();
        Map<String, ProcessEntry> processes = new LinkedHashMap<>();
        for (ConfigReader.Entry entry : reader.entries(PROCESSES, ProcessEntry::ownerOf, ProcessEntry.KEYS)) {
            readers.put(entry.name(), entry.reader());
            processes.put(entry.name(), ProcessEntry.read(entry.name(), entry.reader()));
        }

        List<ProcessEntry> startupSequence = new ArrayList<>();
        Set<String> before = new HashSet<>();
        for (String name : sequence) {
            ProcessEntry process = processes.get(name);
            if (process == null) {
                throw reader.invalid(STARTUP_SEQUENCE, "names '" + name + "', which is no entry of '" + PROCESSES + "'");
            }
            for (Map.Entry<String, String> required : process.requires().entrySet()) {
                if (!before.contains(required.getValue())) {
                    throw readers.get(name).invalid(ConfigUtil.joinPath(ProcessEntry.REQUIRE, required.getKey()),
                        "names '" + required.getValue() + "', which does not stand before '" + name + "' in '"
                            + STARTUP_SEQUENCE + "'");
                }
            }
            startupSequence.add(process);
            before.add(name);
        }
        return new NodeSettings(List.copyOf(startupSequence));
    }

    /**
     * One entry of {@code processes}: a process of the node, built and started by the node when the
     * startup sequence names it.
     *
     * @param name the name of the process, its key in {@code processes}
     * @param className the class of the process
     * @param settings the settings handed to the constructor of the process, as they stand
     * @param requires the processes whose services the process is handed, keyed by the name under
     *                 which the process takes each, in the alphabetical order of those names; a
     *                 name set to {@code null} is not required and is left out; empty when the
     *                 entry has no {@code require}
     */
    record ProcessEntry(String name, ConfigReader.ClassName className, Config settings, Map<String, String> requires) {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
        private static final String CLASS_NAME = KEYS.add("class-name");
        private static final String SETTINGS = KEYS.add("settings");
        private static final String REQUIRE = KEYS.add("require");

        /**
         * Returns what the messages call a process, whether they are about its entry or about
         * building or starting it.
         *
         * @param name the name of the process, its key in {@code processes}
         * @return the kind and the name of the entry
         */
        static String ownerOf(String name) {
            return "Process '" + name + "'";
        }

        /**
         * Reads one entry of {@code processes}.
         *
         * @throws IllegalArgumentException if a setting is missing or of the wrong type, {@code require}
         *                                  is no block or a name under it no string; the message
         *                                  names the process and the setting
         */
        private static ProcessEntry read(String name, ConfigReader entry) {
            ConfigReader.ClassName className = entry.requiredClassName(CLASS_NAME);
            Config settings = entry.freeBlock(SETTINGS);
            Map<String, String> requires = new LinkedHashMap<>();
            for (String localName : entry.optionalEntryNames(REQUIRE).orElse(List.of())) {
                requires.put(localName, entry.requiredString(ConfigUtil.joinPath(REQUIRE, localName)));
            }
            return new ProcessEntry(name, className, settings, Collections.unmodifiableMap(requires));
        }
    }
}
