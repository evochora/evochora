package org.evochora.node;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link NodeSettings} reads the block {@code node} completely and strictly: the startup
 * sequence, every entry of {@code processes} with its keys, and the rules that tie the sequence to
 * the entries.
 */
@Tag("unit")
class NodeSettingsTest {

    private static final Config COMPLETE = ConfigFactory.parseString("""
        startup-sequence = [broker, pipeline, http]
        processes {
          broker { class-name = "a.Broker", settings { port = 1 } }
          pipeline { class-name = "a.Pipeline", settings {} }
          http {
            class-name = "a.Http"
            settings { host = "localhost" }
            require { serviceManager = "pipeline", gone = null }
          }
          unused { class-name = "a.Unused", settings {} }
          removed = null
        }
        """);

    @Test
    void readsTheProcessesOfTheSequenceInItsOrderWithTheirKeys() {
        NodeSettings settings = NodeSettings.fromConfig(COMPLETE);

        assertThat(settings.startupSequence()).extracting(NodeSettings.ProcessEntry::name)
            .containsExactly("broker", "pipeline", "http");
        NodeSettings.ProcessEntry broker = settings.startupSequence().get(0);
        assertThat(broker.className().name()).isEqualTo("a.Broker");
        assertThat(broker.settings().getInt("port")).isEqualTo(1);
        assertThat(broker.requires()).isEmpty();
        NodeSettings.ProcessEntry http = settings.startupSequence().get(2);
        assertThat(http.settings().getString("host")).isEqualTo("localhost");
        assertThat(http.requires()).as("a name set to null is not required")
            .containsExactlyEntriesOf(Map.of("serviceManager", "pipeline"));
    }

    @Test
    void anEmptySequenceStartsNothing() {
        NodeSettings settings = NodeSettings.fromConfig(
            ConfigFactory.parseString("startup-sequence = []").withFallback(COMPLETE));

        assertThat(settings.startupSequence()).isEmpty();
    }

    @Test
    void theSequenceIsRequired() {
        assertThatThrownBy(() -> NodeSettings.fromConfig(COMPLETE.withoutPath("startup-sequence")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Node: setting 'startup-sequence' is missing");
    }

    @Test
    void theProcessesAreRequired() {
        assertThatThrownBy(() -> NodeSettings.fromConfig(COMPLETE.withoutPath("processes")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Node: setting 'processes' is missing");
    }

    @Test
    void anUnknownSettingOfTheBlockIsRejected() {
        assertThatThrownBy(() -> NodeSettings.fromConfig(ConfigFactory.parseString("other = 1").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("Node: unknown setting 'other'")
            .hasMessageEndingWith("Known settings: processes, startup-sequence");
    }

    @Test
    void theClassNameOfAProcessIsRequired() {
        assertThatThrownBy(() -> NodeSettings.fromConfig(COMPLETE.withoutPath("processes.unused.class-name")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Process 'unused': setting 'class-name' is missing");
    }

    @Test
    void theSettingsOfAProcessAreRequired() {
        assertThatThrownBy(() -> NodeSettings.fromConfig(COMPLETE.withoutPath("processes.pipeline.settings")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Process 'pipeline': setting 'settings' is missing");
    }

    @Test
    void anUnknownSettingOfAProcessIsRejected() {
        Config config = ConfigFactory.parseString("processes.broker.enabled = true").withFallback(COMPLETE);

        assertThatThrownBy(() -> NodeSettings.fromConfig(config))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("Process 'broker': unknown setting 'enabled'")
            .hasMessageEndingWith("Known settings: class-name, require, settings");
    }

    @Test
    void aProcessThatIsNoBlockIsRejected() {
        Config config = ConfigFactory.parseString("processes.broker = 1").withFallback(COMPLETE);

        assertThatThrownBy(() -> NodeSettings.fromConfig(config))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Process 'broker': the entry must be a block, but was 1");
    }

    @Test
    void aRequireThatIsNoBlockIsRejected() {
        Config config = ConfigFactory.parseString("processes.http.require = \"pipeline\"").withFallback(COMPLETE);

        assertThatThrownBy(() -> NodeSettings.fromConfig(config))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Process 'http': setting 'require' must be a block of named entries, "
                + "but was \"pipeline\"");
    }

    @Test
    void aRequiredNameThatIsNoStringIsRejected() {
        Config config = ConfigFactory.parseString("processes.http.require.serviceManager = [pipeline]")
            .withFallback(COMPLETE);

        assertThatThrownBy(() -> NodeSettings.fromConfig(config))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Process 'http': setting 'require.serviceManager' must be a string, but was a list");
    }

    @Test
    void aNameTwiceInTheSequenceIsRejected() {
        Config config = ConfigFactory.parseString("startup-sequence = [broker, pipeline, broker]").withFallback(COMPLETE);

        assertThatThrownBy(() -> NodeSettings.fromConfig(config))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Node: setting 'startup-sequence' names 'broker' twice");
    }

    @Test
    void aNameOfTheSequenceWithoutAnEntryIsRejected() {
        Config config = ConfigFactory.parseString("startup-sequence = [broker, missing]").withFallback(COMPLETE);

        assertThatThrownBy(() -> NodeSettings.fromConfig(config))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Node: setting 'startup-sequence' names 'missing', which is no entry of 'processes'");
    }

    @Test
    void aNameOfTheSequenceWhoseEntryIsSetToNullIsRejected() {
        Config config = ConfigFactory.parseString("startup-sequence = [removed]").withFallback(COMPLETE);

        assertThatThrownBy(() -> NodeSettings.fromConfig(config))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Node: setting 'startup-sequence' names 'removed', which is no entry of 'processes'");
    }

    @Test
    void aProcessThatRequiresOneAfterItIsRejected() {
        Config config = ConfigFactory.parseString("startup-sequence = [broker, http, pipeline]").withFallback(COMPLETE);

        assertThatThrownBy(() -> NodeSettings.fromConfig(config))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Process 'http': setting 'require.serviceManager' names 'pipeline', "
                + "which does not stand before 'http' in 'startup-sequence'");
    }

    @Test
    void aProcessThatRequiresOneOutsideTheSequenceIsRejected() {
        Config config = ConfigFactory.parseString("startup-sequence = [broker, http]").withFallback(COMPLETE);

        assertThatThrownBy(() -> NodeSettings.fromConfig(config))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Process 'http': setting 'require.serviceManager' names 'pipeline', "
                + "which does not stand before 'http' in 'startup-sequence'");
    }

    @Test
    void aProcessThatRequiresAnUndefinedOneIsRejected() {
        Config config = ConfigFactory.parseString("processes.http.require.serviceManager = nowhere").withFallback(COMPLETE);

        assertThatThrownBy(() -> NodeSettings.fromConfig(config))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Process 'http': setting 'require.serviceManager' names 'nowhere', "
                + "which does not stand before 'http' in 'startup-sequence'");
    }

    @Test
    void aProcessOutsideTheSequenceIsReadAndItsRequiresAreNotChecked() {
        Config config = ConfigFactory.parseString("processes.unused.require.x = nowhere").withFallback(COMPLETE);

        assertThat(NodeSettings.fromConfig(config).startupSequence()).extracting(NodeSettings.ProcessEntry::name)
            .containsExactly("broker", "pipeline", "http");
    }
}
