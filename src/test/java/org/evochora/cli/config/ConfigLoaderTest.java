package org.evochora.cli.config;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link ConfigLoader} to verify the configuration priority hierarchy:
 * <ol>
 *   <li>Override layer of the caller (highest priority)</li>
 *   <li>System Properties</li>
 *   <li>Configuration File</li>
 *   <li>Default reference configuration (lowest priority)</li>
 * </ol>
 */
@Tag("unit")
@ExtendWith(LogWatchExtension.class)
class ConfigLoaderTest {

    @BeforeEach
    void setUp() {
        // reference.conf resolves its paths against the project directory, which resolve() sets
        System.setProperty(ConfigLoader.HOME_KEY, System.getProperty("java.io.tmpdir"));
        ConfigFactory.invalidateCaches();
    }

    @AfterEach
    void tearDown() {
        System.clearProperty("test.value");
        System.clearProperty("test.priority");
        System.clearProperty("test.nested.setting");
        System.clearProperty("test.base-value");
        System.clearProperty("test.referenced-value");
        System.clearProperty(ConfigLoader.HOME_KEY);
        ConfigFactory.invalidateCaches();
    }

    @Test
    @DisplayName("loadFromFile should load configuration file with defaults when no overrides present")
    void loadFromFile_shouldLoadConfigFileWithDefaults() {
        Config config = ConfigLoader.loadFromFile(testResource("test-config.conf"));

        assertNotNull(config);
        assertTrue(config.hasPath("test.value"));
        assertEquals("file-value", config.getString("test.value"));
        assertEquals("file-priority", config.getString("test.priority"));
        assertEquals("file-nested", config.getString("test.nested.setting"));
    }

    @Test
    @DisplayName("System property should override file configuration")
    void loadFromFile_systemPropertyShouldOverrideFileConfig() {
        System.setProperty("test.value", "system-value");
        ConfigFactory.invalidateCaches();

        Config config = ConfigLoader.loadFromFile(testResource("test-config.conf"));

        assertEquals("system-value", config.getString("test.value"));
        assertEquals("file-priority", config.getString("test.priority"));
    }

    @Test
    @DisplayName("System property should override nested configuration values")
    void loadFromFile_systemPropertyShouldOverrideNestedConfig() {
        System.setProperty("test.nested.setting", "system-nested");
        ConfigFactory.invalidateCaches();

        Config config = ConfigLoader.loadFromFile(testResource("test-config.conf"));

        assertEquals("system-nested", config.getString("test.nested.setting"));
        assertEquals("file-value", config.getString("test.value"));
    }

    @Test
    @DisplayName("loadDefaults should return valid config without a config file")
    void loadDefaults_shouldReturnValidConfig() {
        Config config = ConfigLoader.loadDefaults();

        assertEquals(1, config.getInt("shared.presets.recordings.full.sampling-interval"),
                "The classpath defaults carry the recording profiles from reference.conf");
    }

    @Test
    @DisplayName("Should preserve configuration hierarchy order")
    void loadFromFile_shouldPreserveConfigurationHierarchyOrder() {
        System.setProperty("test.priority", "system-priority");
        System.setProperty("test.value", "system-value");
        ConfigFactory.invalidateCaches();

        Config config = ConfigLoader.loadFromFile(testResource("test-config.conf"));

        assertEquals("system-priority", config.getString("test.priority"));
        assertEquals("system-value", config.getString("test.value"));
        assertEquals("file-nested", config.getString("test.nested.setting"));
    }

    @Test
    @DisplayName("Should resolve configuration references correctly")
    void loadFromFile_shouldResolveConfigurationReferences() {
        System.setProperty("test.priority", "system-override");
        ConfigFactory.invalidateCaches();

        Config config = ConfigLoader.loadFromFile(testResource("references-config.conf"));

        assertEquals("base-suffix", config.getString("test.referenced-value"));
        assertEquals("system-override", config.getString("test.priority"));
    }

