package org.evochora.cli.commands.node;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.Consumer;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import com.typesafe.config.ConfigObject;
import com.typesafe.config.ConfigUtil;
import com.typesafe.config.ConfigValue;
import com.typesafe.config.ConfigValueFactory;

/**
 * Builds the layer one call of a command of the node lays over the configuration: the settings of
 * the command and the switches the call gives, as an unresolved configuration that is resolved
 * together with everything else of the call.
 * <p>
 * The layer holds, from the weakest to the strongest:
 * <ol>
 *   <li>the settings of the command: one substitution per setting of its block {@code settings},
 *       pointing at that setting in the command's own entry, so that a setting is resolved with
 *       everything else of the call and a setting that refers to another one takes the value the
 *       same call gives that one;</li>
 *   <li>the switches given, each over the one given before it: a value from the call is set as a
 *       value at the path the switch sets; a choice is a substitution of the chosen entry of
 *       {@code choices}; a fixed value is a substitution of the switch's {@code value}.</li>
 * </ol>
 * A substitution lays its target over the setting as a line of a configuration file would: a block
 * is merged with what lies below it. A switch thereby sets exactly what {@code --set} with its
 * setting and value sets.
 * <p>
 * A setting of a command is every value of its block {@code settings} that is no block with
 * entries: a text, a number, a boolean, a list, an empty block and {@code null}.
 * <p>
 * <strong>Thread Safety:</strong> stateless.
 */
final class CallLayer {

    private CallLayer() {
    }

    /**
     * Builds the layer of one call.
     *
     * @param optionsPath the path of the options of the command {@code node} in the configuration,
     *                    as the configuration library writes a path
     * @param command the command of the node the call carries out
     * @param given the switches the call gives, in the order it gives them
     * @return the layer, an unresolved configuration that names its settings by their full paths
     */
    static Config build(String optionsPath, NodeCommandOptions.CommandEntry command, List<GivenSwitch> given) {
        Config layer = command.settings()
            .map(settings -> settingsOf(optionsPath, command, settings))
            .orElse(ConfigFactory.empty());
        for (GivenSwitch givenSwitch : given) {
            layer = givenSwitch.layer(optionsPath).withFallback(layer);
        }
        return layer;
    }

    /** One substitution per setting of the command, each pointing at that setting in the command's entry. */
    private static Config settingsOf(String optionsPath, NodeCommandOptions.CommandEntry command, Config settings) {
        Map<String, String> substitutions = new TreeMap<>();
        collectSettings(settings.root(), new ArrayList<>(), keys -> substitutions.put(
            ConfigUtil.joinPath(keys), optionsPath + "." + command.settingPath(keys)));
        StringBuilder lines = new StringBuilder();
        substitutions.forEach((path, target) -> lines.append(path).append(" = ${").append(target).append("}\n"));
        return ConfigFactory.parseString(lines.toString());
    }

    /**
     * Hands every setting below a block to the consumer, by its keys from the block {@code settings}:
     * every value that is no block with entries. The block is walked as an object, so that a
     * setting whose value is {@code null} is handed over as well.
     */
    private static void collectSettings(ConfigObject block, List<String> keys,
                                        Consumer<List<String>> settings) {
        for (Map.Entry<String, ConfigValue> entry : block.entrySet()) {
            List<String> path = new ArrayList<>(keys);
            path.add(entry.getKey());
            if (entry.getValue() instanceof ConfigObject nested && !nested.isEmpty()) {
                collectSettings(nested, path, settings);
            } else {
                settings.accept(List.copyOf(path));
            }
        }
    }

    /**
     * A switch the call gives.
     *
     * @param entry the entry of the switch under {@code switches}
     * @param argument what the call gives with the switch: the value, or the name of the chosen
     *                 entry of {@code choices}; empty for a switch with {@code value}, which takes
     *                 none
     */
    record GivenSwitch(NodeCommandOptions.SwitchEntry entry, Optional<String> argument) {

        /** The layer of this switch alone. */
        private Config layer(String optionsPath) {
            String sets = ConfigUtil.joinPath(ConfigUtil.splitPath(entry.sets()));
            if (entry.value().isPresent()) {
                return substitution(sets, optionsPath + "." + entry.valuePath());
            }
            String given = argument.orElseThrow(() -> new IllegalStateException(
                "The switch '" + entry.name() + "' takes a value, and none is given"));
            if (entry.choices().isPresent()) {
                return substitution(sets, optionsPath + "." + entry.choicePath(given));
            }
            return ConfigFactory.empty().withValue(sets, ConfigValueFactory.fromAnyRef(given));
        }

        private static Config substitution(String path, String target) {
            return ConfigFactory.parseString(path + " = ${" + target + "}");
        }
    }
}
