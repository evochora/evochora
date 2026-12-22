package org.evochora.cli.commands.cleanup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link CleanupCommandOptions} reads every option of the command {@code cleanup}, takes
 * none for granted, rejects an option it does not know, reads every entry of {@code resources} as a
 * definition of a resource, takes the entry {@code storage} names as the storage, and takes
 * {@code resources} and {@code database} as a whole.
 */
@Tag("unit")
class CleanupCommandOptionsTest {

    private static final String OWNER = "Command 'cleanup'";

    private static final Config COMPLETE = ConfigFactory.parseString("""
        resources { any-storage { className = "a.Storage", options { rootDirectory = "/x" } } }
        storage = "any-storage"
        data-directory = "/data"
        database { jdbcUrl = "jdbc:h2:/data/db", username = "sa", password = "", maxPoolSize = 3 }
        """);

    @Test
    void readsEveryOption() {
        CleanupCommandOptions options = CleanupCommandOptions.fromConfig(OWNER, COMPLETE);

        assertThat(options.resources().getString("any-storage.className")).isEqualTo("a.Storage");
        assertThat(options.definitions()).singleElement().satisfies(definition -> {
            assertThat(definition.name()).isEqualTo("any-storage");
            assertThat(definition.className()).isEqualTo("a.Storage");
            assertThat(definition.options().getString("rootDirectory")).isEqualTo("/x");
        });
        assertThat(options.storage().name()).isEqualTo("any-storage");
        assertThat(options.storage().className()).isEqualTo("a.Storage");
        assertThat(options.dataDirectory()).isEqualTo("/data");
        assertThat(options.database().getString("jdbcUrl")).isEqualTo("jdbc:h2:/data/db");
        assertThat(options.database().getInt("maxPoolSize")).isEqualTo(3);
    }

    @Test
    void anEntryOfTheResourcesThatCannotBeReadIsNamedWithTheResource() {
        assertThatThrownBy(() -> CleanupCommandOptions.fromConfig(OWNER, COMPLETE.withoutPath("resources.any-storage.options")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage(OWNER + ", resource 'any-storage': setting 'options' is missing");
    }

    @ParameterizedTest
    @ValueSource(strings = {"resources", "storage", "data-directory", "database"})
    void aMissingOptionIsNamed(String option) {
        assertThatThrownBy(() -> CleanupCommandOptions.fromConfig(OWNER, COMPLETE.withoutPath(option)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage(OWNER + ": setting '" + option + "' is missing");
    }

    @Test
    void anUnknownOptionIsNamed() {
        assertThatThrownBy(() -> CleanupCommandOptions.fromConfig(OWNER,
                ConfigFactory.parseString("storage-directory = x").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith(OWNER + ": unknown setting 'storage-directory' (");
    }

    @Test
    void aStorageThatIsNoEntryOfTheResourcesIsNamed() {
        assertThatThrownBy(() -> CleanupCommandOptions.fromConfig(OWNER,
                ConfigFactory.parseString("storage = other-storage").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage(OWNER + ": setting 'storage' names 'other-storage', which is no entry of 'resources'");
    }
}
