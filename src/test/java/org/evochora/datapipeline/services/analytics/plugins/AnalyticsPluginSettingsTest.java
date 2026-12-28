package org.evochora.datapipeline.services.analytics.plugins;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.function.BiFunction;
import java.util.stream.Stream;

import org.evochora.datapipeline.TestMetadataHelper;
import org.evochora.datapipeline.api.analytics.IAnalyticsContext;
import org.evochora.datapipeline.api.analytics.IAnalyticsPlugin;
import org.evochora.datapipeline.api.contracts.SimulationMetadata;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that the {@code Settings} of every analytics plugin read every setting of the plugin, take none
 * for granted but the upper bound of the points a card draws, reject a value that breaks a rule and
 * reject a setting they do not know, and that a plugin which must see every recorded tick has no
 * setting {@code analysis-interval}.
 */
@Tag("unit")
class AnalyticsPluginSettingsTest {

    private static final String INTERVAL = "analysis-interval";
    private static final String MAX_POINTS = "max-data-points";

    /**
     * A plugin with the settings it knows.
     *
     * @param type the class of the plugin
     * @param constructor the constructor the plugin is built through
     * @param required the keys of its required settings besides {@code analysis-interval}, each of which
     *                 names another metric
     * @param hasInterval whether its analysis interval is a setting
     */
    private record Plugin(Class<? extends IAnalyticsPlugin> type, BiFunction<String, Config, IAnalyticsPlugin> constructor,
                          List<String> required, boolean hasInterval) {

        /** A block with every setting of the plugin, each named metric after its key. */
        Config complete() {
            StringBuilder settings = new StringBuilder(MAX_POINTS + " = 200\n");
            if (hasInterval) {
                settings.append(INTERVAL).append(" = 3\n");
            }
            required.forEach(key -> settings.append(key).append(" = \"the ").append(key).append("\"\n"));
            return ConfigFactory.parseString(settings.toString());
        }

        String known() {
            return String.join(", ", Stream.concat(required.stream(), hasInterval ? Stream.of(INTERVAL, MAX_POINTS)
                : Stream.of(MAX_POINTS)).sorted().toList());
        }

        IAnalyticsPlugin build(Config settings) {
            return constructor.apply("a_metric", settings);
        }

        /** Builds the plugin and hands it a run, which some need for their cards. */
        IAnalyticsPlugin buildForARun(Config settings) {
            IAnalyticsPlugin plugin = build(settings);
            SimulationMetadata metadata = SimulationMetadata.newBuilder()
                .setSimulationRunId("test-run")
                .setResolvedConfigJson(TestMetadataHelper.createResolvedConfigJson(64, 64))
                .build();
            plugin.initialize(new IAnalyticsContext() {
                @Override public SimulationMetadata getMetadata() { return metadata; }
                @Override public String getRunId() { return "test-run"; }
            });
            return plugin;
        }

        @Override
        public String toString() {
            return type.getSimpleName();
        }
    }

    private static final List<Plugin> PLUGINS = List.of(
        new Plugin(AgeDistributionPlugin.class, AgeDistributionPlugin::new, List.of(), true),
        new Plugin(EnvironmentCompositionPlugin.class, EnvironmentCompositionPlugin::new, List.of(), true),
        new Plugin(GenerationDepthPlugin.class, GenerationDepthPlugin::new, List.of("population-metric-id", "lineage-metric-id"), true),
        new Plugin(GenomeDiversityPlugin.class, GenomeDiversityPlugin::new, List.of(), true),
        new Plugin(GenomePopulationPlugin.class, GenomePopulationPlugin::new,
            List.of("lineage-metric-id", "mutation-summary-metric-id"), true),
        new Plugin(InstructionFailuresPlugin.class, InstructionFailuresPlugin::new, List.of(), true),
        new Plugin(InstructionUsagePlugin.class, InstructionUsagePlugin::new, List.of("failures-metric-id"), true),
        new Plugin(PopulationMetricsPlugin.class, PopulationMetricsPlugin::new, List.of(), true),
        new Plugin(BirthsPlugin.class, BirthsPlugin::new, List.of(), false),
        new Plugin(DeathsPlugin.class, DeathsPlugin::new, List.of("births-metric-id"), false),
        new Plugin(GenomeLineagePlugin.class, GenomeLineagePlugin::new, List.of(), false),
        new Plugin(MutationEventsPlugin.class, MutationEventsPlugin::new, List.of(), false),
        new Plugin(MutationSummaryPlugin.class, MutationSummaryPlugin::new, List.of(), false),
        new Plugin(VariationSourcesPlugin.class, VariationSourcesPlugin::new, List.of("births-metric-id"), false),
        new Plugin(VitalStatsPlugin.class, VitalStatsPlugin::new, List.of(), false));