    @Test
    @DisplayName("Profile override should propagate through substitution chain to downstream services")
    void loadFromFile_profileOverrideShouldPropagateToServices() {
        Config userConfig = ConfigFactory.parseString("shared.run.recording = ${shared.presets.recordings.dense}");
        Config config = ConfigFactory.systemProperties()
                .withFallback(userConfig)
                .withFallback(ConfigFactory.defaultReferenceUnresolved())
                .resolve();

        // Read profile values as source of truth (not hardcoded — profile values may change)
        int profileSamplingInterval = config.getInt("shared.presets.recordings.dense.sampling-interval");
        int profileInsertBatchSize = config.getInt("shared.presets.recordings.dense.insert-batch-size");
        int profileAnalysisInterval = config.getInt("shared.presets.recordings.dense.analysis-interval");

        // Recording level: profile values applied
        assertEquals(profileSamplingInterval, config.getInt("shared.run.recording.sampling-interval"));
        assertEquals(profileInsertBatchSize, config.getInt("shared.run.recording.insert-batch-size"));

        // Downstream: simulation-engine picks up the recording via ${shared.run.recording.xxx}
        assertEquals(profileSamplingInterval, config.getInt("pipeline.services.simulation-engine.settings.sampling-interval"));

        // Downstream: indexer picks up the insert batch size the profile names
        assertEquals(profileInsertBatchSize, config.getInt("pipeline.services.environment-indexer-1.settings.insert-batch-size"));

        // Downstream: the analytics plugins pick up the analysis interval through shared.analytics
        assertEquals(profileAnalysisInterval, config.getInt("shared.analytics.analysis-interval"));
        assertEquals(profileAnalysisInterval, config.getInt("shared.analytics.plugins.population.settings.analysis-interval"));
    }

    @Test
    @DisplayName("Override layer should win over the config file and the system properties")
    void loadFromFile_overrideShouldWinOverFileAndSystemProperty() {
        System.setProperty("test.value", "system-value");
        ConfigFactory.invalidateCaches();
        Config overrides = ConfigFactory.parseString("test.value = \"override-value\"");

        Config config = ConfigLoader.loadFromFile(testResource("test-config.conf"), overrides);

        assertEquals("override-value", config.getString("test.value"));
        assertEquals("file-priority", config.getString("test.priority"));
    }

    @Test
    @DisplayName("Override of shared.run-id should reach the simulation engine's resume.run-id")
    void loadFromFile_runIdOverrideShouldReachResumeRunId() {
        Config overrides = ConfigFactory.parseString("shared.run-id = \"20260101-12000000-abc\"");

        Config config = ConfigLoader.loadFromFile(testResource("test-config.conf"), overrides);

        assertEquals("20260101-12000000-abc",
                config.getString("pipeline.services.simulation-engine.settings.resume.run-id"));
    }

    @Test
    @DisplayName("Profile substitution in the override layer should reach downstream services")
    void loadFromFile_profileSubstitutionInOverrideShouldReachServices() {
        Config overrides = ConfigFactory.parseString("shared.run.recording = ${shared.presets.recordings.dense}");

        Config config = ConfigLoader.loadFromFile(testResource("test-config.conf"), overrides);

        int profileSamplingInterval = config.getInt("shared.presets.recordings.dense.sampling-interval");
        assertEquals(profileSamplingInterval, config.getInt("shared.run.recording.sampling-interval"));
        assertEquals(profileSamplingInterval,
                config.getInt("pipeline.services.simulation-engine.settings.sampling-interval"));
    }

