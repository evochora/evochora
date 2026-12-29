package org.evochora.datapipeline.api.analytics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.evochora.util.TestKeys.keys;

import java.io.IOException;
import java.util.List;

import org.evochora.datapipeline.api.contracts.TickData;
import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link AnalyticsPluginDefinition} builds a plugin with its name as metric id and with its
 * settings, and how a class that cannot be used and a constructor that fails are reported.
 */
@Tag("unit")
class AnalyticsPluginDefinitionTest {

    /** A plugin that keeps the settings it was built with. */
    public static class RecordingPlugin extends AbstractAnalyticsPlugin {
        final Config settings;

        public RecordingPlugin(String metricId, Config settings) {
            super(metricId, EVERY_RECORDED_TICK, new Settings(ConfigReader.ofEntry(settings, keys("max-data-points", "size", "failure"))));
            this.settings = settings;
        }

        @Override
        public TableSchema getSchema() {
            return TableSchema.builder("A table of a test.")
                .column("tick", ColumnType.BIGINT, "The recorded tick the row describes.").build();
        }

        @Override
        public List<Object[]> extractRows(TickData tick) {
            return List.of();
        }

        @Override
        public ManifestEntry getManifestEntry() {
            return null;
        }
    }

    /** A plugin whose construction fails in the way its setting {@code failure} names. */
    public static class ConstructionFailingPlugin extends RecordingPlugin {
        public ConstructionFailingPlugin(String metricId, Config settings) throws IOException {
            super(metricId, settings);
            switch (settings.getString("failure")) {
                case "fault" -> ConfigReader.ofEntry(settings, keys("failure", "size")).requiredInt("size");
                case "argument" -> throw new IllegalArgumentException("test-induced defect");
                case "error" -> throw new LinkageError("test-induced error");
                default -> throw new IOException("test-induced failure");
            }
        }
    }

    /** A plugin without the constructor {@code (String, Config)}. */
    public static class PluginWithoutConstructor extends RecordingPlugin {
        public PluginWithoutConstructor() {
            super("test", ConfigFactory.empty());
        }
    }

    /** A plugin that says nothing about the columns of its table. */
    public static class PluginWithoutSchema extends RecordingPlugin {
        public PluginWithoutSchema(String metricId, Config settings) {
            super(metricId, settings);
        }

        @Override
        public TableSchema getSchema() {
            return null;
        }
    }

    /** A plugin that has no schema and says that it knows its schema only with a run. */
    public static class PluginWithoutSchemaThatNeedsTheRun extends PluginWithoutSchema {
        public PluginWithoutSchemaThatNeedsTheRun(String metricId, Config settings) {
            super(metricId, settings);
        }

        @Override
        public boolean needsRunForSchema() {
            return true;
        }
    }

    private static AnalyticsPluginDefinition definition(String className, String settings) {
        ConfigReader reader = ConfigReader.ofEntry(ConfigFactory.parseString("""
            plugins.births { class-name = "%s", settings { %s }, card { full-width = true } }
            """.formatted(className, settings)), keys("plugins"));
        return new AnalyticsPluginDefinition("births", AnalyticsPluginDefinition.Settings.readAll(reader, "plugins").get("births"));
    }

    private static void buildFailingWith(String failure) {
        definition(ConstructionFailingPlugin.class.getName(), "failure = " + failure).build();
    }

    @Test
    void givesItsCardAsItStands() {
        assertThat(definition(RecordingPlugin.class.getName(), "").card()).hasValue(ConfigFactory.parseString("full-width = true"));
    }

    @Test
    void buildsThePluginWithItsNameAsMetricIdAndItsSettings() {
        IAnalyticsPlugin plugin = definition(RecordingPlugin.class.getName(), "size = 3").build();

        assertThat(plugin).isInstanceOfSatisfying(RecordingPlugin.class, built -> {
            assertThat(built.getMetricId()).isEqualTo("births");
            assertThat(built.settings.getInt("size")).isEqualTo(3);
        });
    }

    @Test
    void aClassThatCannotBeUsedIsAFaultOfTheClassName() {
        assertClassNameRejected("org.example.Missing",
            "analytics plugin 'births': setting 'class-name' names 'org.example.Missing', which is not found");
        assertClassNameRejected("java.lang.String",
            "analytics plugin 'births': setting 'class-name' names 'java.lang.String', which does not implement "
                + IAnalyticsPlugin.class.getName());
    }

    private static void assertClassNameRejected(String className, String message) {
        AnalyticsPluginDefinition definition = definition(className, "");
        assertThatThrownBy(definition::build).isExactlyInstanceOf(InvalidConfigurationException.class).hasMessage(message);
    }

    @Test
    void aFaultOfTheSettingsTheConstructorReadsNamesThePluginAndIsTheCause() {
        assertThatThrownBy(() -> buildFailingWith("fault"))
            .isExactlyInstanceOf(InvalidConfigurationException.class)
            .hasMessage("analytics plugin 'births': setting 'size' is missing")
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
        String message = "Cannot construct the analytics plugin class " + ConstructionFailingPlugin.class.getName();
        assertThatThrownBy(() -> buildFailingWith("error")).isExactlyInstanceOf(IllegalStateException.class)
            .hasMessage(message).cause().isExactlyInstanceOf(LinkageError.class).hasMessage("test-induced error");
        assertThatThrownBy(() -> buildFailingWith("checked")).isExactlyInstanceOf(IllegalStateException.class)
            .hasMessage(message).cause().isExactlyInstanceOf(IOException.class).hasMessage("test-induced failure");
    }

    @Test
    void aClassWithoutTheConstructorOfAPluginIsADefectOfTheClassAndNoFaultOfTheEntry() {
        assertThatThrownBy(() -> definition(PluginWithoutConstructor.class.getName(), "").build())
            .isExactlyInstanceOf(IllegalStateException.class)
            .hasMessage("Cannot construct the analytics plugin class " + PluginWithoutConstructor.class.getName())
            .hasCauseInstanceOf(NoSuchMethodException.class);
    }

    @Test
    void aPluginWithoutASchemaIsADefectOfTheClassAndNoFaultOfTheEntry() {
        assertThatThrownBy(() -> definition(PluginWithoutSchema.class.getName(), "").build())
            .isExactlyInstanceOf(IllegalStateException.class)
            .hasMessage("The analytics plugin class " + PluginWithoutSchema.class.getName() + " returns no schema");
    }

    @Test
    void thePluginThatNeedsTheRunForItsSchemaIsAskedForItOnlyWhenItsTableIsDescribed() {
        IAnalyticsPlugin plugin = definition(PluginWithoutSchemaThatNeedsTheRun.class.getName(), "").build();

        assertThatThrownBy(() -> TableDescription.of(plugin))
            .isExactlyInstanceOf(IllegalStateException.class)
            .hasMessage("The analytics plugin class " + PluginWithoutSchemaThatNeedsTheRun.class.getName() + " returns no schema");
    }
}
