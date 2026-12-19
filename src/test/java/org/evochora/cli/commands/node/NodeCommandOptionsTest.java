package org.evochora.cli.commands.node;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link NodeCommandOptions} reads every option of the command {@code node}, takes none
 * for granted, rejects an option it does not know, takes the blocks {@code resources},
 * {@code profiles} and {@code node} as a whole, and checks what can be checked of them.
 */
@Tag("unit")
class NodeCommandOptionsTest {

    private static final String OWNER = "Command 'node'";

    private static final Config COMPLETE = ConfigFactory.parseString("""
        resources { "any.storage" { className = "a.Storage" } }
        storage = "any.storage"
        profiles { sparse { sampling-interval = 10 }, dense { sampling-interval = 250 } }
        node { processes { http { className = "a.Process" } } }
        show-welcome-message = false
        """);

    @Test
    void readsEveryOption() {
        NodeCommandOptions options = NodeCommandOptions.fromConfig(OWNER, COMPLETE);

        assertThat(options.resources().root().keySet()).containsExactly("any.storage");
        assertThat(options.storage()).isEqualTo("any.storage");
        assertThat(options.profiles().root().keySet()).containsExactlyInAnyOrder("sparse", "dense");
        assertThat(options.node().getString("processes.http.className")).isEqualTo("a.Process");
        assertThat(options.showWelcomeMessage()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"resources", "storage", "profiles", "node", "show-welcome-message"})
    void aMissingOptionIsNamed(String option) {
        assertThatThrownBy(() -> NodeCommandOptions.fromConfig(OWNER, COMPLETE.withoutPath(option)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith(OWNER + ": setting '" + option + "'");
    }

    @Test
    void anUnknownOptionIsNamed() {
        assertThatThrownBy(() -> NodeCommandOptions.fromConfig(OWNER,
                ConfigFactory.parseString("environment {}").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith(OWNER + ": unknown setting 'environment' (");
    }

    @Test
    void aStorageThatIsNoResourceIsNamed() {
        assertThatThrownBy(() -> NodeCommandOptions.fromConfig(OWNER,
                ConfigFactory.parseString("storage = other").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage(OWNER + ": setting 'storage' names 'other', which is no entry of 'resources'");
    }

    @Test
    void aNodeWithoutProcessesIsNamed() {
        assertThatThrownBy(() -> NodeCommandOptions.fromConfig(OWNER, COMPLETE.withoutPath("node.processes")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage(OWNER + ": setting 'node.processes' is missing");
    }
}
