package org.evochora.util;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import com.typesafe.config.ConfigParseOptions;

/**
 * The place the reader names for a fault of a value: the file and the line, where the value comes
 * from a single line of one file, and nothing anywhere else.
 */
@Tag("integration")
class ConfigReaderOriginTest {

    @TempDir
    Path directory;

    private Path file(String name, String content) throws IOException {
        return Files.writeString(directory.resolve(name), content);
    }

    private static Config parse(Path file) {
        return ConfigFactory.parseFile(file.toFile());
    }

    private static ConfigReader.Keys keys(String... names) {
        ConfigReader.Keys keys = new ConfigReader.Keys();
        for (String name : names) {
            keys.add(name);
        }
        return keys;
    }

    @Test
    void aFaultOfAValueFromAFileNamesTheFileAndTheLine() throws IOException {
        Path file = file("evochora.conf", """
            size = 0
            block {
              level = high
              colour = red
            }
            entries { one = 1 }
            """);
        ConfigReader reader = ConfigReader.ofEntryWithoutKeyCheck(parse(file));

        assertThatThrownBy(() -> reader.requiredInt("size", 1))
            .hasMessage("setting 'size' must be at least 1, but was 0 (" + file + ": 1)");
        assertThatThrownBy(() -> reader.requiredInt("block.level"))
            .hasMessage("setting 'block.level' must be an integer, but was \"high\" (" + file + ": 3)");
        assertThatThrownBy(() -> reader.block("block", keys("level", "size")))
            .hasMessage("unknown setting 'block.colour' (" + file + ": 4). Known settings: level, size");
        assertThatThrownBy(() -> reader.entries("entries", name -> "Entry '" + name + "'", keys("size")))
            .hasMessage("Entry 'one': the entry must be a block, but was 1 (" + file + ": 6)");
    }

    @Test
    void aFaultOfAValueThatRefersToAnotherNamesTheLineTheValueStandsIn() throws IOException {
        Path file = file("evochora.conf", """
            shared = 0
            size = ${shared}
            """);

        assertThatThrownBy(() -> ConfigReader.ofEntryWithoutKeyCheck(parse(file).resolve()).requiredInt("size", 1))
            .hasMessage("setting 'size' must be at least 1, but was 0 (" + file + ": 1)");
    }

    @Test
    void aFaultOfAValueFromAResourceOfTheClassPathNamesTheResourceAndTheLine() throws IOException {
        file("defaults.conf", "\nsize = 0\n");

        try (URLClassLoader loader = new URLClassLoader(new URL[] {directory.toUri().toURL()}, null)) {
            Config config = ConfigFactory.parseResources("defaults.conf",
                ConfigParseOptions.defaults().setClassLoader(loader));

            assertThatThrownBy(() -> ConfigReader.ofEntryWithoutKeyCheck(config).requiredInt("size", 1))
                .hasMessage("setting 'size' must be at least 1, but was 0 (defaults.conf: 2)");
        }
    }

    @Test
    void aClassNameThatCannotBeUsedNamesTheFileAndTheLineOfTheName() throws IOException {
        Path file = file("evochora.conf", "\nclass-name = org.example.Missing\nother = java.lang.String\n");
        ConfigReader reader = ConfigReader.ofEntryWithoutKeyCheck(parse(file));

        assertThatThrownBy(() -> reader.requiredClassName("class-name").load(Runnable.class))
            .hasMessage("setting 'class-name' names 'org.example.Missing', which is not found (" + file + ": 2)");
        assertThatThrownBy(() -> reader.requiredClassName("other").load(Runnable.class))
            .hasMessage("setting 'other' names 'java.lang.String', which does not implement java.lang.Runnable ("
                + file + ": 3)");
    }

    @Test
    void aMissingSettingHasNoPlace() throws IOException {
        Path file = file("evochora.conf", "size = null");

        assertThatThrownBy(() -> ConfigReader.ofEntryWithoutKeyCheck(parse(file)).requiredInt("size"))
            .hasMessage("setting 'size' is missing");
    }

    @Test
    void aValuePutTogetherFromSeveralLinesHasNoPlace() throws IOException {
        Path file = file("evochora.conf", """
            base = data
            path = ${base}"/runs"
            """);

        assertThatThrownBy(() -> ConfigReader.ofEntryWithoutKeyCheck(parse(file).resolve()).requiredInt("path"))
            .hasMessage("setting 'path' must be an integer, but was \"data/runs\"");
    }

    @Test
    void aBlockMergedFromTwoFilesHasNoPlace() throws IOException {
        Config merged = parse(file("evochora.conf", "block { size = 1 }"))
            .withFallback(parse(file("defaults.conf", "block { level = 1 }")));

        assertThatThrownBy(() -> ConfigReader.ofEntryWithoutKeyCheck(merged).requiredInt("block"))
            .hasMessage("setting 'block' must be an integer, but was a block");
    }

    @Test
    void aValueThatDoesNotComeFromAFileHasNoPlace() {
        assertThatThrownBy(() -> ConfigReader.ofEntryWithoutKeyCheck(ConfigFactory.parseString("size = 0")).requiredInt("size", 1))
            .hasMessage("setting 'size' must be at least 1, but was 0");
        assertThatThrownBy(() -> ConfigReader.ofEntryWithoutKeyCheck(ConfigFactory.parseMap(Map.of("size", 0)))
                .requiredInt("size", 1))
            .hasMessage("setting 'size' must be at least 1, but was 0");
    }
}
