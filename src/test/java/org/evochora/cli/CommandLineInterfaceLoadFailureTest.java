package org.evochora.cli;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;

import org.evochora.junit.extensions.logging.ExpectLog;
import org.evochora.junit.extensions.logging.LogLevel;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A configuration that cannot be loaded ends the call with exit code 1, a call that asks only for
 * the help included: the help lists the commands, which the configuration names.
 */
@Tag("unit")
class CommandLineInterfaceLoadFailureTest {

    @Test
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Configuration file not found: .*missing\\.conf.*")
    void aConfigurationThatCannotBeLoadedEndsEvenTheHelp(@TempDir Path dir) {
        CliCall call = CliCall.of("-c", dir.resolve("missing.conf").toString(), "--help");

        assertThat(call.exitCode()).isEqualTo(1);
        assertThat(call.out()).isEmpty();
        assertThat(call.faults()).singleElement().satisfies(fault -> assertThat(fault.thrown()).isNull());
    }
}
