package org.evochora.cli.commands.compile;

import java.util.List;

import org.evochora.runtime.model.EnvironmentProperties;
import org.evochora.runtime.model.Topology;
import org.evochora.util.ConfigReader;

import com.typesafe.config.Config;

/**
 * The options of the {@link CompileCommand}, read from the options of its entry under
 * {@code commandline.commands}. Every option is required; the shipped values stand in
 * {@code reference.conf}.
 * <p>
 * The shape and the topology of the option {@code environment} are checked when the command line
 * starts: the shape has at least one dimension and every dimension at least one cell, and the
 * topology is {@code TORUS} or {@code BOUND}, in any case.
 *
 * @param environment the environment a program is laid out for when {@code --env} is not given
 */
record CompileCommandOptions(EnvironmentProperties environment) {

    private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
    private static final String ENVIRONMENT = KEYS.add("environment");

    private static final ConfigReader.Keys ENVIRONMENT_KEYS = new ConfigReader.Keys();
    private static final String SHAPE = ENVIRONMENT_KEYS.add("shape");
    private static final String TOPOLOGY = ENVIRONMENT_KEYS.add("topology");

    /**
     * Reads the options of the compile command.
     *
     * @param owner the owner the messages name, the command by its entry
     * @param options the options of the command's entry
     * @return the options as read
     * @throws IllegalArgumentException if an option is missing or unknown, the shape has no
     *                                  dimension or one of less than one cell, or the topology is
     *                                  neither {@code TORUS} nor {@code BOUND}; the message names the
     *                                  owner and the option
     * @throws com.typesafe.config.ConfigException.WrongType if an option has the wrong type
     */
    static CompileCommandOptions fromConfig(String owner, Config options) {
        ConfigReader environment = new ConfigReader(owner, options, KEYS).block(ENVIRONMENT, ENVIRONMENT_KEYS);
        List<Integer> shape = environment.requiredIntList(SHAPE);
        if (shape.isEmpty() || shape.stream().anyMatch(extent -> extent < 1)) {
            throw new IllegalArgumentException(owner + ": setting '" + ENVIRONMENT + "." + SHAPE
                + "' must name at least one dimension, each of at least 1 cell, but was " + shape);
        }
        String topologyWord = environment.requiredString(TOPOLOGY);
        Topology topology;
        try {
            topology = Topology.parse(topologyWord);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(owner + ": setting '" + ENVIRONMENT + "." + TOPOLOGY + "': "
                + e.getMessage(), e);
        }
        return new CompileCommandOptions(
            new EnvironmentProperties(shape.stream().mapToInt(Integer::intValue).toArray(), topology.isToroidal()));
    }
}
