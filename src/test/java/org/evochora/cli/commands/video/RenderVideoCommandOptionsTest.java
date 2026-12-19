package org.evochora.cli.commands.video;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link RenderVideoCommandOptions} reads every option of the command {@code video}, takes
 * none for granted, rejects an option it does not know, and checks that the option {@code storage}
 * names an entry of {@code resources}.
 */
@Tag("unit")
class RenderVideoCommandOptionsTest {

    private static final String OWNER = "Command 'video'";

    private static final Config COMPLETE = ConfigFactory.parseString("""
        resources { any-storage { className = "a.Storage", options { rootDirectory = "/x" } } }
        storage = "any-storage"
        """);

    @Test
    void readsEveryOption() {
        RenderVideoCommandOptions options = RenderVideoCommandOptions.fromConfig(OWNER, COMPLETE);

        assertThat(options.storage()).isEqualTo("any-storage");
        assertThat(options.resources().getString("any-storage.className")).isEqualTo("a.Storage");
    }

    @ParameterizedTest
    @ValueSource(strings = {"resources", "storage"})
    void aMissingOptionIsNamed(String option) {
        assertThatThrownBy(() -> RenderVideoCommandOptions.fromConfig(OWNER, COMPLETE.withoutPath(option)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith(OWNER + ": setting '");
    }

    @Test
    void anUnknownOptionIsNamed() {
        assertThatThrownBy(() -> RenderVideoCommandOptions.fromConfig(OWNER,
                ConfigFactory.parseString("profiles {}").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith(OWNER + ": unknown setting 'profiles' (");
    }

    @Test
    void aStorageThatIsNoResourceIsNamed() {
        assertThatThrownBy(() -> RenderVideoCommandOptions.fromConfig(OWNER,
                ConfigFactory.parseString("storage = other").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage(OWNER + ": setting 'storage' names 'other', which is no entry of 'resources'");
    }
}
