package org.evochora.datapipeline.services.analytics;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.evochora.cli.config.ConfigLoader;
import org.evochora.datapipeline.api.analytics.AnalyticsPluginDefinition;
import org.evochora.datapipeline.TestMetadataHelper;
import org.evochora.datapipeline.api.analytics.IAnalyticsContext;
import org.evochora.datapipeline.api.analytics.IAnalyticsPlugin;
import org.evochora.datapipeline.api.contracts.SimulationMetadata;
import org.evochora.datapipeline.api.analytics.ManifestEntry;
import org.evochora.util.ConfigReader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.ConfigFactory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.evochora.util.TestKeys.keys;

/**
 * Holds every configured analytics plugin against the chart types the frontend can render.
 * <p>
 * A chart type is a string travelling from a plugin through the manifest into the browser, where
 * an unknown one produces a console warning and an empty diagram — a failure nobody sees until
 * someone opens that metric. The registry the charts register themselves in is the only place the
 * types are declared, so this test reads them from there rather than repeating them, and asks the
 * plugins for their manifest rather than reading their source.
 */
class AnalyticsChartTypesTest {

    /** reference.conf resolves its paths against the project directory, which the loader sets at startup. */
    @BeforeEach
    void setProjectDirectory() {
        System.setProperty(ConfigLoader.HOME_KEY, System.getProperty("java.io.tmpdir"));
        ConfigFactory.invalidateCaches();
    }

    @AfterEach
    void clearProjectDirectory() {
        System.clearProperty(ConfigLoader.HOME_KEY);
        ConfigFactory.invalidateCaches();
    }

    private static final String PLUGINS = "plugins";
    private static final Path CHART_DIR = Path.of("src/main/web/analyzer/js/charts");
    // Matches the registration as it is written today: the chart type is a quoted literal directly
    // after the call. Registered any other way it is not seen here, and the plugin naming that type
    // fails this test.
    private static final Pattern REGISTRATION =
            Pattern.compile("ChartRegistry\\.register\\(\\s*['\"]([^'\"]+)['\"]");

    @Test
    @Tag("integration")
    void everyPluginAsksForAChartTheFrontendCanRender() throws Exception {
        List<String> registered = registeredChartTypes();
        assertThat(registered).as("chart types registered in %s", CHART_DIR).isNotEmpty();

        Map<String, AnalyticsPluginDefinition.Settings> plugins = AnalyticsPluginDefinition.Settings.readAll(
                ConfigReader.ofEntry(ConfigFactory.load().getConfig("shared.analytics").withOnlyPath(PLUGINS), keys(PLUGINS)), PLUGINS);
        assertThat(plugins).as("analytics plugins of the shipped configuration").isNotEmpty();

        plugins.forEach((name, settings) -> {
            ManifestEntry entry = manifestOf(new AnalyticsPluginDefinition(name, settings));
            if (entry != null && entry.visualization != null) {
                assertThat(entry.visualization.type)
                        .as("%s asks for a chart type the frontend registers", name)
                        .isIn(registered);
            }
        });
    }

    private static ManifestEntry manifestOf(AnalyticsPluginDefinition definition) {
        IAnalyticsPlugin plugin = definition.build();
        SimulationMetadata metadata = SimulationMetadata.newBuilder()
            .setSimulationRunId("test-run")
            .setResolvedConfigJson(TestMetadataHelper.createResolvedConfigJson(64, 64))
            .build();
        plugin.initialize(new IAnalyticsContext() {
            @Override public SimulationMetadata getMetadata() { return metadata; }
            @Override public String getRunId() { return "test-run"; }
        });
        return plugin.getManifestEntry();
    }

    private static List<String> registeredChartTypes() throws IOException {
        List<String> types = new ArrayList<>();
        try (Stream<Path> files = Files.walk(CHART_DIR)) {
            for (Path file : files.filter(f -> f.toString().endsWith(".js")).toList()) {
                Matcher matcher = REGISTRATION.matcher(Files.readString(file));
                while (matcher.find()) {
                    types.add(matcher.group(1));
                }
            }
        }
        return types;
    }
}