    @Test
    @DisplayName("Sampling interval set on top of a profile should win over the profile's value")
    void loadFromFile_samplingIntervalShouldWinOverProfileInSameOverrideDocument() {
        Config overrides = ConfigFactory.parseString("""
                shared.run.recording = ${shared.presets.recordings.dense}
                shared.run.recording.sampling-interval = 7
                """);

        Config config = ConfigLoader.loadFromFile(testResource("test-config.conf"), overrides);

        assertEquals(7, config.getInt("shared.run.recording.sampling-interval"));
        assertEquals(7, config.getInt("pipeline.services.simulation-engine.settings.sampling-interval"));
        // The rest of the profile still applies
        assertEquals(config.getInt("shared.presets.recordings.dense.snapshot-interval"),
                config.getInt("shared.run.recording.snapshot-interval"));
    }

    @Test
    @DisplayName("Sampling interval alone should win over the configured recording profile")
    void loadFromFile_samplingIntervalWithoutProfileShouldWinOverConfiguredProfile() {
        Config overrides = ConfigFactory.parseString("shared.run.recording.sampling-interval = 13");

        Config config = ConfigLoader.loadFromFile(testResource("test-config.conf"), overrides);

        assertEquals(13, config.getInt("shared.run.recording.sampling-interval"));
        assertEquals(13, config.getInt("pipeline.services.simulation-engine.settings.sampling-interval"));
    }

    @Test
    @DisplayName("loadDefaults should place the override layer above the system properties")
    void loadDefaults_overrideShouldWinOverSystemProperty() {
        System.setProperty("test.value", "system-value");
        ConfigFactory.invalidateCaches();
        Config overrides = ConfigFactory.parseString("test.value = \"override-value\"");

        Config config = ConfigLoader.loadDefaults(overrides);

        assertEquals("override-value", config.getString("test.value"));
    }

    @Test
    @DisplayName("The system property evochora.home names the project directory")
    void detectProjectDirectory_systemPropertyWins(@TempDir Path dir) throws IOException {
        File jar = jarIn(dir.resolve("install").resolve("lib"));

        ConfigLoader.ProjectDirectory folder = ConfigLoader.detectProjectDirectory(
                dir.resolve("given").toString(), jar, dir.toFile());

        assertEquals(dir.resolve("given").toFile().getAbsoluteFile(), folder.directory());
        assertEquals("-Devochora.home", folder.source());
    }

    @Test
    @DisplayName("A JAR in lib/ makes the directory above it the project directory")
    void detectProjectDirectory_jarInLibIsAnInstallation(@TempDir Path dir) throws IOException {
        File jar = jarIn(dir.resolve("install").resolve("lib"));

        ConfigLoader.ProjectDirectory folder = ConfigLoader.detectProjectDirectory(null, jar, dir.resolve("elsewhere").toFile());

        assertEquals(dir.resolve("install").toFile().getAbsoluteFile(), folder.directory());
        assertEquals("the installation", folder.source());
    }

    @Test
    @DisplayName("A JAR outside lib/ belongs to no installation: the working directory is the project directory")
    void detectProjectDirectory_jarOutsideLibFallsBackToWorkingDirectory(@TempDir Path dir) throws IOException {
        File jar = jarIn(dir.resolve("build").resolve("libs"));

        ConfigLoader.ProjectDirectory folder = ConfigLoader.detectProjectDirectory(null, jar, dir.toFile());

        assertEquals(dir.toFile().getAbsoluteFile(), folder.directory());
        assertEquals("the working directory", folder.source());
    }

    @Test
    @DisplayName("Classes run from a build directory fall back to the working directory")
    void detectProjectDirectory_classesDirectoryFallsBackToWorkingDirectory(@TempDir Path dir) throws IOException {
        File classes = Files.createDirectories(dir.resolve("build").resolve("classes")).toFile();

        assertEquals(dir.toFile().getAbsoluteFile(),
                ConfigLoader.detectProjectDirectory(null, classes, dir.toFile()).directory());
        assertEquals(dir.toFile().getAbsoluteFile(),
                ConfigLoader.detectProjectDirectory(null, null, dir.toFile()).directory());
    }

