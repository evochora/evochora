package org.evochora.runtime.spi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.util.Map;

import org.evochora.runtime.Simulation;
import org.evochora.runtime.internal.services.SeededRandomProvider;
import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link SimulationPluginDefinition} reads the entries of a block of plugins, builds a plugin
 * with the random provider and its settings, and how an entry that cannot be read, a class that cannot be
 * used and a constructor that fails are reported.
 */
@Tag("unit")
class SimulationPluginDefinitionTest {

    private static final IRandomProvider RANDOM = new SeededRandomProvider(1);

    /** A plugin that keeps what it was built with. */
    public static class RecordingPlugin implements ITickPlugin {
        private final IRandomProvider random;
        private final Config settings;

        public RecordingPlugin(IRandomProvider random, Config settings) {
            this.random = random;
            this.settings = settings;
        }

        @Override
        public void execute(Simulation simulation) {
            // Nothing to do
        }

        @Override
        public byte[] saveState() {
            return new byte[0];
        }

        @Override
        public void loadState(byte[] state) {
            // Stateless
        }
    }

    /** A plugin whose construction fails in the way its setting {@code failure} names. */
    public static class ConstructionFailingPlugin extends RecordingPlugin {
        public ConstructionFailingPlugin(IRandomProvider random, Config settings) throws IOException {
            super(random, settings);
            switch (settings.getString("failure")) {
                case "fault" -> throw new InvalidConfigurationException("setting 'size' is missing");
                case "argument" -> throw new IllegalArgumentException("test-induced defect");
                case "error" -> throw new LinkageError("test-induced error");
                default -> throw new IOException("test-induced failure");
            }
        }
    }

    /** A plugin without the constructor {@code (IRandomProvider, Config)}. */
    public static class PluginWithoutConstructor extends RecordingPlugin {
        public PluginWithoutConstructor() {
            super(RANDOM, ConfigFactory.empty());
        }
    }

    private static Map<String, SimulationPluginDefinition.Settings> readAll(String plugins) {
        return SimulationPluginDefinition.Settings.readAll(
            ConfigReader.ofEntryWithoutKeyCheck(ConfigFactory.parseString(plugins)), "plugins");
    }

    private static SimulationPluginDefinition definition(String className, String settings) {
        return new SimulationPluginDefinition("sun",
            readAll("plugins.sun { class-name = \"%s\", settings { %s } }".formatted(className, settings)).get("sun"));
    }

    private static void buildFailingWith(String failure) {
        definition(ConstructionFailingPlugin.class.getName(), "failure = " + failure).build(RANDOM);
    }

    @Test
    void readsEveryEntryOfABlockInAlphabeticalOrderAndLeavesOutAnEntrySetToNull() {
        Map<String, SimulationPluginDefinition.Settings> plugins = readAll("""
            plugins {
              sun-2 { class-name = "a.Sun", settings { size = 4 } }
              geyser { class-name = "a.Geyser", settings {} }
              gone = null
            }
            """);

        assertThat(plugins.keySet()).containsExactly("geyser", "sun-2");
        assertThat(plugins.get("sun-2").className.name()).isEqualTo("a.Sun");
        assertThat(plugins.get("sun-2").settings.getInt("size")).isEqualTo(4);
        assertThat(readAll("plugins {}")).isEmpty();
    }

    @Test
    void anEntryThatCannotBeReadIsNamedWithTheSetting() {
        assertRejected("", "setting 'plugins' is missing");
        assertRejected("plugins.sun { settings {} }", "plugin 'sun': setting 'class-name' is missing");
        assertRejected("plugins.sun { class-name = a.X }", "plugin 'sun': setting 'settings' is missing");
        assertRejected("plugins.sun { class-name = a.X, settings {}, rate = 1 }",
            "plugin 'sun': unknown setting 'rate'. Known settings: class-name, settings");
        assertRejected("plugins.sun = 5", "plugin 'sun': the entry must be a block, but was 5");
    }

    @Test
    void aNameOfOtherCharactersIsRejected() {
        String fault = " must have a name of lower-case letters, digits and hyphens as its key";
        assertRejected("plugins.Sun { class-name = a.X, settings {} }", "setting 'plugins.Sun'" + fault);
        assertRejected("plugins.the_sun { class-name = a.X, settings {} }", "setting 'plugins.the_sun'" + fault);
        assertRejected("plugins.\"a.sun\" { class-name = a.X, settings {} }", "setting 'plugins.\"a.sun\"'" + fault);
    }

    private static void assertRejected(String plugins, String message) {
        assertThatThrownBy(() -> readAll(plugins))
            .isExactlyInstanceOf(InvalidConfigurationException.class).hasMessage(message);
    }

    @Test
    void buildsThePluginWithTheRandomProviderAndItsSettings() {
        SimulationPluginDefinition definition = definition(RecordingPlugin.class.getName(), "size = 3");

        assertThat(definition.name()).isEqualTo("sun");
        assertThat(definition.build(RANDOM)).isInstanceOfSatisfying(RecordingPlugin.class, built -> {
            assertThat(built.random).isSameAs(RANDOM);
            assertThat(built.settings.getInt("size")).isEqualTo(3);
        });
    }

    @Test
    void aClassThatCannotBeUsedIsAFaultOfTheClassName() {
        assertThatThrownBy(() -> definition("org.example.Missing", "").build(RANDOM))
            .isExactlyInstanceOf(InvalidConfigurationException.class)
            .hasMessage("plugin 'sun': setting 'class-name' names 'org.example.Missing', which is not found");
        assertThatThrownBy(() -> definition("java.lang.String", "").build(RANDOM))
            .isExactlyInstanceOf(InvalidConfigurationException.class)
            .hasMessage("plugin 'sun': setting 'class-name' names 'java.lang.String', which does not implement "
                + ISimulationPlugin.class.getName());
    }

    @Test
    void aFaultOfTheSettingsTheConstructorReadsNamesThePluginAndIsTheCause() {
        assertThatThrownBy(() -> buildFailingWith("fault"))
            .isExactlyInstanceOf(InvalidConfigurationException.class)
            .hasMessage("plugin 'sun': setting 'size' is missing")
            .cause().isExactlyInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'size' is missing");
    }

    @Test
    void anyOtherUncheckedExceptionOfTheConstructorIsPassedOnAsItIs() {
        assertThatThrownBy(() -> buildFailingWith("argument"))
            .isExactlyInstanceOf(IllegalArgumentException.class)
            .hasMessage("test-induced defect")
            .hasNoCause();
    }

    @Test
    void anErrorOrACheckedExceptionOfTheConstructorIsTheCause() {
        String message = "Cannot construct the plugin class " + ConstructionFailingPlugin.class.getName();
        assertThatThrownBy(() -> buildFailingWith("error")).isExactlyInstanceOf(IllegalStateException.class)
            .hasMessage(message).cause().isExactlyInstanceOf(LinkageError.class).hasMessage("test-induced error");
        assertThatThrownBy(() -> buildFailingWith("checked")).isExactlyInstanceOf(IllegalStateException.class)
            .hasMessage(message).cause().isExactlyInstanceOf(IOException.class).hasMessage("test-induced failure");
    }

    @Test
    void aClassWithoutTheConstructorOfAPluginIsADefectOfTheClassAndNoFaultOfTheEntry() {
        assertThatThrownBy(() -> definition(PluginWithoutConstructor.class.getName(), "").build(RANDOM))
            .isExactlyInstanceOf(IllegalStateException.class)
            .hasMessage("Cannot construct the plugin class " + PluginWithoutConstructor.class.getName())
            .hasCauseInstanceOf(NoSuchMethodException.class);
    }
}
