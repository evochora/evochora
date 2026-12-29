package org.evochora.cli.commands.node;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;

import picocli.CommandLine;
import picocli.CommandLine.Model.ArgSpec;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Model.OptionSpec;

/**
 * A command of the node that an entry under the setting {@code commands} of the command
 * {@code node} describes, such as {@code node run}: its help, its switches and how it is carried
 * out.
 * <p>
 * The command is built as a PicoCLI command of its own, without annotations: its description is the
 * entry's, it has the standard help options, and one option per switch the entry lists, in the
 * order of the list, which its help keeps in the synopsis and in the list of options. A switch with {@code value} takes no value; any other takes one, labelled with
 * the name of the switch. A switch with {@code choices} lists the names it chooses from in its
 * help, and a name that {@code choices} does not hold is rejected while the call is parsed, as a
 * wrong call.
 * <p>
 * Carried out, it hands the switches the call gave, in the order it gave them, to the command
 * {@code node}, which starts the node.
 * <p>
 * <strong>Thread Safety:</strong> not thread-safe; it is built and carried out on one thread.
 */
final class ConfiguredNodeCommand implements Callable<Integer> {

    private final NodeCommand node;
    private final NodeCommandSettings.CommandEntry entry;
    private final CommandSpec spec;

    /** The switch each option of the command stands for. */
    private final Map<OptionSpec, NodeCommandSettings.SwitchEntry> switchOfOption = new LinkedHashMap<>();

    /**
     * Builds the command of an entry.
     *
     * @param node the command {@code node}, which carries the command out
     * @param entry the entry of the command
     * @param switches the switches of the command {@code node}, keyed by their names; holds every
     *                 switch the entry lists
     */
    ConfiguredNodeCommand(NodeCommand node, NodeCommandSettings.CommandEntry entry,
                          Map<String, NodeCommandSettings.SwitchEntry> switches) {
        this.node = node;
        this.entry = entry;
        this.spec = CommandSpec.wrapWithoutInspection(this);
        spec.usageMessage().description(entry.description());
        spec.usageMessage().sortOptions(false);
        spec.usageMessage().sortSynopsis(false);
        spec.mixinStandardHelpOptions(true);
        for (String name : entry.switches()) {
            NodeCommandSettings.SwitchEntry switchEntry = switches.get(name);
            OptionSpec option = option(switchEntry);
            spec.addOption(option);
            switchOfOption.put(option, switchEntry);
        }
    }

    /**
     * Returns the command as PicoCLI carries it out.
     *
     * @return the specification of the command
     */
    CommandSpec spec() {
        return spec;
    }

    /**
     * Starts the node with the overrides of the command and the switches the call gave, and waits
     * for its end.
     *
     * @return the exit code, 0 once the node has stopped, 1 if it did not start for a known cause
     * @throws org.evochora.cli.spi.CommandConfigurationException if the configuration with the
     *                                                            layer of the call cannot be loaded
     *                                                            or the settings cannot be read
     *                                                            from it
     */
    @Override
    public Integer call() {
        List<CallLayer.GivenSwitch> given = new ArrayList<>();
        for (ArgSpec matched : spec.commandLine().getParseResult().matchedArgs()) {
            NodeCommandSettings.SwitchEntry switchEntry = switchOfOption.get(matched);
            if (switchEntry != null) {
                given.add(new CallLayer.GivenSwitch(switchEntry, switchEntry.value().isPresent()
                    ? Optional.empty()
                    : Optional.of(matched.getValue())));
            }
        }
        return node.carryOut(entry, given);
    }

    /** The option of a switch. */
    private static OptionSpec option(NodeCommandSettings.SwitchEntry switchEntry) {
        OptionSpec.Builder option = OptionSpec.builder("--" + switchEntry.name());
        if (switchEntry.value().isPresent()) {
            return option.arity("0").type(boolean.class).description(switchEntry.description()).build();
        }
        option.paramLabel("<" + switchEntry.name() + ">").type(String.class);
        return switchEntry.choices()
            .map(choices -> option
                .description(switchEntry.description(), "One of: " + String.join(", ", choices) + ".")
                .converters(argument -> {
                    if (!choices.contains(argument)) {
                        throw new CommandLine.TypeConversionException("'" + argument + "' is not one of "
                            + String.join(", ", choices));
                    }
                    return argument;
                })
                .build())
            .orElseGet(() -> option
                .description(switchEntry.description())
                .converters(argument -> {
                    try {
                        CallLayer.valueOf(switchEntry.name(), argument);
                    } catch (IllegalArgumentException e) {
                        throw new CommandLine.TypeConversionException(e.getMessage());
                    }
                    return argument;
                })
                .build());
    }
}