    private static List<Plugin> plugins() {
        return PLUGINS;
    }

    private static Stream<Plugin> pluginsWithAnInterval() {
        return PLUGINS.stream().filter(Plugin::hasInterval);
    }

    private static Stream<Plugin> pluginsThatMustSeeEveryRecordedTick() {
        return PLUGINS.stream().filter(plugin -> !plugin.hasInterval());
    }

    private static Stream<Arguments> namesOfOtherMetrics() {
        return PLUGINS.stream().flatMap(plugin -> plugin.required().stream().map(key -> Arguments.of(plugin, key)));
    }

    @ParameterizedTest
    @MethodSource("plugins")
    void aPluginTakesItsMetricIdItsIntervalAndTheUpperBoundOfItsPoints(Plugin plugin) {
        IAnalyticsPlugin built = plugin.buildForARun(plugin.complete());

        assertThat(built.getMetricId()).isEqualTo("a_metric");
        assertThat(built.getAnalysisInterval()).isEqualTo(plugin.hasInterval() ? 3 : 1);
        assertThat(built.getManifestEntries()).allSatisfy(card -> assertThat(card.maxDataPoints).isEqualTo(200));
    }

    @ParameterizedTest
    @MethodSource("plugins")
    void theUpperBoundOfThePointsMayBeLeftOut(Plugin plugin) {
        assertThat(plugin.buildForARun(plugin.complete().withoutPath(MAX_POINTS)).getManifestEntries())
            .allSatisfy(card -> assertThat(card.maxDataPoints).isNull());
    }

    @ParameterizedTest
    @MethodSource("plugins")
    void anUpperBoundOfThePointsThatIsNoIntegerIsRejected(Plugin plugin) {
        assertRejected(plugin, ConfigFactory.parseString("max-data-points = many").withFallback(plugin.complete()),
            "setting 'max-data-points' must be an integer, but was \"many\"");
    }

    @ParameterizedTest
    @MethodSource("plugins")
    void anUnknownSettingIsNamedWithTheKnownOnes(Plugin plugin) {
        assertRejected(plugin, plugin.complete().withFallback(ConfigFactory.parseString("samplingInterval = 1")),
            "unknown setting 'samplingInterval'. Known settings: " + plugin.known());
    }

    @ParameterizedTest
    @MethodSource("pluginsWithAnInterval")
    void theAnalysisIntervalIsRequiredAndAtLeastOne(Plugin plugin) {
        assertRejected(plugin, plugin.complete().withoutPath(INTERVAL), "setting 'analysis-interval' is missing");
        assertRejected(plugin, ConfigFactory.parseString("analysis-interval = 0").withFallback(plugin.complete()),
            "setting 'analysis-interval' must be at least 1, but was 0");
    }

    @ParameterizedTest
    @MethodSource("pluginsThatMustSeeEveryRecordedTick")
    void aPluginThatMustSeeEveryRecordedTickHasNoSettingForItsInterval(Plugin plugin) {
        assertRejected(plugin, ConfigFactory.parseString("analysis-interval = 1").withFallback(plugin.complete()),
            "unknown setting 'analysis-interval'. Known settings: " + plugin.known());
    }

    @ParameterizedTest
    @MethodSource("namesOfOtherMetrics")
    void theNameOfAnotherMetricIsRequiredAndNotEmpty(Plugin plugin, String key) {
        assertRejected(plugin, plugin.complete().withoutPath(key), "setting '" + key + "' is missing");
        assertThatThrownBy(() -> plugin.build(ConfigFactory.parseString(key + " = \" \"").withFallback(plugin.complete())))
            .isExactlyInstanceOf(InvalidConfigurationException.class)
            .hasMessageMatching("setting '" + key + "' names the metric holding .+ and cannot be empty");
    }

    private static void assertRejected(Plugin plugin, Config settings, String message) {
        assertThatThrownBy(() -> plugin.build(settings))
            .isExactlyInstanceOf(InvalidConfigurationException.class).hasMessage(message);
    }
}
