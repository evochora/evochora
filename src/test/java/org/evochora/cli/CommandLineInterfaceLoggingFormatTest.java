package org.evochora.cli;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;

import org.evochora.junit.extensions.logging.ExpectLog;
import org.evochora.junit.extensions.logging.LogLevel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.typesafe.config.ConfigFactory;

/**
 * The format of the log given as the Java system property {@code logging.format} or with
 * {@code --set} holds before the configuration file is read, so that a file that cannot be loaded is
 * reported in it. The tests see the format by the appender the call selected.
 */
@Tag("unit")
@ExpectLog(level = LogLevel.ERROR, messagePattern = "Configuration file not found: .*missing\\.conf.*")
class CommandLineInterfaceLoggingFormatTest {

    private static final String FORMAT_PROPERTY = "logging.format";

    @TempDir
    Path dir;

    @BeforeEach
    @AfterEach
    void clearTheFormat() {
        System.clearProperty(FORMAT_PROPERTY);
        ConfigFactory.invalidateCaches();
    }

    @Test
    void aFileThatCannotBeLoadedIsReportedInTheFormatOfTheSystemProperty() {
        System.setProperty(FORMAT_PROPERTY, "JSON");
        ConfigFactory.invalidateCaches();

        assertReportedThrough("JSON", CliCall.onTheShippedLogging("-c", missing(), "probe"));
    }

    @Test
    void aFileThatCannotBeLoadedIsReportedInTheFormatOfSet() {
        assertReportedThrough("JSON", CliCall.onTheShippedLogging("-c", missing(), "--set", "logging.format=JSON", "probe"));
    }

    @Test
    void setRanksAboveTheSystemPropertyAlsoBeforeTheFileIsRead() {
        System.setProperty(FORMAT_PROPERTY, "JSON");
        ConfigFactory.invalidateCaches();

        assertReportedThrough("DETAILED",
            CliCall.onTheShippedLogging("-c", missing(), "--set", "logging.format=DETAILED", "probe"));
    }

    /** What the format refers to stands in the file, so the logging stays as it was when the JVM started. */
    @Test
    void aFormatOnlyTheFileCouldDefineLeavesTheLoggingAsItIs() {
        assertReportedThrough(null, CliCall.of("-c", missing(), "--set", "logging.format=${my.format}", "probe"));
    }

    private String missing() {
        return dir.resolve("missing.conf").toString();
    }

    private static void assertReportedThrough(String appender, CliCall call) {
        assertThat(call.exitCode()).isEqualTo(1);
        assertThat(call.log()).singleElement().satisfies(event -> {
            assertThat(event.message()).startsWith("Configuration file not found").hasLineCount(1);
            assertThat(event.thrown()).isNull();
            assertThat(event.appender()).isEqualTo(appender);
        });
    }
}
