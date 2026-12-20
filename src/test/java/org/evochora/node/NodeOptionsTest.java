package org.evochora.node;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigException;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link NodeOptions} reads the block {@code node} completely and strictly: the startup
 * sequence, every entry of {@code processes} with its keys, and the rules that tie the sequence to
 * the entries.
 */
@Tag("unit")
class NodeOptionsTest {

    private static final Config COMPLETE = ConfigFactory.parseString("""
        startup-sequence = [broker, pipeline, http]
        processes {
          broker { className = "a.Broker", options { port = 1 } }
          pipeline { className = "a.Pipeline", options {} }
          http {
            className = "a.Http"
            options { host = "localhost" }
            require { serviceManager = "pipeline", gone = null }
          }
          unused { className = "a.Unused", options {} }
          removed = null
        }
        """);

    @Test
    void readsTheProcessesOfTheSequenceInItsOrderWithTheirKeys() {
        NodeOptions options = NodeOptions.fromConfig(COMPLETE);

        assertThat(options.startupSequence()).extracting(NodeOptions.ProcessEntry::name)
            .containsExactly("broker", "pipeline", "http");
        NodeOptions.ProcessEntry broker = options.startupSequence().get(0);
        assertThat(broker.className()).isEqualTo("a.Broker");
        assertThat(broker.options().getInt("port")).isEqualTo(1);
        assertThat(broker.requires()).isEmpty();
        NodeOptions.ProcessEntry http = options.startupSequence().get(2);
        assertThat(http.options().getString("host")).isEqualTo("localhost");
        assertThat(http.requires()).as("a name set to null is not required")
            .containsExactlyEntriesOf(Map.of("serviceManager", "pipeline"));
    }

    @Test
    void anEmptySequenceStartsNothing() {
        NodeOptions options = NodeOptions.fromConfig(
            ConfigFactory.parseString("startup-sequence = []").withFallback(COMPLETE));

        assertThat(options.startupSequence()).isEmpty();
    }

    @Test
    void theSequenceIsRequired() {
        assertThatThrownBy(() -> NodeOptions.fromConfig(COMPLETE.withoutPath("startup-sequence")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Node: setting 'startup-sequence' is missing");
    }

    @Test
    void theProcessesAreRequired() {
        assertThatThrownBy(() -> NodeOptions.fromConfig(COMPLETE.withoutPath("processes")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Node: setting 'processes' is missing");
    }

    @Test
    void anUnknownSettingOfTheBlockIsRejected() {
        assertThatThrownBy(() -> NodeOptions.fromConfig(ConfigFactory.parseString("other = 1").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("Node: unknown setting 'other'")
            .hasMessageEndingWith("Known settings: processes, startup-sequence");
    }

    @Test
    void theClassNameOfAProcessIsRequired() {
        assertThatThrownBy(() -> NodeOptions.fromConfig(COMPLETE.withoutPath("processes.unused.className")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Node, process 'unused': setting 'className' is missing");
    }

    @Test
    void theOptionsOfAProcessAreRequired() {
        assertThatThrownBy(() -> NodeOptions.fromConfig(COMPLETE.withoutPath("processes.pipeline.options")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Node, process 'pipeline': setting 'options' is missing");
    }

    @Test
    void anUnknownSettingOfAProcessIsRejected() {
        Config config = ConfigFactory.parseString("processes.broker.enabled = true").withFallback(COMPLETE);

        assertThatThrownBy(() -> NodeOptions.fromConfig(config))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("Node, process 'broker': unknown setting 'enabled'")
            .hasMessageEndingWith("Known settings: className, options, require");
    }

    @Test
    void aProcessThatIsNoBlockIsRejected() {
        Config config = ConfigFactory.parseString("processes.broker = 1").withFallback(COMPLETE);

        assertThatThrownBy(() -> NodeOptions.fromConfig(config))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("Node, process 'broker': the entry is no block but number");
    }

    @Test
    void aRequireThatIsNoBlockIsRejected() {
        Config config = ConfigFactory.parseString("processes.http.require = \"pipeline\"").withFallback(COMPLETE);

        assertThatThrownBy(() -> NodeOptions.fromConfig(config))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Node, process 'http': setting 'require' must be a block of named entries, but is string");
    }

    @Test
    void aRequiredNameThatIsNoStringIsRejected() {
        Config config = ConfigFactory.parseString("processes.http.require.serviceManager = [pipeline]")
            .withFallback(COMPLETE);

        assertThatThrownBy(() -> NodeOptions.fromConfig(config)).isInstanceOf(ConfigException.WrongType.class);
    }

    @Test
    void aNameTwiceInTheSequenceIsRejected() {
        Config config = ConfigFactory.parseString("startup-sequence = [broker, pipeline, broker]").withFallback(COMPLETE);

        assertThatThrownBy(() -> NodeOptions.fromConfig(config))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Node: setting 'startup-sequence' names 'broker' twice");
    }

    @Test
    void aNameOfTheSequenceWithoutAnEntryIsRejected() {
        Config config = ConfigFactory.parseString("startup-sequence = [broker, missing]").withFallback(COMPLETE);

        assertThatThrownBy(() -> NodeOptions.fromConfig(config))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Node: setting 'startup-sequence' names 'missing', which is no entry of 'processes'");
    }

    @Test
    void aNameOfTheSequenceWhoseEntryIsSetToNullIsRejected() {
        Config config = ConfigFactory.parseString("startup-sequence = [removed]").withFallback(COMPLETE);

        assertThatThrownBy(() -> NodeOptions.fromConfig(config))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Node: setting 'startup-sequence' names 'removed', which is no entry of 'processes'");
    }

    @Test
    void aProcessThatRequiresOneAfterItIsRejected() {
        Config config = ConfigFactory.parseString("startup-sequence = [broker, http, pipeline]").withFallback(COMPLETE);

        assertThatThrownBy(() -> NodeOptions.fromConfig(config))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Node, process 'http': setting 'require.serviceManager' names 'pipeline', "
                + "which does not stand before 'http' in 'startup-sequence'");
    }

    @Test
    void aProcessThatRequiresOneOutsideTheSequenceIsRejected() {
        Config config = ConfigFactory.parseString("startup-sequence = [broker, http]").withFallback(COMPLETE);

        assertThatThrownBy(() -> NodeOptions.fromConfig(config))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Node, process 'http': setting 'require.serviceManager' names 'pipeline', "
                + "which does not stand before 'http' in 'startup-sequence'");
    }

    @Test
    void aProcessThatRequiresAnUndefinedOneIsRejected() {
        Config config = ConfigFactory.parseString("processes.http.require.serviceManager = nowhere").withFallback(COMPLETE);

        assertThatThrownBy(() -> NodeOptions.fromConfig(config))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Node, process 'http': setting 'require.serviceManager' names 'nowhere', "
                + "which does not stand before 'http' in 'startup-sequence'");
    }

    @Test
    void aProcessOutsideTheSequenceIsReadAndItsRequiresAreNotChecked() {
        Config config = ConfigFactory.parseString("processes.unused.require.x = nowhere").withFallback(COMPLETE);

        assertThat(NodeOptions.fromConfig(config).startupSequence()).extracting(NodeOptions.ProcessEntry::name)
            .containsExactly("broker", "pipeline", "http");
    }
}