    @Test
    @DisplayName("resolve takes config/evochora.conf of the project directory, puts the folder into evochora.home and names it")
    void resolve_takesTheConfigurationOfTheProjectDirectory(@TempDir Path dir) throws IOException {
        Files.createDirectories(dir.resolve("config"));
        Files.writeString(dir.resolve("config").resolve("evochora.conf"), "test.value = \"project-value\"\n");
        System.setProperty(ConfigLoader.HOME_KEY, dir.toString());
        ConfigFactory.invalidateCaches();
        List<String> messages = new ArrayList<>();

        LoadedConfiguration loaded = ConfigLoader.resolve(null, (level, message) -> messages.add(message));

        assertEquals("project-value", loaded.block("test").getString("value"));
        assertEquals(Optional.of(dir.resolve("config").resolve("evochora.conf").toAbsolutePath()), loaded.file());
        assertEquals(dir.toFile().getAbsolutePath(), loaded.block("evochora").getString("home"));
        assertTrue(messages.contains("Project: " + dir.toFile().getAbsolutePath()), "Messages: " + messages);
        assertTrue(messages.contains("Project directory taken from -Devochora.home"), "Messages: " + messages);
    }

    @Test
    @DisplayName("A relative -Devochora.home reaches the configuration as the absolute directory the messages name")
    void resolve_relativeProjectDirectoryReachesTheConfigurationAbsolute() {
        System.setProperty(ConfigLoader.HOME_KEY, "my-project");
        ConfigFactory.invalidateCaches();
        List<String> messages = new ArrayList<>();
        String absolute = new File("my-project").getAbsolutePath();

        LoadedConfiguration loaded = ConfigLoader.resolve(null, (level, message) -> messages.add(message));

        assertEquals(Optional.empty(), loaded.file(), "no file is found, only the shipped defaults hold");
        assertEquals(absolute, loaded.block("evochora").getString("home"));
        assertTrue(new File(loaded.block("shared").getString("data-directory")).isAbsolute(),
            "shared.data-directory is relative: " + loaded.block("shared").getString("data-directory"));
        assertTrue(messages.contains("Project: " + absolute), "Messages: " + messages);
        assertTrue(messages.contains("Project directory taken from -Devochora.home"), "Messages: " + messages);
    }

    @Test
    @DisplayName("An explicit configuration file gets evochora.home as well")
    void resolve_explicitFileGetsTheProjectDirectory(@TempDir Path dir) {
        System.setProperty(ConfigLoader.HOME_KEY, dir.toString());
        ConfigFactory.invalidateCaches();

        LoadedConfiguration loaded = ConfigLoader.resolve(testResource("test-config.conf"), (level, message) -> { });

        assertEquals("file-value", loaded.block("test").getString("value"));
        assertEquals(Optional.of(testResource("test-config.conf").getAbsoluteFile().toPath()), loaded.file());
        assertEquals(dir.toFile().getAbsolutePath(), loaded.block("evochora").getString("home"));
    }

    @Test
    @DisplayName("shared.project-directory set in a file moves the data and the base directory of the source roots with it")
    void resolve_projectDirectoryMovesWhatDerivesFromIt(@TempDir Path dir) throws IOException {
        Path elsewhere = dir.resolve("elsewhere");
        Path file = dir.resolve("experiment.conf");
        Files.writeString(file, "shared.project-directory = \"" + elsewhere.toString().replace("\\", "/") + "\"\n");
        System.setProperty(ConfigLoader.HOME_KEY, dir.toString());
        ConfigFactory.invalidateCaches();

        LoadedConfiguration loaded = ConfigLoader.resolve(file.toFile(), (level, message) -> { });

        String moved = elsewhere.toString().replace("\\", "/");
        assertEquals(moved + "/data", loaded.block("shared").getString("data-directory"));
        assertEquals(moved, loaded.block("pipeline")
                .getString("services.simulation-engine.settings.compiler.base-directory"));
    }

