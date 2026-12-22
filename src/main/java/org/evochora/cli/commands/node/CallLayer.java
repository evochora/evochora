package org.evochora.cli.commands.node;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.Consumer;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigException;
import com.typesafe.config.ConfigFactory;
import com.typesafe.config.ConfigObject;
import com.typesafe.config.ConfigParseOptions;
import com.typesafe.config.ConfigUtil;
import com.typesafe.config.ConfigValue;
import com.typesafe.config.ConfigValueType;

/**
 * Builds the layer one call of a command of the node lays over the configuration: the overrides of
 * the command and the switches the call gives, as an unresolved configuration that is resolved
 * together with everything else of the call.
 * <p>
 * The layer holds, from the weakest to the strongest:
 * <ol>
 *   <li>the overrides of the command: one substitution per setting of its block {@code overrides},
 *       pointing at that setting in the command's own entry, so that a setting is resolved with
 *       everything else of the call and a setting that refers to another one takes the value the
 *       same call gives that one;</li>
 *   <li>the switches given, each over the one given before it: a value from the call is read as
 *       the value of a line of a configuration file and set at the path the switch sets; a choice
 *       is a substitution of the chosen entry of {@code choices}; a fixed value is a substitution
 *       of the switch's {@code value}.</li>
 * </ol>
 * A substitution lays its target over the setting as a line of a configuration file would: a block
 * is merged with what lies below it. A switch thereby sets exactly what {@code --set} with its
 * setting and value sets.
 * <p>
 * An override of a command is every value of its block {@code overrides} that is no block with
 * entries: a text, a number, a boolean, a list, an empty block and {@code null}.
 * <p>
 * <strong>Thread Safety:</strong> stateless.
 */
final class CallLayer {

    /** The key under which the argument of a switch is parsed as the value of a line. */
    private static final String VALUE_KEY = "value";

    private CallLayer() {
    }

    /**
     * Builds the layer of one call.
     *
     * @param settingsPath the path of the settings of the command {@code node} in the configuration,
     *                    as the configuration library writes a path
     * @param command the command of the node the call carries out
     * @param given the switches the call gives, in the order it gives them
     * @return the layer, an unresolved configuration that names its settings by their full paths
     */
    static Config build(String settingsPath, NodeCommandSettings.CommandEntry command, List<GivenSwitch> given) {
        Config layer = command.overrides()
            .map(overrides -> overridesOf(settingsPath, command, overrides))
            .orElse(ConfigFactory.empty());
        for (GivenSwitch givenSwitch : given) {
            layer = givenSwitch.layer(settingsPath).withFallback(layer);
        }
        return layer;
    }

    /** One substitution per override of the command, each pointing at that override in the command's entry. */
    private static Config overridesOf(String settingsPath, NodeCommandSettings.CommandEntry command, Config overrides) {
        Map<String, String> substitutions = new TreeMap<>();
        collectOverrides(overrides.root(), new ArrayList<>(), keys -> substitutions.put(
            ConfigUtil.joinPath(keys), settingsPath + "." + command.overridePath(keys)));
        StringBuilder lines = new StringBuilder();
        substitutions.forEach((path, target) -> lines.append(path).append(" = ${").append(target).append("}\n"));
        return ConfigFactory.parseString(lines.toString());
    }

    /**
     * Hands every override below a block to the consumer, by its keys from the block
     * {@code overrides}: every value that is no block with entries. The block is walked as an
     * object, so that an override whose value is {@code null} is handed over as well.
     */
    private static void collectOverrides(ConfigObject block, List<String> keys,
                                         Consumer<List<String>> overrides) {
        for (Map.Entry<String, ConfigValue> entry : block.entrySet()) {
            List<String> path = new ArrayList<>(keys);
            path.add(entry.getKey());
            if (entry.getValue() instanceof ConfigObject nested && !nested.isEmpty()) {
                collectOverrides(nested, path, overrides);
            } else {
                overrides.accept(List.copyOf(path));
            }
        }
    }

    /**
     * Reads what a call gives with a switch as the value of a line of a configuration file, as
     * {@code --set} reads what stands behind its equals sign: a number, a boolean, a list, a block,
     * a reference or a text, which is quoted where it would read as one of the others.
     *
     * @param switchName the name of the switch, for the origin of the value
     * @param argument what the call gives with the switch
     * @return the value, unresolved
     * @throws IllegalArgumentException if the argument is no value of a configuration file, is more
     *                                  than one value, or is {@code null} and so sets nothing; the
     *                                  message names the argument
     */
    static ConfigValue valueOf(String switchName, String argument) {
        final ConfigObject line;
        try {
            line = ConfigFactory.parseString(VALUE_KEY + " = " + argument,
                ConfigParseOptions.defaults().setOriginDescription("--" + switchName + " " + argument)).root();
        } catch (ConfigException e) {
            throw new IllegalArgumentException("'" + argument + "' is no value of a configuration file: "
                + e.getMessage(), e);
        }
        if (line.size() != 1) {
            throw new IllegalArgumentException("'" + argument + "' is more than one value");
        }
        ConfigValue value = line.get(VALUE_KEY);
        // A reference has no type before it is resolved, and it is not null
        if (line.toConfig().isResolved() && value.valueType() == ConfigValueType.NULL) {
            throw new IllegalArgumentException("'" + argument + "' sets nothing");
        }
        return value;
    }

    /**
     * A switch the call gives.
     *
     * @param entry the entry of the switch under {@code switches}
     * @param argument what the call gives with the switch: the value, or the name of the chosen
     *                 entry of {@code choices}; empty for a switch with {@code value}, which takes
     *                 none
     */
    record GivenSwitch(NodeCommandSettings.SwitchEntry entry, Optional<String> argument) {

        /** The layer of this switch alone. */
        private Config layer(String settingsPath) {
            String sets = ConfigUtil.joinPath(ConfigUtil.splitPath(entry.sets()));
            if (entry.value().isPresent()) {
                return substitution(sets, settingsPath + "." + entry.valuePath());
            }
            String given = argument.orElseThrow(() -> new IllegalStateException(
                "The switch '" + entry.name() + "' takes a value, and none is given"));
            if (entry.choices().isPresent()) {
                return substitution(sets, settingsPath + "." + entry.choicePath(given));
            }
            return valueOf(entry.name(), given).atPath(sets);
        }

        private static Config substitution(String path, String target) {
            return ConfigFactory.parseString(path + " = ${" + target + "}");
        }
    }
}
