package org.evochora.cli;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.evochora.util.TestKeys.keys;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.stream.Stream;

import org.evochora.cli.config.ConfigLoader;
import org.evochora.cli.spi.CommandConfigurationException;
import org.evochora.datapipeline.api.resources.IResource;
import org.evochora.datapipeline.api.resources.ResourceBuildException;
import org.evochora.datapipeline.api.resources.ResourceDefinition;
import org.evochora.junit.extensions.logging.ExpectLog;
import org.evochora.junit.extensions.logging.LogLevel;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.evochora.node.Node;
import org.evochora.node.NodeStartException;
import org.evochora.util.ConfigReader;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import com.typesafe.config.ConfigUtil;

import picocli.CommandLine;
import picocli.CommandLine.Command;

/**
 * Contract test for the line that reports a fault in the settings of an entry: every resource, every
 * process and every command of {@code reference.conf} is given a setting it does not know and built
 * by the place that builds entries of its kind, and the line names the kind and the name of the
 * entry once and then the setting.
 * <p>
 * An entry whose class does not reject unknown settings yet stands by its name in the list of
 * exceptions of its kind. The services are not built here: all but the simulation engine reject a
 * setting they do not know, which the tests of their settings show.
 */
@Tag("unit")
@ExtendWith(LogWatchExtension.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ShippedEntriesFaultTest {

    private static final String UNKNOWN = "no-such-setting";

    /** The rest of the line after the entry: the unknown setting and the known ones. */
    private static final String FAULT = "unknown setting 'no-such-setting'\\. Known settings: [a-z-]+(, [a-z-]+)*";

    /** The resources whose classes do not reject a setting they do not know. */
    private static final Set<String> LENIENT_RESOURCES = Set.of("index-database", "analytics-store", "index-idempotency",
        "indexer-retry");

    /** The processes whose classes do not reject a setting they do not know. */
    private static final Set<String> LENIENT_PROCESSES = Set.of("http");

    /** The process whose settings are the block {@code pipeline}, which is no entry and names itself. */
    private static final String PIPELINE = "pipeline";

    private Config shipped;

    /** The root command the shipped commands are registered with. */
    @Command(name = "evochora")
    static class Root implements Callable<Integer> {
        @Override
        public Integer call() {
            return 0;
        }
    }

    /** The loader keeps the project directory in a system property, which {@code reference.conf} refers to. */
    @BeforeAll
    void loadTheShippedConfiguration() {
        System.setProperty(ConfigLoader.HOME_KEY, System.getProperty("java.io.tmpdir"));
        ConfigFactory.invalidateCaches();
        shipped = ConfigFactory.systemProperties().withFallback(ConfigFactory.defaultReferenceUnresolved()).resolve();
    }

    @AfterAll
    void clearProjectDirectory() {
        System.clearProperty(ConfigLoader.HOME_KEY);
        ConfigFactory.invalidateCaches();
    }

    private Stream<String> entries(String block, Set<String> lenient) {
        Set<String> names = shipped.getObject(block).keySet();
        assertThat(names).as("the exceptions are entries of " + block).containsAll(lenient);
        return names.stream().filter(name -> !lenient.contains(name)).sorted();
    }

    private Stream<String> strictResources() {
        return entries("pipeline.resources", LENIENT_RESOURCES);
    }

    private Stream<String> strictProcesses() {
        return entries("node.processes", LENIENT_PROCESSES).filter(name -> !name.equals(PIPELINE));
    }

    private Stream<String> commands() {
        return entries("commandline.commands", Set.of());
    }

    /** The block with a setting the entry does not know in the settings of the entry. */
    private static Config withUnknownSetting(Config block, String entry) {
        return ConfigFactory.parseMap(Map.of(ConfigUtil.joinPath(entry, "settings", UNKNOWN), 1)).withFallback(block);
    }

    @ParameterizedTest
    @MethodSource("strictResources")
    void aResourceWithAnUnknownSettingIsNamedOnceWithTheSetting(String name) {
        Config resources = withUnknownSetting(shipped.getConfig("pipeline.resources"), name);
        ResourceDefinition definition = new ResourceDefinition(name, ResourceDefinition.Settings.read(
            ConfigReader.ofEntry(resources.atKey("resources"), keys("resources")), "resources", name).orElseThrow());

        assertThatThrownBy(() -> definition.build(IResource.class)).isInstanceOf(ResourceBuildException.class)
            .satisfies(e -> assertLine(e.getMessage(), "Resource", name));
    }

    @ParameterizedTest
    @MethodSource("strictProcesses")
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Process '[a-z0-9-]+': " + FAULT)
    void aProcessWithAnUnknownSettingIsNamedOnceWithTheSetting(String name) {
        Config node = nodeOf(withUnknownSetting(shipped.getConfig("node.processes"), name), name);

        assertThatThrownBy(() -> new Node(node)).isInstanceOf(NodeStartException.class)
            .satisfies(e -> assertLine(e.getCause().getMessage(), "Process", name));
    }

    /** What is wrong with the pipeline is said by the block, the resource or the service at fault. */
    @Test
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Pipeline: " + FAULT)
    void theProcessOfThePipelineIsNotNamedBeforeWhatThePipelineReports() {
        Config node = nodeOf(withUnknownSetting(shipped.getConfig("node.processes"), PIPELINE), PIPELINE);

        assertThatThrownBy(() -> new Node(node)).isInstanceOf(NodeStartException.class);
    }

    @ParameterizedTest
    @MethodSource("commands")
    void aCommandWithAnUnknownSettingIsNamedOnceWithTheSetting(String name) {
        Config commandline = withUnknownSetting(shipped.getConfig("commandline.commands"), name).atKey("commands")
            .withFallback(ConfigFactory.parseMap(Map.of("help-order", List.of())));
        CommandLoader loader = new CommandLoader(commandline, (command, settings) -> new CommandContext(command, settings,
            "commandline." + CommandLoader.settingsPathOf(command),
            overrides -> {
                throw new UnsupportedOperationException("no overrides are laid over the settings here");
            }, () -> true));

        assertThatThrownBy(() -> loader.registerCommands(new CommandLine(new Root())))
            .isInstanceOf(CommandConfigurationException.class)
            .satisfies(e -> assertLine(e.getMessage(), "Command", name));
    }

    /** The block {@code node} that starts the one named process. */
    private static Config nodeOf(Config processes, String name) {
        return processes.atKey("processes")
            .withFallback(ConfigFactory.parseMap(Map.of("startup-sequence", List.of(name))));
    }

    private static void assertLine(String line, String kind, String name) {
        assertThat(line).matches(kind + " '" + name + "': " + FAULT);
        assertThat(line.split("'" + name + "'", -1)).as("the name stands once in: " + line).hasSize(2);
    }
}