    @Test
    @DisplayName("A file named by -Dconfig.file is loaded and handed back as the loaded file")
    void resolve_systemPropertyFileIsTheLoadedFile() {
        File file = testResource("test-config.conf");
        System.setProperty("config.file", file.getPath());
        ConfigFactory.invalidateCaches();
        try {
            List<String> messages = new ArrayList<>();

            LoadedConfiguration loaded = ConfigLoader.resolve(null, (level, message) -> messages.add(message));

            assertEquals("file-value", loaded.block("test").getString("value"));
            assertEquals(Optional.of(file.getAbsoluteFile().toPath()), loaded.file());
            assertTrue(messages.contains("Configuration: " + file.getAbsolutePath()), "Messages: " + messages);
        } finally {
            System.clearProperty("config.file");
            ConfigFactory.invalidateCaches();
        }
    }

    private static File jarIn(Path directory) throws IOException {
        Files.createDirectories(directory);
        return Files.createFile(directory.resolve("evochora.jar")).toFile();
    }

    /**
     * Locates a test resource file on the classpath.
     *
     * @param name the resource file name (relative to this test class's package).
     * @return the {@link File} pointing to the test resource.
     */
    private File testResource(final String name) {
        final URL url = getClass().getResource(name);
        assertNotNull(url, "Test resource not found: " + name);
        try {
            return new File(url.toURI());
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("Invalid test resource URI: " + url, e);
        }
    }

    @Test
    @DisplayName("An environment variable reaches the configuration through a reference and in no other way")
    void environmentVariableReachesTheConfigurationThroughAReferenceOnly() {
        // Every process has this variable; Windows writes its name Path
        String name = System.getenv().keySet().stream().filter("PATH"::equalsIgnoreCase).findFirst().orElseThrow();
        Config overrides = ConfigFactory.parseString("test.from-environment = ${?" + name + "}");

        Config overFile = ConfigLoader.loadFromFile(testResource("test-config.conf"), overrides);
        Config overDefaults = ConfigLoader.loadDefaults(overrides);

        assertEquals(System.getenv(name), overFile.getString("test.from-environment"));
        assertFalse(overFile.hasPath(name));
        assertEquals(System.getenv(name), overDefaults.getString("test.from-environment"));
        assertFalse(overDefaults.hasPath(name));
    }

    @Test
    @DisplayName("Without its file, a block is known unless it refers to something the file defines")
    void blockWithoutFile_isEmptyWhereItRefersIntoTheFile() {
        Config overrides = ConfigFactory.parseString(
            "shared.run.recording = ${my.recording}, logging.default-level = WARN");

        assertEquals(Optional.empty(), ConfigLoader.blockWithoutFile("shared", overrides));
        Config logging = ConfigLoader.blockWithoutFile("logging", overrides).orElseThrow();
        assertEquals("WARN", logging.getString("default-level"));
        assertEquals("PLAIN", logging.getString("format"));
    }

    @Test
    @DisplayName("A block that is missing or no block is a fault of the configuration")
    void aMissingBlockIsAFaultOfTheConfiguration() {
        LoadedConfiguration loaded = ConfigLoader.resolve(testResource("test-config.conf"),
            ConfigFactory.parseString("text = 5, nothing = null"), (level, message) -> { });

        assertFault("Configuration: setting 'absent' is missing", () -> loaded.block("absent"));
        assertFault("Configuration: setting 'nothing' is missing", () -> loaded.block("nothing"));
        assertFault("Configuration: setting 'text' must be a block, but was 5", () -> loaded.block("text"));
        assertFault("Configuration: setting 'logging' is missing",
            () -> ConfigLoader.blockWithoutFile("logging", ConfigFactory.parseString("logging = null")));
    }

    private static void assertFault(String message, Executable call) {
        assertEquals(message, assertThrows(InvalidConfigurationException.class, call).getMessage());
    }
}
